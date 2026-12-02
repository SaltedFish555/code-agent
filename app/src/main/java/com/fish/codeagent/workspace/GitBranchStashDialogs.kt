package com.fish.codeagent.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.StatusBadgeChip

@Composable
fun GitCommitLogPanel(
    workspaceId: String,
    manager: GitBranchStashManager,
    refreshKey: Int,
    onError: (String) -> Unit,
) {
    var loading by remember(workspaceId) { mutableStateOf(true) }
    var commits by remember(workspaceId) { mutableStateOf<List<GitCommitEntry>>(emptyList()) }

    LaunchedEffect(workspaceId, refreshKey) {
        loading = true
        try {
            manager.recentCommits(workspaceId, limit = 20).fold({ commits = it }, { onError(it.message ?: "读取提交历史失败") })
        } finally { loading = false }
    }

    if (loading) {
        Row(
            modifier = Modifier.padding(vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("正在加载提交历史...", style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    if (commits.isEmpty()) {
        ManagerEmptyState("暂无提交历史")
        return
    }

    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(commits, key = { it.shortHash }) { commit ->
            Surface(
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusBadgeChip(
                            text = commit.shortHash,
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 11.sp,
                        )
                        Text(
                            text = commit.subject,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        text = "${commit.author} · ${commit.relativeTime}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CreateBranchDialog(busyAction: Boolean, onDismiss: () -> Unit, onConfirm: (branchName: String, checkout: Boolean) -> Unit) {
    var branchDraft by remember { mutableStateOf("") }
    var checkoutAfterCreate by remember { mutableStateOf(true) }
    val trimmed = branchDraft.trim()
    val valid = trimmed.isNotEmpty() && GitBranchStashManager.isValidBranchName(trimmed) && !trimmed.startsWith("remotes/")

    AlertDialog(
        onDismissRequest = { if (!busyAction) onDismiss() },
        title = { Text("新建分支") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = branchDraft,
                    onValueChange = { branchDraft = it },
                    label = { Text("分支名称") },
                    placeholder = { Text("feature/my-branch") },
                    singleLine = true,
                    enabled = !busyAction,
                    isError = trimmed.isNotEmpty() && !valid,
                    supportingText = if (trimmed.isNotEmpty() && !valid) ({ Text("仅允许字母、数字、._/-，不能包含空格或 ..") }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable(enabled = !busyAction) { checkoutAfterCreate = !checkoutAfterCreate },
                ) {
                    Checkbox(checked = checkoutAfterCreate, enabled = !busyAction, onCheckedChange = { checkoutAfterCreate = it })
                    Text("创建后立即切换", style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = { TextButton(enabled = !busyAction && valid, onClick = { onConfirm(trimmed, checkoutAfterCreate) }) { Text("创建") } },
        dismissButton = { TextButton(enabled = !busyAction, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun StashPushDialog(busyAction: Boolean, onDismiss: () -> Unit, onConfirm: (message: String) -> Unit) {
    var messageDraft by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busyAction) onDismiss() },
        title = { Text("暂存当前工作区变更") },
        text = {
            OutlinedTextField(
                value = messageDraft,
                onValueChange = { messageDraft = it },
                label = { Text("备注信息（可选）") },
                placeholder = { Text("WIP: 临时保存改动") },
                singleLine = true,
                enabled = !busyAction,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(enabled = !busyAction, onClick = { onConfirm(messageDraft.trim()) }) { Text("暂存") } },
        dismissButton = { TextButton(enabled = !busyAction, onClick = onDismiss) { Text("取消") } },
    )
}
