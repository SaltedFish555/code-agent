package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AskUserTool
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.permissions.PermissionRule
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.review.GuardianDecision
import com.fish.codeagent.review.GuardianReviewRequest
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.review.GuardianVerdict
import com.fish.codeagent.review.RiskLevel
import com.fish.codeagent.sandbox.CommandRiskAssessment
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File

internal sealed interface ApprovalGateResult {
    data class Approved(val guardianAuditNote: String? = null) : ApprovalGateResult
    data class Rejected(val content: String, val diff: String) : ApprovalGateResult
}

/**
 * Coordinates Guardian AI auto-review, human tool-approval prompts, and `ask_user` interactive prompts.
 */
internal class ToolApprovalCoordinator(
    private val guardianReviewer: GuardianReviewer,
    private val state: MutableStateFlow<AgentRuntimeState>,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit,
    private val onAgentEvent: (AgentNotificationEvent) -> Unit,
    private val permissionRuleEngine: PermissionRuleEngine? = null,
) {
    suspend fun authorizeToolCall(
        conversationId: Long,
        conversationTitle: String,
        call: ToolCallPayload,
        toolName: String,
        effectiveToolRisk: ToolRisk,
        preview: ToolPreview,
        config: LlmConfig,
        approvalPolicy: ApprovalPolicy,
        effectiveSandboxMode: SandboxMode,
        justification: String,
        recentUserGoal: String,
        cmdRisk: CommandRiskAssessment,
        wantsEscalation: Boolean,
        step: Int,
        maxSteps: Int,
        hostDir: File? = null,
        permissionAskRule: PermissionRule? = null,
        suggestedAllowRule: PermissionRule? = null,
    ): ApprovalGateResult {
        var guardianVerdict: GuardianVerdict? = null
        var guardianAuditNote: String? = null
        var autoApprovedByGuardian = false

        if (approvalPolicy == ApprovalPolicy.AUTO_REVIEW && permissionAskRule == null) {
            state.update {
                it.copy(
                    activeToolName = toolName,
                    activeToolTitle = preview.title,
                    statusBanner = "Guardian 正在自动审核操作风险...",
                )
            }
            onForegroundStatus(conversationId, "第 $step/$maxSteps 步：Guardian 正在审核 $toolName")
            val rawVerdict = try {
                guardianReviewer.review(
                    config = config,
                    request = GuardianReviewRequest(
                        toolName = toolName,
                        actionSummary = preview.title,
                        diffOrCommand = preview.diff.ifBlank { preview.detail }.ifBlank { call.function.arguments },
                        sandboxMode = effectiveSandboxMode,
                        justification = justification,
                        recentUserGoal = recentUserGoal,
                        isHighRiskCommand = cmdRisk.isHighRisk,
                        wantsEscalation = wantsEscalation,
                    ),
                )
            } finally {
                state.update { it.copy(statusBanner = null) }
            }

            // Fail-closed defense: never silently auto-approve destructive commands, sandbox escapes, or read-only writes.
            val verdict = if (rawVerdict.decision == GuardianDecision.APPROVE &&
                (cmdRisk.isHighRisk || wantsEscalation || effectiveSandboxMode == SandboxMode.READ_ONLY)
            ) {
                GuardianVerdict(
                    decision = GuardianDecision.ESCALATE,
                    riskLevel = RiskLevel.HIGH,
                    reason = "检测到高危命令或沙箱提权，已按安全策略强制转交人工确认（原评估：${rawVerdict.reason}）",
                    checkedAction = rawVerdict.checkedAction,
                )
            } else {
                rawVerdict
            }

            when {
                verdict.decision == GuardianDecision.APPROVE && verdict.riskLevel == RiskLevel.LOW -> {
                    guardianAuditNote = "[Guardian 已自动通过: ${verdict.reason}]"
                    autoApprovedByGuardian = true
                }
                verdict.decision == GuardianDecision.DENY -> {
                    state.update { it.copy(activeToolName = null, activeToolTitle = null) }
                    return ApprovalGateResult.Rejected(
                        content = "[Guardian 已拒绝该操作 (${verdict.riskLevel.displayName})] ${verdict.reason}\n请尊重安全审核结论，改用更安全的方案或向用户说明情况。",
                        diff = preview.diff,
                    )
                }
                else -> {
                    guardianVerdict = verdict
                }
            }
        }

        if (!autoApprovedByGuardian) {
            val deferred = CompletableDeferred<ApprovalDecision>()
            val escalationReason = when {
                wantsEscalation -> justification.ifBlank { "申请临时退出沙箱，以完全访问权限执行该命令" }
                cmdRisk.isHighRisk -> cmdRisk.reason
                else -> null
            }
            val isEscalated = wantsEscalation || cmdRisk.isHighRisk || guardianVerdict?.riskLevel == RiskLevel.HIGH
            val safeSuggestedRule = if (isEscalated || permissionAskRule != null) null else suggestedAllowRule
            val pending = PendingApproval(
                conversationId = conversationId,
                toolCallId = call.id,
                toolName = toolName,
                risk = effectiveToolRisk,
                preview = preview,
                rawArguments = call.function.arguments,
                deferred = deferred,
                isEscalation = isEscalated,
                escalationReason = escalationReason,
                guardianVerdict = guardianVerdict,
                permissionRuleSpec = permissionAskRule?.toClaudeSpec(),
                permissionRuleNote = permissionAskRule?.note?.trim()?.ifEmpty { null },
                suggestedAllowRule = safeSuggestedRule,
            )
            state.update {
                it.copy(
                    activeToolName = toolName,
                    activeToolTitle = "等待确认：${preview.title}",
                    pendingApproval = pending,
                )
            }
            onForegroundStatus(conversationId, "第 $step/$maxSteps 步：等待你确认 ${preview.title}")
            onAgentEvent(
                AgentNotificationEvent.ApprovalRequired(
                    conversationId = conversationId,
                    conversationTitle = conversationTitle,
                    actionTitle = preview.title,
                ),
            )

            val decision = try {
                deferred.await()
            } finally {
                state.update { it.copy(pendingApproval = null) }
                onAgentEvent(AgentNotificationEvent.ClearApproval(conversationId))
            }

            if (decision == ApprovalDecision.REJECT) {
                state.update { it.copy(activeToolName = null, activeToolTitle = null) }
                return ApprovalGateResult.Rejected(
                    content = "User rejected this tool call (${preview.title}). Respect this decision and ask or choose another approach.",
                    diff = preview.diff,
                )
            }
            if (decision == ApprovalDecision.APPROVE_ALWAYS_PATTERN &&
                safeSuggestedRule != null &&
                permissionRuleEngine != null
            ) {
                try {
                    withContext(Dispatchers.IO) {
                        permissionRuleEngine.store().saveOrEnableRule(safeSuggestedRule, hostDir)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort rule persistence; current tool call still proceeds as approved.
                }
            }
        }

        return ApprovalGateResult.Approved(guardianAuditNote = guardianAuditNote)
    }

    suspend fun awaitUserQuestion(
        conversationId: Long,
        conversationTitle: String,
        toolCallId: String,
        question: String,
        options: List<String>,
        allowCustom: Boolean,
        step: Int,
        maxSteps: Int,
    ): String {
        val deferred = CompletableDeferred<String>()
        val pending = PendingUserQuestion(
            conversationId = conversationId,
            toolCallId = toolCallId,
            question = question,
            options = options,
            allowCustom = allowCustom,
            deferred = deferred,
        )
        state.update {
            it.copy(
                activeToolName = AskUserTool.NAME,
                activeToolTitle = "等待你的选择",
                pendingQuestion = pending,
            )
        }
        onForegroundStatus(conversationId, "第 $step/$maxSteps 步：Agent 等待你回答问题")
        onAgentEvent(
            AgentNotificationEvent.QuestionRequired(
                conversationId = conversationId,
                conversationTitle = conversationTitle,
                question = question,
            ),
        )
        return try {
            deferred.await()
        } finally {
            state.update { it.copy(pendingQuestion = null) }
            onAgentEvent(AgentNotificationEvent.ClearQuestion(conversationId))
        }
    }
}
