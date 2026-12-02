package com.fish.codeagent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProotCommandTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `builds expected proot args and env`() {
        val filesDir = tmp.newFolder("files")
        val nativeDir = tmp.newFolder("native")
        File(nativeDir, "libproot.so").writeText("bin")
        File(nativeDir, "libproot-loader.so").writeText("loader")

        val paths = RuntimePaths(filesDir, nativeDir.path)
        RootfsConfigurator.configure(paths.rootfsDir, paths.fakeProcDir, AptMirror.USTC)

        val spec = ProotCommand.build(
            paths = paths,
            cmd = listOf("/bin/bash", "-lc", "uname -a"),
            cwd = "/root/workspace",
        )

        assertEquals(paths.prootExecutable.path, spec.executable)
        assertTrue(spec.args.contains("--kill-on-exit"))
        assertTrue(spec.args.contains("--link2symlink"))
        assertTrue(spec.args.contains("-0"))
        assertTrue(spec.args.contains(paths.rootfsDir.path))
        assertTrue(spec.args.contains("/root/workspace"))
        assertTrue(spec.args.any { it.endsWith(":/proc/stat") })
        assertEquals(listOf("/bin/bash", "-lc", "uname -a"), spec.args.takeLast(3))

        assertEquals(paths.prootLoader.path, spec.env["PROOT_LOADER"])
        assertEquals(paths.prootTmpDir.path, spec.env["PROOT_TMP_DIR"])
        assertEquals(nativeDir.path, spec.env["LD_LIBRARY_PATH"])
        assertFalse(spec.env.containsKey("PROOT_NO_SECCOMP"))
    }

    @Test
    fun `adds PROOT_NO_SECCOMP when requested`() {
        val paths = RuntimePaths(tmp.newFolder("files2"), tmp.newFolder("native2").path)
        val spec = ProotCommand.build(paths, listOf("/bin/sh"), disableSeccomp = true)
        assertEquals("1", spec.env["PROOT_NO_SECCOMP"])
    }
}
