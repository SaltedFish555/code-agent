package com.fish.codeagent.agent.tools

import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Interactive clarification tool aligned with Claude Code `AskUserQuestion` and OpenCode `question`.
 * Marked READ_ONLY so the agent can clarify ambiguous requirements in both Plan Mode and Execute Mode.
 */
class AskUserTool : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Ask the user a focused clarifying question with 2-5 concise options when requirements, design trade-offs, or scope are genuinely ambiguous. Suspends until the user selects an option or submits a custom reply.",
        required = listOf("question", "options"),
    ) {
        prop("question", "string", "Clear, concise question for the user.")
        put("options", buildJsonObject {
            put("type", "array")
            put("minItems", MIN_OPTIONS)
            put("maxItems", MAX_OPTIONS)
            put("items", buildJsonObject { put("type", "string") })
            put("description", "2 to 5 concise, distinct choices (place recommended option first if applicable).")
        })
        prop("allow_custom", "boolean", "Whether the user may also enter a custom free-text reply (default true).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("向用户提问", args.str("question")?.trim().orEmpty().ifBlank { "等待用户确认" })

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val question = args.str("question")?.trim().orEmpty()
        if (question.isEmpty()) return ToolResult(false, "Missing required argument: question", "缺少问题内容")

        val rawOptions = (args["options"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()
        if (rawOptions.size < MIN_OPTIONS) {
            return ToolResult(
                false,
                "Invalid argument 'options': provide between $MIN_OPTIONS and $MAX_OPTIONS concise non-empty choices.",
                "选项不足（需 $MIN_OPTIONS-$MAX_OPTIONS 项）",
            )
        }
        val handler = ctx.onAskUser ?: return ToolResult(
            false,
            "Interactive ask_user prompt is unavailable in this execution context.",
            "当前上下文不支持交互提问",
        )
        val answer = handler(question, rawOptions.take(MAX_OPTIONS), args.boolVal("allow_custom") ?: true).trim()
        if (answer.isEmpty()) return ToolResult(false, "User did not provide an answer.", "未收到用户回答")
        return ToolResult(true, "Question: $question\nUser answer: $answer", "用户回复：${answer.take(48)}")
    }

    companion object {
        const val NAME = "ask_user"
        const val MIN_OPTIONS = 2
        const val MAX_OPTIONS = 5
    }
}
