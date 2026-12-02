package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.settings.ModelProfile

@Composable
internal fun AgentStatusStrip(
    agentMode: Boolean,
    planMode: Boolean,
    sandboxMode: SandboxMode,
    workspaceId: String,
    rulesFileName: String?,
    usageRatio: Float,
    isStreaming: Boolean,
    onClickMode: () -> Unit,
    onTogglePlanMode: () -> Unit,
    onClickSandbox: () -> Unit,
    onClickWorkspace: () -> Unit,
    onClickRules: () -> Unit,
    onClickContext: () -> Unit,
    enabledSkillCount: Int = 0,
    onClickSkills: (() -> Unit)? = null,
    reasoningEffort: String = "",
    onSelectReasoningEffort: ((String) -> Unit)? = null,
    runningBgTaskCount: Int = 0,
    onClickBgTasks: (() -> Unit)? = null,
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(cs.surface)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState())
                .padding(end = 6.dp),
        ) {
            StatusStripPill(
                text = if (agentMode) "Agent" else "纯对话 ↗",
                containerColor = if (agentMode) cs.primaryContainer else cs.surfaceVariant,
                contentColor = if (agentMode) cs.primary else cs.onSurfaceVariant,
                icon = if (agentMode) Icons.Default.AutoAwesome else Icons.Default.ChatBubbleOutline,
                iconSize = 13.dp,
                fontSize = 11.5.sp,
                horizontalPadding = 8.dp,
                enabled = !isStreaming,
                onClick = onClickMode,
            )

            if (onClickBgTasks != null && runningBgTaskCount > 0) {
                StatusStripPill(
                    text = "⚡ $runningBgTaskCount 后台",
                    containerColor = cs.primaryContainer,
                    contentColor = cs.primary,
                    border = BorderStroke(1.dp, cs.primary.copy(alpha = 0.5f)),
                    fontWeight = FontWeight.SemiBold,
                    onClick = onClickBgTasks,
                )
            }

            if (agentMode) {
                StatusStripPill(
                    text = if (planMode) "Plan 只读" else "Plan",
                    containerColor = if (planMode) cs.tertiaryContainer else cs.surfaceVariant,
                    contentColor = if (planMode) cs.onTertiaryContainer else cs.onSurfaceVariant,
                    icon = Icons.Default.Checklist,
                    iconTint = if (planMode) cs.tertiary else cs.onSurfaceVariant,
                    iconSize = 13.dp,
                    border = if (planMode) BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.55f)) else null,
                    fontSize = 11.5.sp,
                    fontWeight = if (planMode) FontWeight.SemiBold else FontWeight.Medium,
                    horizontalPadding = 8.dp,
                    enabled = !isStreaming,
                    onClick = onTogglePlanMode,
                )

                val (sbContainer, sbTint) = when (sandboxMode) {
                    SandboxMode.READ_ONLY -> cs.tertiaryContainer to cs.tertiary
                    SandboxMode.WORKSPACE_WRITE -> cs.surfaceVariant to cs.primary
                    SandboxMode.FULL_ACCESS -> cs.errorContainer to cs.error
                }
                StatusStripPill(
                    text = sandboxMode.shortLabel,
                    containerColor = sbContainer,
                    contentColor = sbTint,
                    icon = Icons.Default.Shield,
                    iconDescription = "切换沙箱模式",
                    enabled = !isStreaming,
                    onClick = onClickSandbox,
                )

                StatusStripPill(
                    text = workspaceId,
                    containerColor = cs.surfaceVariant,
                    contentColor = cs.onSurface,
                    icon = Icons.Default.Folder,
                    iconTint = cs.onSurfaceVariant,
                    iconSize = 13.dp,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace,
                    horizontalPadding = 8.dp,
                    enabled = !isStreaming,
                    onClick = onClickWorkspace,
                )

                StatusStripPill(
                    text = "RULES",
                    containerColor = if (rulesFileName != null) cs.tertiaryContainer else cs.surfaceVariant,
                    contentColor = if (rulesFileName != null) cs.onTertiaryContainer else cs.onSurfaceVariant,
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    leadingContent = {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(if (rulesFileName != null) Color(0xFF059669) else cs.outline),
                        )
                    },
                    onClick = onClickRules,
                )

                if (onClickSkills != null) {
                    val hasSkills = enabledSkillCount > 0
                    StatusStripPill(
                        text = if (hasSkills) "SKILLS·$enabledSkillCount" else "SKILLS",
                        containerColor = if (hasSkills) cs.primaryContainer else cs.surfaceVariant,
                        contentColor = if (hasSkills) cs.primary else cs.onSurfaceVariant,
                        icon = Icons.Default.AutoAwesome,
                        iconDescription = "管理技能",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        onClick = onClickSkills,
                    )
                }
            }

            if (onSelectReasoningEffort != null || reasoningEffort.isNotBlank()) {
                var showReasoningMenu by remember { mutableStateOf(false) }
                val hasCustom = reasoningEffort.isNotBlank()
                Box {
                    StatusStripPill(
                        text = if (hasCustom) "推理·${reasoningEffort.uppercase()}" else "推理·默认",
                        containerColor = if (hasCustom) cs.secondaryContainer else cs.surfaceVariant,
                        contentColor = if (hasCustom) cs.onSecondaryContainer else cs.onSurfaceVariant,
                        icon = Icons.Default.Psychology,
                        iconDescription = "切换推理强度",
                        iconTint = if (hasCustom) cs.secondary else cs.onSurfaceVariant,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = if (hasCustom) FontWeight.SemiBold else FontWeight.Medium,
                        enabled = !isStreaming && onSelectReasoningEffort != null,
                        onClick = { showReasoningMenu = true },
                    )
                    if (onSelectReasoningEffort != null) {
                        DropdownMenu(expanded = showReasoningMenu, onDismissRequest = { showReasoningMenu = false }) {
                            ModelProfile.REASONING_EFFORT_OPTIONS.forEach { (value, label) ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = if (value == reasoningEffort) "✓ $label" else label,
                                            fontWeight = if (value == reasoningEffort) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    },
                                    onClick = {
                                        showReasoningMenu = false
                                        onSelectReasoningEffort(value)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        ContextRingIndicator(usageRatio = usageRatio, onClick = onClickContext)
    }
}

@Composable
private fun StatusStripPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
    border: BorderStroke? = null,
    icon: ImageVector? = null,
    iconDescription: String? = null,
    iconTint: Color = contentColor,
    iconSize: Dp = 12.dp,
    fontSize: TextUnit = 11.sp,
    fontFamily: FontFamily? = null,
    fontWeight: FontWeight = FontWeight.Medium,
    horizontalPadding: Dp = 7.dp,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    Surface(
        color = containerColor,
        border = border,
        shape = RoundedCornerShape(8.dp),
        modifier = Modifier.clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = horizontalPadding, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (leadingContent != null) {
                leadingContent()
            } else if (icon != null) {
                Icon(icon, contentDescription = iconDescription, tint = iconTint, modifier = Modifier.size(iconSize))
            }
            Text(
                text = text,
                fontSize = fontSize,
                fontFamily = fontFamily,
                fontWeight = fontWeight,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ContextRingIndicator(usageRatio: Float, onClick: () -> Unit) {
    val trackColor = MaterialTheme.colorScheme.outlineVariant
    val progressColor = when {
        usageRatio >= 0.80f -> MaterialTheme.colorScheme.error
        usageRatio >= 0.60f -> Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }
    Box(
        modifier = Modifier
            .size(30.dp)
            .clip(CircleShape)
            .clickable(onClick = onClick)
            .semantics { contentDescription = "查看上下文占用详情" },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(20.dp)) {
            val stroke = Stroke(width = 2.6.dp.toPx(), cap = StrokeCap.Round)
            drawArc(color = trackColor, startAngle = 0f, sweepAngle = 360f, useCenter = false, style = stroke)
            if (usageRatio > 0f) {
                val sweep = (usageRatio.coerceIn(0f, 1f) * 360f).coerceAtLeast(12f)
                drawArc(color = progressColor, startAngle = -90f, sweepAngle = sweep, useCenter = false, style = stroke)
            }
        }
    }
}
