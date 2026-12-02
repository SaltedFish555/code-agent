package com.fish.codeagent.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class RuntimeCleanerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `deletes tree without following symlinks outside root`() {
        val outsideDir = tmp.newFolder("outside")
        val sentinel = File(outsideDir, "precious.txt").apply { writeText("keep me") }

        val rootfs = tmp.newFolder("rootfs")
        File(rootfs, "normal.txt").writeText("delete me")
        val linkDir = File(rootfs, "link-to-outside").toPath()
        Files.createSymbolicLink(linkDir, outsideDir.toPath())

        RuntimeCleaner.deleteTreeNoFollow(rootfs)

        assertFalse(rootfs.exists())
        assertTrue(outsideDir.exists())
        assertTrue(sentinel.exists())
    }

    @Test
    fun `deletes tree containing read-only and unreadable subdirectories cleanly`() {
        val rootfs = tmp.newFolder("rootfs_locked")
        val lockedDir = File(rootfs, "locked").apply { mkdirs() }
        File(lockedDir, "inner.txt").writeText("inside locked dir")
        lockedDir.setReadable(false, false)
        lockedDir.setWritable(false, false)
        lockedDir.setExecutable(false, false)

        RuntimeCleaner.deleteTreeNoFollow(rootfs)
        assertFalse("Tree with chmod-000 dir must be deleted cleanly", rootfs.exists())
    }
}
