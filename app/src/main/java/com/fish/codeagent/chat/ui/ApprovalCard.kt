package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GppMaybe
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.PendingApproval
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.review.RiskLevel
import com.fish.codeagent.ui.components.StatusBadgeChip

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ApprovalCard(
    pending: PendingApproval,
    onDecision: (ApprovalDecision) -> Unit,
) {
    val verdict = pending.guardianVerdict
    val hasAskRule = !pending.permissionRuleSpec.isNullOrBlank()
    val accent = when {
        pending.isEscalation || verdict?.riskLevel == RiskLevel.HIGH -> Color(0xFFDC2626)
        hasAskRule || verdict?.riskLevel == RiskLevel.MEDIUM || pending.risk == ToolRisk.SHELL_EXEC -> Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }
    val borderColor = if (pending.isEscalation || verdict != null || hasAskRule) accent.copy(alpha = 0.55f)
    else MaterialTheme.colorScheme.outline

    AccentStripCard(accent = accent, borderColor = borderColor) {
        if (pending.isEscalation || verdict != null || hasAskRule) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (pending.isEscalation) {
                    StatusBadgeChip(
                        text = "沙箱提权 / 高危确认",
                        containerColor = accent.copy(alpha = 0.12f),
                        contentColor = accent,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        horizontalPadding = 8.dp,
                    )
                }
                if (hasAskRule) {
                    val ruleAmber = Color(0xFFD97706)
                    StatusBadgeChip(
                        text = "权限规则确认 · ${pending.permissionRuleSpec}",
                        containerColor = ruleAmber.copy(alpha = 0.12f),
                        contentColor = ruleAmber,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 11.sp,
                        horizontalPadding = 8.dp,
                    )
                }
                if (verdict != null) {
                    val badgeColor = when (verdict.riskLevel) {
                        RiskLevel.HIGH -> Color(0xFFDC2626)
                        RiskLevel.MEDIUM -> Color(0xFFD97706)
                        RiskLevel.LOW -> Color(0xFF059669)
                    }
                    Surface(color = badgeColor.copy(alpha = 0.12f), shape = RoundedCornerShape(6.dp)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Default.GppMaybe, contentDescription = null, tint = badgeColor, modifier = Modifier.size(13.dp))
                            Text(
                                text = "Guardian · ${verdict.riskLevel.displayName}",
                                color = badgeColor,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Icons.Default.Security, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
            Text(pending.preview.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }

        verdict?.let { ApprovalNoteBox("Guardian 风险分析：${it.reason}", accent) }
        pending.escalationReason?.takeIf { it.isNotBlank() }?.let {
            Text("原因：$it", style = MaterialTheme.typography.bodySmall, color = accent)
        }
        pending.permissionRuleNote?.takeIf { it.isNotBlank() }?.let { ApprovalNoteBox("规则说明：$it", Color(0xFFD97706)) }

        if (pending.preview.diff.isNotBlank()) {
            DiffViewer(unifiedDiff = pending.preview.diff, maxLines = 80)
        } else if (pending.preview.detail.isNotBlank()) {
            val raw = pending.preview.detail
            TerminalOutputBox(
                text = if (raw.length > 4000) raw.take(4000) + "\n... (共 ${raw.length} 字符，已截断)" else raw,
                cornerRadius = 8.dp,
                padding = 10.dp,
                fontSize = 12.sp,
                lineHeight = 18.sp,
            )
        }

        val suggestedRule = pending.suggestedAllowRule?.takeIf { !pending.isEscalation && !hasAskRule }
        suggestedRule?.let {
            Text(
                text = "同类放行规则：${it.toClaudeSpec()}",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(onClick = { onDecision(ApprovalDecision.APPROVE_ONCE) }, shape = RoundedCornerShape(8.dp)) {
                Text(if (pending.isEscalation) "允许本次提权" else "允许一次", fontSize = 13.sp)
            }
            if (suggestedRule != null) {
                OutlinedButton(onClick = { onDecision(ApprovalDecision.APPROVE_ALWAYS_PATTERN) }, shape = RoundedCornerShape(8.dp)) {
                    Text("始终允许同类", fontSize = 13.sp)
                }
            }
            if (!pending.isEscalation && !hasAskRule) {
                OutlinedButton(onClick = { onDecision(ApprovalDecision.APPROVE_SESSION) }, shape = RoundedCornerShape(8.dp)) {
                    Text("本会话放行", fontSize = 13.sp)
                }
            }
            TextButton(
                onClick = { onDecision(ApprovalDecision.REJECT) },
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("拒绝", fontSize = 13.sp) }
        }
    }
}

@Composable
private fun ApprovalNoteBox(text: String, accent: Color) {
    Surface(color = accent.copy(alpha = 0.08f), shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
        )
    }
}

@Composable
internal fun AccentStripCard(
    accent: Color,
    borderColor: Color,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
    ) {
        Row(modifier = Modifier.height(IntrinsicSize.Min)) {
            Box(modifier = Modifier.width(3.5.dp).fillMaxHeight().background(accent))
            Column(modifier = Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
internal fun TerminalOutputBox(
    text: String,
    cornerRadius: Dp = 6.dp,
    padding: Dp = 8.dp,
    fontSize: TextUnit = 11.sp,
    lineHeight: TextUnit = 16.sp,
    textColor: Color = Color(0xFFE2E8F0),
    selectable: Boolean = false,
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(cornerRadius))
            .background(Color(0xFF0F172A))
            .horizontalScroll(rememberScrollState())
            .padding(padding),
    ) {
        if (selectable) {
            SelectionContainer {
                Text(text, color = textColor, fontFamily = FontFamily.Monospace, fontSize = fontSize, lineHeight = lineHeight)
            }
        } else {
            Text(text, color = textColor, fontFamily = FontFamily.Monospace, fontSize = fontSize, lineHeight = lineHeight)
        }
    }
}
