package com.fish.codeagent.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.chat.ui.DiffViewer
import com.fish.codeagent.ui.components.StatusBadgeChip

@Composable
internal fun GitSheetTabStrip(activeTab: GitSheetTab, changeCount: Int, onSelectTab: (GitSheetTab) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        GitSheetTab.entries.forEach { tab ->
            val selected = tab == activeTab
            val title = if (tab == GitSheetTab.CHANGES && changeCount > 0) "${tab.label} ($changeCount)" else tab.label
            Surface(
                color = if (selected) MaterialTheme.colorScheme.surface else Color.Transparent,
                shape = RoundedCornerShape(8.dp),
                shadowElevation = if (selected) 1.dp else 0.dp,
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).clickable { onSelectTab(tab) },
            ) {
                Box(modifier = Modifier.padding(vertical = 7.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun GitChangeFileRow(
    change: GitFileChange,
    expanded: Boolean,
    diffText: String?,
    discardEnabled: Boolean,
    onToggle: () -> Unit,
    onRequestDiscard: () -> Unit,
) {
    val badgeColor = when (change.kind) {
        GitChangeKind.ADDED, GitChangeKind.UNTRACKED -> Color(0xFF059669)
        GitChangeKind.DELETED -> Color(0xFFDC2626)
        GitChangeKind.CONFLICT -> Color(0xFFD97706)
        GitChangeKind.MODIFIED, GitChangeKind.RENAMED -> Color(0xFF0F62FE)
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                StatusBadgeChip(
                    text = change.kind.badge,
                    containerColor = badgeColor.copy(alpha = 0.12f),
                    contentColor = badgeColor,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 11.sp,
                )
                Text(
                    text = change.path,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onRequestDiscard, enabled = discardEnabled, modifier = Modifier.size(26.dp)) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Undo,
                        contentDescription = "还原文件",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(15.dp),
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                when {
                    diffText == null -> Text("加载 Diff...", style = MaterialTheme.typography.labelSmall)
                    diffText.isBlank() -> Text("(无文本差异)", style = MaterialTheme.typography.labelSmall)
                    else -> DiffViewer(unifiedDiff = diffText, maxLines = 100)
                }
            }
        }
    }
}

@Composable
internal fun GitPushDialog(busyAction: Boolean, onDismiss: () -> Unit, onConfirm: (token: String) -> Unit) {
    var token by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busyAction) onDismiss() },
        title = { Text("推送到远程仓库 (git push)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("若远程仓库为公开或已配凭据可直接推送；HTTPS 私有仓库可填入临时 Token（不会落盘）。", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("HTTPS PAT Token（可选）") },
                    singleLine = true,
                    enabled = !busyAction,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = { TextButton(enabled = !busyAction, onClick = { onConfirm(token) }) { Text("确认推送") } },
        dismissButton = { TextButton(enabled = !busyAction, onClick = onDismiss) { Text("取消") } },
    )
}
