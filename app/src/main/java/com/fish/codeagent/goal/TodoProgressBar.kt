package com.fish.codeagent.goal

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.StopCircle
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.StatusBadgeChip

@Composable
fun TodoProgressBar(
    todos: List<TodoItem>,
    goalState: GoalState?,
    isStreaming: Boolean,
    onCancelGoal: () -> Unit,
    onClearTodos: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeGoal = goalState?.takeIf { it.active }
    val isGoalActive = activeGoal != null
    if (todos.isEmpty() && !isGoalActive) return

    var expanded by rememberSaveable { mutableStateOf(false) }
    val stats = remember(todos) { todos.progressSummary() }
    val activeItem = stats.currentInProgress
    val goalCompleted = goalState?.completed == true && !isGoalActive

    val (containerColor, borderColor) = when {
        isGoalActive -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.52f) to
            MaterialTheme.colorScheme.primary.copy(alpha = 0.38f)
        goalCompleted -> MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f) to
            MaterialTheme.colorScheme.tertiary.copy(alpha = 0.40f)
        else -> MaterialTheme.colorScheme.surface to MaterialTheme.colorScheme.outlineVariant
    }

    Surface(
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 11.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = when {
                        isGoalActive -> Icons.Default.Flag
                        goalCompleted -> Icons.Default.Verified
                        else -> Icons.Default.Checklist
                    },
                    contentDescription = null,
                    tint = if (goalCompleted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp),
                )

                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (activeGoal != null) {
                            StatusBadgeChip(
                                text = "Goal 第 ${activeGoal.currentAuditRound}/${activeGoal.maxAuditRounds} 轮",
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 10.5.sp,
                                horizontalPadding = 7.dp,
                            )
                        } else if (goalCompleted) {
                            StatusBadgeChip(
                                text = "Goal 已完成",
                                containerColor = MaterialTheme.colorScheme.tertiary,
                                contentColor = MaterialTheme.colorScheme.onTertiary,
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 10.5.sp,
                                horizontalPadding = 7.dp,
                            )
                        }
                        Text(
                            text = if (todos.isNotEmpty()) "已完成 ${stats.completed}/${stats.activeTotal}" else "正在拆解目标任务...",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    val subtitle = when {
                        activeItem != null -> "进行中：${activeItem.content}"
                        activeGoal != null && activeGoal.objective.isNotBlank() -> activeGoal.objective
                        todos.isNotEmpty() && stats.pending == 0 -> "所有待办事项已处理"
                        todos.isNotEmpty() -> todos.firstOrNull { it.status == TodoStatus.PENDING }?.content.orEmpty()
                        else -> ""
                    }
                    if (subtitle.isNotBlank()) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (isGoalActive) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onCancelGoal),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.StopCircle,
                                contentDescription = "终止 Goal",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(13.dp),
                            )
                            Text("终止 Goal", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "收起清单" else "展开清单",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }

            if (todos.isNotEmpty()) {
                LinearProgressIndicator(
                    progress = { stats.progressRatio },
                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                    color = if (goalCompleted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                )
            } else if (isGoalActive && isStreaming) {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(2.5.dp),
                    color = MaterialTheme.colorScheme.primary,
                    trackColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 11.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    goalState?.objective?.trim()?.takeIf { it.isNotBlank() }?.let { objective ->
                        Surface(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = "目标：$objective",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            )
                        }
                    }

                    if (todos.isEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(vertical = 4.dp),
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 1.6.dp)
                            Text(
                                text = "等待 Agent 通过 todo_write 创建任务清单...",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else {
                        Column(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            todos.forEach { TodoChecklistRow(it) }
                        }
                    }

                    if (!isGoalActive && !isStreaming && todos.isNotEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            Text(
                                text = "清空清单",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onClearTodos)
                                    .padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TodoChecklistRow(item: TodoItem) {
    val isDone = item.status == TodoStatus.COMPLETED || item.status == TodoStatus.CANCELLED
    val (icon, tint) = when (item.status) {
        TodoStatus.COMPLETED -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.tertiary
        TodoStatus.IN_PROGRESS -> Icons.Default.PlayCircle to MaterialTheme.colorScheme.primary
        TodoStatus.PENDING -> Icons.Default.RadioButtonUnchecked to MaterialTheme.colorScheme.onSurfaceVariant
        TodoStatus.CANCELLED -> Icons.Default.Cancel to MaterialTheme.colorScheme.outline
    }
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(icon, contentDescription = item.status.displayName, tint = tint, modifier = Modifier.padding(top = 2.dp).size(15.dp))
        Text(
            text = item.content,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (item.status == TodoStatus.IN_PROGRESS) FontWeight.SemiBold else FontWeight.Normal,
            color = if (isDone) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
            modifier = Modifier.weight(1f),
        )
        val (bg, fg) = when (item.priority) {
            TodoPriority.HIGH -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.error
            TodoPriority.MEDIUM -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
            TodoPriority.LOW -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f) to Color(0xFF64748B)
        }
        StatusBadgeChip(item.priority.displayName, containerColor = bg, contentColor = fg, horizontalPadding = 5.dp)
    }
}
