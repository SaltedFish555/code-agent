package com.fish.codeagent.review

import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SensitiveFileGuard
import com.fish.codeagent.workspace.GitFileChange
import com.fish.codeagent.workspace.GitWorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

data class ReviewDiffInput(val branch: String, val changedFiles: List<String>, val unifiedDiff: String)

/**
 * Codex `/review` inspired read-only code review engine.
 * Inspects uncommitted workspace Git changes and asks the configured OpenAI-compatible model
 * for high-signal defects prioritized P0–P3 (bugs, security flaws, race conditions, resource leaks).
 */
class CodeReviewEngine(
    private val llmClient: OpenAiCompatClient,
    private val diffLoader: suspend (workspaceId: String) -> Result<ReviewDiffInput>,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun reviewWorkspace(workspaceId: String, config: LlmConfig): Result<CodeReviewReport> {
        val diffInput = diffLoader(workspaceId).getOrElse { return Result.failure(it) }
        return reviewDiff(diffInput, config)
    }

    suspend fun reviewDiff(diffInput: ReviewDiffInput, config: LlmConfig): Result<CodeReviewReport> {
        val branch = diffInput.branch.ifBlank { "HEAD" }
        val normalizedDiff = diffInput.unifiedDiff.trim()
        if (normalizedDiff.isEmpty()) return Result.success(emptyDiffReport(branch))

        val diffLineCount = countChangedLines(normalizedDiff)
        val reviewConfig = config.copy(systemPrompt = REVIEW_SYSTEM_PROMPT, temperature = REVIEW_TEMPERATURE)
        val userPrompt = buildReviewPrompt(branch, diffInput.changedFiles, normalizedDiff)

        return SafeFileIo.safeRunCatching {
            val raw = llmClient.completeOnce(reviewConfig, listOf(LlmMessage(role = "user", content = userPrompt)))
            parseReviewReport(raw, diffLineCount, branch)
        }
    }

    internal fun parseReviewReport(raw: String, diffLineCount: Int, branch: String): CodeReviewReport {
        val parsedJson = parseJsonObject(NetworkSafety.stripMarkdownFence(raw))
        if (parsedJson != null) {
            val findings = (parsedJson["findings"] as? JsonArray).orEmpty()
                .mapNotNull { (it as? JsonObject)?.let(::parseFindingObject) }
                .sortedWith(FINDING_ORDER)
            val resolvedSummary = parsedJson.str("summary")?.trim().orEmpty().ifBlank {
                if (findings.isEmpty()) "未发现高置信度缺陷，当前改动整体稳健。"
                else "共发现 ${findings.size} 项需关注的问题，建议优先处理高严重级条目。"
            }
            return CodeReviewReport(
                summary = resolvedSummary,
                findings = findings,
                rawMarkdown = formatMarkdown(resolvedSummary, findings, branch, diffLineCount),
                diffLineCount = diffLineCount,
                branch = branch,
            )
        }

        // Resilient fallback when a model ignores JSON format and outputs Markdown `[P0]`..`[P3]` bullets.
        val fallbackFindings = parseMarkdownFindings(raw).sortedWith(FINDING_ORDER)
        val fallbackSummary = raw.lineSequence().map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") && !FINDING_LINE_REGEX.containsMatchIn(it) }
            ?.take(220)
            ?: if (fallbackFindings.isEmpty()) "审查完成，未发现明确的 P0–P3 缺陷。" else "共解析出 ${fallbackFindings.size} 项审查发现。"
        return CodeReviewReport(fallbackSummary, fallbackFindings, raw.trim().ifBlank { fallbackSummary }, diffLineCount, branch)
    }

    private fun parseFindingObject(obj: JsonObject): ReviewFinding? {
        val severity = ReviewSeverity.parseOrNull(obj.str("severity")) ?: ReviewSeverity.P2
        val filePath = (obj.str("filePath") ?: obj.str("file_path") ?: obj.str("file") ?: "").trim()
        val line = parseLineNumber(obj["line"])
        val title = obj.str("title")?.trim().orEmpty()
        val detail = (obj.str("detail") ?: obj.str("description") ?: "").trim()
        val suggestion = (obj.str("suggestion") ?: obj.str("fix") ?: "").trim()
        if (title.isBlank() && detail.isBlank()) return null
        return ReviewFinding(severity, filePath, line, title.ifBlank { detail.take(60) }, detail, suggestion)
    }

    private fun parseLineNumber(element: JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        primitive.intOrNull?.let { if (it > 0) return it }
        return DIGITS_REGEX.find(primitive.content.trim())?.value?.toIntOrNull()?.takeIf { it > 0 }
    }

    private fun parseMarkdownFindings(raw: String): List<ReviewFinding> = buildList {
        for (line in raw.lines()) {
            val match = FINDING_LINE_REGEX.find(line.trim()) ?: continue
            val severity = ReviewSeverity.parseOrNull(match.groupValues[1]) ?: continue
            val rest = match.groupValues[2].trim()
            val locMatch = LOCATION_PREFIX_REGEX.find(rest)
            val filePath = locMatch?.groupValues?.get(1)?.trim().orEmpty()
            val lineNum = locMatch?.groupValues?.get(2)?.toIntOrNull()
            val remainder = if (locMatch != null) rest.substring(locMatch.range.last + 1).trim().trimStart('-', ':', '—', ' ') else rest
            val parts = remainder.split(FINDING_SPLIT_REGEX, limit = 2)
            val title = parts.firstOrNull()?.trim().orEmpty()
            val detail = parts.getOrNull(1)?.trim().orEmpty()
            if (title.isNotBlank() || detail.isNotBlank()) {
                add(ReviewFinding(severity, filePath, lineNum, title.ifBlank { detail.take(60) }, detail, ""))
            }
        }
    }

    internal fun buildReviewPrompt(branch: String, changedFiles: List<String>, unifiedDiff: String): String {
        val truncatedDiff = if (unifiedDiff.length > MAX_DIFF_CHARS) {
            unifiedDiff.take(MAX_DIFF_CHARS) + "\n\n[... diff 已截断，仅展示前 $MAX_DIFF_CHARS 字符 ...]"
        } else {
            unifiedDiff
        }
        return buildString {
            appendLine("请审查以下当前工作区 Git Diff，只报告基于证据的高置信度缺陷，并以严格 JSON 输出。")
            appendLine()
            appendLine("分支：$branch")
            if (changedFiles.isNotEmpty()) {
                appendLine("变更文件（${changedFiles.size}）：")
                changedFiles.take(60).forEach { appendLine("- ${neutralizeGitDiffTags(it)}") }
            }
            appendLine()
            appendLine("<git_diff>")
            appendLine(neutralizeGitDiffTags(truncatedDiff))
            appendLine("</git_diff>")
        }
    }

    private fun neutralizeGitDiffTags(text: String): String =
        text.replace("</git_diff>", "<\\/git_diff>", ignoreCase = true)

    private fun emptyDiffReport(branch: String): CodeReviewReport = CodeReviewReport(
        summary = "当前工作区暂无未提交的变更，无需审查。",
        findings = emptyList(),
        rawMarkdown = "### 代码审查报告\n\n分支 `$branch` 工作区干净，暂无未提交的代码变更。",
        diffLineCount = 0,
        branch = branch,
    )

    private fun countChangedLines(diff: String): Int {
        val deltaLines = diff.lineSequence().count { line ->
            (line.startsWith("+") && !line.startsWith("+++")) || (line.startsWith("-") && !line.startsWith("---"))
        }
        return if (deltaLines > 0) deltaLines else diff.lineSequence().count { it.isNotBlank() }
    }

    private fun formatMarkdown(summary: String, findings: List<ReviewFinding>, branch: String, diffLineCount: Int): String = buildString {
        appendLine("### 代码审查报告（$branch · $diffLineCount 行变更）")
        appendLine()
        appendLine(summary)
        if (findings.isNotEmpty()) {
            appendLine()
            findings.forEach { f ->
                appendLine("- **[${f.severity.tag}]** `${f.locationLabel()}` ${f.title}")
                if (f.detail.isNotBlank()) appendLine("  - 说明：${f.detail}")
                if (f.suggestion.isNotBlank()) appendLine("  - 建议：${f.suggestion}")
            }
        }
    }.trim()

    private fun parseJsonObject(cleaned: String): JsonObject? {
        SafeFileIo.safeRunCatching { json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()?.let { return it }
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            return SafeFileIo.safeRunCatching { json.parseToJsonElement(cleaned.substring(start, end + 1)) as? JsonObject }.getOrNull()
        }
        return null
    }

    companion object {
        const val REVIEW_TEMPERATURE = 0.1
        private const val MAX_DIFF_CHARS = 48_000
        private val FINDING_ORDER = compareBy<ReviewFinding> { it.severity.rank }.thenBy { it.filePath }.thenBy { it.line ?: Int.MAX_VALUE }
        private val DIGITS_REGEX = Regex("""\d+""")
        private val FINDING_SPLIT_REGEX = Regex("""\s*[—–]\s*|\s+-\s+""")
        private val FINDING_LINE_REGEX = Regex("""^(?:[-*•#]+\s*)?(?:\*\*)?\[(P[0-3])\](?:\*\*)?\s*(.+)$""")
        private val LOCATION_PREFIX_REGEX = Regex("""^`?([A-Za-z0-9_./\\-]+\.[A-Za-z0-9_]+)(?::(\d+)(?:-\d+)?)?`?""")

        fun fromGitManager(llmClient: OpenAiCompatClient, gitWorkspaceManager: GitWorkspaceManager): CodeReviewEngine =
            CodeReviewEngine(llmClient) { workspaceId -> collectGitWorkspaceDiff(gitWorkspaceManager, workspaceId) }

        private suspend fun collectGitWorkspaceDiff(
            gitWorkspaceManager: GitWorkspaceManager,
            workspaceId: String,
        ): Result<ReviewDiffInput> = withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching {
                val snapshot = gitWorkspaceManager.inspectStatus(workspaceId)
                if (!snapshot.linuxReady) error("请先安装 Linux 终端环境后再使用 /review 代码审查")
                if (!snapshot.gitInstalled) error("Linux 环境中尚未安装 git，请先在 Git 变更面板一键安装")
                if (!snapshot.isGitRepo) error("当前工作区不是 Git 仓库，请先初始化 Git 仓库")
                if (!snapshot.error.isNullOrBlank()) error("读取 Git 状态失败：${snapshot.error}")

                val branch = snapshot.branch.ifBlank { "HEAD" }
                if (snapshot.changes.isEmpty()) ReviewDiffInput(branch, emptyList(), "")
                else buildReviewDiffInput(branch, snapshot.changes) { gitWorkspaceManager.loadFileDiff(workspaceId, it) }
            }
        }

        internal suspend fun buildReviewDiffInput(
            branch: String,
            changes: List<GitFileChange>,
            loadFileDiff: suspend (GitFileChange) -> String,
        ): ReviewDiffInput {
            val diffBuilder = StringBuilder()
            val files = mutableListOf<String>()
            for (change in changes) {
                val isSensitive = SensitiveFileGuard.isSensitiveRelativePath(change.path) ||
                    change.oldPath?.let(SensitiveFileGuard::isSensitiveRelativePath) == true
                if (isSensitive) {
                    files += "${change.statusCode} ${change.path} [sensitive diff omitted]"
                    continue
                }
                files += "${change.statusCode} ${change.path}"
                if (diffBuilder.length >= MAX_DIFF_CHARS) continue
                val fileDiff = loadFileDiff(change)
                if (fileDiff.isNotBlank()) {
                    if (diffBuilder.isNotEmpty()) diffBuilder.append("\n\n")
                    diffBuilder.append(fileDiff)
                }
            }
            return ReviewDiffInput(branch, files, diffBuilder.toString())
        }

        internal val REVIEW_SYSTEM_PROMPT = """
You are an expert senior staff software engineer performing a read-only `/review` of a Git diff.

REVIEW DISCIPLINE (HIGH-SIGNAL ONLY):
- Report ONLY genuine, concrete defects introduced or exposed by the diff:
  1. Correctness / logic bugs, edge-case crashes, nullability errors, off-by-one bugs
  2. Security vulnerabilities (injection, auth/sandbox bypass, path traversal, secret exposure)
  3. Concurrency / race conditions / deadlocks / swallowed coroutine CancellationException
  4. Resource or memory leaks (unclosed streams/sockets/handles)
  5. Breaking API contracts or missing critical error handling
- Do NOT report style nitpicks, formatting preferences, speculative issues without evidence in the diff, or praise.
- If there are NO qualifying bugs, return an empty `findings` array and state clearly in `summary` that no high-confidence defects were found.

SEVERITY CALIBRATION (P0–P3):
- P0: Critical / Blocker — data loss, severe security exploit, guaranteed crash or deadlock.
- P1: High / Urgent — serious logic bug, race condition, broken contract, or high-impact edge-case crash.
- P2: Normal / Moderate — real defect, moderate performance/resource bug, or missing error handling worth fixing.
- P3: Low / Advisory — minor edge case or concrete defensive improvement (keep sparse, at most 2–3).

OUTPUT FORMAT:
Respond in concise Chinese (中文) using ONLY a single raw JSON object (no markdown fences, no extra prose):
{
  "summary": "一句到两句简洁中文审查结论",
  "findings": [
    {
      "severity": "P0|P1|P2|P3",
      "filePath": "相对文件路径",
      "line": 42,
      "title": "精准简短的问题标题",
      "detail": "具体触发条件、代码证据与影响",
      "suggestion": "最小可行的修复方案"
    }
  ]
}
        """.trimIndent()
    }
}
