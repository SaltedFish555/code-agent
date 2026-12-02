package com.fish.codeagent.subagent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/**
 * Delegates a self-contained sub-task to an isolated subagent (`explore`, `reviewer`, `coder`,
 * or a custom `.md` agent). Classified as [ToolRisk.READ_ONLY] at registry level so Plan mode
 * exposes read-only delegation while `AgentToolExecutor` and [SubagentRunner] gate mutating agents.
 */
class SpawnSubagentTool(
    private val subagentStore: SubagentStore,
    private val subagentRunner: SubagentRunner,
) : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Spawn an isolated subagent to handle a focused sub-task and return a concise structured report. Built-ins: 'explore' (read-only codebase/docs research), 'reviewer' (read-only P0-P3 code/diff audit), 'coder' (workspace-write scoped implementation), plus any custom markdown agents.",
        required = listOf("agent_type", "description", "prompt"),
    ) {
        prop("agent_type", "string", "Subagent role name: 'explore', 'reviewer', 'coder', or a custom agent slug.")
        prop("description", "string", "Short 3-8 word label describing the delegated task (shown in live UI).")
        prop("prompt", "string", "Detailed, self-contained instructions for the subagent (it has no access to prior chat history).")
        prop("max_steps", "integer", "Optional maximum tool-calling steps for the subagent (default 8, max 15).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val agentType = args.str("agent_type")?.trim().orEmpty().ifBlank { "explore" }
        val description = args.str("description")?.trim().orEmpty().ifBlank { "执行子任务" }
        val prompt = args.str("prompt")?.trim().orEmpty()
        val profile = withContext(Dispatchers.IO) { subagentStore.resolveAgent(agentType, ctx.workspaceHostDir) }
        val requestedSteps = args.intVal("max_steps")?.coerceIn(1, SubagentProfile.MAX_STEPS_CAP)
            ?: profile?.maxSteps ?: SubagentProfile.DEFAULT_MAX_STEPS
        val modeLabel = when {
            profile == null -> "未知角色"
            profile.readOnly -> "只读"
            else -> "工作区可写"
        }
        val detail = buildString {
            appendLine("角色：$agentType ($modeLabel，最多 $requestedSteps 步)")
            appendLine("任务：$description")
            if (prompt.isNotBlank()) appendLine("提示摘要：${prompt.take(240)}${if (prompt.length > 240) "…" else ""}")
        }.trimEnd()
        return ToolPreview("委派子代理：$agentType（$modeLabel）· ${description.take(40)}", detail)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val agentType = args.str("agent_type")?.trim().orEmpty()
        if (agentType.isEmpty()) return ToolResult(false, "Missing required argument: agent_type", "缺少 agent_type")
        val description = args.str("description")?.trim().orEmpty().ifBlank { agentType }
        val prompt = args.str("prompt")?.trim().orEmpty()
        if (prompt.isEmpty()) return ToolResult(false, "Missing required argument: prompt", "缺少 prompt")
        val llmConfig = ctx.llmConfig ?: return ToolResult(false, "Subagent execution requires active LLM configuration.", "缺少模型配置")

        val profile = withContext(Dispatchers.IO) { subagentStore.resolveAgent(agentType, ctx.workspaceHostDir) } ?: run {
            val available = withContext(Dispatchers.IO) {
                subagentStore.discoverAgents(ctx.workspaceHostDir).joinToString(", ") { it.name }
            }
            return ToolResult(false, "Unknown agent_type '$agentType'. Available agents: $available", "未知子代理：$agentType")
        }
        if (!profile.readOnly && ctx.sandboxMode == SandboxMode.READ_ONLY) {
            return ToolResult(
                false,
                "Plan/read-only sandbox mode blocks mutating subagent '${profile.name}'. Use 'explore' or 'reviewer' instead.",
                "只读模式禁止可写子代理",
            )
        }
        val maxSteps = (args.intVal("max_steps") ?: profile.maxSteps).coerceIn(1, SubagentProfile.MAX_STEPS_CAP)
        val execResult = subagentRunner.run(SubagentRequest(profile.name, description, prompt, maxSteps, ctx, llmConfig))
        return ToolResult(execResult.success, formatReport(execResult), "${execResult.agentName}: ${execResult.summary}", execResult.diff)
    }

    private fun formatReport(result: SubagentExecutionResult): String = buildString {
        val modeLabel = if (result.readOnly) "read-only" else "workspace-write"
        val statusLabel = if (result.success) "completed" else "failed"
        appendLine("[Subagent `${result.agentName}` | $modeLabel | $statusLabel | ${result.stepsTaken} step(s)]")
        appendLine("Task: ${result.description}")
        if (result.toolsUsed.isNotEmpty()) appendLine("Tools used: ${result.toolsUsed.joinToString(", ")}")
        if (result.modifiedFiles.isNotEmpty()) appendLine("Modified files: ${result.modifiedFiles.joinToString(", ")}")
        appendLine("---")
        val body = result.output.trim()
        if (body.length <= MAX_REPORT_BODY_CHARS) append(body)
        else append("${body.take(MAX_REPORT_BODY_CHARS)}\n... [subagent report truncated to $MAX_REPORT_BODY_CHARS chars]")
    }.trimEnd()

    companion object {
        const val NAME = "spawn_subagent"
        private const val MAX_REPORT_BODY_CHARS = 6_000
    }
}
