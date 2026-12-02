package com.fish.codeagent.runtime

import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.sandbox.SensitiveFileGuard
import com.fish.codeagent.workspace.WorkspacePathGuard
import java.io.File

data class ProcessSpec(
    val executable: String,
    val args: List<String>,
    val env: Map<String, String>,
)

data class SandboxExecOptions(
    val mode: SandboxMode = SandboxMode.FULL_ACCESS,
    val networkMode: SandboxNetworkMode = SandboxNetworkMode.UNRESTRICTED,
    val activeWorkspaceHostDir: File? = null,
    val activeWorkspaceGuestPath: String? = null,
    val maskedSensitiveGuestPaths: List<String> = emptyList(),
    val proxyPort: Int? = null,
    val maskedSensitiveGuestDirs: List<String> = emptyList(),
    val invocationTmpDir: File? = null,
    val invocationShmDir: File? = null,
) {
    companion object {
        fun forWorkspace(
            mode: SandboxMode,
            sandboxConfig: SandboxConfig,
            workspaceHostDir: File?,
            workspaceGuestPath: String,
            proxyPort: Int? = null,
        ): SandboxExecOptions {
            if (mode == SandboxMode.FULL_ACCESS) {
                return SandboxExecOptions(SandboxMode.FULL_ACCESS, SandboxNetworkMode.UNRESTRICTED)
            }
            val cleanGuestRoot = workspaceGuestPath.trimEnd('/').ifEmpty { "/root" }
            val (maskedFiles, maskedDirs) = if (workspaceHostDir != null && sandboxConfig.protectSensitiveFiles) {
                val guard = WorkspacePathGuard(workspaceHostDir, cleanGuestRoot, protectSensitiveFiles = true)
                val targets = SensitiveFileGuard.findSensitiveTargets(workspaceHostDir)
                targets.files.map { "$cleanGuestRoot/${guard.relativeDisplayPath(it)}" } to
                    targets.directories.map { "$cleanGuestRoot/${guard.relativeDisplayPath(it)}" }
            } else {
                emptyList<String>() to emptyList()
            }
            return SandboxExecOptions(
                mode = mode,
                networkMode = sandboxConfig.effectiveNetworkMode(mode),
                activeWorkspaceHostDir = workspaceHostDir,
                activeWorkspaceGuestPath = cleanGuestRoot,
                maskedSensitiveGuestPaths = maskedFiles,
                proxyPort = proxyPort,
                maskedSensitiveGuestDirs = maskedDirs,
            )
        }
    }
}

object ProotCommand {
    private const val GUEST_PRELOAD_PATH = "/usr/lib/codeagent/libca_sandbox.so"
    private val BASE_PROOT_BINDS = listOf(
        "/dev", "/proc", "/sys",
        "/proc/self/fd:/dev/fd", "/proc/self/fd/0:/dev/stdin",
        "/proc/self/fd/1:/dev/stdout", "/proc/self/fd/2:/dev/stderr",
    )
    private val BASE_GUEST_ENV = listOf(
        "HOME=/root", "USER=root", "TERM=xterm-256color",
        "LANG=C.UTF-8", "LC_ALL=C.UTF-8", "TMPDIR=/tmp",
        "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
    )
    private val LANDLOCK_RW_DEV_NODES = listOf("/dev/null", "/dev/zero", "/dev/full", "/dev/tty", "/dev/ptmx")
    private val LANDLOCK_SYSTEM_RO_DIRS = listOf("/system", "/vendor", "/apex", "/dev", "/proc", "/sys")

    fun build(
        paths: RuntimePaths,
        cmd: List<String>,
        cwd: String = "/root",
        disableSeccomp: Boolean = false,
        sandbox: SandboxExecOptions = SandboxExecOptions(),
    ): ProcessSpec {
        val rootfs = paths.rootfsDir.path
        val isSandboxed = sandbox.mode != SandboxMode.FULL_ACCESS
        val effectiveNet = if (isSandboxed) sandbox.networkMode else SandboxNetworkMode.UNRESTRICTED
        val useGuestPreload = isSandboxed && paths.sandboxPreloadLib.isFile
        val effectiveTmpDir = sandbox.invocationTmpDir ?: paths.sandboxTmpDir
        val effectiveShmDir = sandbox.invocationShmDir ?: paths.sandboxShmDir

        val prootArgs = buildList {
            fun bind(host: String, guest: String) {
                add("-b")
                add(safeBindSpec(host, guest))
            }

            addAll(listOf("--kill-on-exit", "--link2symlink", "-0", "-r", rootfs))
            BASE_PROOT_BINDS.forEach {
                add("-b")
                add(it)
            }
            add("-b")
            add(if (isSandboxed) safeBindSpec(effectiveShmDir.path, "/dev/shm") else "$rootfs/tmp:/dev/shm")

            for ((hostFile, guestPath) in paths.fakeProcEntries()) {
                if (hostFile.exists()) bind(hostFile.path, guestPath)
            }

            if (isSandboxed) {
                // Hide sibling workspaces by overlaying /root/workspace with an empty dir, then mount ONLY active workspace.
                bind(paths.sandboxEmptyDir.path, "/root/workspace")
                val wsHost = sandbox.activeWorkspaceHostDir
                val wsGuest = sandbox.activeWorkspaceGuestPath?.trimEnd('/')
                if (wsHost != null && !wsGuest.isNullOrBlank()) bind(wsHost.path, wsGuest)

                bind(effectiveTmpDir.path, "/tmp")

                // Mask sensitive directories (.ssh, .aws, .gnupg, .kube) with an empty dir.
                val maskedDirs = linkedSetOf<String>()
                for (guestSecretDir in sandbox.maskedSensitiveGuestDirs) {
                    val safeDir = sanitizeMaskTarget(guestSecretDir, wsGuest)
                    if (maskedDirs.add(safeDir)) bind(paths.sandboxEmptyDir.path, safeDir)
                }

                // Mask sensitive files (.env, *.key, *.pem, etc.) with /dev/null.
                val maskedFiles = linkedSetOf<String>()
                for (guestSecretPath in sandbox.maskedSensitiveGuestPaths) {
                    if (guestSecretPath.contains(':') || guestSecretPath.contains('\u0000')) {
                        val safeAncestor = findSafeAncestorForMask(guestSecretPath, wsGuest)
                            ?: throw SecurityException("无法在 PRoot 沙箱中安全遮蔽含冒号的敏感路径: $guestSecretPath")
                        if (maskedDirs.add(safeAncestor)) bind(paths.sandboxEmptyDir.path, safeAncestor)
                    } else if (maskedFiles.add(guestSecretPath)) {
                        bind("/dev/null", guestSecretPath)
                    }
                }

                if (effectiveNet == SandboxNetworkMode.OFFLINE) {
                    add("-b")
                    add("/dev/null:/etc/resolv.conf")
                }
                if (useGuestPreload) bind(paths.sandboxPreloadLib.path, GUEST_PRELOAD_PATH)
            }

            addAll(listOf("-w", cwd, "/usr/bin/env", "-i"))
            addAll(BASE_GUEST_ENV)

            if (isSandboxed) {
                if (useGuestPreload) {
                    val writeRoots = when (sandbox.mode) {
                        SandboxMode.READ_ONLY -> "/tmp"
                        SandboxMode.WORKSPACE_WRITE -> {
                            val wsGuest = sandbox.activeWorkspaceGuestPath?.trimEnd('/')
                            if (!wsGuest.isNullOrBlank()) "$wsGuest:/tmp:/dev/shm" else "/tmp:/dev/shm"
                        }
                        SandboxMode.FULL_ACCESS -> ""
                    }
                    val netFlag = when (effectiveNet) {
                        SandboxNetworkMode.OFFLINE -> "offline"
                        SandboxNetworkMode.ALLOWLIST_PROXY -> "proxy"
                        SandboxNetworkMode.UNRESTRICTED -> "allow"
                    }
                    addAll(
                        listOf(
                            "LD_PRELOAD=$GUEST_PRELOAD_PATH",
                            "CA_SB_WRITE_ROOTS=$writeRoots",
                            "CA_SB_NET_MODE=$netFlag",
                            "CA_SB_ALLOW_LOOPBACK=1",
                        ),
                    )
                }
                when (effectiveNet) {
                    SandboxNetworkMode.ALLOWLIST_PROXY -> sandbox.proxyPort?.takeIf { it > 0 }?.let { port ->
                        val url = "http://127.0.0.1:$port"
                        listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")
                            .forEach { add("$it=$url") }
                        add("NO_PROXY=localhost,127.0.0.1")
                        add("no_proxy=localhost,127.0.0.1")
                    }
                    SandboxNetworkMode.OFFLINE -> {
                        listOf("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy")
                            .forEach { add("$it=http://127.0.0.1:9") }
                        add("NO_PROXY=localhost,127.0.0.1")
                        add("no_proxy=localhost,127.0.0.1")
                    }
                    SandboxNetworkMode.UNRESTRICTED -> Unit
                }
            }

            addAll(cmd)
        }

        val useLandlockWrapper = isSandboxed && paths.landlockWrapperExecutable.exists()
        val env = buildMap {
            if (paths.prootLoader.exists()) put("PROOT_LOADER", paths.prootLoader.path)
            put("PROOT_TMP_DIR", paths.prootTmpDir.path)
            put("LD_LIBRARY_PATH", paths.nativeLibDir)
            if (disableSeccomp) put("PROOT_NO_SECCOMP", "1")
            if (useLandlockWrapper) {
                val roPaths = buildList {
                    addAll(listOf(paths.rootfsDir.path, paths.nativeLibDir, paths.sandboxDir.path, paths.fakeProcDir.path))
                    addAll(LANDLOCK_SYSTEM_RO_DIRS)
                    if (sandbox.mode == SandboxMode.READ_ONLY) {
                        add(effectiveShmDir.path)
                        sandbox.activeWorkspaceHostDir?.let { add(it.path) }
                    }
                }.distinct()
                val rwPaths = buildList {
                    add(paths.prootTmpDir.path)
                    add(effectiveTmpDir.path)
                    addAll(LANDLOCK_RW_DEV_NODES)
                    if (sandbox.mode == SandboxMode.WORKSPACE_WRITE) {
                        add(effectiveShmDir.path)
                        sandbox.activeWorkspaceHostDir?.let { add(it.path) }
                    }
                }.distinct()
                put("CA_LL_STRICT", "1")
                put("CA_LL_RO_PATHS", roPaths.joinToString(":"))
                put("CA_LL_RW_PATHS", rwPaths.joinToString(":"))
                when (effectiveNet) {
                    SandboxNetworkMode.OFFLINE -> put("CA_LL_NET_MODE", "offline")
                    SandboxNetworkMode.ALLOWLIST_PROXY -> {
                        put("CA_LL_NET_MODE", "proxy")
                        sandbox.proxyPort?.takeIf { it in 1..65535 }?.let { put("CA_LL_ALLOWED_TCP_PORTS", it.toString()) }
                    }
                    SandboxNetworkMode.UNRESTRICTED -> put("CA_LL_NET_MODE", "allow")
                }
            }
        }

        return if (useLandlockWrapper) {
            ProcessSpec(paths.landlockWrapperExecutable.path, listOf(paths.prootExecutable.path) + prootArgs, env)
        } else {
            ProcessSpec(paths.prootExecutable.path, prootArgs, env)
        }
    }

    private fun safeBindSpec(hostPath: String, guestPath: String): String {
        require(!hostPath.contains(':') && !hostPath.contains('\u0000')) {
            "PRoot bind host path must not contain ':' or NUL: $hostPath"
        }
        require(!guestPath.contains(':') && !guestPath.contains('\u0000')) {
            "PRoot bind guest path must not contain ':' or NUL: $guestPath"
        }
        return "$hostPath:$guestPath"
    }

    private fun sanitizeMaskTarget(guestPath: String, wsGuest: String?): String =
        if (!guestPath.contains(':') && !guestPath.contains('\u0000')) guestPath
        else findSafeAncestorForMask(guestPath, wsGuest)
            ?: throw SecurityException("无法在 PRoot 沙箱中安全遮蔽含冒号的敏感目录: $guestPath")

    private fun findSafeAncestorForMask(guestPath: String, wsGuest: String?): String? {
        val root = wsGuest?.trimEnd('/') ?: return null
        if (root.contains(':') || !guestPath.startsWith("$root/")) return null
        var cur = guestPath.substringBeforeLast('/', "")
        while (cur.length > root.length && cur.startsWith("$root/")) {
            if (!cur.contains(':') && !cur.contains('\u0000')) return cur
            cur = cur.substringBeforeLast('/', "")
        }
        return null
    }
}
