package com.fish.codeagent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class RootfsInstallerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var filesDir: File
    private lateinit var paths: RuntimePaths
    private lateinit var installer: RootfsInstaller

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        filesDir = tmp.newFolder("files")
        val nativeDir = tmp.newFolder("native")
        paths = RuntimePaths(filesDir, nativeDir.absolutePath)
        installer = RootfsInstaller(paths, OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `installFromUrl downloads verifies sha256 extracts atomically and cleans cache`() = runBlocking {
        val tarGz = buildMinimalRootfsTarGz("v1")
        val sha = sha256Hex(tarGz)
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tarGz)))

        installer.installFromUrl(
            url = server.url("/rootfs.tar.gz").toString(),
            expectedSha256 = sha,
            mirror = AptMirror.USTC,
        )

        val state = installer.state.value
        assertTrue("Expected Ready state, got $state", state is InstallState.Ready)
        assertTrue(File(paths.rootfsDir, "bin/bash").isFile)
        assertTrue(File(paths.rootfsDir, "etc/apt/sources.list.d/debian.sources").isFile)
        assertFalse(paths.downloadCacheFile.exists())
        assertFalse(paths.downloadMetaFile.exists())
        assertFalse(paths.partialRootfsDir.exists())
    }

    @Test
    fun `downloadWithResume discards stale part when URL changes and retries fresh on HTTP 416`() = runBlocking {
        val tarGz = buildMinimalRootfsTarGz("fresh")
        val sha = sha256Hex(tarGz)

        // Seed stale cache for an older URL
        paths.downloadCacheFile.writeBytes("OLD_CORRUPT_BYTES_FROM_URL_A".toByteArray())
        paths.downloadMetaFile.writeText("http://old.example/rootfs.tar.xz")

        // New URL should NOT receive Range header from old URL
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tarGz)))
        val urlB = server.url("/new-rootfs.tar.gz").toString()
        installer.installFromUrl(url = urlB, expectedSha256 = sha)
        assertTrue(installer.state.value is InstallState.Ready)
        val req1 = server.takeRequest()
        assertEquals(null, req1.getHeader("Range"))

        // Now simulate same URL with oversized stale .part -> server responds 416 -> installer resets & retries fresh
        installer.reset()
        paths.downloadCacheFile.writeBytes(ByteArray(tarGz.size + 512) { 0x42 })
        paths.downloadMetaFile.writeText(urlB)
        server.enqueue(MockResponse().setResponseCode(416))
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tarGz)))

        installer.installFromUrl(url = urlB, expectedSha256 = sha)
        assertTrue("Expected Ready after 416 fresh retry, got ${installer.state.value}", installer.state.value is InstallState.Ready)
    }

    @Test
    fun `downloadWithResume validates Content-Range and recovers from mismatch`() = runBlocking {
        val tarGz = buildMinimalRootfsTarGz("range")
        val sha = sha256Hex(tarGz)
        val url = server.url("/range.tar.gz").toString()

        // Seed first half
        val split = tarGz.size / 2
        paths.downloadCacheFile.writeBytes(tarGz.copyOfRange(0, split))
        paths.downloadMetaFile.writeText(url)

        // Server returns broken 206 with mismatched Content-Range offset 0 -> installer must retry full download cleanly
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .addHeader("Content-Range", "bytes 0-${tarGz.size - 1}/${tarGz.size}")
                .setBody(Buffer().write(tarGz)),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(tarGz)))

        installer.installFromUrl(url = url, expectedSha256 = sha)
        assertTrue("Expected Ready after Content-Range mismatch recovery", installer.state.value is InstallState.Ready)
    }

    @Test
    fun `installFromUrl rethrows CancellationException instead of swallowing it`() = runBlocking {
        val slowBody = Buffer().write(ByteArray(256 * 1024))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .throttleBody(1024, 200, TimeUnit.MILLISECONDS)
                .setBody(slowBody),
        )

        var cancelled = false
        val job = async {
            try {
                installer.installFromUrl(url = server.url("/slow.tar.xz").toString(), expectedSha256 = null)
            } catch (_: CancellationException) {
                cancelled = true
            }
        }
        delay(120)
        job.cancel()
        job.join()

        assertTrue("CancellationException must propagate", cancelled)
        assertFalse(
            "State must not become Failed on cancellation, got ${installer.state.value}",
            installer.state.value is InstallState.Failed,
        )
    }

    @Test
    fun `reinstall atomically swaps rootfs while preserving existing user workspace files`() = runBlocking {
        val v1 = buildMinimalRootfsTarGz("v1")
        installer.installFromLocalStream({ v1.inputStream() }, "v1.tar.gz", v1.size.toLong())
        assertTrue(installer.state.value is InstallState.Ready)

        // User creates project files inside rootfs/root/workspace/myproj
        val userFile = File(paths.workspaceDir, "myproj/app.py").apply {
            parentFile?.mkdirs()
            writeText("print('precious')\n")
        }

        val v2 = buildMinimalRootfsTarGz("v2")
        installer.installFromLocalStream({ v2.inputStream() }, "v2.tar.gz", v2.size.toLong())

        assertTrue(installer.state.value is InstallState.Ready)
        assertTrue("Existing user workspace must survive reinstall", userFile.isFile)
        assertEquals("print('precious')\n", userFile.readText())
        assertEquals("v2", File(paths.rootfsDir, "etc/version-marker").readText())
        assertFalse(paths.oldRootfsDir.exists())
    }

    @Test
    fun `reset cleans sandboxTmpDir sandboxShmDir and download metadata`() = runBlocking {
        paths.ensureSupportDirs()
        File(paths.sandboxTmpDir, "run-1/leak.txt").apply { parentFile?.mkdirs(); writeText("x") }
        File(paths.sandboxShmDir, "run-1/shm.bin").apply { parentFile?.mkdirs(); writeText("y") }
        paths.downloadMetaFile.writeText("http://x")

        installer.reset()

        assertEquals(InstallState.NotInstalled, installer.state.value)
        assertFalse(paths.sandboxTmpDir.exists())
        assertFalse(paths.sandboxShmDir.exists())
        assertFalse(paths.downloadMetaFile.exists())
    }

    @Test(expected = IOException::class)
    fun `RootfsConfigurator refuses to write through escaping symlink under rootfs`() {
        val outside = tmp.newFolder("outside_host")
        val rootfs = tmp.newFolder("crafted_rootfs")
        val fakeProc = tmp.newFolder("fake_proc")
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), outside.toPath())

        RootfsConfigurator.configure(rootfs, fakeProc, AptMirror.USTC)
    }

    @Test
    fun `RuntimePaths ensurePreloadBytesSynced updates binary even when byte length is identical`() {
        val v1 = ByteArray(16384) { 0x11 }
        val v2 = ByteArray(16384) { 0x22 }
        paths.ensurePreloadBytesSynced(v1)
        assertTrue(paths.sandboxPreloadLib.readBytes().contentEquals(v1))

        paths.ensurePreloadBytesSynced(v2)
        assertTrue(
            "Same-size 16KB-aligned ELF upgrade must overwrite cached libca_sandbox.so",
            paths.sandboxPreloadLib.readBytes().contentEquals(v2),
        )
    }

    @Test
    fun `round2 preserves colliding workspaces on reinstall, salvages stranded oldRootfsDir, and supports lazy preload & async state`() = runBlocking {
        // 1. Reinstall where new rootfs tarball ALREADY contains root/workspace/myproj (colliding name!)
        val v1 = buildMinimalRootfsTarGz("v1")
        installer.installFromLocalStream({ v1.inputStream() }, "v1.tar.gz", v1.size.toLong())
        val userFile = File(paths.workspaceDir, "myproj/app.py").apply {
            parentFile?.mkdirs()
            writeText("print('must-not-lose')\n")
        }

        val v2WithCollision = ByteArrayOutputStream().also { baos ->
            GzipCompressorOutputStream(baos).use { gz ->
                TarArchiveOutputStream(gz).use { tar ->
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    addDir(tar, "bin/")
                    addFile(tar, "bin/bash", "#!/bin/sh\n", 0b111_101_101)
                    addDir(tar, "root/")
                    addDir(tar, "root/workspace/")
                    addDir(tar, "root/workspace/myproj/")
                    addFile(tar, "root/workspace/myproj/template.txt", "default-template", 0b110_100_100)
                }
            }
        }.toByteArray()
        installer.installFromLocalStream({ v2WithCollision.inputStream() }, "v2.tar.gz", v2WithCollision.size.toLong())

        assertTrue(installer.state.value is InstallState.Ready)
        assertTrue("User workspace must survive colliding tarball dir", userFile.isFile)
        assertEquals("print('must-not-lose')\n", userFile.readText())
        assertTrue("Colliding tarball dir should be preserved as backup", File(paths.workspaceDir, "myproj.rootfs-default/template.txt").isFile)

        // 2. Stranded oldRootfsDir recovery (simulates crash between rootfs->oldRootfsDir and partial->rootfs)
        val strandedFile = File(paths.oldRootfsDir, "root/workspace/stranded/notes.txt").apply {
            parentFile?.mkdirs()
            writeText("recovered-after-crash")
        }
        assertTrue(strandedFile.isFile)
        installer.installFromLocalStream({ v1.inputStream() }, "v3.tar.gz", v1.size.toLong())
        assertTrue(installer.state.value is InstallState.Ready)
        assertEquals("recovered-after-crash", File(paths.workspaceDir, "stranded/notes.txt").readText())
        assertFalse(paths.oldRootfsDir.exists())

        // 3. eagerReadState = false avoids sync disk read and refreshStatusAsync() hydrates Ready
        val lazyInstaller = RootfsInstaller(paths, OkHttpClient(), eagerReadState = false)
        assertEquals(InstallState.NotInstalled, lazyInstaller.state.value)
        lazyInstaller.refreshStatusAsync()
        assertTrue(lazyInstaller.state.value is InstallState.Ready)

        // 4. RuntimePaths lazy preload extraction & LinuxRuntime fail-closed when preload provider fails
        val lazyPaths = RuntimePaths(tmp.newFolder("lazy_files"), tmp.newFolder("lazy_native").absolutePath)
        val elf = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
        lazyPaths.setPreloadAssetProvider { elf }
        assertFalse(lazyPaths.sandboxPreloadLib.exists())
        assertTrue(lazyPaths.ensureSandboxPreloadExtracted())
        assertTrue(lazyPaths.sandboxPreloadLib.readBytes().contentEquals(elf))

        val brokenPaths = RuntimePaths(tmp.newFolder("broken_files"), tmp.newFolder("broken_native").absolutePath)
        brokenPaths.prootExecutable.writeBytes(byteArrayOf(1))
        brokenPaths.markerFile.writeText("{}")
        File(brokenPaths.rootfsDir, "bin/bash").apply { parentFile?.mkdirs(); writeText("#!/bin/sh\n") }
        brokenPaths.setPreloadAssetProvider { throw IOException("asset missing") }
        var failedClosed = false
        try {
            LinuxRuntime(brokenPaths).startProcess(
                command = "echo hi",
                sandbox = SandboxExecOptions(mode = com.fish.codeagent.sandbox.SandboxMode.WORKSPACE_WRITE),
            )
        } catch (_: IllegalStateException) {
            failedClosed = true
        }
        assertTrue("LinuxRuntime.startProcess must fail closed when preload extraction fails", failedClosed)
    }

    @Test(expected = IOException::class)
    fun `RootfsConfigurator refuses nested dir symlink plus dangling relative symlink escape`() {
        val rootfs = tmp.newFolder("nested_cfg_rootfs")
        val fakeProc = tmp.newFolder("nested_cfg_proc")
        val nested = File(rootfs, "a/b").apply { mkdirs() }
        Files.createSymbolicLink(File(nested, "back").toPath(), rootfs.toPath())
        Files.createSymbolicLink(File(rootfs, "dangling").toPath(), java.nio.file.Paths.get("../outside_dangling_etc"))
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), java.nio.file.Paths.get("a/b/back/dangling"))

        RootfsConfigurator.configure(rootfs, fakeProc, AptMirror.USTC)
    }

    @Test
    fun `RootfsConfigurator refuses chained symlink-dot-dot without creating outside dirs`() {
        val parent = tmp.newFolder("cfg_chain_parent")
        val sibling = File(parent, "sibling").apply { mkdirs() }
        val rootfs = File(parent, "rootfs").apply { mkdirs() }
        val fakeProc = File(parent, "fake_proc").apply { mkdirs() }
        val sub = File(rootfs, "sub").apply { mkdirs() }
        Files.createSymbolicLink(File(sub, "escape").toPath(), java.nio.file.Paths.get("../../${sibling.name}"))
        Files.createSymbolicLink(File(rootfs, "etc").toPath(), java.nio.file.Paths.get("sub/escape/.."))

        var blocked = false
        try {
            RootfsConfigurator.configure(rootfs, fakeProc, AptMirror.USTC)
        } catch (_: IOException) {
            blocked = true
        }
        assertTrue("Chained symlink-.. under rootfs must be rejected", blocked)
        assertFalse("Parent dir outside rootfs must NOT receive etc/apt dirs", File(parent, "apt").exists())
        assertFalse("Parent dir outside rootfs must NOT receive resolv.conf", File(parent, "resolv.conf").exists())
    }

    @Test
    fun `refreshStatusAsync and refreshStatus do not clobber active install progress while mutex is held`() = runBlocking {
        val slowBody = Buffer().write(ByteArray(256 * 1024))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .throttleBody(1024, 200, TimeUnit.MILLISECONDS)
                .setBody(slowBody),
        )

        val job = async {
            installer.installFromUrl(url = server.url("/slow-mutex.tar.xz").toString(), expectedSha256 = null)
        }
        repeat(40) {
            if (installer.state.value is InstallState.Downloading) return@repeat
            delay(25)
        }
        assertTrue("Expected Downloading state", installer.state.value is InstallState.Downloading)

        installer.refreshStatus()
        installer.refreshStatusAsync()
        assertTrue(
            "Active Downloading state must not be clobbered by concurrent refreshStatus/refreshStatusAsync",
            installer.state.value is InstallState.Downloading,
        )

        job.cancel()
        job.join()
    }

    @Test
    fun `cancelling installFromUrl during stalled HTTP headers aborts immediately and releases mutex`() = runBlocking {
        val longReadClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        val stalledInstaller = RootfsInstaller(paths, longReadClient)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(30, TimeUnit.SECONDS)
                .setBody("never-arrives"),
        )

        var sawCancellation = false
        val job = async {
            try {
                stalledInstaller.installFromUrl(
                    url = server.url("/stalled-headers.tar.xz").toString(),
                    expectedSha256 = null,
                )
            } catch (_: CancellationException) {
                sawCancellation = true
            }
        }
        delay(150)
        job.cancel()
        withTimeout(2_000L) {
            job.join()
            // Mutex must already be released so follow-up operations do not hang behind the cancelled call.
            stalledInstaller.reset()
        }

        assertTrue("CancellationException must propagate on stalled header abort", sawCancellation)
        assertEquals(InstallState.NotInstalled, stalledInstaller.state.value)
    }

    private fun buildMinimalRootfsTarGz(marker: String): ByteArray {
        val baos = ByteArrayOutputStream()
        GzipCompressorOutputStream(baos).use { gz ->
            TarArchiveOutputStream(gz).use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                addDir(tar, "bin/")
                addFile(tar, "bin/bash", "#!/bin/sh\n", 0b111_101_101)
                addDir(tar, "etc/")
                addFile(tar, "etc/version-marker", marker, 0b110_100_100)
            }
        }
        return baos.toByteArray()
    }

    private fun addDir(tar: TarArchiveOutputStream, name: String) {
        val entry = TarArchiveEntry(name)
        entry.mode = 0b111_101_101
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    private fun addFile(tar: TarArchiveOutputStream, name: String, content: String, mode: Int) {
        val bytes = content.toByteArray()
        val entry = TarArchiveEntry(name)
        entry.size = bytes.size.toLong()
        entry.mode = mode
        tar.putArchiveEntry(entry)
        tar.write(bytes)
        tar.closeArchiveEntry()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
