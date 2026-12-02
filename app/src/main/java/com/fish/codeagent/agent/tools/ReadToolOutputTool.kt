package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Read-only tool allowing the Agent to inspect omitted line ranges or regex-filtered lines
 * from oversized tool outputs persisted in [ToolOutputSpillStore].
 * Strictly confined to validated `output_id` entries for the active conversation (zero path traversal).
 */
class ReadToolOutputTool(
    private val fallbackStore: ToolOutputSpillStore? = null,
) : AgentTool {
    override val name = NAME
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "Inspect a truncated/spilled tool output by its output_id using 1-based line ranges (max 250 lines/call) or a regex pattern filter.",
        required = listOf("output_id"),
    ) {
        prop("output_id", "string", "The output_id shown in the '[Output truncated: ... saved as output_id=\"...\"]' footer.")
        prop("start_line", "integer", "1-based inclusive start line (default 1).")
        prop("end_line", "integer", "1-based inclusive end line (capped at 250 lines per call).")
        prop("pattern", "string", "Optional regex pattern to filter matching lines from the spilled output.")
        prop("case_sensitive", "boolean", "Whether regex pattern matching is case-sensitive (default true).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val outputId = args.str("output_id").orEmpty()
        val pattern = args.str("pattern")?.takeIf { it.isNotBlank() }
        return ToolPreview("读取工具输出", if (pattern != null) "$outputId (pattern: $pattern)" else outputId)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val store = ctx.toolOutputSpillStore ?: fallbackStore
            ?: return@withContext ToolResult(false, "Tool output spill store is not available.", "输出存储未初始化")
        val outputId = args.str("output_id")?.trim().orEmpty()
        if (outputId.isEmpty()) return@withContext ToolResult(false, "Missing required argument: output_id", "缺少 output_id")

        val startLine = (args.intVal("start_line") ?: 1).coerceAtLeast(1)
        val endLine = args.intVal("end_line")
        val rawPattern = args.str("pattern")?.takeIf { it.isNotEmpty() }
        val caseSensitive = args.boolVal("case_sensitive") ?: true

        SafeFileIo.safeRunCatching {
            if (rawPattern != null) {
                val regex = SafeFileIo.safeRunCatching {
                    if (caseSensitive) Regex(rawPattern) else Regex(rawPattern, RegexOption.IGNORE_CASE)
                }.getOrElse { return@safeRunCatching ToolResult(false, "Invalid regex '$rawPattern': ${it.message}", "无效正则") }

                val res = store.searchPattern(ctx.conversationId, outputId, regex, startLine, endLine, ToolOutputSpillStore.MAX_LINES_PER_READ)
                    .getOrElse { return@safeRunCatching ToolResult(false, it.message ?: "Failed to read output", "读取输出失败") }
                if (res.entries.isEmpty()) {
                    return@safeRunCatching ToolResult(
                        true,
                        "Tool output $outputId (${res.totalLines} total lines): no lines matched pattern '$rawPattern'.",
                        "$outputId (0 处命中)",
                    )
                }
                val body = buildString {
                    appendLine("Tool output $outputId (matched ${res.totalMatches} of ${res.totalLines} lines for /$rawPattern/):")
                    res.entries.forEach { appendLine("${it.lineNumber}: ${it.content}") }
                    if (res.truncated) {
                        val nextStart = (res.entries.lastOrNull()?.lineNumber ?: startLine) + 1
                        append("... (showing ${res.entries.size} of ${res.totalMatches} matches; pass start_line=$nextStart or narrow pattern to continue)")
                    }
                }.trimEnd()
                return@safeRunCatching ToolResult(true, body, "$outputId (${res.entries.size}/${res.totalMatches} 处命中)")
            }

            val res = store.readRange(ctx.conversationId, outputId, startLine, endLine, ToolOutputSpillStore.MAX_LINES_PER_READ)
                .getOrElse { return@safeRunCatching ToolResult(false, it.message ?: "Failed to read output", "读取输出失败") }
            if (res.totalLines == 0) return@safeRunCatching ToolResult(true, "Tool output $outputId is empty (0 lines).", "$outputId (空)")
            if (res.entries.isEmpty()) {
                return@safeRunCatching ToolResult(
                    false,
                    "Requested start_line=$startLine is past the end of tool output $outputId (total ${res.totalLines} lines).",
                    "行号超出范围",
                )
            }
            val body = buildString {
                appendLine("Tool output $outputId (lines ${res.startLine}-${res.endLine} of ${res.totalLines}):")
                res.entries.forEach { appendLine("${it.lineNumber}: ${it.content}") }
                when {
                    res.byteTruncated -> append("... (truncated at 32KB; pass start_line=${res.endLine + 1} to continue)")
                    res.endLine < res.totalLines -> append("... (${res.totalLines - res.endLine} more lines; pass start_line=${res.endLine + 1} to continue)")
                }
            }.trimEnd()
            ToolResult(true, body, "$outputId (L${res.startLine}-L${res.endLine}/${res.totalLines})")
        }.getOrElse { ToolResult(false, "Failed to read tool output '$outputId': ${it.message}", "读取输出失败") }
    }

    companion object {
        const val NAME = "read_tool_output"
    }
}
