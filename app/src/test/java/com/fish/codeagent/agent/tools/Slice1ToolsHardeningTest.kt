package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class Slice1ToolsHardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeCtx(
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        sandboxConfig: SandboxConfig = SandboxConfig(protectSensitiveFiles = true),
    ): Pair<File, ToolContext> {
        val filesDir = tmp.newFolder("files_${System.nanoTime()}")
        val ws = File(filesDir, "ws").apply { mkdirs() }
        val ctx = ToolContext(
            conversationId = 1L,
            turnId = "turn_hardening",
            workspaceId = "demo",
            workspaceHostDir = ws,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = sandboxConfig.protectSensitiveFiles),
            checkpointManager = CheckpointManager(filesDir),
            sandboxMode = sandboxMode,
            sandboxConfig = sandboxConfig,
        )
        return ws to ctx
    }

    @Test
    fun `WebFetchTool blocks SSRF private IPs, metadata, public-to-loopback redirects, offline mode, binary types, and caps body`() = runBlocking {
        val (_, allowlistCtx) = makeCtx(
            sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.ALLOWLIST_PROXY),
        )
        val (_, offlineCtx) = makeCtx(
            sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.OFFLINE),
        )
        val (_, unrestrictedCtx) = makeCtx(
            sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.UNRESTRICTED),
        )

        // 1. Metadata & RFC1918 SSRF blocked even in UNRESTRICTED mode
        val fakeDns: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "metadata.evil" -> arrayOf(InetAddress.getByAddress(host, byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                "lan.evil" -> arrayOf(InetAddress.getByAddress(host, byteArrayOf(192.toByte(), 168.toByte(), 1, 10)))
                "public.example.com" -> arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
                "localhost", "127.0.0.1" -> arrayOf(InetAddress.getLoopbackAddress())
                else -> arrayOf(InetAddress.getByAddress(host, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)))
            }
        }
        val tool = WebFetchTool(OkHttpClient(), maxResponseBytes = 512, dnsResolver = fakeDns)

        val metaRes = tool.execute(buildJsonObject { put("url", "http://metadata.evil/latest/meta-data/") }, unrestrictedCtx)
        assertFalse(metaRes.success)
        assertTrue(metaRes.output.contains("Blocked SSRF", ignoreCase = true))

        val lanRes = tool.execute(buildJsonObject { put("url", "http://lan.evil/admin") }, unrestrictedCtx)
        assertFalse(lanRes.success)
        assertTrue(lanRes.output.contains("Blocked SSRF", ignoreCase = true))

        // 2. Sandbox OFFLINE & ALLOWLIST_PROXY enforced + DNS-to-loopback domain rejection + IPv4-mapped IPv6 SSRF + DNS pinning
        val offlineRes = tool.execute(buildJsonObject { put("url", "https://public.example.com/doc") }, offlineCtx)
        assertFalse(offlineRes.success)
        assertTrue(offlineRes.output.contains("OFFLINE"))

        val unallowedRes = tool.execute(buildJsonObject { put("url", "https://not-allowlisted.example/doc") }, allowlistCtx)
        assertFalse(unallowedRes.success)
        assertTrue(unallowedRes.output.contains("allowlist", ignoreCase = true))

        // DNS-to-loopback domain (`evil-loopback.com` -> 127.0.0.1 / ::1) must NEVER bypass SSRF, OFFLINE, or ALLOWLIST_PROXY
        val loopbackSpoofDns: (String) -> Array<InetAddress> = { host ->
            when (host) {
                "evil-loopback.com" -> arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                "evil-loopback6.com" -> arrayOf(Inet6Address.getByAddress(host, byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1), -1))
                else -> arrayOf(InetAddress.getLoopbackAddress())
            }
        }
        val spoofTool = WebFetchTool(OkHttpClient(), dnsResolver = loopbackSpoofDns)
        val spoofUnrestricted = spoofTool.execute(buildJsonObject { put("url", "http://evil-loopback.com/admin") }, unrestrictedCtx)
        assertFalse("Non-loopback domain resolving to 127.0.0.1 must be blocked even in UNRESTRICTED mode", spoofUnrestricted.success)
        val spoofV6 = spoofTool.execute(buildJsonObject { put("url", "http://evil-loopback6.com/admin") }, unrestrictedCtx)
        assertFalse("Non-loopback domain resolving to ::1 must be blocked", spoofV6.success)
        val spoofOffline = spoofTool.execute(buildJsonObject { put("url", "http://evil-loopback.com/admin") }, offlineCtx)
        assertFalse("Non-loopback domain resolving to 127.0.0.1 must be blocked in OFFLINE mode", spoofOffline.success)
        val (_, allowlistedEvilCtx) = makeCtx(
            sandboxConfig = SandboxConfig(
                networkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
                allowedDomains = listOf("evil-loopback.com"),
            ),
        )
        val spoofAllowlisted = spoofTool.execute(buildJsonObject { put("url", "http://evil-loopback.com/admin") }, allowlistedEvilCtx)
        assertFalse("Allowlisted domain resolving to 127.0.0.1 must still be blocked as SSRF", spoofAllowlisted.success)

        // IPv4-mapped IPv6 (`::ffff:169.254.169.254`, `::ffff:10.0.0.1`, `::ffff:100.64.0.1`, `::ffff:127.0.0.1`) constructed as 16-byte Inet6Address
        fun ipv4Mapped(host: String, a: Int, b: Int, c: Int, d: Int): Inet6Address =
            Inet6Address.getByAddress(
                host,
                byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), a.toByte(), b.toByte(), c.toByte(), d.toByte()),
                -1,
            )
        for (mapped in listOf(
            ipv4Mapped("mapped-meta.evil", 169, 254, 169, 254),
            ipv4Mapped("mapped-rfc1918.evil", 10, 0, 0, 1),
            ipv4Mapped("mapped-cgnat.evil", 100, 64, 0, 1),
            ipv4Mapped("mapped-loopback.evil", 127, 0, 0, 1),
        )) {
            val blocked = runCatching {
                WebNetworkGuard.validateAddress(mapped.hostName, mapped, allowLoopback = false)
            }.isFailure
            assertTrue("IPv4-mapped IPv6 ${mapped.hostAddress} must be blocked", blocked)
        }

        // 3. Public-to-loopback redirect blocked, DNS pinning (single lookup), binary content-type rejected, and oversized body capped
        val server = MockWebServer().apply { start() }
        try {
            val port = server.port
            // DNS pinning test: 2nd DNS lookup would rebind to 169.254.169.254; pinned OkHttp must perform ONLY 1 lookup
            val dnsLookups = AtomicInteger(0)
            val rebindingDns: (String) -> Array<InetAddress> = { host ->
                val callNo = dnsLookups.incrementAndGet()
                if (callNo == 1) {
                    arrayOf(InetAddress.getByAddress(host, byteArrayOf(127, 0, 0, 1)))
                } else {
                    arrayOf(InetAddress.getByAddress(host, byteArrayOf(169.toByte(), 254.toByte(), 169.toByte(), 254.toByte())))
                }
            }
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/plain").setBody("pinned-ok"))
            val pinnedTool = WebFetchTool(OkHttpClient(), dnsResolver = rebindingDns)
            val pinnedRes = pinnedTool.execute(buildJsonObject { put("url", "http://localhost:$port/pin") }, unrestrictedCtx)
            assertTrue("Pinned fetch should succeed on 1st validated IP: ${pinnedRes.output}", pinnedRes.success)
            assertTrue(pinnedRes.output.contains("pinned-ok"))
            assertEquals("OkHttp must use pinned DNS addresses with zero second lookup", 1, dnsLookups.get())
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/octet-stream")
                    .setBody("binary-data"),
            )
            val binRes = tool.execute(buildJsonObject { put("url", server.url("/file.bin").toString()) }, unrestrictedCtx)
            assertFalse(binRes.success)
            assertTrue(binRes.output.contains("binary", ignoreCase = true))

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("A".repeat(2048)),
            )
            val capRes = tool.execute(buildJsonObject { put("url", server.url("/huge.txt").toString()) }, unrestrictedCtx)
            assertTrue(capRes.success)
            assertTrue(capRes.output.contains("capped at"))
            assertTrue(capRes.output.length < 1024)

            // Direct redirect-to-metadata check
            server.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "http://metadata.evil/secret"),
            )
            val redirRes = tool.execute(buildJsonObject { put("url", server.url("/go").toString()) }, unrestrictedCtx)
            assertFalse(redirRes.success)
            assertTrue(redirRes.output.contains("Blocked SSRF", ignoreCase = true))

            // Verify public-to-loopback validation fails when allowLoopback = false
            val blockedLoopback = runCatching {
                WebNetworkGuard.validateUrlAndPolicy(
                    rawUrl = "http://127.0.0.1:$port/internal",
                    sandboxMode = SandboxMode.WORKSPACE_WRITE,
                    sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.UNRESTRICTED),
                    allowLoopback = false,
                    dnsResolver = fakeDns,
                )
            }.isFailure
            assertTrue(blockedLoopback)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `WebSearchTool enforces offline and allowlist sandbox, redacts api key, and avoids double URL-decoding uddg`() = runBlocking {
        val (_, offlineCtx) = makeCtx(sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.OFFLINE))
        val (_, allowlistCtx) = makeCtx(sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.ALLOWLIST_PROXY))
        val remoteTool = WebSearchTool(
            httpClient = OkHttpClient(),
            settingsProvider = { SearchSettings(SearchProvider.DUCKDUCKGO) },
        )
        val offlineRes = remoteTool.execute(buildJsonObject { put("query", "kotlin") }, offlineCtx)
        assertFalse(offlineRes.success)
        assertTrue(offlineRes.output.contains("OFFLINE"))

        val allowlistRes = remoteTool.execute(buildJsonObject { put("query", "kotlin") }, allowlistCtx)
        assertFalse("ALLOWLIST_PROXY must block non-allowlisted DuckDuckGo endpoint", allowlistRes.success)
        assertTrue(allowlistRes.output.contains("allowlist", ignoreCase = true))

        val tavilyAllowlistRes = remoteTool.searchDirect(
            query = "kotlin",
            settings = SearchSettings(SearchProvider.TAVILY, "tvly-key"),
            sandboxMode = SandboxMode.WORKSPACE_WRITE,
            sandboxConfig = SandboxConfig(networkMode = SandboxNetworkMode.ALLOWLIST_PROXY),
        )
        assertFalse("ALLOWLIST_PROXY must block non-allowlisted Tavily endpoint", tavilyAllowlistRes.success)
        assertTrue(tavilyAllowlistRes.output.contains("allowlist", ignoreCase = true))

        // Double-decode check: %2B should become '+', NOT space
        val unwrapped = remoteTool.unwrapDuckDuckGoHref(
            "//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fsearch%3Fq%3Dc%252B%252B",
        )
        assertEquals("https://example.com/search?q=c%2B%2B", unwrapped)

        // API key redaction in error body
        val server = MockWebServer().apply { start() }
        try {
            val secretKey = "tvly-super-secret-token-999"
            server.enqueue(MockResponse().setResponseCode(400).setBody("Invalid request with api_key=$secretKey"))
            val localTool = WebSearchTool(
                httpClient = OkHttpClient(),
                settingsProvider = { SearchSettings(SearchProvider.TAVILY, secretKey) },
                tavilyUrl = server.url("/tavily").toString(),
            )
            val errRes = localTool.searchDirect("q", 3, SearchSettings(SearchProvider.TAVILY, secretKey))
            assertFalse(errRes.success)
            assertFalse("API key must not leak in error output", errRes.output.contains(secretKey))
            assertTrue(errRes.output.contains("[REDACTED]"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `FileReadTools and FileSearchTools block symlink escapes, survive cyclic symlinks, fix subdir glob and truncated footer`() = runBlocking {
        val outsideDir = tmp.newFolder("outside_secret")
        val outsideSecret = File(outsideDir, "secret.txt").apply { writeText("TOP_SECRET_OUTSIDE_TOKEN") }

        val (ws, ctx) = makeCtx(sandboxConfig = SandboxConfig(protectSensitiveFiles = true))
        File(ws, ".env").writeText("API_KEY=HIDDEN_ENV_SECRET")
        File(ws, "sub/src/App.kt").apply {
            parentFile?.mkdirs()
            writeText("fun main() {}\n")
        }
        File(ws, "other/OutsideSub.kt").apply {
            parentFile?.mkdirs()
            writeText("const val OTHER_SUBDIR_TOKEN = 1\n")
        }
        // Symlink to outside directory, symlink to outside file, symlink to .env, cyclic loop, and subdir symlink to sibling
        Files.createSymbolicLink(File(ws, "escape_dir").toPath(), outsideDir.toPath())
        Files.createSymbolicLink(File(ws, "escape_file.txt").toPath(), outsideSecret.toPath())
        Files.createSymbolicLink(File(ws, "innocent.txt").toPath(), File(ws, ".env").toPath())
        Files.createSymbolicLink(File(ws, "sub/loop").toPath(), ws.toPath())
        Files.createSymbolicLink(File(ws, "sub/link_other").toPath(), File(ws, "other").toPath())

        // Glob subdir matching + symlink/loop safety (scoped walk must stay inside `sub`)
        val globSub = GlobTool().execute(buildJsonObject { put("pattern", "src/*.kt"); put("path", "sub") }, ctx)
        assertTrue(globSub.success)
        assertEquals("sub/src/App.kt", globSub.output.trim())

        val globSubAll = GlobTool().execute(buildJsonObject { put("pattern", "**/*.kt"); put("path", "sub") }, ctx)
        assertTrue(globSubAll.success)
        assertTrue(globSubAll.output.contains("sub/src/App.kt"))
        assertFalse("Scoped subdir glob must not escape via symlink into sibling dir", globSubAll.output.contains("OutsideSub.kt"))
        assertFalse(globSubAll.output.contains(".."))

        val grepSub = GrepTool().execute(buildJsonObject { put("pattern", "OTHER_SUBDIR_TOKEN"); put("path", "sub") }, ctx)
        assertTrue(grepSub.success)
        assertTrue("Scoped subdir grep must not follow symlink into sibling dir", grepSub.output.contains("No matches found"))

        val globAll = GlobTool().execute(buildJsonObject { put("pattern", "**/*.txt") }, ctx)
        assertTrue(globAll.success)
        assertFalse(globAll.output.contains("escape_file"))
        assertFalse(globAll.output.contains("secret.txt"))
        assertFalse(globAll.output.contains("innocent.txt"))

        // Grep must NOT exfiltrate outside files or .env via symlink, and must NOT StackOverflow on loop
        val grepOutside = GrepTool().execute(buildJsonObject { put("pattern", "TOP_SECRET_OUTSIDE_TOKEN") }, ctx)
        assertTrue(grepOutside.success)
        assertTrue(grepOutside.output.contains("No matches found"))

        val grepEnv = GrepTool().execute(buildJsonObject { put("pattern", "HIDDEN_ENV_SECRET") }, ctx)
        assertTrue(grepEnv.success)
        assertTrue(grepEnv.output.contains("No matches found"))

        // ReadFileTool emits 'more lines' footer even when file content itself contains the word 'truncated'
        val docFile = File(ws, "notes.txt")
        docFile.writeText("line 1 mentions truncated output\nline 2\nline 3\nline 4\n")
        val readRes = ReadFileTool().execute(
            buildJsonObject { put("path", "notes.txt"); put("start_line", 1); put("end_line", 2) },
            ctx,
        )
        assertTrue(readRes.success)
        assertTrue(readRes.output.contains("2 more lines"))

        // isLikelyBinary API-26 safe detection
        val binFile = File(ws, "raw.bin").apply { writeBytes(byteArrayOf(0x41, 0x00, 0x42)) }
        assertTrue(SafeFileIo.isLikelyBinary(binFile))
        assertFalse(SafeFileIo.isLikelyBinary(docFile))
    }

    @Test
    fun `ApplyPatchParser handles blank separators and End Patch context lines, ApplyPatchTool fixes pure-add off-by-one, DiffGenerator headers`() = runBlocking {
        val (ws, ctx) = makeCtx()
        File(ws, "a.txt").writeText("alpha\n*** End Patch\nbeta\n")
        File(ws, "b.txt").writeText("one\ntwo\nthree\n")

        val codexPatch = """
            *** Begin Patch
            *** Update File: a.txt
            @@
             alpha
             *** End Patch
            -beta
            +BETA

            *** Update File: b.txt
            @@
             one
            -two
            +TWO
             three
            *** End Patch
        """.trimIndent()

        val res = ApplyPatchTool().execute(buildJsonObject { put("patch", codexPatch) }, ctx)
        assertTrue("Expected patch to succeed: ${res.output}", res.success)
        assertEquals("alpha\n*** End Patch\nBETA\n", File(ws, "a.txt").readText())
        assertEquals("one\nTWO\nthree\n", File(ws, "b.txt").readText())

        // Unified diff pure addition after line 2 (`@@ -2,0 +3,2 @@`)
        File(ws, "lines.txt").writeText("L1\nL2\nL3\n")
        val pureAddDiff = """
            --- a/lines.txt
            +++ b/lines.txt
            @@ -2,0 +3,2 @@
            +INS1
            +INS2
        """.trimIndent()
        val addRes = ApplyPatchTool().execute(buildJsonObject { put("patch", pureAddDiff) }, ctx)
        assertTrue("Expected pure-add unified diff to succeed: ${addRes.output}", addRes.success)
        assertEquals("L1\nL2\nINS1\nINS2\nL3\n", File(ws, "lines.txt").readText())

        // DiffGenerator standard @@ -0,0 +1,2 @@ and @@ -1,2 +0,0 @@ headers
        val newDiff = DiffGenerator.unifiedDiff("new.kt", null, "a\nb\n")
        assertTrue(newDiff.unifiedDiff.contains("@@ -0,0 +1,2 @@"))
        val delDiff = DiffGenerator.unifiedDiff("old.kt", "a\nb\n", "")
        assertTrue(delDiff.unifiedDiff.contains("@@ -1,2 +0,0 @@"))
    }

    @Test
    fun `EditFileMatcher Tier 3 deletes lines cleanly without stray blank line and preserves mixed tab indent`() {
        val source = "fun f() {\n    val keep = 1\n    val drop = 2\n    return keep\n}\n"
        val deleted = EditFileMatcher.replace(
            source = source,
            oldText = "      val drop = 2\n",
            newText = "",
            replaceAll = false,
        ).getOrThrow()
        assertEquals("fun f() {\n    val keep = 1\n    return keep\n}\n", deleted)

        val tabSource = "\tval a = 1\n\tval b = 2\n"
        val reindented = EditFileMatcher.replace(
            source = tabSource,
            oldText = "\t  val a = 1",
            newText = "\t  val a = 42",
            replaceAll = false,
        ).getOrThrow()
        assertEquals("\tval a = 42\n\tval b = 2\n", reindented)
    }

    @Test
    fun `ToolRegistry rethrows CancellationException from dynamicToolsProvider`() = runBlocking {
        val registry = ToolRegistry(
            tools = emptyList(),
            dynamicToolsProvider = { throw CancellationException("cancelled") },
        )
        var caughtCancel = false
        try {
            registry.resolveAllTools()
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue(caughtCancel)
    }
}
