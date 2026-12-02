package com.fish.codeagent.sandbox

import com.fish.codeagent.runtime.ProotCommand
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.workspace.WorkspacePathGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProotCommandSandboxTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `workspace-write isolates sibling workspaces masks secrets enables preload and landlock`() {
        val filesDir = tmp.newFolder("files")
        val nativeDir = tmp.newFolder("native")
        val paths = RuntimePaths(filesDir, nativeDir.absolutePath)
        paths.ensureSupportDirs()
        paths.sandboxPreloadLib.writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        paths.landlockWrapperExecutable.writeBytes(byteArrayOf(1))
        val activeWs = File(paths.workspaceDir, "projA").apply { mkdirs() }

        val spec = ProotCommand.build(
            paths = paths,
            cmd = listOf("/bin/bash", "-lc", "pytest"),
            cwd = "/root/workspace/projA",
            sandbox = SandboxExecOptions(
                mode = SandboxMode.WORKSPACE_WRITE,
                networkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
                activeWorkspaceHostDir = activeWs,
                activeWorkspaceGuestPath = "/root/workspace/projA",
                maskedSensitiveGuestPaths = listOf("/root/workspace/projA/.env"),
                proxyPort = 18080,
            ),
        )

        assertEquals(paths.landlockWrapperExecutable.path, spec.executable)
        assertEquals(paths.prootExecutable.path, spec.args.first())
        assertTrue(spec.args.contains("${paths.sandboxEmptyDir.path}:/root/workspace"))
        assertTrue(spec.args.contains("${activeWs.path}:/root/workspace/projA"))
        assertTrue(spec.args.contains("${paths.sandboxTmpDir.path}:/tmp"))
        assertTrue(spec.args.contains("${paths.sandboxShmDir.path}:/dev/shm"))
        assertFalse(spec.args.contains("${paths.rootfsDir.path}/tmp:/dev/shm"))
        assertTrue(spec.args.contains("/dev/null:/root/workspace/projA/.env"))
        assertTrue(spec.args.contains("LD_PRELOAD=/usr/lib/codeagent/libca_sandbox.so"))
        assertTrue(spec.args.contains("CA_SB_WRITE_ROOTS=/root/workspace/projA:/tmp:/dev/shm"))
        assertTrue(spec.args.contains("CA_SB_NET_MODE=proxy"))
        assertTrue(spec.args.contains("HTTP_PROXY=http://127.0.0.1:18080"))
        assertEquals("1", spec.env["CA_LL_STRICT"])
        assertEquals("proxy", spec.env["CA_LL_NET_MODE"])
        assertEquals("18080", spec.env["CA_LL_ALLOWED_TCP_PORTS"])
        val rwPaths = spec.env["CA_LL_RW_PATHS"]!!.split(":")
        assertTrue(rwPaths.contains(activeWs.path))
        assertTrue(rwPaths.contains("/dev/null"))
        assertTrue(rwPaths.contains("/dev/zero"))
        assertTrue(rwPaths.contains("/dev/tty"))
        assertTrue(rwPaths.contains(paths.sandboxShmDir.path))
    }

    @Test
    fun `read-only offline mode locks workspace read-only and hides resolv conf`() {
        val filesDir = tmp.newFolder("files2")
        val nativeDir = tmp.newFolder("native2")
        val paths = RuntimePaths(filesDir, nativeDir.absolutePath)
        paths.ensureSupportDirs()
        paths.sandboxPreloadLib.writeBytes(byteArrayOf(1))
        paths.landlockWrapperExecutable.writeBytes(byteArrayOf(1))
        val activeWs = File(paths.workspaceDir, "projB").apply { mkdirs() }

        val spec = ProotCommand.build(
            paths = paths,
            cmd = listOf("/bin/bash", "-lc", "git status"),
            cwd = "/root/workspace/projB",
            sandbox = SandboxExecOptions(
                mode = SandboxMode.READ_ONLY,
                networkMode = SandboxNetworkMode.OFFLINE,
                activeWorkspaceHostDir = activeWs,
                activeWorkspaceGuestPath = "/root/workspace/projB",
            ),
        )

        assertTrue(spec.args.contains("/dev/null:/etc/resolv.conf"))
        assertTrue(spec.args.contains("CA_SB_WRITE_ROOTS=/tmp"))
        assertTrue(spec.args.contains("CA_SB_NET_MODE=offline"))
        assertEquals("offline", spec.env["CA_LL_NET_MODE"])
        assertFalse(spec.env["CA_LL_RW_PATHS"]!!.contains(activeWs.path))
        assertTrue(spec.env["CA_LL_RO_PATHS"]!!.contains(activeWs.path))
        assertTrue(spec.env["CA_LL_RW_PATHS"]!!.contains("/dev/null"))
    }

    @Test
    fun `forWorkspace masks sensitive directories with empty dir and guards colons in secret paths`() {
        val filesDir = tmp.newFolder("files3")
        val nativeDir = tmp.newFolder("native3")
        val paths = RuntimePaths(filesDir, nativeDir.absolutePath)
        paths.ensureSupportDirs()
        val activeWs = File(paths.workspaceDir, "projC").apply { mkdirs() }
        File(activeWs, ".env").writeText("SECRET=1")
        File(activeWs, ".ssh/id_rsa").apply { parentFile?.mkdirs(); writeText("KEY") }
        File(activeWs, "sub/dir:colon/.env").apply { parentFile?.mkdirs(); writeText("COLON_SECRET=1") }

        val opts = SandboxExecOptions.forWorkspace(
            mode = SandboxMode.WORKSPACE_WRITE,
            sandboxConfig = SandboxConfig(protectSensitiveFiles = true),
            workspaceHostDir = activeWs,
            workspaceGuestPath = "/root/workspace/projC",
        )
        assertTrue(opts.maskedSensitiveGuestDirs.contains("/root/workspace/projC/.ssh"))
        assertTrue(opts.maskedSensitiveGuestPaths.contains("/root/workspace/projC/.env"))

        val spec = ProotCommand.build(
            paths = paths,
            cmd = listOf("/bin/sh"),
            cwd = "/root/workspace/projC",
            sandbox = opts,
        )
        assertTrue(spec.args.contains("${paths.sandboxEmptyDir.path}:/root/workspace/projC/.ssh"))
        assertTrue(spec.args.contains("/dev/null:/root/workspace/projC/.env"))
        // Colon-containing path falls back to masking safe ancestor directory `sub` rather than emitting broken `-b`
        assertTrue(spec.args.contains("${paths.sandboxEmptyDir.path}:/root/workspace/projC/sub"))
    }

    @Test
    fun `WorkspacePathGuard blocks sensitive files when protection is enabled`() {
        val ws = tmp.newFolder("ws_sec")
        File(ws, ".env").writeText("API_KEY=secret")
        File(ws, ".env.example").writeText("API_KEY=")
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = true)

        assertEquals(".env.example", guard.relativeDisplayPath(guard.resolve(".env.example")))
        try {
            guard.resolve(".env")
            fail("Expected SecurityException for .env")
        } catch (e: SecurityException) {
            assertTrue(e.message!!.contains("敏感文件"))
        }
    }
}
