package com.fish.codeagent.goal

import kotlinx.serialization.Serializable

@Serializable
enum class TodoStatus(
    val wireName: String,
    val displayName: String,
) {
    PENDING("pending", "待处理"),
    IN_PROGRESS("in_progress", "进行中"),
    COMPLETED("completed", "已完成"),
    CANCELLED("cancelled", "已取消");

    val isOpen: Boolean
        get() = this == PENDING || this == IN_PROGRESS

    companion object {
        fun fromWire(raw: String?): TodoStatus? {
            val normalized = raw?.trim()?.lowercase()?.replace('-', '_') ?: return null
            return when (normalized) {
                "pending", "todo", "open" -> PENDING
                "in_progress", "inprogress", "doing", "active" -> IN_PROGRESS
                "completed", "complete", "done" -> COMPLETED
                "cancelled", "canceled", "skipped" -> CANCELLED
                else -> null
            }
        }
    }
}

@Serializable
enum class TodoPriority(
    val wireName: String,
    val displayName: String,
) {
    HIGH("high", "高"),
    MEDIUM("medium", "中"),
    LOW("low", "低");

    companion object {
        fun fromWire(raw: String?): TodoPriority {
            return when (raw?.trim()?.lowercase()) {
                "high", "p0", "p1" -> HIGH
                "low", "p3" -> LOW
                else -> MEDIUM
            }
        }
    }
}

@Serializable
data class TodoItem(
    val id: String,
    val content: String,
    val status: TodoStatus = TodoStatus.PENDING,
    val priority: TodoPriority = TodoPriority.MEDIUM,
)

@Serializable
data class GoalState(
    val active: Boolean = false,
    val objective: String = "",
    val currentAuditRound: Int = 0,
    val maxAuditRounds: Int = DEFAULT_MAX_AUDIT_ROUNDS,
    val completed: Boolean = false,
) {
    val hasHistory: Boolean
        get() = active || completed || objective.isNotBlank() || currentAuditRound > 0

    companion object {
        const val DEFAULT_MAX_AUDIT_ROUNDS = 5
        const val MAX_AUDIT_ROUNDS_CAP = 20
    }
}

@Serializable
internal data class ConversationGoalRecord(
    val conversationId: Long,
    val todos: List<TodoItem> = emptyList(),
    val goal: GoalState = GoalState(),
)

data class TodoProgressSummary(
    val completed: Int,
    val activeTotal: Int,
    val total: Int,
    val inProgress: Int,
    val pending: Int,
    val cancelled: Int,
    val currentInProgress: TodoItem?,
) {
    val progressRatio: Float
        get() = when {
            activeTotal > 0 -> (completed.toFloat() / activeTotal.toFloat()).coerceIn(0f, 1f)
            cancelled > 0 -> 1f
            else -> 0f
        }
}

fun List<TodoItem>.incompleteItems(): List<TodoItem> = filter { it.status.isOpen }

fun List<TodoItem>.progressSummary(): TodoProgressSummary {
    val completed = count { it.status == TodoStatus.COMPLETED }
    val inProgressItems = filter { it.status == TodoStatus.IN_PROGRESS }
    val pending = count { it.status == TodoStatus.PENDING }
    val cancelled = count { it.status == TodoStatus.CANCELLED }
    val activeTotal = (size - cancelled).coerceAtLeast(0)
    return TodoProgressSummary(
        completed = completed,
        activeTotal = activeTotal,
        total = size,
        inProgress = inProgressItems.size,
        pending = pending,
        cancelled = cancelled,
        currentInProgress = inProgressItems.firstOrNull(),
    )
}
