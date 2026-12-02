package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Inet6Address
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class Slice1ToolsRound2HardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeCtx(
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        sandboxConfig: SandboxConfig = SandboxConfig(protectSensitiveFiles = true),
    ): Pair<File, ToolContext> {
        val filesDir = tmp.newFolder("r2_files_${System.nanoTime()}")
        val ws = File(filesDir, "ws").apply { mkdirs() }
        val ctx = ToolContext(
            conversationId = 1L,
            turnId = "turn_r2",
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
    fun `ReadFileTool bounds huge single line and ListDirTool blocks symlink subdir escape`() = runBlocking {
        val (ws, ctx) = makeCtx()
        File(ws, "minified.js").writeText("X".repeat(120_000) + "\nsecond line\n")

        val readRes = ReadFileTool().execute(buildJsonObject { put("path", "minified.js") }, ctx)
        assertTrue(readRes.success)
        assertTrue(readRes.output.contains("line truncated at 4096 chars"))
        assertTrue(readRes.output.contains("2: second line"))
        assertTrue("Bounded single-line output must stay compact", readRes.output.length < 6_000)

        File(ws, "sub/inside.txt").apply {
            parentFile?.mkdirs()
            writeText("inside")
        }
        File(ws, "other/sibling_secret.txt").apply {
            parentFile?.mkdirs()
            writeText("sibling")
        }
        Files.createSymbolicLink(File(ws, "sub/link_other").toPath(), File(ws, "other").toPath())

        val listRes = ListDirTool().execute(
            buildJsonObject {
                put("path", "sub")
                put("max_depth", 3)
            },
            ctx,
        )
        assertTrue(listRes.success)
        assertTrue(listRes.output.contains("inside.txt"))
        assertFalse("ListDirTool must not follow symlink out of requested subdir", listRes.output.contains("sibling_secret.txt"))
    }

    @Test
    fun `EditFileTool preserves POSIX executable bit on edited scripts`() = runBlocking {
        val (ws, ctx) = makeCtx()
        val script = File(ws, "deploy.sh").apply {
            writeText("#!/bin/sh\necho old\n")
            setExecutable(true, false)
        }
        assertTrue(script.canExecute())

        val res = EditFileTool().execute(
            buildJsonObject {
                put("path", "deploy.sh")
                put("old_text", "echo old")
                put("new_text", "echo new")
            },
            ctx,
        )
        assertTrue("Edit should succeed: ${res.output}", res.success)
        assertEquals("#!/bin/sh\necho new\n", script.readText())
        assertTrue("Atomic edit must preserve +x executable bit", script.canExecute())
    }

    @Test
    fun `ApplyPatchTool rolls back earlier files and preserves POSIX executable bit when later hunk fails`() = runBlocking {
        val (ws, ctx) = makeCtx()
        val script = File(ws, "run.sh").apply {
            writeText("#!/bin/sh\necho orig\n")
            setExecutable(true, false)
        }
        val second = File(ws, "second.txt").apply { writeText("actual line\n") }

        val failingPatch = """
            *** Begin Patch
            *** Update File: run.sh
            @@
            -echo orig
            +echo patched
            *** Update File: second.txt
            @@
            -nonexistent line
            +boom
            *** End Patch
        """.trimIndent()

        val res = ApplyPatchTool().execute(buildJsonObject { put("patch", failingPatch) }, ctx)
        assertFalse("Patch with mismatched second hunk must fail", res.success)
        assertEquals("#!/bin/sh\necho orig\n", script.readText())
        assertTrue("Rollback must preserve POSIX +x executable bit", script.canExecute())
        assertEquals("actual line\n", second.readText())
    }

    @Test
    fun `WebNetworkGuard unwrapIpv4MappedIpv6 avoids reverse DNS and cancels stalled response stream promptly`() = runBlocking {
        val mapped = Inet6Address.getByAddress(
            null,
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
            -1,
        )
        val t0 = System.nanoTime()
        val unwrapped = WebNetworkGuard.unwrapIpv4MappedIpv6(mapped)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
        assertEquals("169.254.169.254", unwrapped.hostAddress)
        assertTrue("Unwrapping IPv4-mapped IPv6 must not block on reverse DNS (took ${elapsedMs}ms)", elapsedMs < 500L)

        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain")
                    .setBody("chunk-" + "B".repeat(32 * 1024))
                    .throttleBody(8, 5, TimeUnit.SECONDS),
            )
            val client = OkHttpClient.Builder()
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
            val req = Request.Builder().url(server.url("/slow")).get().build()
            val caughtCancel = AtomicBoolean(false)

            val job = async(Dispatchers.IO) {
                try {
                    WebNetworkGuard.executeCancellableAndUse(client, req) { res ->
                        WebNetworkGuard.readBoundedBodyCancellable(res.body, 32 * 1024)
                    }
                } catch (e: CancellationException) {
                    caughtCancel.set(true)
                    throw e
                }
            }
            delay(200L)
            val cancelStart = System.nanoTime()
            withTimeout(2_500L) {
                job.cancelAndJoin()
            }
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStart)
            assertTrue("Stalled HTTP body stream must cancel promptly (took ${cancelElapsedMs}ms)", cancelElapsedMs < 2_500L)
            assertTrue("CancellationException must propagate instead of hanging or being swallowed", caughtCancel.get())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `WebSearchTool follows validated redirects and strips sensitive headers across origin changes`() = runBlocking {
        val serverA = MockWebServer().apply { start() }
        val serverB = MockWebServer().apply { start() }
        try {
            // Cross-origin 302 from serverA -> serverB for Brave Search: X-Subscription-Token must be stripped!
            serverA.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", serverB.url("/brave-final").toString()),
            )
            serverB.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"web":{"results":[{"title":"Redirected Brave Result","url":"https://example.com/ok","description":"ok"}]}}"""),
            )

            // Same-origin 302 for DuckDuckGo under sandboxConfig != null
            serverA.enqueue(
                MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/ddg-final"),
            )
            serverA.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html")
                    .setBody(
                        """
                        <html><body><div class="result">
                          <a class="result__a" href="https://example.org/ddg">DDG Redirected</a>
                          <a class="result__snippet">Works across 302.</a>
                        </div></body></html>
                        """.trimIndent(),
                    ),
            )

            val tool = WebSearchTool(
                httpClient = OkHttpClient(),
                settingsProvider = { SearchSettings(SearchProvider.BRAVE, "brave-secret-token") },
                duckDuckGoUrl = serverA.url("/ddg").toString(),
                braveUrl = serverA.url("/brave").toString(),
            )
            val unrestricted = SandboxConfig(networkMode = SandboxNetworkMode.UNRESTRICTED)

            val braveRes = tool.searchDirect(
                query = "kotlin",
                maxResults = 3,
                settings = SearchSettings(SearchProvider.BRAVE, "brave-secret-token"),
                sandboxMode = SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = unrestricted,
            )
            assertTrue("Brave 302 redirect should succeed: ${braveRes.output}", braveRes.success)
            assertTrue(braveRes.output.contains("Redirected Brave Result"))

            val reqA = serverA.takeRequest()
            val reqB = serverB.takeRequest()
            assertEquals("brave-secret-token", reqA.getHeader("X-Subscription-Token"))
            assertNull("Sensitive auth header must be stripped on cross-origin redirect", reqB.getHeader("X-Subscription-Token"))

            val ddgRes = tool.searchDirect(
                query = "kotlin",
                maxResults = 3,
                settings = SearchSettings(SearchProvider.DUCKDUCKGO),
                sandboxMode = SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = unrestricted,
            )
            assertTrue("DDG 302 redirect should succeed: ${ddgRes.output}", ddgRes.success)
            assertTrue(ddgRes.output.contains("DDG Redirected"))
        } finally {
            serverA.shutdown()
            serverB.shutdown()
        }
    }
}
