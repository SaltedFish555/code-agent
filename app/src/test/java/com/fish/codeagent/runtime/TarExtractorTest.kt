package com.fish.codeagent.runtime

import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

class TarExtractorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `extracts wrapped tarball with symlinks hardlinks and executable bits`() {
        val tarBytes = buildTar { tar ->
            addDir(tar, "debian-trixie-aarch64/")
            addDir(tar, "debian-trixie-aarch64/usr/")
            addDir(tar, "debian-trixie-aarch64/usr/bin/")
            addFile(tar, "debian-trixie-aarch64/usr/bin/hello.sh", "#!/bin/sh\necho hi\n", mode = 0b111_101_101)
            addSymlink(tar, "debian-trixie-aarch64/bin", "usr/bin")
            addHardlink(tar, "debian-trixie-aarch64/usr/bin/hello-hard", "debian-trixie-aarch64/usr/bin/hello.sh")
        }

        val dest = tmp.newFolder("rootfs")
        val count = TarExtractor().extract(ByteArrayInputStream(tarBytes), dest)
        assertTrue(count >= 5)

        val script = File(dest, "usr/bin/hello.sh")
        assertTrue(script.exists())
        assertEquals("#!/bin/sh\necho hi\n", script.readText())
        assertTrue(script.canExecute())

        val symlink = File(dest, "bin").toPath()
        assertTrue(Files.isSymbolicLink(symlink))
        assertEquals("usr/bin", Files.readSymbolicLink(symlink).toString())

        val hardCopy = File(dest, "usr/bin/hello-hard")
        assertTrue(hardCopy.exists())
        assertEquals("#!/bin/sh\necho hi\n", hardCopy.readText())
    }

    @Test(expected = IOException::class)
    fun `rejects path traversal entries`() {
        val tarBytes = buildTar { tar ->
            addFile(tar, "etc/ok.txt", "ok", mode = 0b110_100_100)
            addFile(tar, "../evil.txt", "bad", mode = 0b110_100_100)
        }
        val dest = tmp.newFolder("rootfs-bad")
        TarExtractor().extract(ByteArrayInputStream(tarBytes), dest)
    }

    @Test
    fun `rejects ZipSlip write-through via escaping symlink ancestor`() {
        val outside = tmp.newFolder("outside-victim")
        val tarBytes = buildTar { tar ->
            addDir(tar, "etc/")
            addSymlink(tar, "escape", outside.absolutePath)
            addFile(tar, "escape/pwned.txt", "evil", mode = 0b110_100_100)
        }
        val dest = tmp.newFolder("rootfs-symlink-escape")
        try {
            TarExtractor().extract(ByteArrayInputStream(tarBytes), dest)
            fail("Expected IOException on write through escaping symlink")
        } catch (_: IOException) {
            // Expected
        }
        assertFalse("Host file outside destDir must NOT be created", File(outside, "pwned.txt").exists())
    }

    @Test
    fun `rejects relative symlink escape and hardlink through escaping symlink`() {
        val outside = tmp.newFolder("outside-rel")
        val secret = File(outside, "secret.txt").apply { writeText("host-secret") }
        val dest = tmp.newFolder("rootfs-rel-escape")
        val relToOutside = "../${outside.name}"

        val tarBytes = buildTar { tar ->
            addDir(tar, "wrapped-rootfs/")
            addSymlink(tar, "wrapped-rootfs/outlink", relToOutside)
            addHardlink(tar, "wrapped-rootfs/stolen.txt", "wrapped-rootfs/outlink/${secret.name}")
        }
        try {
            TarExtractor().extract(ByteArrayInputStream(tarBytes), dest)
            fail("Expected IOException on hardlink reading through escaping symlink")
        } catch (_: IOException) {
            // Expected
        }
        assertFalse(File(dest, "stolen.txt").exists())
    }

    @Test
    fun `skips device nodes enforces size cap and honors cancellation`() {
        val tarBytes = buildTar { tar ->
            val chr = TarArchiveEntry("dev/null", TarArchiveEntry.LF_CHR)
            tar.putArchiveEntry(chr)
            tar.closeArchiveEntry()
            addFile(tar, "etc/a.txt", "0123456789", mode = 0b110_100_100)
        }
        val dest = tmp.newFolder("rootfs-dev")
        val gzBytes = ByteArrayOutputStream().also { out ->
            GzipCompressorOutputStream(out).use { it.write(tarBytes) }
        }.toByteArray()
        val count = TarExtractor().extract(ByteArrayInputStream(gzBytes), dest)
        assertEquals(1, count)
        assertFalse(File(dest, "dev/null").exists())
        assertEquals("0123456789", File(dest, "etc/a.txt").readText())

        // Size limit exceeded
        try {
            TarExtractor().extract(
                rawStream = ByteArrayInputStream(tarBytes),
                destDir = tmp.newFolder("rootfs-cap"),
                maxTotalExtractedBytes = 5L,
            )
            fail("Expected IOException when tar exceeds maxTotalExtractedBytes")
        } catch (_: IOException) {
            // Expected
        }

        // Cooperative cancellation
        try {
            TarExtractor().extract(
                rawStream = ByteArrayInputStream(tarBytes),
                destDir = tmp.newFolder("rootfs-cancel"),
                isCancelled = { true },
            )
            fail("Expected CancellationException when cancelled")
        } catch (_: CancellationException) {
            // Expected
        }
    }

    @Test
    fun `rejects directory entry over nested symlink plus dangling relative symlink escape`() {
        val tarBytes = buildTar { tar ->
            addDir(tar, "a/")
            addDir(tar, "a/b/")
            addSymlink(tar, "a/b/back", "../..")
            addSymlink(tar, "escape", "../outside_nonexistent_dir")
            addDir(tar, "a/b/back/escape/")
        }
        val dest = tmp.newFolder("rootfs-nested-dangling")
        var blocked = false
        try {
            TarExtractor().extract(ByteArrayInputStream(tarBytes), dest)
        } catch (_: IOException) {
            blocked = true
        }
        assertTrue("Nested symlink + dangling relative symlink dir entry must be rejected", blocked)
    }

    @Test
    fun `rejects chained relative symlink with dot-dot without creating outside directories`() {
        val parent = tmp.newFolder("tar_chain_parent")
        val sibling = File(parent, "sibling").apply { mkdirs() }
        val dest = File(parent, "dest").apply { mkdirs() }

        // 1. Directory entry through chained symlink `a/hop -> escape/..` (where `a/escape -> ../../sibling`)
        val dirEscapeTar = buildTar { tar ->
            addDir(tar, "a/")
            addSymlink(tar, "a/escape", "../../${sibling.name}")
            addSymlink(tar, "a/hop", "escape/..")
            addDir(tar, "a/hop/pwn_dir/")
        }
        var dirBlocked = false
        try {
            TarExtractor().extract(ByteArrayInputStream(dirEscapeTar), dest)
        } catch (_: IOException) {
            dirBlocked = true
        }
        assertTrue("Chained symlink-.. directory entry must be rejected", dirBlocked)
        assertFalse("Directory outside dest must NOT be created before rejection", File(parent, "pwn_dir").exists())

        // 2. File entry inside uncreated subdir through same chained symlink
        val dest2 = File(parent, "dest2").apply { mkdirs() }
        val fileEscapeTar = buildTar { tar ->
            addDir(tar, "a/")
            addSymlink(tar, "a/escape", "../../${sibling.name}")
            addSymlink(tar, "a/hop", "escape/..")
            addFile(tar, "a/hop/pwn_dir2/evil.txt", "pwn", mode = 0b110_100_100)
        }
        var fileBlocked = false
        try {
            TarExtractor().extract(ByteArrayInputStream(fileEscapeTar), dest2)
        } catch (_: IOException) {
            fileBlocked = true
        }
        assertTrue("Chained symlink-.. file entry must be rejected", fileBlocked)
        assertFalse("Parent dir outside dest must NOT be created before rejection", File(parent, "pwn_dir2").exists())

        // 3. Directory entry targeting the escaping symlink `a/hop/` itself must also be rejected
        val dest3 = File(parent, "dest3").apply { mkdirs() }
        val selfDirTar = buildTar { tar ->
            addDir(tar, "a/")
            addSymlink(tar, "a/escape", "../../${sibling.name}")
            addSymlink(tar, "a/hop", "escape/..")
            addDir(tar, "a/hop/")
        }
        var selfBlocked = false
        try {
            TarExtractor().extract(ByteArrayInputStream(selfDirTar), dest3)
        } catch (_: IOException) {
            selfBlocked = true
        }
        assertTrue("Directory entry directly over chained escaping symlink must be rejected", selfBlocked)

        // 4. Legitimate in-dest symlink-before-target (e.g. bin -> usr/bin, then bin/sh) still works cleanly
        val destOk = File(parent, "dest_ok").apply { mkdirs() }
        val okTar = buildTar { tar ->
            addSymlink(tar, "bin", "usr/bin")
            addFile(tar, "bin/hello.sh", "echo ok\n", mode = 0b111_101_101)
        }
        TarExtractor().extract(ByteArrayInputStream(okTar), destOk)
        assertEquals("echo ok\n", File(destOk, "usr/bin/hello.sh").readText())
    }

    private fun buildTar(block: (TarArchiveOutputStream) -> Unit): ByteArray {
        val baos = ByteArrayOutputStream()
        TarArchiveOutputStream(baos).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            block(tar)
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

    private fun addSymlink(tar: TarArchiveOutputStream, name: String, target: String) {
        val entry = TarArchiveEntry(name, TarArchiveEntry.LF_SYMLINK)
        entry.linkName = target
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    private fun addHardlink(tar: TarArchiveOutputStream, name: String, target: String) {
        val entry = TarArchiveEntry(name, TarArchiveEntry.LF_LINK)
        entry.linkName = target
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }
}
