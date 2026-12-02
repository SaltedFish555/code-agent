package com.fish.codeagent.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fish.codeagent.agent.SessionUsageStats
import com.fish.codeagent.agent.TokenEstimator

@Composable
fun ContextInspectorDialog(
    lastPromptTokens: Int,
    contextWindowTokens: Int,
    totalPromptTokens: Long,
    totalCompletionTokens: Long,
    autoCompactEnabled: Boolean,
    compactedSummary: String,
    canCompact: Boolean,
    isBusy: Boolean,
    onCompactNow: () -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
    sessionUsage: SessionUsageStats = SessionUsageStats(),
) {
    val ratio = if (contextWindowTokens > 0) (lastPromptTokens.toFloat() / contextWindowTokens).coerceIn(0f, 1f) else 0f
    val barColor = when {
        ratio >= 0.80f -> MaterialTheme.colorScheme.error
        ratio >= 0.60f -> Color(0xFFD97706)
        else -> MaterialTheme.colorScheme.primary
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("上下文与 Token 统计", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                StatRow(
                    label = "当前上下文占用",
                    value = "${TokenEstimator.formatCompact(lastPromptTokens)} / ${TokenEstimator.formatCompact(contextWindowTokens)} (${(ratio * 100).toInt()}%)",
                    labelColor = MaterialTheme.colorScheme.onSurface,
                    valueColor = barColor,
                    boldValue = true,
                )
                LinearProgressIndicator(progress = { ratio }, color = barColor, modifier = Modifier.fillMaxWidth())
                StatRow("上下文窗口上限", "${TokenEstimator.formatCompact(contextWindowTokens)} tokens")
                StatRow(
                    "自动压缩策略",
                    if (autoCompactEnabled) "开启（达 80% ≈ ${TokenEstimator.formatCompact((contextWindowTokens * 0.8).toInt())} 自动触发）" else "仅手动",
                )
                StatRow("本会话累计输入", "${TokenEstimator.formatCompact(totalPromptTokens)} tokens")
                StatRow("本会话累计输出", "${TokenEstimator.formatCompact(totalCompletionTokens)} tokens")

                HorizontalDivider()
                Text("Prompt 缓存命中统计（本次运行）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                val cacheColor = if (sessionUsage.cacheHitPercent >= 50) Color(0xFF059669) else MaterialTheme.colorScheme.primary
                StatRow(
                    label = "缓存命中率",
                    value = if (sessionUsage.requestCount > 0) {
                        "${sessionUsage.cacheHitPercent}% (${TokenEstimator.formatCompact(sessionUsage.cachedTokens)} / ${TokenEstimator.formatCompact(sessionUsage.promptTokens)})"
                    } else "0%（暂无请求记录）",
                    valueColor = if (sessionUsage.cachedTokens > 0L) cacheColor else MaterialTheme.colorScheme.onSurfaceVariant,
                    boldValue = true,
                )
                if (sessionUsage.requestCount > 0) {
                    LinearProgressIndicator(
                        progress = { sessionUsage.cacheHitRatio },
                        color = cacheColor,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    StatRow("本次运行请求次数", "${sessionUsage.requestCount} 次")
                    if (sessionUsage.lastCachedTokens > 0) {
                        StatRow(
                            "最近一轮缓存命中",
                            "${TokenEstimator.formatCompact(sessionUsage.lastCachedTokens)} / ${TokenEstimator.formatCompact(sessionUsage.lastPromptTokens)}",
                        )
                    }
                }
                if (compactedSummary.isNotBlank()) {
                    HorizontalDivider()
                    Text("最近一次压缩基线摘要", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = compactedSummary.take(600),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onDismiss()
                    onCompactNow()
                },
                enabled = canCompact && !isBusy,
            ) { Text("立即压缩 (/compact)") }
        },
        dismissButton = {
            Row {
                TextButton(
                    onClick = {
                        onDismiss()
                        onOpenSettings()
                    },
                ) { Text("调整窗口") }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}

@Composable
private fun StatRow(
    label: String,
    value: String,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    valueColor: Color = Color.Unspecified,
    boldValue: Boolean = false,
) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = labelColor)
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (boldValue) FontWeight.SemiBold else FontWeight.Normal,
            color = valueColor,
        )
    }
}
