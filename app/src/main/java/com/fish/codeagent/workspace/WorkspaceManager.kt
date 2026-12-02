package com.fish.codeagent.workspace

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimeCleaner
import com.fish.codeagent.runtime.RuntimePaths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

data class WorkspaceInfo(
    val id: String,
    val hostDir: File,
    val guestPath: String,
    val isGitRepo: Boolean,
    val lastModifiedMs: Long,
)

data class FileEntryInfo(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
)

data class EditableFileSnapshot(
    val relativePath: String,
    val content: String,
    val isBinary: Boolean,
    val isTruncated: Boolean,
    val sizeBytes: Long,
)

class WorkspaceManager(
    private val paths: RuntimePaths,
    private val runtime: LinuxRuntime,
    eagerRefresh: Boolean = false,
) {
    private val stateLock = Any()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var selectionGeneration: Long = 0L
    private var pendingSelectedWorkspaceId: String? = null

    private val _workspaces = MutableStateFlow(
        listOf(WorkspaceInfo(DEFAULT_ID, File(paths.workspaceDir, DEFAULT_ID), "$GUEST_WORKSPACE_ROOT/$DEFAULT_ID", false, 0L)),
    )
    val workspaces: StateFlow<List<WorkspaceInfo>> = _workspaces.asStateFlow()

    private val _activeWorkspaceId = MutableStateFlow(DEFAULT_ID)
    val activeWorkspaceId: StateFlow<String> = _activeWorkspaceId.asStateFlow()

    private val rootDirEnsured = AtomicBoolean(false)
    private val ensuredWorkspaceIds = ConcurrentHashMap.newKeySet<String>()

    init {
        if (eagerRefresh) refreshWorkspaces()
        else ioScope.launch { SafeFileIo.safeRunCatching { refreshWorkspaces() } }
    }

    internal fun rootfsDir(): File = paths.rootfsDir

    fun workspacesRootHostDir(): File = paths.workspaceDir.also {
        if (rootDirEnsured.compareAndSet(false, true)) it.mkdirs()
    }

    fun hostDirFor(workspaceId: String): File {
        val safeId = sanitizeOrDefault(workspaceId)
        return File(workspacesRootHostDir(), safeId).also { if (ensuredWorkspaceIds.add(safeId)) it.mkdirs() }
    }

    fun guestPathFor(workspaceId: String): String = "$GUEST_WORKSPACE_ROOT/${sanitizeOrDefault(workspaceId)}"

    fun activeGuestPath(): String = guestPathFor(_activeWorkspaceId.value)

    fun pathGuardFor(workspaceId: String): WorkspacePathGuard =
        WorkspacePathGuard(hostDirFor(workspaceId), guestPathFor(workspaceId))

    fun selectWorkspace(workspaceId: String) {
        val safeId = sanitizeOrDefault(workspaceId)
        val capturedGen = synchronized(stateLock) {
            selectionGeneration++
            pendingSelectedWorkspaceId = safeId
            _activeWorkspaceId.value = safeId
            selectionGeneration
        }
        ioScope.launch {
            SafeFileIo.safeRunCatching {
                synchronized(stateLock) {
                    if (selectionGeneration != capturedGen) return@synchronized
                    hostDirFor(safeId)
                    if (pendingSelectedWorkspaceId == safeId) pendingSelectedWorkspaceId = null
                    refreshWorkspacesLocked()
                }
            }
        }
    }

    fun refreshWorkspaces() = synchronized(stateLock) { refreshWorkspacesLocked() }

    private fun refreshWorkspacesLocked() {
        val root = paths.workspaceDir.apply { mkdirs() }
        rootDirEnsured.set(true)
        File(root, DEFAULT_ID).mkdirs()
        val list = root.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath()) }
            ?.map { dir ->
                WorkspaceInfo(dir.name, dir, "$GUEST_WORKSPACE_ROOT/${dir.name}", File(dir, ".git").exists(), dir.lastModified())
            }
            ?.sortedWith(compareBy<WorkspaceInfo> { it.id != DEFAULT_ID }.thenByDescending { it.lastModifiedMs })
            ?: emptyList()
        val existingIds = list.mapTo(HashSet()) { it.id }
        ensuredWorkspaceIds.retainAll(existingIds)
        ensuredWorkspaceIds.addAll(existingIds)
        _workspaces.value = list
        val currentActive = _activeWorkspaceId.value
        if (list.none { it.id == currentActive } && pendingSelectedWorkspaceId != currentActive) {
            _activeWorkspaceId.value = DEFAULT_ID
        }
    }

    private fun activateCreatedWorkspaceLocked(name: String, dir: File): WorkspaceInfo {
        selectionGeneration++
        pendingSelectedWorkspaceId = null
        ensuredWorkspaceIds.add(name)
        _activeWorkspaceId.value = name
        refreshWorkspacesLocked()
        return _workspaces.value.firstOrNull { it.id == name }
            ?: WorkspaceInfo(name, dir, "$GUEST_WORKSPACE_ROOT/$name", File(dir, ".git").exists(), dir.lastModified())
    }

    fun createProject(rawName: String): Result<WorkspaceInfo> = SafeFileIo.safeRunCatching {
        synchronized(stateLock) {
            val name = validateProjectName(rawName)
            val dir = File(workspacesRootHostDir(), name)
            if (dir.exists()) error("项目「$name」已存在")
            if (!dir.mkdirs()) error("无法创建项目目录：$name")
            activateCreatedWorkspaceLocked(name, dir)
        }
    }

    suspend fun deleteProject(workspaceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            synchronized(stateLock) {
                val safeId = sanitizeOrDefault(workspaceId)
                if (safeId == DEFAULT_ID) error("默认工作区不可删除")
                if (pendingSelectedWorkspaceId == safeId || _activeWorkspaceId.value == safeId) {
                    selectionGeneration++
                    pendingSelectedWorkspaceId = null
                }
                RuntimeCleaner.deleteTreeNoFollow(File(workspacesRootHostDir(), safeId))
                ensuredWorkspaceIds.remove(safeId)
                if (_activeWorkspaceId.value == safeId) _activeWorkspaceId.value = DEFAULT_ID
                refreshWorkspacesLocked()
            }
        }
    }

    suspend fun hasGitInstalled(): Boolean =
        runtime.isReady() && runtime.exec("command -v git", timeout = 10.seconds).let { it.isSuccess && it.stdout.isNotBlank() }

    suspend fun installGit(onOutput: (String) -> Unit = {}): Result<String> {
        if (!runtime.isReady()) return Result.failure(IllegalStateException("Debian 环境尚未安装"))
        val res = runtime.exec(
            "apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends git ca-certificates",
            timeout = 4.minutes,
            onOutput = onOutput,
        )
        return if (res.isSuccess) Result.success("git 安装完成")
        else Result.failure(IllegalStateException(res.stderr.ifBlank { res.stdout }.trim()))
    }

    suspend fun cloneRepository(
        rawUrl: String,
        targetName: String = "",
        token: String = "",
        onOutput: (String) -> Unit = {},
    ): Result<WorkspaceInfo> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            if (!runtime.isReady()) error("请先在终端或设置页安装 Debian 环境后再克隆仓库")
            val cleanUrl = rawUrl.trim()
            if (cleanUrl.isBlank()) error("仓库地址不能为空")
            if (cleanUrl.any { it.isWhitespace() || it.code < 0x20 }) error("仓库地址包含非法空白或控制字符")
            if (!cleanUrl.startsWith("https://") && !cleanUrl.startsWith("http://") && !cleanUrl.startsWith("git@")) {
                error("仅支持 https://、http:// 或 git@ 开头的仓库地址")
            }
            if (!hasGitInstalled()) error("Debian 环境中尚未安装 git，请先点击「一键安装 git」或在终端执行 apt install git")

            val projectName = validateProjectName(targetName.trim().ifEmpty { deriveRepoName(cleanUrl) })
            val targetDir = File(workspacesRootHostDir(), projectName)
            if (targetDir.exists()) error("目录「$projectName」已存在，请换一个项目名称")

            val trimmedToken = token.trim()
            if (trimmedToken.any { it == '\r' || it == '\n' || it == '\u0000' }) error("Token 包含非法换行或空字符")
            val httpsOrigin = if (trimmedToken.isNotEmpty() && cleanUrl.startsWith("https://")) {
                GitAuthHelper.extractHttpsOrigin(cleanUrl) ?: error("无法解析 HTTPS 仓库主机地址")
            } else null
            val basicAuth = httpsOrigin?.let { GitAuthHelper.encodeBasicAuth(trimmedToken) }
            val maskSecrets: (String) -> String = { GitAuthHelper.redactSecrets(it, trimmedToken, basicAuth) }

            var authEnvFile: File? = null
            val res = try {
                val authPrefix = if (httpsOrigin != null && basicAuth != null) {
                    val (envFile, prefix) = GitAuthHelper.createScopedAuthEnv(paths.rootfsDir, httpsOrigin, basicAuth)
                    authEnvFile = envFile
                    prefix
                } else ""
                val cmd = "mkdir -p $GUEST_WORKSPACE_ROOT && ${authPrefix}git clone --progress -- " +
                    "${SafeFileIo.shellQuote(cleanUrl)} ${SafeFileIo.shellQuote("$GUEST_WORKSPACE_ROOT/$projectName")}"
                runtime.exec(cmd, cwd = GUEST_WORKSPACE_ROOT, timeout = 3.minutes, onOutput = { onOutput(maskSecrets(it)) })
            } catch (e: CancellationException) {
                RuntimeCleaner.deleteTreeNoFollow(targetDir)
                throw e
            } finally {
                SafeFileIo.safeRunCatching { authEnvFile?.delete() }
            }

            if (!res.isSuccess) {
                RuntimeCleaner.deleteTreeNoFollow(targetDir)
                error("克隆失败：${maskSecrets(res.stderr.ifBlank { res.stdout }.trim()).ifBlank { "exit=${res.exitCode}" }}")
            }
            synchronized(stateLock) { activateCreatedWorkspaceLocked(projectName, targetDir) }
        }
    }

    fun listEntries(workspaceId: String, relativePath: String = ""): List<FileEntryInfo> {
        val guard = pathGuardFor(workspaceId)
        val rootPath = guard.rootDir().toPath()
        val dir = guard.resolve(relativePath)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.name != ".git" && isEntryConfined(it.toPath(), rootPath) }
            ?.map { FileEntryInfo(it.name, guard.relativeDisplayPath(it), it.isDirectory, if (it.isFile) it.length() else 0L) }
            ?.sortedWith(compareBy<FileEntryInfo> { !it.isDirectory }.thenBy { it.name.lowercase() })
            ?: emptyList()
    }

    fun listAllRelativeFiles(workspaceId: String, maxFiles: Int = 300): List<String> {
        val guard = pathGuardFor(workspaceId)
        val root = guard.rootDir()
        val rootPath = root.toPath()
        val result = mutableListOf<String>()
        val visitedDirs = HashSet<Path>()
        try { visitedDirs.add(rootPath.toRealPath()) } catch (_: Exception) { return emptyList() }

        fun walk(dir: File) {
            if (result.size >= maxFiles) return
            for (child in dir.listFiles()?.sortedBy { it.name.lowercase() } ?: return) {
                if (result.size >= maxFiles) return
                val childPath = child.toPath()
                if (!isEntryConfined(childPath, rootPath)) continue
                if (child.isDirectory) {
                    if (child.name in IGNORED_DIRS) continue
                    val realDir = try { childPath.toRealPath() } catch (_: Exception) { continue }
                    if (!realDir.startsWith(rootPath) || !visitedDirs.add(realDir)) continue
                    walk(child)
                } else if (child.isFile) {
                    result += guard.relativeDisplayPath(child)
                }
            }
        }
        walk(root)
        return result
    }

    fun readFilePreview(workspaceId: String, relativePath: String, maxBytes: Int = 64 * 1024): String {
        val snap = readFileForEditor(workspaceId, relativePath, maxBytes)
        return when {
            snap.isBinary -> "[二进制文件，无法文本预览（${snap.sizeBytes} 字节）]"
            snap.isTruncated -> "${snap.content}\n\n...（文件较大，仅展示前 ${maxBytes / 1024} KB）"
            else -> snap.content
        }
    }

    fun readFileForEditor(
        workspaceId: String,
        relativePath: String,
        maxBytes: Int = MAX_EDITABLE_BYTES,
    ): EditableFileSnapshot {
        val guard = pathGuardFor(workspaceId)
        val file = guard.resolve(relativePath)
        val normalizedRel = guard.relativeDisplayPath(file)
        if (!file.isFile) return EditableFileSnapshot(normalizedRel, "", isBinary = false, isTruncated = false, sizeBytes = 0L)
        val size = file.length()
        val bytes = SafeFileIo.readFileUpToBytes(file, maxBytes)
        if ((0 until minOf(bytes.size, 4096)).any { bytes[it] == 0.toByte() }) {
            return EditableFileSnapshot(normalizedRel, "", isBinary = true, isTruncated = false, sizeBytes = size)
        }
        return EditableFileSnapshot(
            relativePath = normalizedRel,
            content = bytes.toString(Charsets.UTF_8),
            isBinary = false,
            isTruncated = size > maxBytes,
            sizeBytes = size,
        )
    }

    fun writeFileAtomically(workspaceId: String, relativePath: String, content: String): Result<Unit> =
        SafeFileIo.safeRunCatching {
            val target = pathGuardFor(workspaceId).resolve(relativePath)
            if (Files.isSymbolicLink(target.toPath())) throw SecurityException("拒绝覆盖符号链接文件：$relativePath")
            if (target.isDirectory) error("目标路径是目录，无法写入：$relativePath")
            SafeFileIo.writeTextAtomically(target, content)
        }

    private fun isEntryConfined(path: Path, rootPath: Path): Boolean {
        if (!Files.isSymbolicLink(path)) return true
        val real = try { path.toRealPath() } catch (_: Exception) { return false }
        return real.startsWith(rootPath)
    }

    private fun deriveRepoName(url: String): String =
        url.trimEnd('/').substringAfterLast('/').substringAfterLast(':').removeSuffix(".git").ifBlank { "repo" }

    private fun validateProjectName(raw: String): String {
        val name = raw.trim()
        if (name.isEmpty()) error("项目名称不能为空")
        if (name.length > 48) error("项目名称不能超过 48 个字符")
        if (!PROJECT_NAME_REGEX.matches(name)) error("项目名称仅支持字母、数字、点、下划线和连字符，且不能以点开头")
        return name
    }

    private fun sanitizeOrDefault(id: String): String =
        id.trim().takeIf { it.isNotEmpty() && PROJECT_NAME_REGEX.matches(it) } ?: DEFAULT_ID

    companion object {
        const val DEFAULT_ID = "default"
        const val GUEST_WORKSPACE_ROOT = "/root/workspace"
        const val MAX_EDITABLE_BYTES = 256 * 1024
        private val PROJECT_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,47}$")
        private val IGNORED_DIRS = setOf(".git", "node_modules", "__pycache__", ".venv", "venv", "build", ".gradle", ".idea", "dist", "target")
    }
}
