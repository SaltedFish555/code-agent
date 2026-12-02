package com.fish.codeagent.review

import com.fish.codeagent.sandbox.SandboxMode

enum class GuardianDecision {
    APPROVE,
    ESCALATE,
    DENY;

    companion object {
        fun parseStrict(raw: String?): GuardianDecision? = when (raw?.trim()?.uppercase()) {
            "APPROVE" -> APPROVE
            "ESCALATE" -> ESCALATE
            "DENY" -> DENY
            else -> null
        }
    }
}

enum class RiskLevel(val displayName: String) {
    LOW("低风险"),
    MEDIUM("中风险"),
    HIGH("高风险");

    companion object {
        fun parseStrict(raw: String?): RiskLevel? = when (raw?.trim()?.uppercase()) {
            "LOW" -> LOW
            "MEDIUM" -> MEDIUM
            "HIGH" -> HIGH
            else -> null
        }
    }
}

data class GuardianVerdict(
    val decision: GuardianDecision,
    val riskLevel: RiskLevel,
    val reason: String,
    val checkedAction: String,
)

data class GuardianReviewRequest(
    val toolName: String,
    val actionSummary: String,
    val diffOrCommand: String,
    val sandboxMode: SandboxMode,
    val justification: String = "",
    val recentUserGoal: String = "",
    val isHighRiskCommand: Boolean = false,
    val wantsEscalation: Boolean = false,
)

enum class ReviewSeverity(
    val tag: String,
    val displayName: String,
    val rank: Int,
) {
    P0("P0", "阻断", 0),
    P1("P1", "高优", 1),
    P2("P2", "中等", 2),
    P3("P3", "低优", 3);

    companion object {
        fun parseOrNull(raw: String?): ReviewSeverity? = when (raw?.trim()?.uppercase()?.removeSurrounding("[", "]")) {
            "P0", "CRITICAL", "BLOCKER" -> P0
            "P1", "HIGH", "URGENT" -> P1
            "P2", "MEDIUM", "NORMAL", "MODERATE" -> P2
            "P3", "LOW", "MINOR", "ADVISORY" -> P3
            else -> null
        }
    }
}

data class ReviewFinding(
    val severity: ReviewSeverity,
    val filePath: String,
    val line: Int?,
    val title: String,
    val detail: String,
    val suggestion: String,
) {
    fun locationLabel(): String = when {
        filePath.isBlank() -> "工作区变更"
        line != null && line > 0 -> "$filePath:$line"
        else -> filePath
    }
}

data class CodeReviewReport(
    val summary: String,
    val findings: List<ReviewFinding>,
    val rawMarkdown: String,
    val diffLineCount: Int,
    val branch: String,
) {
    fun countBySeverity(severity: ReviewSeverity): Int = findings.count { it.severity == severity }

    fun buildFixPrompt(): String {
        if (findings.isEmpty()) return ""
        return buildString {
            appendLine("请根据以下 `/review` 代码审查发现，按优先级（P0 -> P3）逐项核实并修复问题，修复后运行必要的检查确认没有引入回归：")
            appendLine()
            findings.sortedBy { it.severity.rank }.forEachIndexed { idx, item ->
                appendLine("${idx + 1}. [${item.severity.tag}] `${item.locationLabel()}` ${item.title}")
                if (item.detail.isNotBlank()) {
                    appendLine("   - 问题说明：${item.detail}")
                }
                if (item.suggestion.isNotBlank()) {
                    appendLine("   - 建议修复：${item.suggestion}")
                }
            }
        }.trim()
    }
}
