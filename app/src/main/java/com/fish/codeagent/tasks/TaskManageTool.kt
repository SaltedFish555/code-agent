package com.fish.codeagent.tasks

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.boolVal
import com.fish.codeagent.agent.tools.enumProp
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.serialization.json.JsonObject
import java.util.Locale

class TaskManageTool(
    private val taskManager: BackgroundTaskManager,
) : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Inspect, read logs from, send stdin input to, or stop detached background tasks launched via run_command(background=true).",
        required = listOf("action"),
    ) {
        enumProp("action", VALID_ACTIONS.toList(), "Operation to perform: list | status | output | send_input | kill.")
        prop("task_id", "string", "Background task ID (required for status, output, send_input, kill).")
        prop("tail_lines", "integer", "Number of trailing log lines to read for action='output' (default 80, max 500).")
        prop("offset_chars", "integer", "Optional character offset for incremental log reading on action='output'.")
        prop("input", "string", "Text to write to stdin for action='send_input'.")
        prop("append_newline", "boolean", "Whether to append a trailing newline for action='send_input' when missing (default true).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val action = args.str("action")?.trim()?.lowercase().orEmpty()
        val taskId = args.str("task_id")?.trim().orEmpty()
        val snap = taskId.takeIf { it.isNotEmpty() }?.let { taskManager.getTask(it) }?.takeIf { it.conversationId == ctx.conversationId }
        return when (action) {
            "send_input" -> ToolPreview(
                "向后台任务发送输入（$taskId）",
                buildString {
                    if (snap != null) appendLine("命令：$ ${snap.command}")
                    append("stdin: ${args.str("input").orEmpty().replace('\n', ' ').take(120)}")
                },
            )
            "kill" -> ToolPreview(
                "终止后台任务（$taskId）",
                buildString {
                    appendLine("任务 ID：$taskId")
                    if (snap != null) append("命令：$ ${snap.command}")
                },
            )
            else -> ToolPreview(
                "查看后台任务（${action.ifBlank { "list" }}）",
                if (taskId.isNotBlank()) "task_id=$taskId" else "列出当前会话的后台任务",
            )
        }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val action = args.str("action")?.trim()?.lowercase().orEmpty()
        if (action !in VALID_ACTIONS) {
            return ToolResult(false, "Invalid action '$action'. Valid actions: list, status, output, send_input, kill.", "无效操作 $action")
        }
        if (isMutatingAction(action) && ctx.sandboxMode == SandboxMode.READ_ONLY) {
            return ToolResult(false, "Action '$action' on task_manage is disabled in read-only/Plan mode.", "只读模式禁止 $action")
        }
        val taskId = args.str("task_id")?.trim().orEmpty()
        return when (action) {
            "list" -> handleList(ctx.conversationId)
            "status" -> handleStatus(ctx.conversationId, taskId)
            "output" -> handleOutput(
                ctx.conversationId, taskId,
                args.intVal("tail_lines") ?: BackgroundTaskManager.DEFAULT_TAIL_LINES,
                args.intVal("offset_chars")?.takeIf { it >= 0 },
            )
            "send_input" -> handleSendInput(ctx.conversationId, taskId, args.str("input"), args.boolVal("append_newline") ?: true)
            "kill" -> handleKill(ctx.conversationId, taskId)
            else -> ToolResult(false, "Unsupported action: $action", "不支持的操作")
        }
    }

    private fun resolveOwnedTask(conversationId: Long, taskId: String): Pair<BackgroundTaskSnapshot?, ToolResult?> {
        if (taskId.isEmpty()) return null to ToolResult(false, "Missing required argument: task_id", "缺少 task_id")
        val task = taskManager.getTask(taskId)
        if (task == null || task.conversationId != conversationId) {
            return null to ToolResult(false, "Background task not found for this conversation: $taskId", "未找到任务 $taskId")
        }
        return task to null
    }

    private fun handleList(conversationId: Long): ToolResult {
        val tasks = taskManager.listTasks(conversationId)
        if (tasks.isEmpty()) return ToolResult(true, "No background tasks recorded for this conversation.", "无后台任务")
        val now = System.currentTimeMillis()
        val runningCount = tasks.count { it.status == BackgroundTaskStatus.RUNNING }
        val body = buildString {
            appendLine("Background tasks: ${tasks.size} total ($runningCount running)")
            for (task in tasks) {
                val elapsedSec = ((task.endedAt ?: now) - task.startedAt).coerceAtLeast(0L) / 1000L
                val exitPart = task.exitCode?.let { " exit=$it" }.orEmpty()
                appendLine(
                    "- ${task.taskId} [${task.status.name}$exitPart] ${elapsedSec}s ${formatBytes(task.outputBytes)} " +
                        "sandbox=${task.sandboxModeLabel} cwd=${task.cwd} cmd=`${task.command.replace('\n', ' ').take(100)}`",
                )
            }
        }.trimEnd()
        return ToolResult(true, body, "共 ${tasks.size} 个任务（$runningCount 运行中）")
    }

    private fun handleStatus(conversationId: Long, taskId: String): ToolResult {
        val (task, err) = resolveOwnedTask(conversationId, taskId)
        if (err != null) return err
        val snap = task ?: return ToolResult(false, "Background task not found: $taskId", "未找到后台任务")
        val elapsedSec = ((snap.endedAt ?: System.currentTimeMillis()) - snap.startedAt).coerceAtLeast(0L) / 1000L
        val output = buildString {
            appendLine("task_id: ${snap.taskId}")
            appendLine("status: ${snap.status.name}")
            snap.exitCode?.let { appendLine("exit_code: $it") }
            appendLine("elapsed_seconds: $elapsedSec")
            appendLine("sandbox: ${snap.sandboxModeLabel}")
            appendLine("cwd: ${snap.cwd}")
            appendLine("command: ${snap.command}")
            appendLine("output_bytes: ${snap.outputBytes}")
            appendLine("log_file: ${snap.logFilePath}")
            if (snap.blockedDomains.isNotEmpty()) appendLine("blocked_domains: ${snap.blockedDomains.joinToString(", ")}")
            if (snap.tailPreview.isNotBlank()) {
                appendLine("--- tail preview ---")
                append(snap.tailPreview)
            }
        }.trimEnd()
        return ToolResult(true, output, "${snap.taskId}: ${snap.status.label}")
    }

    private suspend fun handleOutput(conversationId: Long, taskId: String, tailLines: Int, offsetChars: Int?): ToolResult {
        resolveOwnedTask(conversationId, taskId).second?.let { return it }
        return taskManager.readOutput(taskId, tailLines, offsetChars).fold(
            onSuccess = { page ->
                val out = buildString {
                    append("task_id=${page.taskId} status=${page.status.name}")
                    page.exitCode?.let { append(" exit_code=$it") }
                    append(" total_bytes=${page.totalBytes} next_offset_chars=${page.nextOffsetChars}")
                    if (page.truncated) append(" truncated=true")
                    appendLine()
                    if (page.blockedDomains.isNotEmpty()) {
                        appendLine("[Sandbox Notice] Blocked outbound connections: ${page.blockedDomains.joinToString(", ")}")
                    }
                    append(page.content.ifEmpty { "(no output)" })
                }
                ToolResult(true, out, "读取 ${page.taskId} 日志（${formatBytes(page.totalBytes)}）")
            },
            onFailure = { ToolResult(false, it.message ?: "Failed to read output for $taskId", "读取日志失败") },
        )
    }

    private suspend fun handleSendInput(conversationId: Long, taskId: String, rawInput: String?, appendNewline: Boolean): ToolResult {
        resolveOwnedTask(conversationId, taskId).second?.let { return it }
        if (rawInput == null) return ToolResult(false, "Missing required argument: input", "缺少 input")
        val payload = if (appendNewline && !rawInput.endsWith("\n")) "$rawInput\n" else rawInput
        return taskManager.sendInput(taskId, payload).fold(
            onSuccess = { ToolResult(true, "Sent ${payload.length} chars to stdin of task $taskId.", "已向 $taskId 发送输入") },
            onFailure = { ToolResult(false, it.message ?: "Failed to send input to $taskId", "发送输入失败") },
        )
    }

    private suspend fun handleKill(conversationId: Long, taskId: String): ToolResult {
        resolveOwnedTask(conversationId, taskId).second?.let { return it }
        return taskManager.stopTask(taskId).fold(
            onSuccess = { snap ->
                val out = buildString {
                    appendLine("Stopped task ${snap.taskId}: status=${snap.status.name}, exit_code=${snap.exitCode ?: "n/a"}")
                    if (snap.tailPreview.isNotBlank()) {
                        appendLine("--- final tail ---")
                        append(snap.tailPreview)
                    }
                }.trimEnd()
                ToolResult(true, out, "已停止 ${snap.taskId}（${snap.status.label}）")
            },
            onFailure = { ToolResult(false, it.message ?: "Failed to stop task $taskId", "停止任务失败") },
        )
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }

    companion object {
        const val NAME = "task_manage"
        private val VALID_ACTIONS = setOf("list", "status", "output", "send_input", "kill")
        private val MUTATING_ACTIONS = setOf("send_input", "kill")

        fun isMutatingAction(action: String?): Boolean = action?.trim()?.lowercase() in MUTATING_ACTIONS
    }
}
