package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.boolVal
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionEvaluation
import com.fish.codeagent.permissions.PermissionRule
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.permissions.PermissionScope
import com.fish.codeagent.sandbox.CommandRiskAssessment
import com.fish.codeagent.sandbox.SandboxCommandClassifier
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SpawnSubagentTool
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.TaskManageTool
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.serialization.json.JsonObject
import java.io.File

internal data class ToolPolicyAssessment(
    val effectiveToolRisk: ToolRisk,
    val wantsEscalation: Boolean,
    val justification: String,
    val cmdRisk: CommandRiskAssessment,
    val permissionEval: PermissionEvaluation?,
    val readOnlyRejection: String?,
) {
    val permissionAskRule: PermissionRule?
        get() = permissionEval?.takeIf { it.effect == PermissionEffect.ASK }?.matchedRule

    val isDeniedByRule: Boolean
        get() = permissionEval?.effect == PermissionEffect.DENY

    fun needsApproval(
        toolName: String,
        conversationId: Long,
        approvalPolicy: ApprovalPolicy,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        sessionAutoApproved: Set<Long>,
    ): Boolean {
        val permissionAllowed = permissionEval?.effect == PermissionEffect.ALLOW
        return when {
            wantsEscalation || permissionAskRule != null -> true
            permissionAllowed -> false
            cmdRisk.isHighRisk -> approvalPolicy != ApprovalPolicy.AUTO_ALL
            effectiveSandboxMode == SandboxMode.READ_ONLY && toolName == "run_command" -> false
            approvalPolicy == ApprovalPolicy.AUTO_REVIEW ->
                effectiveToolRisk != ToolRisk.READ_ONLY && !sessionAutoApproved.contains(conversationId)
            effectiveSandboxMode == SandboxMode.WORKSPACE_WRITE && sandboxConfig.autoApproveInSandbox ->
                toolName.startsWith("mcp__") && effectiveToolRisk != ToolRisk.READ_ONLY &&
                    approvalPolicy == ApprovalPolicy.TIERED && !sessionAutoApproved.contains(conversationId)
            else -> approvalPolicy == ApprovalPolicy.TIERED &&
                effectiveToolRisk != ToolRisk.READ_ONLY && !sessionAutoApproved.contains(conversationId)
        }
    }

    fun suggestAllowRule(
        permissionRuleEngine: PermissionRuleEngine?,
        toolName: String,
        parsedArgs: JsonObject,
        pathGuard: WorkspacePathGuard,
    ): PermissionRule? =
        if (permissionRuleEngine == null || permissionAskRule != null || wantsEscalation || cmdRisk.isHighRisk) null
        else PermissionRuleEngine.suggestAllowRule(toolName, parsedArgs, PermissionScope.PROJECT, false, pathGuard)
}

/**
 * Evaluates tool risk, read-only/Plan restrictions, command hazard classification, and declarative
 * [PermissionRuleEngine] policies for [AgentToolExecutor].
 */
internal object ToolPolicyGate {
    fun assess(
        toolName: String,
        tool: AgentTool,
        parsedArgs: JsonObject,
        hostDir: File,
        pathGuard: WorkspacePathGuard,
        effectiveSandboxMode: SandboxMode,
        subagentStore: SubagentStore?,
        permissionRuleEngine: PermissionRuleEngine?,
    ): ToolPolicyAssessment {
        val escalationFlag = parsedArgs.boolVal("sandbox_escalation") == true
        val backgroundFlag = parsedArgs.boolVal("background") == true
        val justification = parsedArgs.str("justification")?.trim().orEmpty()
        val action = parsedArgs.str("action")?.trim()?.lowercase()
        val isMutatingTaskManage = toolName == TaskManageTool.NAME && TaskManageTool.isMutatingAction(action)
        val isMutatingMemory = toolName == MemoryTool.NAME && MemoryTool.isMutatingAction(action)
        val requestedSubagentType = if (toolName == SpawnSubagentTool.NAME) parsedArgs.str("agent_type")?.trim().orEmpty() else ""
        val isMutatingSubagent = toolName == SpawnSubagentTool.NAME && isMutatingSubagentType(requestedSubagentType, hostDir, subagentStore)
        val effectiveToolRisk = when {
            isMutatingTaskManage -> ToolRisk.SHELL_EXEC
            isMutatingMemory || isMutatingSubagent -> ToolRisk.FILE_WRITE
            else -> tool.risk
        }

        val readOnlyRejection = if (effectiveSandboxMode == SandboxMode.READ_ONLY) {
            when {
                toolName == "run_command" && escalationFlag ->
                    "Sandbox is strictly read-only; sandbox_escalation is disabled until switching out of read-only/Plan mode."
                toolName == "run_command" && backgroundFlag ->
                    "Sandbox is strictly read-only; background tasks are disabled until switching out of read-only/Plan mode."
                isMutatingTaskManage ->
                    "Plan/read-only sandbox mode is strictly read-only; task_manage action '$action' is disabled until switching out of read-only/Plan mode."
                isMutatingMemory ->
                    "Plan/read-only sandbox mode is strictly read-only; memory action '$action' is disabled until switching out of read-only/Plan mode."
                isMutatingSubagent ->
                    "Plan/read-only sandbox mode blocks mutating subagent '$requestedSubagentType'. Use a read-only subagent ('explore' or 'reviewer') or exit read-only/Plan mode."
                effectiveToolRisk != ToolRisk.READ_ONLY && toolName != "run_command" ->
                    "Plan/read-only sandbox mode is strictly read-only; tool '$toolName' is disabled until the user approves the plan or switches sandbox mode."
                else -> null
            }
        } else {
            null
        }

        val wantsEscalation = toolName == "run_command" && escalationFlag && effectiveSandboxMode == SandboxMode.WORKSPACE_WRITE
        val cmdRisk = if (toolName == "run_command") {
            SandboxCommandClassifier.assess(parsedArgs.str("command").orEmpty())
        } else {
            CommandRiskAssessment(false)
        }
        val permissionEval = if (readOnlyRejection == null) {
            permissionRuleEngine?.evaluate(
                toolName = toolName,
                args = parsedArgs,
                workspaceHostDir = hostDir,
                pathGuard = pathGuard,
                sandboxMode = effectiveSandboxMode,
                wantsEscalation = wantsEscalation,
                isMutatingTool = effectiveToolRisk != ToolRisk.READ_ONLY,
            )
        } else {
            null
        }
        return ToolPolicyAssessment(effectiveToolRisk, wantsEscalation, justification, cmdRisk, permissionEval, readOnlyRejection)
    }

    private fun isMutatingSubagentType(agentType: String, hostDir: File, subagentStore: SubagentStore?): Boolean {
        if (agentType.isBlank()) return false
        val store = subagentStore ?: return agentType.equals("coder", ignoreCase = true)
        return store.resolveAgent(agentType, hostDir)?.let { !it.readOnly } ?: false
    }
}
