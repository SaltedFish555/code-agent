package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.permissions.PermissionRule
import com.fish.codeagent.review.GuardianVerdict
import kotlinx.coroutines.CompletableDeferred

enum class ApprovalPolicy(val id: String, val displayName: String) {
    TIERED("tiered", "分级审批（推荐）"),
    AUTO_REVIEW("auto_review", "AI 自动审核（Guardian）"),
    AUTO_ALL("auto_all", "全自动执行");

    companion object {
        fun fromId(id: String?): ApprovalPolicy =
            entries.firstOrNull { it.id == id } ?: TIERED
    }
}

enum class ApprovalDecision {
    APPROVE_ONCE,
    APPROVE_SESSION,
    APPROVE_ALWAYS_PATTERN,
    REJECT,
}

data class PendingApproval(
    val conversationId: Long,
    val toolCallId: String,
    val toolName: String,
    val risk: ToolRisk,
    val preview: ToolPreview,
    val rawArguments: String,
    val deferred: CompletableDeferred<ApprovalDecision>,
    val isEscalation: Boolean = false,
    val escalationReason: String? = null,
    val guardianVerdict: GuardianVerdict? = null,
    val permissionRuleSpec: String? = null,
    val permissionRuleNote: String? = null,
    val suggestedAllowRule: PermissionRule? = null,
) {
    fun respond(decision: ApprovalDecision) {
        deferred.complete(decision)
    }
}

data class PendingUserQuestion(
    val conversationId: Long,
    val toolCallId: String,
    val question: String,
    val options: List<String>,
    val allowCustom: Boolean = true,
    val deferred: CompletableDeferred<String>,
) {
    fun respond(answer: String) {
        deferred.complete(answer)
    }
}

data class AgentRuntimeState(
    val isRunning: Boolean = false,
    val conversationId: Long? = null,
    val currentStep: Int = 0,
    val maxSteps: Int = 20,
    val activeToolName: String? = null,
    val activeToolTitle: String? = null,
    val streamingToolOutput: String = "",
    val statusBanner: String? = null,
    val pendingApproval: PendingApproval? = null,
    val pendingQuestion: PendingUserQuestion? = null,
    val goalMode: Boolean = false,
    val goalAuditRound: Int = 0,
    val goalMaxAuditRounds: Int = 0,
)
