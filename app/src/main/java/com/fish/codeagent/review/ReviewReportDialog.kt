package com.fish.codeagent.review

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import com.fish.codeagent.ui.components.StatusBadgeChip

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReviewReportDialog(
    workspaceId: String,
    isLoading: Boolean,
    report: CodeReviewReport?,
    errorMessage: String?,
    isAgentBusy: Boolean,
    onRefresh: () -> Unit,
    onRequestFix: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var selectedSeverity by remember(report) { mutableStateOf<ReviewSeverity?>(null) }
    val expandedMap = remember(report, selectedSeverity) { mutableStateMapOf<Int, Boolean>() }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ManagerSheetTopBar(
                title = "代码审查报告 (/review)",
                subtitle = report?.let { "工作区 $workspaceId · 分支 ${it.branch} · ${it.diffLineCount} 行变更" }
                    ?: "工作区 $workspaceId · 只读高信号缺陷审查",
            ) {
                IconButton(onClick = onRefresh, enabled = !isLoading) {
                    Icon(Icons.Default.Refresh, contentDescription = "重新审查")
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            when {
                isLoading -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("正在分析工作区 Git Diff...", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(
                                text = "重点检查逻辑缺陷、安全漏洞、竞态条件与资源泄漏",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                !errorMessage.isNullOrBlank() -> {
                    ManagerErrorBanner(errorMessage)
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                        Button(onClick = onRefresh) { Text("重新审查") }
                    }
                }

                report != null -> {
                    SeverityChipBar(report, selectedSeverity) { sev ->
                        selectedSeverity = if (selectedSeverity == sev) null else sev
                    }
                    SummaryCard(report.summary, isClean = report.findings.isEmpty())

                    val visibleFindings = remember(report.findings, selectedSeverity) {
                        selectedSeverity?.let { s -> report.findings.filter { it.severity == s } } ?: report.findings
                    }
                    if (visibleFindings.isNotEmpty()) {
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            itemsIndexed(
                                items = visibleFindings,
                                key = { idx, item -> "${item.severity.tag}_${item.filePath}_${item.line}_$idx" },
                            ) { index, finding ->
                                val expanded = expandedMap[index]
                                    ?: (index == 0 || finding.severity == ReviewSeverity.P0 || finding.severity == ReviewSeverity.P1)
                                FindingCard(finding, expanded) { expandedMap[index] = !expanded }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                        if (report.findings.isNotEmpty()) {
                            Button(
                                enabled = !isAgentBusy,
                                onClick = { report.buildFixPrompt().takeIf { it.isNotBlank() }?.let(onRequestFix) },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Default.Build, contentDescription = null, modifier = Modifier.size(16.dp))
                                Text("让 Agent 修复上述问题", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeverityChipBar(
    report: CodeReviewReport,
    selectedSeverity: ReviewSeverity?,
    onToggleSeverity: (ReviewSeverity) -> Unit,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ReviewSeverity.entries.forEach { sev ->
            val count = report.countBySeverity(sev)
            val (accent, container) = severityColors(sev)
            val selected = selectedSeverity == sev
            FilterChip(
                selected = selected,
                onClick = { onToggleSeverity(sev) },
                enabled = count > 0 || selected,
                label = {
                    Text(
                        text = "${sev.tag} ${sev.displayName} ($count)",
                        fontSize = 12.sp,
                        fontWeight = if (count > 0) FontWeight.SemiBold else FontWeight.Normal,
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = if (count > 0) container else MaterialTheme.colorScheme.surfaceVariant,
                    labelColor = if (count > 0) accent else MaterialTheme.colorScheme.onSurfaceVariant,
                    selectedContainerColor = accent,
                    selectedLabelColor = Color.White,
                ),
            )
        }
    }
}

@Composable
private fun SummaryCard(summary: String, isClean: Boolean) {
    Surface(
        color = if (isClean) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(
            width = 1.dp,
            color = if (isClean) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.4f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (isClean) {
                Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = if (isClean) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun FindingCard(finding: ReviewFinding, expanded: Boolean, onToggle: () -> Unit) {
    val (accent, container) = severityColors(finding.severity)
    ManagerItemCard(onClick = onToggle, borderColor = accent.copy(alpha = 0.32f)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusBadgeChip(
                    text = finding.severity.tag,
                    containerColor = container,
                    contentColor = accent,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                    horizontalPadding = 7.dp,
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = finding.title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = if (expanded) Int.MAX_VALUE else 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = finding.locationLabel(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            if (expanded) {
                if (finding.detail.isNotBlank()) {
                    Text(finding.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                }
                if (finding.suggestion.isNotBlank()) {
                    ManagerErrorBanner(message = "修复建议：${finding.suggestion}", isError = false)
                }
            }
        }
    }
}

@Composable
private fun severityColors(severity: ReviewSeverity): Pair<Color, Color> {
    val dark = isSystemInDarkTheme()
    return when (severity) {
        ReviewSeverity.P0 -> if (dark) Color(0xFFFCA5A5) to Color(0xFF450A0A) else Color(0xFFDC2626) to Color(0xFFFEF2F2)
        ReviewSeverity.P1 -> if (dark) Color(0xFFFCD34D) to Color(0xFF451A03) else Color(0xFFD97706) to Color(0xFFFFFBEB)
        ReviewSeverity.P2 -> if (dark) Color(0xFF93C5FD) to Color(0xFF172554) else Color(0xFF0F62FE) to Color(0xFFEBF2FF)
        ReviewSeverity.P3 -> MaterialTheme.colorScheme.onSurfaceVariant to MaterialTheme.colorScheme.surfaceVariant
    }
}
