package com.fish.codeagent.workspace

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.ExecResult
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimeCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class GitBranchInfo(val name: String, val isCurrent: Boolean, val isRemote: Boolean)

data class GitStashEntry(val ref: String, val branch: String, val message: String)

data class GitCommitEntry(
    val shortHash: String,
    val subject: String,
    val relativeTime: String,
    val author: String,
)

/**
 * Git Pro manager handling branches, stashes, recent commit log, and safe per-file discard.
 * All shell arguments are validated and POSIX single-quoted; untracked file deletion is
 * strictly confined by [WorkspacePathGuard].
 */
class GitBranchStashManager(
    private val execCommand: suspend (command: String, cwd: String, timeout: Duration) -> ExecResult,
    private val resolveGuestPath: (workspaceId: String) -> String,
    private val resolveHostDir: (workspaceId: String) -> File,
) {
    constructor(runtime: LinuxRuntime, workspaceManager: WorkspaceManager) : this(
        execCommand = { command, cwd, timeout -> runtime.exec(command, cwd = cwd, timeout = timeout) },
        resolveGuestPath = workspaceManager::guestPathFor,
        resolveHostDir = workspaceManager::hostDirFor,
    )

    suspend fun listBranches(workspaceId: String): Result<List<GitBranchInfo>> = runGitOp {
        val res = execCommand("git branch -a --no-color", resolveGuestPath(workspaceId), 15.seconds)
        res.requireOk("读取分支列表失败")
        parseBranches(res.stdout)
    }

    suspend fun checkoutBranch(
        workspaceId: String,
        branchName: String,
        isRemote: Boolean = false,
    ): Result<String> = runGitOp {
        val validated = validateBranchName(branchName).getOrThrow()
        val guestDir = resolveGuestPath(workspaceId)
        val cmd = if (isRemote || validated.startsWith("remotes/")) {
            val remoteRef = if (validated.startsWith("remotes/")) validated else "remotes/$validated"
            val localShort = remoteRef.removePrefix("remotes/").substringAfter('/', missingDelimiterValue = "")
            val hasLocal = localShort.isNotEmpty() && isValidBranchName(localShort) && execCommand(
                "git show-ref --verify --quiet ${SafeFileIo.shellQuote("refs/heads/$localShort")}",
                guestDir,
                10.seconds,
            ).isSuccess
            if (hasLocal) "git checkout ${SafeFileIo.shellQuote(localShort)}"
            else "git checkout --track ${SafeFileIo.shellQuote(remoteRef)}"
        } else {
            "git checkout ${SafeFileIo.shellQuote(validated)}"
        }
        execCommand(cmd, guestDir, 20.seconds).requireOutput("切换分支失败", "已切换至分支 $validated")
    }

    suspend fun createBranch(
        workspaceId: String,
        branchName: String,
        checkout: Boolean = true,
    ): Result<String> = runGitOp {
        val validated = validateBranchName(branchName).getOrThrow()
        require(!validated.startsWith("remotes/")) { "新建分支名不能以 remotes/ 开头" }
        val cmd = (if (checkout) "git checkout -b " else "git branch ") + SafeFileIo.shellQuote(validated)
        val defaultMsg = if (checkout) "已创建并切换至分支 $validated" else "已创建分支 $validated"
        execCommand(cmd, resolveGuestPath(workspaceId), 20.seconds).requireOutput("创建分支失败", defaultMsg)
    }

    suspend fun listStashes(workspaceId: String): Result<List<GitStashEntry>> = runGitOp {
        val res = execCommand("git stash list --no-color", resolveGuestPath(workspaceId), 15.seconds)
        res.requireOk("读取暂存栈失败")
        parseStashes(res.stdout)
    }

    suspend fun stashPush(workspaceId: String, message: String = ""): Result<String> = runGitOp {
        require(!message.contains('\u0000')) { "暂存备注包含非法字符" }
        val cleanMsg = message.replace('\r', ' ').replace('\n', ' ').trim()
        val cmd = if (cleanMsg.isEmpty()) "git stash push -u" else "git stash push -u -m ${SafeFileIo.shellQuote(cleanMsg)}"
        execCommand(cmd, resolveGuestPath(workspaceId), 20.seconds).requireOutput("暂存变更失败", "已暂存当前工作区变更")
    }

    suspend fun stashPop(workspaceId: String, stashRef: String): Result<String> = runGitOp {
        val trimmedRef = stashRef.trim()
        require(isValidStashRef(trimmedRef)) { "非法的暂存引用：$stashRef" }
        execCommand("git stash pop ${SafeFileIo.shellQuote(trimmedRef)}", resolveGuestPath(workspaceId), 20.seconds)
            .requireOutput("恢复暂存失败", "已恢复暂存 $trimmedRef")
    }

    suspend fun recentCommits(workspaceId: String, limit: Int = 20): Result<List<GitCommitEntry>> = runGitOp {
        val safeLimit = limit.coerceIn(1, 100)
        val res = execCommand("git log --format=%h%x1f%s%x1f%ar%x1f%an -n $safeLimit", resolveGuestPath(workspaceId), 15.seconds)
        if (!res.isSuccess) {
            val errText = (res.stderr + "\n" + res.stdout).lowercase()
            if (errText.contains("does not have any commits yet") || errText.contains("bad default revision")) {
                return@runGitOp emptyList()
            }
            res.requireOk("读取提交历史失败")
        }
        parseCommits(res.stdout)
    }

    suspend fun discardFile(workspaceId: String, change: GitFileChange): Result<String> = runGitOp {
        val rawPath = change.path
        require(rawPath.isNotBlank() && !rawPath.contains('\u0000')) { "非法文件路径：$rawPath" }
        val guestDir = resolveGuestPath(workspaceId)
        val guard = WorkspacePathGuard(resolveHostDir(workspaceId), guestDir, protectSensitiveFiles = false)
        // Untracked deletion enforces full symlink-escape rejection; tracked operations use logical containment
        // without leaf dereference so tracked symlinks restore via git without touching host symlink targets.
        val safeHostFile = if (change.kind == GitChangeKind.UNTRACKED) {
            guard.resolve(rawPath)
        } else {
            guard.resolveLogicalPathWithoutLeafFollow(rawPath)
        }
        if (safeHostFile == guard.rootDir()) throw SecurityException("拒绝还原工作区根目录")
        val safeRelPath = guard.relativeDisplayPath(safeHostFile)
        val quoted = SafeFileIo.shellQuote(safeRelPath)

        when (change.kind) {
            GitChangeKind.UNTRACKED -> {
                deleteConfinedTarget(safeHostFile)
                "已删除未追踪文件：$safeRelPath"
            }
            GitChangeKind.ADDED -> {
                val cmd = "git rm -f --cached -- $quoted >/dev/null 2>&1 || git reset HEAD -- $quoted >/dev/null 2>&1"
                execCommand(cmd, guestDir, 15.seconds).requireOk("取消暂存新增文件失败，已保留磁盘文件：$safeRelPath")
                deleteConfinedTarget(safeHostFile)
                "已撤销新增文件：$safeRelPath"
            }
            GitChangeKind.RENAMED -> discardRenamedFile(guard, guestDir, safeRelPath, safeHostFile, change.oldPath)
            GitChangeKind.CONFLICT -> {
                val cmd = "git reset -q HEAD -- $quoted >/dev/null 2>&1; git checkout HEAD -- $quoted 2>/dev/null || git rm -f -- $quoted"
                execCommand(cmd, guestDir, 15.seconds).requireOk("还原冲突文件失败：$safeRelPath")
                "已还原冲突文件：$safeRelPath"
            }
            GitChangeKind.MODIFIED, GitChangeKind.DELETED -> {
                val cmd = "git checkout HEAD -- $quoted 2>/dev/null || git checkout -- $quoted"
                execCommand(cmd, guestDir, 15.seconds).requireOk("还原文件失败：$safeRelPath")
                "已还原文件：$safeRelPath"
            }
        }
    }

    private suspend fun discardRenamedFile(
        guard: WorkspacePathGuard,
        guestDir: String,
        newRelPath: String,
        newHostFile: File,
        rawOldPath: String?,
    ): String {
        val quotedNew = SafeFileIo.shellQuote(newRelPath)
        execCommand(
            "git reset HEAD -- $quotedNew >/dev/null 2>&1 || git rm -f --cached -- $quotedNew >/dev/null 2>&1",
            guestDir,
            15.seconds,
        ).requireOk("取消重命名暂存失败：$newRelPath")
        if (!execCommand("git checkout HEAD -- $quotedNew", guestDir, 15.seconds).isSuccess) {
            deleteConfinedTarget(newHostFile)
        }
        if (!rawOldPath.isNullOrBlank()) {
            val safeOldFile = guard.resolveLogicalPathWithoutLeafFollow(rawOldPath)
            if (safeOldFile != guard.rootDir()) {
                val oldRel = guard.relativeDisplayPath(safeOldFile)
                val quotedOld = SafeFileIo.shellQuote(oldRel)
                execCommand(
                    "git reset HEAD -- $quotedOld >/dev/null 2>&1; git checkout HEAD -- $quotedOld",
                    guestDir,
                    15.seconds,
                ).requireOk("恢复原文件失败：$oldRel")
            }
        }
        return "已还原重命名文件：$newRelPath"
    }

    private suspend inline fun <T> runGitOp(crossinline block: suspend () -> T): Result<T> =
        withContext(Dispatchers.IO) { SafeFileIo.safeRunCatching { block() } }

    private fun ExecResult.requireOk(fallbackError: String) {
        if (!isSuccess) error(stderr.ifBlank { stdout }.trim().ifBlank { fallbackError })
    }

    private fun ExecResult.requireOutput(fallbackError: String, fallbackSuccess: String): String {
        val combined = stdout.ifBlank { stderr }.trim()
        if (!isSuccess) error(stderr.ifBlank { stdout }.trim().ifBlank { fallbackError })
        return combined.ifBlank { fallbackSuccess }
    }

    private fun deleteConfinedTarget(target: File) {
        val path = target.toPath()
        when {
            Files.isSymbolicLink(path) || target.isFile -> Files.deleteIfExists(path)
            target.isDirectory -> RuntimeCleaner.deleteTreeNoFollow(target)
        }
    }

    companion object {
        private val SAFE_BRANCH_REGEX = Regex("^[A-Za-z0-9._/-]+$")
        private val STASH_REF_REGEX = Regex("^stash@\\{\\d+\\}$")
        private val STASH_LINE_REGEX = Regex("^(stash@\\{\\d+\\}):\\s*(.*)$")
        private val STASH_BRANCH_REGEX = Regex("^(?:WIP on|On)\\s+([^:]+):\\s*(.*)$")
        private const val UNIT_SEPARATOR = '\u001F'
        private const val MAX_BRANCH_NAME_LEN = 128

        fun validateBranchName(raw: String): Result<String> {
            if (raw.isEmpty() || raw.length > MAX_BRANCH_NAME_LEN) {
                return Result.failure(IllegalArgumentException("分支名长度需在 1-$MAX_BRANCH_NAME_LEN 个字符之间"))
            }
            if (!SAFE_BRANCH_REGEX.matches(raw)) {
                return Result.failure(IllegalArgumentException("分支名包含非法字符：$raw"))
            }
            if (raw.startsWith("-") || raw.startsWith("/") || raw.endsWith("/") ||
                raw.startsWith(".") || raw.endsWith(".") || raw.contains("..") || raw.contains("//") || raw.endsWith(".lock")
            ) {
                return Result.failure(IllegalArgumentException("非法的 Git 分支名称：$raw"))
            }
            if (raw.split('/').any { it.isEmpty() || it.startsWith(".") || it.endsWith(".") || it.endsWith(".lock") }) {
                return Result.failure(IllegalArgumentException("非法的 Git 分支路径段：$raw"))
            }
            return Result.success(raw)
        }

        fun isValidBranchName(name: String): Boolean = validateBranchName(name).isSuccess

        fun isValidStashRef(ref: String): Boolean = STASH_REF_REGEX.matches(ref)

        fun parseBranches(raw: String): List<GitBranchInfo> {
            val seen = LinkedHashSet<String>()
            val result = mutableListOf<GitBranchInfo>()
            for (line in raw.lines()) {
                if (line.isBlank() || line.contains(" -> ")) continue
                val isCurrent = line.startsWith("* ")
                val cleaned = line.removePrefix("* ").removePrefix("+ ").trim()
                if (cleaned.isEmpty() || cleaned.startsWith("(")) continue
                val isRemote = cleaned.startsWith("remotes/")
                val displayName = if (isRemote) cleaned.removePrefix("remotes/") else cleaned
                if (seen.add("${if (isRemote) "R" else "L"}:$displayName")) {
                    result += GitBranchInfo(displayName, isCurrent, isRemote)
                }
            }
            return result.sortedWith(
                compareByDescending<GitBranchInfo> { it.isCurrent }.thenBy { it.isRemote }.thenBy { it.name.lowercase() },
            )
        }

        fun parseStashes(raw: String): List<GitStashEntry> = raw.lines().mapNotNull { line ->
            val match = STASH_LINE_REGEX.matchEntire(line.trim()) ?: return@mapNotNull null
            val rest = match.groupValues[2].trim()
            val branchMatch = STASH_BRANCH_REGEX.matchEntire(rest)
            val branch = branchMatch?.groupValues?.get(1)?.trim().orEmpty()
            val message = branchMatch?.groupValues?.get(2)?.trim()?.ifEmpty { rest } ?: rest
            GitStashEntry(match.groupValues[1], branch, message)
        }

        fun parseCommits(raw: String): List<GitCommitEntry> = raw.lines().mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val parts = line.split(UNIT_SEPARATOR)
            if (parts.size < 4) return@mapNotNull null
            val shortHash = parts[0].trim().ifEmpty { return@mapNotNull null }
            GitCommitEntry(shortHash, parts[1].trim(), parts[2].trim(), parts[3].trim())
        }
    }
}
