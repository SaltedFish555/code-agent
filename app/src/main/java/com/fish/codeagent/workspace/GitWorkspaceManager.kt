package com.fish.codeagent.workspace

import com.fish.codeagent.agent.tools.DiffGenerator
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.sandbox.SensitiveFileGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

enum class GitChangeKind(val badge: String) {
    MODIFIED("M"), ADDED("A"), DELETED("D"), RENAMED("R"), UNTRACKED("?"), CONFLICT("U"),
}

data class GitFileChange(
    val path: String,
    val statusCode: String,
    val kind: GitChangeKind,
    val oldPath: String? = null,
)

data class GitStatusSnapshot(
    val linuxReady: Boolean,
    val gitInstalled: Boolean,
    val isGitRepo: Boolean,
    val branch: String = "",
    val changes: List<GitFileChange> = emptyList(),
    val error: String? = null,
)

class GitWorkspaceManager(
    private val runtime: LinuxRuntime,
    private val workspaceManager: WorkspaceManager,
    private val llmClient: OpenAiCompatClient,
) {
    val branchStashManager: GitBranchStashManager by lazy { GitBranchStashManager(runtime, workspaceManager) }

    suspend fun inspectStatus(workspaceId: String): GitStatusSnapshot = withContext(Dispatchers.IO) {
        if (!runtime.isReady()) return@withContext GitStatusSnapshot(false, false, false)
        val guestDir = workspaceManager.guestPathFor(workspaceId)
        if (!runtime.exec("command -v git", timeout = 8.seconds).isSuccess) {
            return@withContext GitStatusSnapshot(true, false, false)
        }
        val inside = runtime.exec("git rev-parse --is-inside-work-tree", cwd = guestDir, timeout = 10.seconds)
        if (!inside.isSuccess || inside.stdout.trim() != "true") {
            return@withContext GitStatusSnapshot(true, true, false)
        }
        val statusRes = runtime.exec("git -c core.quotepath=false status --porcelain=v1 -b -uall -z", cwd = guestDir, timeout = 15.seconds)
        if (!statusRes.isSuccess) {
            return@withContext GitStatusSnapshot(true, true, true, error = statusRes.stderr.ifBlank { statusRes.stdout }.trim())
        }
        val (branch, changes) = parsePorcelainStatus(statusRes.stdout)
        GitStatusSnapshot(true, true, true, branch, changes)
    }

    suspend fun loadFileDiff(workspaceId: String, change: GitFileChange): String = withContext(Dispatchers.IO) {
        val guard = workspaceManager.pathGuardFor(workspaceId)
        if (change.kind == GitChangeKind.UNTRACKED) {
            val logicalHost = guard.resolveLogicalPathWithoutLeafFollow(change.path)
            if (Files.isSymbolicLink(logicalHost.toPath())) {
                val target = SafeFileIo.safeRunCatching { Files.readSymbolicLink(logicalHost.toPath()).toString() }.getOrDefault("<unreadable>")
                return@withContext "--- /dev/null\n+++ b/${change.path}\n@@ -0,0 +1,1 @@\n+[Symlink -> $target]"
            }
            val hostFile = guard.resolve(change.path)
            if (!hostFile.isFile) return@withContext ""
            val bytes = SafeFileIo.readFileUpToBytes(hostFile, MAX_UNTRACKED_DIFF_BYTES)
            if ((0 until minOf(bytes.size, 4096)).any { bytes[it] == 0.toByte() }) {
                return@withContext "--- /dev/null\n+++ b/${change.path}\n@@ -0,0 +1,1 @@\n+[Binary file: ${hostFile.length()} bytes]"
            }
            return@withContext truncateDiff(DiffGenerator.unifiedDiff(change.path, null, bytes.toString(Charsets.UTF_8)).unifiedDiff)
        }
        val safePath = guard.relativeDisplayPath(guard.resolveLogicalPathWithoutLeafFollow(change.path))
        val guestDir = workspaceManager.guestPathFor(workspaceId)
        val quoted = SafeFileIo.shellQuote(safePath)
        val diff = runtime.exec("git diff HEAD -- $quoted", cwd = guestDir, timeout = 15.seconds).stdout.trim()
        if (diff.isNotEmpty()) return@withContext truncateDiff(diff)
        truncateDiff(runtime.exec("git diff --cached -- $quoted", cwd = guestDir, timeout = 15.seconds).stdout.trim())
    }

    suspend fun initRepo(workspaceId: String): Result<Unit> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            val res = runtime.exec("git init -b main || git init", cwd = workspaceManager.guestPathFor(workspaceId), timeout = 15.seconds)
            if (!res.isSuccess) error(res.stderr.ifBlank { res.stdout }.trim())
        }
    }

    suspend fun generateCommitMessage(workspaceId: String, config: LlmConfig): Result<String> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            val snapshot = inspectStatus(workspaceId)
            if (!snapshot.isGitRepo) error("当前工作区不是 Git 仓库")
            if (snapshot.changes.isEmpty()) error("当前没有需要提交的文件变更")

            val guestDir = workspaceManager.guestPathFor(workspaceId)
            val (summaryLines, safeDiffPaths) = buildCommitDiffPlan(snapshot.changes)
            val diffOut = if (safeDiffPaths.isNotEmpty()) {
                val pathArgs = safeDiffPaths.joinToString(" ") { SafeFileIo.shellQuote(it) }
                runtime.exec("git diff HEAD -- $pathArgs", cwd = guestDir, timeout = 15.seconds).stdout
                    .ifBlank { runtime.exec("git diff --cached -- $pathArgs", cwd = guestDir, timeout = 15.seconds).stdout }
                    .take(12_000)
            } else ""

            val prompt = buildString {
                appendLine("Generate a concise Conventional Commit message (single line preferred, max 72 chars, e.g. `feat: ...` or `fix: ...`). Output ONLY the commit message text with no quotes or markdown fences.")
                appendLine()
                appendLine("Changed files:")
                appendLine(summaryLines)
                if (diffOut.isNotBlank()) {
                    appendLine()
                    appendLine("Diff excerpt:")
                    appendLine(diffOut)
                }
            }
            val cleanConfig = config.copy(systemPrompt = "You write concise git commit messages.", temperature = 0.2)
            extractCommitMessage(llmClient.completeOnce(cleanConfig, listOf(LlmMessage("user", prompt)))) ?: error("未能生成提交信息")
        }
    }

    suspend fun commitAll(workspaceId: String, message: String): Result<String> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            val trimmed = message.trim()
            if (trimmed.isEmpty()) error("提交信息不能为空")
            val ensureId = "{ git config user.name >/dev/null 2>&1 || git config user.name 'Code Agent'; } && " +
                "{ git config user.email >/dev/null 2>&1 || git config user.email 'code-agent@local'; }"
            val cmd = "$ensureId && git add -A && git commit -m ${SafeFileIo.shellQuote(trimmed)}"
            val res = runtime.exec(cmd, cwd = workspaceManager.guestPathFor(workspaceId), timeout = 30.seconds)
            if (!res.isSuccess) error(res.stderr.ifBlank { res.stdout }.trim().ifBlank { "git commit 失败 (exit=${res.exitCode})" })
            res.stdout.trim().ifBlank { "提交成功" }
        }
    }

    suspend fun push(workspaceId: String, token: String = ""): Result<String> = withContext(Dispatchers.IO) {
        SafeFileIo.safeRunCatching {
            val guestDir = workspaceManager.guestPathFor(workspaceId)
            val trimmedToken = token.trim()
            if (trimmedToken.any { it == '\r' || it == '\n' || it == '\u0000' }) error("Token 包含非法换行或空字符")
            val (remoteName, hasUpstream) = resolvePushTarget(guestDir)
            var basicAuth: String? = null
            var authEnvFile: File? = null
            val res = try {
                val pushCmd = if (hasUpstream) "git push" else "git push ${SafeFileIo.shellQuote(remoteName)} HEAD"
                val cmd = if (trimmedToken.isNotEmpty()) {
                    val remoteUrl = runtime.exec(
                        command = "git remote get-url ${SafeFileIo.shellQuote(remoteName)}",
                        cwd = guestDir,
                        timeout = 10.seconds,
                    ).stdout.trim()
                    val origin = GitAuthHelper.extractHttpsOrigin(remoteUrl)
                        ?: error("仅支持对 https:// 类型的远程仓库（$remoteName）注入临时 Token 推送")
                    val encoded = GitAuthHelper.encodeBasicAuth(trimmedToken)
                    basicAuth = encoded
                    val (envFile, prefix) = GitAuthHelper.createScopedAuthEnv(workspaceManager.rootfsDir(), origin, encoded)
                    authEnvFile = envFile
                    "$prefix$pushCmd"
                } else pushCmd
                runtime.exec(cmd, cwd = guestDir, timeout = 2.minutes)
            } finally {
                SafeFileIo.safeRunCatching { authEnvFile?.delete() }
            }
            val safeOut = GitAuthHelper.redactSecrets((res.stdout + "\n" + res.stderr).trim(), trimmedToken, basicAuth)
            if (!res.isSuccess) error(safeOut.ifBlank { "git push 失败 (exit=${res.exitCode})" })
            safeOut.ifBlank { "推送成功" }
        }
    }

    private suspend fun resolvePushTarget(guestDir: String): Pair<String, Boolean> {
        val upstreamRes = runtime.exec("git rev-parse --abbrev-ref --symbolic-full-name @{u}", cwd = guestDir, timeout = 8.seconds)
        if (upstreamRes.isSuccess) {
            val candidateRemote = upstreamRes.stdout.trim().substringBefore('/', "")
            if (GitAuthHelper.isSafeRemoteName(candidateRemote)) return candidateRemote to true
        }
        val remotes = runtime.exec("git remote", cwd = guestDir, timeout = 8.seconds).stdout
            .lineSequence().map { it.trim() }.filter { GitAuthHelper.isSafeRemoteName(it) }.toList()
        return (if ("origin" in remotes) "origin" else remotes.firstOrNull() ?: "origin") to false
    }

    private fun truncateDiff(diff: String): String =
        if (diff.length <= MAX_DIFF_CHARS) diff
        else diff.take(MAX_DIFF_CHARS) + "\n... [Diff truncated at ${MAX_DIFF_CHARS / 1024}KB]"

    companion object {
        private const val MAX_UNTRACKED_DIFF_BYTES = 32 * 1024
        private const val MAX_DIFF_CHARS = 64 * 1024
        private val CONFLICT_CODES = setOf("DD", "AU", "UD", "UA", "DU", "AA", "UU")

        internal fun isSensitiveChange(item: GitFileChange): Boolean =
            SensitiveFileGuard.isSensitiveRelativePath(item.path) ||
                (item.oldPath != null && SensitiveFileGuard.isSensitiveRelativePath(item.oldPath))

        internal fun buildCommitDiffPlan(changes: List<GitFileChange>): Pair<String, List<String>> {
            val summaryLines = changes.joinToString("\n") { item ->
                if (isSensitiveChange(item)) "${item.statusCode} ${item.path} [sensitive diff omitted]"
                else "${item.statusCode} ${item.path}"
            }
            val safeDiffPaths = changes.filterNot(::isSensitiveChange).map { it.path }.distinct().take(40)
            return summaryLines to safeDiffPaths
        }

        internal fun extractCommitMessage(raw: String): String? =
            NetworkSafety.stripMarkdownFence(raw)
                .lineSequence()
                .map { it.trim().trim('`', '"', '\'') }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("```") }

        internal fun parsePorcelainStatus(raw: String): Pair<String, List<GitFileChange>> {
            if (raw.contains('\u0000')) return parsePorcelainStatusZ(raw)
            var branch = "HEAD"
            val changes = mutableListOf<GitFileChange>()
            for (line in raw.lines()) {
                if (line.isBlank()) continue
                if (line.startsWith("## ")) {
                    branch = parseBranchHeader(line)
                    continue
                }
                if (line.length < 4) continue
                val code = line.substring(0, 2)
                val rawPath = line.substring(3)
                val (newPath, oldPath) = if ('R' in code || 'C' in code) parseRenamePaths(rawPath) else unquoteGitPath(rawPath.trim()) to null
                changes += GitFileChange(newPath, code.trim().ifEmpty { "M" }, classifyStatusCode(code), oldPath)
            }
            return branch to changes
        }

        internal fun parsePorcelainStatusZ(raw: String): Pair<String, List<GitFileChange>> {
            var branch = "HEAD"
            val changes = mutableListOf<GitFileChange>()
            val tokens = raw.split('\u0000')
            var i = 0
            while (i < tokens.size) {
                val entry = tokens[i]
                if (entry.isEmpty()) {
                    i++
                    continue
                }
                if (entry.startsWith("## ")) {
                    branch = parseBranchHeader(entry)
                    i++
                    continue
                }
                if (entry.length < 4) {
                    i++
                    continue
                }
                val code = entry.substring(0, 2)
                val path = entry.substring(3)
                val isRenameOrCopy = code[0] == 'R' || code[0] == 'C' || code[1] == 'R' || code[1] == 'C'
                // In `git status --porcelain=v1 -z`, rename/copy records emit `XY NEW\0OLD\0`.
                val oldPath = if (isRenameOrCopy && i + 1 < tokens.size) tokens[++i].ifEmpty { null } else null
                i++
                changes += GitFileChange(path, code.trim().ifEmpty { "M" }, classifyStatusCode(code), oldPath)
            }
            return branch to changes
        }

        private fun parseBranchHeader(line: String): String =
            line.removePrefix("## ").trim().substringBefore("...").removePrefix("No commits yet on ").trim()

        private fun classifyStatusCode(code: String): GitChangeKind = when {
            code == "??" -> GitChangeKind.UNTRACKED
            code in CONFLICT_CODES -> GitChangeKind.CONFLICT
            'R' in code -> GitChangeKind.RENAMED
            'D' in code -> GitChangeKind.DELETED
            'A' in code -> GitChangeKind.ADDED
            else -> GitChangeKind.MODIFIED
        }

        private fun parseRenamePaths(rawPathPart: String): Pair<String, String?> {
            val trimmed = rawPathPart.trim()
            val arrowIdx = findUnquotedArrow(trimmed)
            if (arrowIdx < 0) return unquoteGitPath(trimmed) to null
            return unquoteGitPath(trimmed.substring(arrowIdx + 4).trim()) to unquoteGitPath(trimmed.substring(0, arrowIdx).trim())
        }

        private fun findUnquotedArrow(text: String): Int {
            var inQuotes = false
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch == '\\' && inQuotes && i + 1 < text.length) {
                    i += 2
                    continue
                }
                if (ch == '"') {
                    inQuotes = !inQuotes
                    i++
                    continue
                }
                if (!inQuotes && text.startsWith(" -> ", i)) return i
                i++
            }
            return -1
        }

        internal fun unquoteGitPath(raw: String): String {
            if (raw.length < 2 || !raw.startsWith('"') || !raw.endsWith('"')) return raw
            val inner = raw.substring(1, raw.length - 1)
            val out = ByteArrayOutputStream(inner.length)
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    val next = inner[i + 1]
                    if (next in '0'..'7' && i + 3 < inner.length && inner[i + 2] in '0'..'7' && inner[i + 3] in '0'..'7') {
                        out.write(inner.substring(i + 1, i + 4).toInt(8))
                        i += 4
                        continue
                    }
                    val decoded = when (next) {
                        '\\' -> '\\'
                        '"' -> '"'
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        'a' -> '\u0007'
                        'b' -> '\b'
                        'f' -> '\u000C'
                        else -> next
                    }
                    out.write(decoded.toString().toByteArray(Charsets.UTF_8))
                    i += 2
                } else {
                    out.write(ch.toString().toByteArray(Charsets.UTF_8))
                    i++
                }
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
