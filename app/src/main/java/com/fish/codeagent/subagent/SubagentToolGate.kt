package com.fish.codeagent.subagent

import com.fish.codeagent.agent.ToolOutputAndHookHelper
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ApplyPatchParser
import com.fish.codeagent.agent.tools.ApplyPatchTool
import com.fish.codeagent.agent.tools.EditToolMode
import com.fish.codeagent.agent.tools.PatchOperation
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolExposurePolicy
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.boolVal
import com.fish.codeagent.agent.tools.parseArgumentsObject
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.sandbox.SandboxCommandClassifier
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.tasks.TaskManageTool
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal data class SubagentToolOutcome(
    val result: ToolResult,
    val executed: Boolean,
    val modifiedPaths: List<String> = emptyList(),
)

/**
 * Enforces subagent tool selection, recursion/interactive bans, fail-closed [PermissionRuleEngine]
 * evaluation (`DENY` and `ASK` both rejected), [HookEngine] lifecycle hooks, sandbox restrictions,
 * and system prompt construction for [SubagentRunner].
 */
internal class SubagentToolGate(
    private val json: Json,
    private val isLinuxReady: () -> Boolean,
    private val permissionRuleEngine: PermissionRuleEngine?,
    private val hookEngine: HookEngine?,
) {
    fun resolveAllowedTools(
        allTools: Map<String, AgentTool>,
        profile: SubagentProfile,
        modelName: String,
    ): Map<String, AgentTool> {
        val allowedNames = profile.effectiveAllowedTools()
        val linuxReadyNow = isLinuxReady()
        val hasApplyPatch = ApplyPatchTool.NAME in allTools && ApplyPatchTool.NAME in allowedNames
        val hasEditOrWrite = ("edit_file" in allTools && "edit_file" in allowedNames) ||
            ("write_file" in allTools && "write_file" in allowedNames)
        val mutuallyExclusiveEdit = !profile.readOnly && hasApplyPatch && hasEditOrWrite
        val useApplyPatch = ToolExposurePolicy.resolveUseApplyPatch(modelName, EditToolMode.AUTO)

        val allowedTools = linkedMapOf<String, AgentTool>()
        for ((toolName, tool) in allTools) {
            val normalizedName = toolName.lowercase()
            if (normalizedName in SubagentProfile.FORBIDDEN_TOOLS || normalizedName !in allowedNames) continue
            if (normalizedName == "run_command" && !linuxReadyNow) continue
            if (profile.readOnly && tool.risk != ToolRisk.READ_ONLY && normalizedName != "run_command") continue
            if (mutuallyExclusiveEdit) {
                if (normalizedName == ApplyPatchTool.NAME && !useApplyPatch) continue
                if ((normalizedName == "edit_file" || normalizedName == "write_file") && useApplyPatch) continue
            }
            allowedTools[toolName] = tool
        }
        return allowedTools
    }

    suspend fun executeToolCall(
        toolName: String,
        rawArguments: String,
        profile: SubagentProfile,
        allowedTools: Map<String, AgentTool>,
        parentCtx: ToolContext,
        childSandboxMode: SandboxMode,
        childPathGuard: WorkspacePathGuard,
    ): SubagentToolOutcome {
        val normalizedName = toolName.lowercase()
        if (normalizedName in SubagentProfile.FORBIDDEN_TOOLS) {
            return rejected(
                "Tool '$toolName' is strictly forbidden inside subagents (recursion and interactive prompts are disabled).",
                "禁止递归/交互工具",
            )
        }

        val tool = allowedTools[toolName]
            ?: allowedTools.entries.firstOrNull { it.key.equals(toolName, ignoreCase = true) }?.value
            ?: return rejected(
                "Tool '$toolName' is not permitted for subagent '${profile.name}' (readOnly=${profile.readOnly}).",
                "工具未授权",
            )

        if (profile.readOnly && tool.risk != ToolRisk.READ_ONLY && normalizedName != "run_command") {
            return rejected("Read-only subagent '${profile.name}' cannot invoke mutating tool '$toolName'.", "只读子代理禁止写操作")
        }

        val parsedArgs = parseArgumentsObject(json, rawArguments).getOrElse { err ->
            return rejected("Invalid JSON arguments for $toolName: ${err.message}", "参数 JSON 无效")
        }

        if (normalizedName == "run_command") {
            if (parsedArgs.boolVal("sandbox_escalation") == true) {
                return rejected("sandbox_escalation is strictly disabled inside subagents.", "禁止沙箱提权")
            }
            if (parsedArgs.boolVal("background") == true) {
                return rejected(
                    "Background tasks (background=true) are disabled inside subagents so detached processes cannot outlive subagent execution. Return control to the parent agent.",
                    "子代理禁止启动后台进程",
                )
            }
            val assessment = SandboxCommandClassifier.assess(parsedArgs.str("command").orEmpty())
            if (assessment.isHighRisk) {
                return rejected(
                    "High-risk command rejected inside subagent (${assessment.reason ?: "unsafe command"}). Return control to the parent agent for explicit user approval.",
                    "拒绝高危命令",
                )
            }
        }

        val action = parsedArgs.str("action")?.trim()?.lowercase()
        val isMutatingTaskManage = normalizedName == TaskManageTool.NAME && TaskManageTool.isMutatingAction(action)
        if (isMutatingTaskManage && profile.readOnly) {
            return rejected("Read-only subagent '${profile.name}' cannot invoke mutating task_manage action '${action.orEmpty()}'.", "只读子代理禁止写操作")
        }
        val isMutatingMemory = normalizedName == MemoryTool.NAME && MemoryTool.isMutatingAction(action)
        if (isMutatingMemory && profile.readOnly) {
            return rejected("Read-only subagent '${profile.name}' can only use memory(action='search'); '${action.orEmpty()}' is disabled.", "只读子代理禁止修改记忆")
        }

        val isMutating = tool.risk != ToolRisk.READ_ONLY || isMutatingTaskManage || isMutatingMemory
        val permEval = permissionRuleEngine?.let { engine ->
            withContext(Dispatchers.IO) {
                engine.evaluate(
                    toolName = tool.name,
                    args = parsedArgs,
                    workspaceHostDir = parentCtx.workspaceHostDir,
                    pathGuard = childPathGuard,
                    sandboxMode = childSandboxMode,
                    wantsEscalation = false,
                    isMutatingTool = isMutating,
                )
            }
        }
        if (permEval?.effect == PermissionEffect.DENY) return rejected(permEval.reason, "权限规则拦截")
        if (permEval?.effect == PermissionEffect.ASK) {
            return rejected(
                "${permEval.reason} Subagents cannot prompt interactively; return control to the parent agent for user confirmation.",
                "需父代理人工确认",
            )
        }

        val childSandboxConfig = parentCtx.sandboxConfig.copy(mode = childSandboxMode)
        val preHookResult = ToolOutputAndHookHelper.evaluatePreToolHook(
            hookEngine = hookEngine,
            conversationId = parentCtx.conversationId,
            workspaceId = parentCtx.workspaceId,
            hostDir = parentCtx.workspaceHostDir,
            guestPath = parentCtx.workspaceGuestPath,
            toolName = tool.name,
            toolArgsJson = rawArguments,
            parsedArgs = parsedArgs,
            effectiveSandboxMode = childSandboxMode,
            sandboxConfig = childSandboxConfig,
        )
        if (preHookResult != null && preHookResult.isBlocked) {
            return rejected(ToolOutputAndHookHelper.formatBlockedMessage(preHookResult), "Hook 拦截")
        }

        // Reuse parent's turnId & checkpointManager so parent rollback reverts subagent edits too.
        val childCtx = ToolContext(
            conversationId = parentCtx.conversationId,
            turnId = parentCtx.turnId,
            workspaceId = parentCtx.workspaceId,
            workspaceHostDir = parentCtx.workspaceHostDir,
            workspaceGuestPath = parentCtx.workspaceGuestPath,
            pathGuard = childPathGuard,
            checkpointManager = parentCtx.checkpointManager,
            sandboxMode = childSandboxMode,
            sandboxConfig = childSandboxConfig,
            escalationApproved = false,
            onStreamOutput = {},
            onAskUser = null,
            toolOutputSpillStore = parentCtx.toolOutputSpillStore,
            llmConfig = null,
        )

        val rawResult = SafeFileIo.safeRunCatching { tool.execute(parsedArgs, childCtx) }.getOrElse { e ->
            ToolResult(false, "Tool error (${e.javaClass.simpleName}): ${e.message}", "执行失败")
        }

        val postHookResult = ToolOutputAndHookHelper.evaluatePostToolHook(
            hookEngine = hookEngine,
            conversationId = parentCtx.conversationId,
            workspaceId = parentCtx.workspaceId,
            hostDir = parentCtx.workspaceHostDir,
            guestPath = parentCtx.workspaceGuestPath,
            toolName = tool.name,
            toolArgsJson = rawArguments,
            parsedArgs = parsedArgs,
            toolOutput = rawResult.output,
            toolSuccess = rawResult.success,
            effectiveSandboxMode = childSandboxMode,
            sandboxConfig = childSandboxConfig,
        )
        val hookFeedback = ToolOutputAndHookHelper.formatHookFeedback(preHookResult, postHookResult)
        val finalResult = if (hookFeedback.isNotEmpty()) {
            rawResult.copy(output = if (rawResult.output.isBlank()) hookFeedback else "${rawResult.output}\n\n$hookFeedback")
        } else {
            rawResult
        }

        val modifiedPaths = if (rawResult.success && tool.risk == ToolRisk.FILE_WRITE) {
            extractModifiedPaths(tool.name, parsedArgs)
        } else {
            emptyList()
        }
        return SubagentToolOutcome(finalResult, executed = true, modifiedPaths = modifiedPaths)
    }

    fun buildSystemPrompt(
        profile: SubagentProfile,
        parentCtx: ToolContext,
        childSandboxMode: SandboxMode,
        allowedToolNames: List<String>,
    ): String = buildString {
        appendLine(profile.systemPrompt.trim())
        appendLine()
        appendLine("## Subagent Execution Environment")
        appendLine("- Role: `${profile.name}` (${if (profile.readOnly) "STRICTLY READ-ONLY" else "WORKSPACE-WRITE"})")
        appendLine("- Active workspace: `${parentCtx.workspaceId}` (Linux path: `${parentCtx.workspaceGuestPath}`)")
        appendLine("- Sandbox mode: `${childSandboxMode.id}`")
        appendLine(
            if (isLinuxReady()) "- Embedded Debian Linux runtime is available."
            else "- Embedded Debian Linux runtime is NOT installed (`run_command` unavailable).",
        )
        appendLine("- Permitted tools: ${allowedToolNames.joinToString(", ").ifBlank { "(none)" }}")
        appendLine("- You are running as an isolated subagent: you CANNOT spawn further subagents (`spawn_subagent`), CANNOT ask the user questions (`ask_user`), CANNOT launch background processes (`background=true`), and CANNOT request `sandbox_escalation`.")
        appendLine("- Keep your final response concise, factual, and directly actionable for the parent agent.")
    }.trimEnd()

    private fun extractModifiedPaths(toolName: String, args: JsonObject): List<String> = when (toolName.lowercase()) {
        ApplyPatchTool.NAME -> {
            val rawPatch = args.str("patch") ?: args.str("input") ?: return emptyList()
            SafeFileIo.safeRunCatching {
                ApplyPatchParser.parse(rawPatch).flatMap { op ->
                    when (op) {
                        is PatchOperation.AddFile -> listOf(op.path)
                        is PatchOperation.DeleteFile -> listOf(op.path)
                        is PatchOperation.UpdateFile -> listOfNotNull(op.path, op.moveTo)
                    }
                }.distinct()
            }.getOrDefault(emptyList())
        }
        else -> listOfNotNull(args.str("path")?.trim()?.ifEmpty { null })
    }

    private fun rejected(output: String, summary: String): SubagentToolOutcome =
        SubagentToolOutcome(ToolResult(false, output, summary), executed = false)
}
