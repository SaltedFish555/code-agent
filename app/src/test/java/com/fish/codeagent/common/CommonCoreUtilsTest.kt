package com.fish.codeagent.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.StringReader
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class CommonCoreUtilsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `PathConfinement blocks POSIX symlink dot-dot escapes dangling chains loops and non-existent root symlink ancestors`() {
        val root = tmp.newFolder("pc_root")
        val outside = tmp.newFolder("pc_outside")
        val secret = File(outside, "secret.txt").apply { writeText("top-secret") }
        val sub = File(root, "sub").apply { mkdirs() }

        // 1. POSIX symlink-.. escape: sub/up -> .. resolves to root, then .. escapes root
        Files.createSymbolicLink(File(sub, "up").toPath(), Paths.get(".."))
        val escapeRel = "sub/up/../${outside.name}/${secret.name}"
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, escapeRel) is PathConfinement.ResolveResult.Escaped)
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, File(root, escapeRel).toPath()) is PathConfinement.ResolveResult.Escaped)
        assertFalse(PathConfinement.isConfinedWithin(File(root, escapeRel), root))

        val insideFile = File(root, "ok.txt").apply { writeText("ok") }
        val valid = PathConfinement.resolveCanonicalLeftToRight(root, "sub/up/ok.txt")
        assertEquals(insideFile.canonicalFile.toPath(), (valid as PathConfinement.ResolveResult.Confined).canonicalPath)

        // 2. Dangling symlink chains (inside vs escaping) and symlink loop
        Files.createSymbolicLink(File(root, "link_b").toPath(), Paths.get("sub/future.txt"))
        Files.createSymbolicLink(File(root, "link_a").toPath(), Paths.get("link_b"))
        val danglingOk = PathConfinement.resolveCanonicalLeftToRight(root, "link_a")
        assertEquals(File(sub, "future.txt").canonicalFile.toPath(), (danglingOk as PathConfinement.ResolveResult.Confined).canonicalPath)

        Files.createSymbolicLink(File(root, "esc_b").toPath(), Paths.get("../../etc/shadow"))
        Files.createSymbolicLink(File(root, "esc_a").toPath(), Paths.get("esc_b"))
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "esc_a") is PathConfinement.ResolveResult.Escaped)

        Files.createSymbolicLink(File(root, "loop1").toPath(), Paths.get("loop2"))
        Files.createSymbolicLink(File(root, "loop2").toPath(), Paths.get("loop1"))
        val loopRes = PathConfinement.resolveCanonicalLeftToRight(root, "loop1") as PathConfinement.ResolveResult.Escaped
        assertEquals("symlink-loop", loopRes.leafHint)

        // 3. Absolute symlink, strict non-symlink store mode, and followLeafSymlink=false
        Files.createSymbolicLink(File(root, "abs_in").toPath(), insideFile.canonicalFile.toPath())
        Files.createSymbolicLink(File(root, "leaf_out").toPath(), outside.canonicalFile.toPath())
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "abs_in", allowAbsoluteSymlinks = true) is PathConfinement.ResolveResult.Confined)
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "abs_in", allowAbsoluteSymlinks = false) is PathConfinement.ResolveResult.Escaped)
        assertFalse(PathConfinement.isConfinedWithin(File(root, "abs_in"), root, allowSymlinks = false))
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "leaf_out", followLeafSymlink = false) is PathConfinement.ResolveResult.Confined)
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "leaf_out/child", followLeafSymlink = false) is PathConfinement.ResolveResult.Escaped)

        // 4. Non-existent root under symlink ancestor vs legitimate non-existent root
        File(outside, "existing_sub").mkdirs()
        val badRoot1 = File(root, "leaf_out/missing")
        val badRoot2 = File(root, "leaf_out/existing_sub/missing")
        val badRoot3 = File(root, "leaf_out/existing_sub")
        assertFalse(PathConfinement.isConfinedWithin(File(badRoot1, "f.md"), badRoot1))
        assertFalse(PathConfinement.isConfinedWithin(File(badRoot2, "f.md"), badRoot2))
        assertFalse(PathConfinement.isConfinedWithin(File(badRoot3, "f.md"), badRoot3))

        val legitRoot = File(root, "fresh_dir/nested")
        assertTrue(PathConfinement.isConfinedWithin(File(legitRoot, "f.md"), legitRoot))
        assertFalse(PathConfinement.isConfinedWithin(File(legitRoot, "../escape.md"), legitRoot))

        // 5. POSIX literal backslash symlink name (a\b -> outside) must NOT be split on '\'
        Files.createSymbolicLink(File(root, "a\\b").toPath(), outside.canonicalFile.toPath())
        val backslashEscapeFile = File(root, "a\\b/${secret.name}")
        assertTrue(PathConfinement.resolveCanonicalLeftToRight(root, "a\\b/${secret.name}") is PathConfinement.ResolveResult.Escaped)
        assertFalse(PathConfinement.isConfinedWithin(backslashEscapeFile, root))
        assertNull(SafeFileIo.readTextBoundedStrict(backslashEscapeFile, 1024, allowedRoot = root))
        val mkdirBackslashThrew = try {
            PathConfinement.createDirectoriesConfined(root, File(root, "a\\b/pwned").toPath()); false
        } catch (_: IOException) { true }
        assertTrue(mkdirBackslashThrew)

        // 6. Non-existent root directly under OS root alias (/tmp) is permitted
        val tmpAliasRoot = File("/tmp/codeagent_nonexistent_alias_${System.nanoTime()}")
        if (!tmpAliasRoot.exists()) {
            assertTrue(PathConfinement.isConfinedWithin(File(tmpAliasRoot, "f.md"), tmpAliasRoot))
        }
    }

    @Test
    fun `PathConfinement createDirectoriesConfined and isNonSymlinkChild enforce containment`() {
        val root = tmp.newFolder("mkdir_root")
        val outside = tmp.newFolder("mkdir_outside")

        val created = PathConfinement.createDirectoriesConfined(root, File(root, "a/b/c").toPath())
        assertTrue(Files.isDirectory(created) && created.startsWith(root.canonicalFile.toPath()))

        Files.createSymbolicLink(File(root, "sym_in").toPath(), Paths.get("real_target"))
        val viaSym = PathConfinement.createDirectoriesConfined(root, File(root, "sym_in/child").toPath())
        assertEquals(File(root, "real_target/child").canonicalFile.toPath(), viaSym)

        Files.createSymbolicLink(File(root, "sym_out").toPath(), Paths.get("../${outside.name}"))
        val escapedThrew = try {
            PathConfinement.createDirectoriesConfined(root, File(root, "sym_out/pwned").toPath())
            false
        } catch (_: IOException) {
            true
        }
        assertTrue(escapedThrew)
        assertFalse(File(outside, "pwned").exists())

        val direct = File(root, "plain.txt").apply { writeText("ok") }
        Files.createSymbolicLink(File(root, "child_link.txt").toPath(), direct.toPath())
        assertTrue(PathConfinement.isNonSymlinkChild(direct, root.canonicalFile))
        assertFalse(PathConfinement.isNonSymlinkChild(File(root, "child_link.txt"), root.canonicalFile))
    }

    @Test
    fun `SafeFileIo preserves POSIX +x enforces ownerOnly 0600 rejects symlink writes and bounds reads`() {
        val dir = tmp.newFolder("safe_io")

        // Preserve POSIX +x permissions on atomic overwrite
        val script = File(dir, "run.sh").apply { writeText("#!/bin/sh\necho v1\n") }
        val rwx = setOf(
            PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE,
            PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE,
        )
        Files.setPosixFilePermissions(script.toPath(), rwx)
        SafeFileIo.writeTextAtomically(script, "#!/bin/sh\necho v2\n", preservePermissions = true)
        assertEquals("#!/bin/sh\necho v2\n", script.readText())
        assertEquals(rwx, Files.getPosixFilePermissions(script.toPath()))

        // Owner-only 0600
        val secretFile = File(dir, "token.env")
        SafeFileIo.writeOwnerOnlyText(secretFile, "TOKEN=abc")
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(secretFile.toPath()),
        )

        // Reject symlink target without modifying destination
        val victim = File(dir, "victim.txt").apply { writeText("untouched") }
        val link = File(dir, "link.txt")
        Files.createSymbolicLink(link.toPath(), victim.toPath())
        val symlinkRejected = try {
            SafeFileIo.writeTextAtomically(link, "pwned"); false
        } catch (_: IllegalArgumentException) { true }
        assertTrue(symlinkRejected)
        assertEquals("untouched", victim.readText())

        // Bounded byte/text/line readers, binary probe, shellQuote, safeRunCatching, backup & disabled IDs
        assertEquals("abcd", SafeFileIo.readUpToBytes(ByteArrayInputStream("abcdef".toByteArray()), 4).toString(Charsets.UTF_8))
        val sample = File(dir, "sample.txt").apply { writeText("0123456789") }
        assertEquals("01234", SafeFileIo.readTextBounded(sample, 5))
        assertNull(SafeFileIo.readTextBoundedStrict(sample, 5, allowedRoot = dir))
        assertEquals("0123456789", SafeFileIo.readTextBoundedStrict(sample, 10, allowedRoot = dir))
        assertEquals("0123456789", SafeFileIo.readTextBoundedStrict(sample, Int.MAX_VALUE, allowedRoot = dir))

        val br = BufferedReader(StringReader("abc\r\na\rb\r\n"))
        assertEquals("abc", SafeFileIo.readLineBounded(br, maxChars = 3))
        assertEquals("a\rb", SafeFileIo.readLineBounded(br, maxChars = 3))
        assertNull(SafeFileIo.readLineBounded(br, maxChars = 3))
        val overflowThrew = try {
            SafeFileIo.readLineBounded(BufferedReader(StringReader("abcd\n")), maxChars = 3); false
        } catch (_: IOException) { true }
        assertTrue(overflowThrew)

        assertFalse(SafeFileIo.isLikelyBinary(sample))
        val bin = File(dir, "data.bin").apply { writeBytes(byteArrayOf(0x41, 0x00, 0x42)) }
        assertTrue(SafeFileIo.isLikelyBinary(bin))

        assertEquals("'it'\\''s safe'", SafeFileIo.shellQuote("it's safe"))
        val nulRejected = try { SafeFileIo.shellQuote("a\u0000b"); false } catch (_: IllegalArgumentException) { true }
        assertTrue(nulRejected)

        val cancelledRethrown = try {
            SafeFileIo.safeRunCatching<Unit> { throw CancellationException("stop") }; false
        } catch (_: CancellationException) { true }
        assertTrue(cancelledRethrown)

        val corrupt = File(dir, "rules.json").apply { writeText("{bad") }
        val bak = SafeFileIo.backupCorruptFile(corrupt, allowedRoot = dir)
        assertNotNull(bak)
        assertEquals("{bad", bak?.readText())

        val disabledFile = File(dir, "disabled.json")
        SafeFileIo.writeDisabledIdSet(disabledFile, setOf("/Review", "deploy"), allowedRoot = dir)
        assertEquals(setOf("review", "deploy"), SafeFileIo.readDisabledIdSet(disabledFile, stripLeadingSlash = true, allowedRoot = dir))

        val wsMapFile = File(dir, "disabled_imported.json")
        val wsKey = SafeFileIo.canonicalWorkspaceKey(dir)
        SafeFileIo.writeWorkspaceDisabledIdMap(wsMapFile, mapOf(wsKey to setOf("claude_allow_0")), allowedRoot = dir)
        assertEquals(mapOf(wsKey to setOf("claude_allow_0")), SafeFileIo.readWorkspaceDisabledIdMap(wsMapFile, allowedRoot = dir))
    }

    @Test
    fun `NetworkSafety validates loopback IPv4-mapped IPv6 non-public ranges headers and markdown fences`() {
        assertTrue(NetworkSafety.isExplicitLoopbackHost("LOCALHOST."))
        assertTrue(NetworkSafety.isExplicitLoopbackHost("127.0.0.1"))
        assertTrue(NetworkSafety.isExplicitLoopbackHost("[::1]."))
        assertTrue(NetworkSafety.isExplicitLoopbackHost("0:0:0:0:0:0:0:1"))
        assertFalse(NetworkSafety.isExplicitLoopbackHost("localhost.evil.com"))
        assertFalse(NetworkSafety.isExplicitLoopbackHost("127.0.0.2"))

        val mappedLoopback = InetAddress.getByAddress(
            byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF.toByte(), 0xFF.toByte(), 127, 0, 0, 1),
        )
        val unwrapped = NetworkSafety.unwrapIpv4MappedIpv6(mappedLoopback)
        assertTrue(unwrapped is Inet4Address && unwrapped.hostAddress == "127.0.0.1")

        val nat64Metadata = InetAddress.getByAddress(
            byteArrayOf(0, 0x64, 0xFF.toByte(), 0x9B.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 169.toByte(), 254.toByte(), 169.toByte(), 254.toByte()),
        )
        assertTrue(NetworkSafety.unwrapIpv4MappedIpv6(nat64Metadata) is Inet4Address)
        assertTrue(NetworkSafety.isBlockedNonPublicAddress(nat64Metadata))

        val v6Loop = InetAddress.getByName("::1")
        assertTrue(NetworkSafety.unwrapIpv4MappedIpv6(v6Loop) is Inet6Address)
        assertTrue(NetworkSafety.isBlockedNonPublicAddress(v6Loop, allowLoopback = false))
        assertFalse(NetworkSafety.isBlockedNonPublicAddress(v6Loop, allowLoopback = true))

        val blockedIps = listOf(
            "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "100.64.0.1", "169.254.169.254",
            "0.0.0.0", "198.18.0.1", "224.0.0.1", "240.0.0.1", "fc00::1", "fd12::1", "fe80::1", "ff02::1",
        )
        blockedIps.forEach { assertTrue("Expected blocked: $it", NetworkSafety.isBlockedNonPublicAddress(InetAddress.getByName(it))) }
        listOf("93.184.216.34", "8.8.8.8", "172.32.0.1", "2606:2800:220:1:248:1893:25c8:1946")
            .forEach { assertFalse("Expected allowed: $it", NetworkSafety.isBlockedNonPublicAddress(InetAddress.getByName(it))) }

        assertTrue(NetworkSafety.isValidHeaderName("X-Api-Key"))
        assertFalse(NetworkSafety.isValidHeaderName("") || NetworkSafety.isValidHeaderName("Bad Key") || NetworkSafety.isValidHeaderName("X\r\nY"))
        assertTrue(NetworkSafety.isValidHeaderValue("Bearer abc\t123"))
        assertFalse(NetworkSafety.isValidHeaderValue("a\r\nb") || NetworkSafety.isValidHeaderValue("a\u0007b") || NetworkSafety.isValidHeaderValue("中文"))
        assertFalse(NetworkSafety.isValidHeaderValue("caf\u00e9", allowObsText = false))
        assertTrue(NetworkSafety.isValidHeaderValue("caf\u00e9", allowObsText = true))

        assertEquals("""{"ok": true}""", NetworkSafety.stripMarkdownFence("```json\n{\"ok\": true}\n```"))
        assertEquals("inner ``` tick", NetworkSafety.stripMarkdownFence("````md\ninner ``` tick\n````"))
        assertEquals("plain", NetworkSafety.stripMarkdownFence("  plain  "))
    }

    @Test
    fun `withImmediateCancellation aborts blocking socket accept in under 2 seconds`() = runBlocking {
        val server = ServerSocket(0)
        val started = CountDownLatch(1)
        val cancelHookFired = AtomicBoolean(false)
        try {
            val job = launch(Dispatchers.IO) {
                NetworkSafety.withImmediateCancellation(
                    onCancel = {
                        cancelHookFired.set(true)
                        runCatching { server.close() }
                    },
                ) {
                    started.countDown()
                    server.accept()
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            delay(50)
            val t0 = System.nanoTime()
            job.cancel()
            job.join()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertTrue(cancelHookFired.get())
            assertTrue("Expected < 2000ms abort, took ${elapsedMs}ms", elapsedMs < 2000L)
        } finally {
            runCatching { server.close() }
        }

        val normalCancelFired = AtomicBoolean(false)
        assertEquals(42, NetworkSafety.withImmediateCancellation(onCancel = { normalCancelFired.set(true) }) { 42 })
        assertFalse(normalCancelFired.get())
    }

    @Test
    fun `YamlFrontmatter handles BOM 0-indent lists explicit empty list and single-pass escape round-trip`() {
        val raw = "\uFEFF---\r\n" +
            "name: reviewer\r\n" +
            "zero_indent:\r\n- read_file\r\n- grep # comment\r\n" +
            "indented:\r\n  - glob\r\n  - \"edit,file\"\r\n" +
            "inline_list: [alpha, \"beta, gamma\", 'delta''s'] # comment\r\n" +
            "empty_list: []\r\n" +
            "---\r\nBody line 1\r\nBody line 2"

        val doc = YamlFrontmatter.parse(raw)
        assertTrue(doc.hasFrontmatter)
        assertEquals("reviewer", doc.scalars["name"])
        assertEquals(listOf("read_file", "grep"), doc.lists["zero_indent"])
        assertEquals(listOf("glob", "edit,file"), doc.lists["indented"])
        assertEquals(listOf("alpha", "beta, gamma", "delta's"), doc.lists["inline_list"])
        assertTrue("empty_list" in doc.presentKeys)
        assertEquals(emptyList<String>(), doc.lists["empty_list"])
        assertFalse("omitted_key" in doc.presentKeys)
        assertNull(doc.lists["omitted_key"])
        assertEquals("Body line 1\nBody line 2", doc.body)

        // Single-pass escape/unescape round-trip including literal \\n, actual \n, \r, \t, \", \\
        val tricky = "line1\nliteral\\npath\\to\\file\r\"quoted\"\t#hash:val"
        val reparsed = YamlFrontmatter.parse("---\ndesc: ${YamlFrontmatter.formatScalar(tricky)}\n---\nbody")
        assertEquals(tricky, reparsed.scalars["desc"])
        assertEquals("foo\\nbar", YamlFrontmatter.parseScalarValue("\"foo\\\\nbar\""))

        // Inline list round-trip
        assertEquals("[]", YamlFrontmatter.formatInlineList(emptyList()))
        val formattedList = YamlFrontmatter.formatInlineList(listOf("read_file", "a, b", "c\\nd"))
        assertEquals(listOf("read_file", "a, b", "c\\nd"), YamlFrontmatter.parseInlineList(formattedList))

        // Block scalar & Memory collapseWhitespaceEscapes mode
        val blockDoc = YamlFrontmatter.parse("---\nsummary: >-\n  first line\n  second line\n...\nbody")
        assertEquals("first line second line", blockDoc.scalars["summary"])
        val memDoc = YamlFrontmatter.parse(
            "---\nname: \"a\\nb\\rc\"\n---\nbody",
            YamlFrontmatter.ParseOptions(
                acceptDotDelimiter = false, parseBlockScalars = false, parseLists = false,
                stripInlineComments = false, collapseWhitespaceEscapes = true,
            ),
        )
        assertEquals("a b c", memDoc.scalars["name"])
    }
}
