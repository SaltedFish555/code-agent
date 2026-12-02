package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.sandbox.SandboxCommandClassifier
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.tasks.BackgroundTaskStatus
import com.fish.codeagent.tasks.StartTaskRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds

class RunCommandTool(
    private val runtime: LinuxRuntime,
    private val backgroundTaskManager: BackgroundTaskManager? = null,
) : AgentTool {
    override val name = "run_command"
    override val risk = ToolRisk.SHELL_EXEC

    override fun definition() = toolDef(
        name = name,
        description = "Execute a shell command inside the built-in Debian Linux environment (PRoot) within the active workspace. Supports detached background execution via background=true.",
        required = listOf("command"),
    ) {
        prop("command", "string", "Bash command to run, e.g. 'python3 main.py' or 'pytest'.")
        prop("cwd", "string", "Optional workspace-relative working directory (default workspace root).")
        prop("timeout_seconds", "integer", "Command timeout in seconds for foreground execution (default 60, max 300).")
        prop(
            "background",
            "boolean",
            "Run detached in the background (for dev servers, watchers, or long-running tasks). Returns task_id and warm-up output immediately, unlocking task_manage to read logs, send stdin, or stop it. Forbidden in read-only/Plan mode.",
        )
        prop(
            "sandbox_escalation",
            "boolean",
            "Request one-time full-access execution outside the sandbox (e.g., for apt-get install or reaching a blocked external host). Always prompts user confirmation; never allowed in read-only/Plan mode.",
        )
        prop("justification", "string", "Short explanation shown to the user when sandbox_escalation is true.")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val cmd = args.str("command").orEmpty().trim()
        val isBackground = args.boolVal("background") == true
        val wantsEscalation = args.boolVal("sandbox_escalation") == true
        val justification = args.str("justification")?.trim().orEmpty()
        val riskAssessment = SandboxCommandClassifier.assess(cmd)
        val guestCwd = withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching { ctx.pathGuard.resolveGuestCwd(args.str("cwd")) }.getOrDefault(ctx.workspaceGuestPath)
        }
        val title = when {
            wantsEscalation && isBackground -> "沙箱提权启动后台任务（完全访问）"
            wantsEscalation -> "沙箱提权执行命令（完全访问）"
            riskAssessment.isHighRisk && isBackground -> "高危后台任务确认"
            riskAssessment.isHighRisk -> "高危终端命令确认"
            isBackground -> "启动后台任务（${ctx.sandboxMode.shortLabel}）"
            else -> "执行终端命令（${ctx.sandboxMode.shortLabel}）"
        }
        val detail = buildString {
            if (isBackground) appendLine("模式：后台持续运行（可用 task_manage 查看/停止）")
            if (wantsEscalation && justification.isNotBlank()) appendLine("提权理由：$justification")
            if (riskAssessment.isHighRisk && !riskAssessment.reason.isNullOrBlank()) appendLine("风险提示：${riskAssessment.reason}")
            appendLine("目录：$guestCwd")
            append("$ $cmd")
        }
        return ToolPreview(title, detail)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val command = args.str("command")?.trim().orEmpty()
        if (command.isEmpty()) return ToolResult(false, "Missing required argument: command", "缺少 command")
        if (args.boolVal("background") == true) return executeBackground(command, args.str("cwd"), ctx)

        val (guestCwd, sandboxOpts) = withContext(Dispatchers.IO) {
            if (!runtime.isReady()) return@withContext null to null
            ctx.pathGuard.resolveGuestCwd(args.str("cwd")) to buildSandboxOptions(ctx)
        }
        if (guestCwd == null || sandboxOpts == null) {
            return ToolResult(
                false,
                "Built-in Debian Linux environment is not installed yet. Ask the user to install it from the Terminal or Settings tab.",
                "Debian 环境未安装",
            )
        }

        val timeoutSec = (args.intVal("timeout_seconds") ?: DEFAULT_TIMEOUT_SEC).coerceIn(5, MAX_TIMEOUT_SEC)
        val execRes = runtime.exec(
            command = command,
            cwd = guestCwd,
            timeout = timeoutSec.seconds,
            sandbox = sandboxOpts,
            isDomainAllowed = ctx.sandboxConfig::isDomainAllowed,
            onOutput = ctx.onStreamOutput,
        )
        val combined = buildString {
            if (execRes.stdout.isNotEmpty()) append(execRes.stdout)
            if (execRes.stderr.isNotEmpty()) {
                if (isNotEmpty() && !endsWith("\n")) append('\n')
                append("[stderr]\n").append(execRes.stderr)
            }
            if (execRes.blockedDomains.isNotEmpty()) {
                if (isNotEmpty() && !endsWith("\n")) append('\n')
                append(
                    "[Sandbox Notice] Blocked outbound connections to: ${execRes.blockedDomains.joinToString(", ")}. " +
                        "Ask the user to add these domains to the sandbox allowlist or retry with sandbox_escalation=true and a justification.",
                )
            }
            if (isEmpty()) append("(no output)")
        }

        val spillStore = ctx.toolOutputSpillStore
        val clipped = if (spillStore != null) {
            withContext(Dispatchers.IO) { spillStore.spillIfNeeded(ctx.conversationId, name, combined, MAX_OUTPUT_CHARS).text }
        } else {
            truncateHeadTail(combined, MAX_OUTPUT_CHARS)
        }
        val statusHeader = if (execRes.timedOut) "Command timed out after ${timeoutSec}s." else "Exit code: ${execRes.exitCode}"
        val shortCmd = command.replace('\n', ' ').take(48)
        return ToolResult(execRes.isSuccess, "$statusHeader\n$clipped", "$shortCmd (exit=${execRes.exitCode})")
    }

    private suspend fun executeBackground(command: String, rawCwd: String?, ctx: ToolContext): ToolResult {
        if (ctx.sandboxMode == SandboxMode.READ_ONLY) {
            return ToolResult(
                false,
                "Background tasks are forbidden in read-only/Plan sandbox mode. Switch to workspace-write or full-access mode first.",
                "只读模式禁止后台任务",
            )
        }
        val manager = backgroundTaskManager ?: return ToolResult(false, "Background task manager is not configured.", "后台任务不可用")
        val (guestCwd, sandboxOpts) = withContext(Dispatchers.IO) {
            ctx.pathGuard.resolveGuestCwd(rawCwd) to buildSandboxOptions(ctx)
        }
        val effectiveMode = if (ctx.escalationApproved) SandboxMode.FULL_ACCESS else ctx.sandboxMode
        val startRes = manager.startTask(
            StartTaskRequest(
                conversationId = ctx.conversationId,
                workspaceId = ctx.workspaceId,
                command = command,
                cwd = guestCwd,
                sandbox = sandboxOpts,
                isDomainAllowed = ctx.sandboxConfig::isDomainAllowed,
                sandboxModeLabel = effectiveMode.shortLabel,
            ),
        )
        return startRes.fold(
            onSuccess = { outcome ->
                val snap = outcome.snapshot
                val shortCmd = command.replace('\n', ' ').take(44)
                val warmupText = truncateHeadTail(outcome.warmupOutput.ifBlank { "(no output during warm-up)" }, MAX_OUTPUT_CHARS)
                val output = buildString {
                    appendLine("task_id: ${snap.taskId}")
                    appendLine("status: ${snap.status.name}")
                    snap.exitCode?.let { appendLine("exit_code: $it") }
                    appendLine("sandbox: ${snap.sandboxModeLabel}")
                    appendLine("cwd: ${snap.cwd}")
                    appendLine("log_file: ${snap.logFilePath}")
                    if (snap.blockedDomains.isNotEmpty()) {
                        appendLine("[Sandbox Notice] Blocked outbound connections to: ${snap.blockedDomains.joinToString(", ")}.")
                    }
                    appendLine("--- warm-up output ---")
                    appendLine(warmupText)
                    if (snap.status == BackgroundTaskStatus.RUNNING) {
                        append("Use task_manage(action='output'|'status'|'send_input'|'kill', task_id='${snap.taskId}') to inspect or stop this task.")
                    }
                }.trimEnd()
                val ok = snap.status == BackgroundTaskStatus.RUNNING ||
                    (snap.status == BackgroundTaskStatus.EXITED && snap.exitCode == 0)
                val summary = when (snap.status) {
                    BackgroundTaskStatus.RUNNING -> "后台启动 ${snap.taskId}: $shortCmd"
                    BackgroundTaskStatus.EXITED -> "后台任务已退出 ${snap.taskId} (exit=${snap.exitCode})"
                    else -> "后台任务 ${snap.taskId} (${snap.status.label})"
                }
                ToolResult(ok, output, summary)
            },
            onFailure = { ToolResult(false, "Failed to start background task: ${it.message}", "后台任务启动失败") },
        )
    }

    internal fun buildSandboxOptions(ctx: ToolContext): SandboxExecOptions {
        val effectiveMode = if (ctx.escalationApproved) SandboxMode.FULL_ACCESS else ctx.sandboxMode
        // Plan/READ_ONLY shell diagnostics must run offline so read-only auto-approval cannot exfiltrate code or mutate remotes.
        val effectiveConfig = if (effectiveMode == SandboxMode.READ_ONLY) {
            ctx.sandboxConfig.copy(networkMode = SandboxNetworkMode.OFFLINE)
        } else {
            ctx.sandboxConfig
        }
        return SandboxExecOptions.forWorkspace(effectiveMode, effectiveConfig, ctx.workspaceHostDir, ctx.workspaceGuestPath)
    }

    private fun truncateHeadTail(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val headSize = limit * 2 / 5
        val tailSize = limit - headSize
        val omitted = text.length - headSize - tailSize
        return "${text.substring(0, headSize)}\n\n... ($omitted chars omitted) ...\n\n${text.substring(text.length - tailSize)}"
    }

    companion object {
        private const val DEFAULT_TIMEOUT_SEC = 60
        private const val MAX_TIMEOUT_SEC = 300
        private const val MAX_OUTPUT_CHARS = 16 * 1024
    }
}
