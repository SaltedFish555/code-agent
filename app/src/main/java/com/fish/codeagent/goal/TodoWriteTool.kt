package com.fish.codeagent.goal

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.enumProp
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Structured task checklist tool aligned with Claude Code `TodoWrite` and OpenCode `todowrite`.
 * Marked [ToolRisk.READ_ONLY] because it only updates conversation task state (never modifies workspace source files).
 */
class TodoWriteTool(
    private val todoStore: TodoStore,
) : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY
    private val parserJson = Json { ignoreUnknownKeys = true }

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Create or replace the structured task checklist for the current conversation. " +
            "Use this to break multi-step coding tasks and /goal runs into clear verifiable items " +
            "and keep progress synced as you work. Always send the full updated list (including " +
            "completed items). Best practice: keep at most ONE item in_progress at a time, and " +
            "only mark an item completed after its implementation and verification succeed.",
        required = listOf("todos"),
    ) {
        put("todos", buildJsonObject {
            put("type", "array")
            put("description", "The full updated task checklist for this conversation.")
            put("items", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    prop("id", "string", "Stable unique identifier for this task (e.g. 't1', 'tests'). Auto-assigned if omitted.")
                    prop("content", "string", "Concise, actionable description of the task step.")
                    enumProp("status", listOf("pending", "in_progress", "completed", "cancelled"), "Current status of the task.")
                    enumProp("priority", listOf("high", "medium", "low"), "Task priority (default: medium).")
                })
                put("required", buildJsonArray {
                    add(JsonPrimitive("content"))
                    add(JsonPrimitive("status"))
                })
            })
        })
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val count = resolveTodosArray(args["todos"]).getOrNull()?.size
        return ToolPreview("更新任务清单", if (count != null) "共 $count 项待办任务" else "更新任务进度清单")
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val rawTodos = args["todos"] ?: return ToolResult(
            false,
            "Missing required argument: todos (must be a JSON array of todo items).",
            "缺少 todos 参数",
        )
        val array = resolveTodosArray(rawTodos).getOrElse { err ->
            return ToolResult(
                false,
                "Invalid 'todos' argument: ${err.message}. Expected a JSON array of objects with {id, content, status, priority}.",
                "todos 参数格式错误",
            )
        }
        val parsed = parseTodoItems(array).getOrElse { err ->
            return ToolResult(false, "Failed to parse todos: ${err.message}", "任务项解析失败")
        }

        todoStore.updateTodos(ctx.conversationId, parsed)
        val stats = parsed.progressSummary()
        val conciseSummary = if (parsed.isEmpty()) {
            "已清空任务清单"
        } else {
            "已完成 ${stats.completed}/${stats.activeTotal}" + if (stats.inProgress > 0) " · 进行中 ${stats.inProgress}" else ""
        }
        return ToolResult(true, formatChecklistOutput(parsed, stats), conciseSummary)
    }

    private fun resolveTodosArray(element: JsonElement?): Result<JsonArray> = SafeFileIo.safeRunCatching {
        when (element) {
            is JsonArray -> element
            is JsonPrimitive -> {
                if (!element.isString) error("expected JSON array, got primitive")
                parserJson.parseToJsonElement(element.content.trim()) as? JsonArray
                    ?: error("stringified 'todos' did not parse to a JSON array")
            }
            else -> error("expected JSON array, got ${element?.javaClass?.simpleName ?: "null"}")
        }
    }

    private fun parseTodoItems(array: JsonArray): Result<List<TodoItem>> = SafeFileIo.safeRunCatching {
        val usedIds = HashSet<String>()
        array.mapIndexed { index, element ->
            val obj = element as? JsonObject ?: error("item at index $index must be a JSON object")
            val content = obj.str("content")?.trim()?.takeIf { it.isNotEmpty() }
                ?: error("item at index $index is missing non-empty 'content'")
            val rawStatus = obj.str("status") ?: error("item at index $index ('$content') is missing 'status'")
            val status = TodoStatus.fromWire(rawStatus) ?: error(
                "item at index $index ('$content') has invalid status '$rawStatus' (expected one of: pending, in_progress, completed, cancelled)",
            )
            var candidateId = obj.str("id")?.trim().orEmpty().ifBlank { "todo_${index + 1}" }
            if (!usedIds.add(candidateId)) {
                var suffix = 2
                while (!usedIds.add("${candidateId}_$suffix")) suffix++
                candidateId = "${candidateId}_$suffix"
            }
            TodoItem(candidateId, content, status, TodoPriority.fromWire(obj.str("priority")))
        }
    }

    private fun formatChecklistOutput(items: List<TodoItem>, stats: TodoProgressSummary): String = buildString {
        if (items.isEmpty()) return "Checklist cleared (0 items)."
        val cancelledPart = if (stats.cancelled > 0) ", ${stats.cancelled} cancelled" else ""
        appendLine("Checklist updated (${stats.completed}/${stats.activeTotal} completed, ${stats.inProgress} in_progress, ${stats.pending} pending$cancelledPart):")
        for (item in items) {
            val mark = when (item.status) {
                TodoStatus.COMPLETED -> "x"
                TodoStatus.IN_PROGRESS -> "~"
                TodoStatus.PENDING -> " "
                TodoStatus.CANCELLED -> "-"
            }
            appendLine("- [$mark] (${item.priority.wireName}) [${item.id}] ${item.content}")
        }
        if (stats.inProgress > 1) {
            appendLine()
            append(
                "Best-practice hint: ${stats.inProgress} items are currently marked in_progress. " +
                    "Keep only ONE item in_progress at a time so focus and progress stay clear.",
            )
        }
    }.trimEnd()

    companion object {
        const val NAME = "todo_write"
    }
}
