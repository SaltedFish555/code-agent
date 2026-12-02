package com.fish.codeagent.workspace

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Inventory2
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import kotlinx.coroutines.launch

@Composable
fun GitBranchStashPanel(
    workspaceId: String,
    manager: GitBranchStashManager,
    hasUncommittedChanges: Boolean,
    busyAction: Boolean,
    refreshKey: Int,
    onBusyChange: (Boolean) -> Unit,
    onFeedback: (message: String, isError: Boolean) -> Unit,
    onRepoMutated: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loading by remember(workspaceId) { mutableStateOf(true) }
    var branches by remember(workspaceId) { mutableStateOf<List<GitBranchInfo>>(emptyList()) }
    var stashes by remember(workspaceId) { mutableStateOf<List<GitStashEntry>>(emptyList()) }
    var showCreateBranchDialog by remember(workspaceId) { mutableStateOf(false) }
    var showStashPushDialog by remember(workspaceId) { mutableStateOf(false) }
    var pendingCheckoutBranch by remember(workspaceId) { mutableStateOf<GitBranchInfo?>(null) }
    var pendingPopStash by remember(workspaceId) { mutableStateOf<GitStashEntry?>(null) }

    fun runMutation(fallbackError: String, op: suspend () -> Result<String>) {
        scope.launch {
            onBusyChange(true)
            val res = try {
                op()
            } finally {
                onBusyChange(false)
            }
            res.fold(
                onSuccess = {
                    onFeedback(it, false)
                    onRepoMutated()
                },
                onFailure = { onFeedback(it.message ?: fallbackError, true) },
            )
        }
    }

    LaunchedEffect(workspaceId, refreshKey) {
        loading = true
        try {
            var firstErr: String? = null
            manager.listBranches(workspaceId).fold({ branches = it }, { firstErr = it.message ?: "读取分支失败" })
            manager.listStashes(workspaceId).fold({ stashes = it }, { if (firstErr == null) firstErr = it.message ?: "读取暂存栈失败" })
            firstErr?.let { onFeedback(it, true) }
        } finally {
            loading = false
        }
    }

    if (loading) {
        Row(
            modifier = Modifier.padding(vertical = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("正在加载分支与暂存栈...", style = MaterialTheme.typography.bodySmall)
        }
        return
    }

    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "branch_header") {
            SectionActionHeader("分支（${branches.size}）", "新建分支", Icons.Default.Add, !busyAction) { showCreateBranchDialog = true }
        }
        if (branches.isEmpty()) {
            item(key = "branch_empty") {
                Text("暂无分支（请先创建首次提交）", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            items(branches, key = { "${if (it.isRemote) "r" else "l"}:${it.name}" }) { branch ->
                BranchRowItem(branch, enabled = !busyAction && !branch.isCurrent) { pendingCheckoutBranch = branch }
            }
        }
        item(key = "stash_divider") {
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            SectionActionHeader("暂存栈 Stash（${stashes.size}）", "暂存当前变更", Icons.Default.Inventory2, !busyAction && hasUncommittedChanges) {
                showStashPushDialog = true
            }
        }
        if (stashes.isEmpty()) {
            item(key = "stash_empty") {
                Text("暂无暂存记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            items(stashes, key = { it.ref }) { stash ->
                StashRowItem(stash, enabled = !busyAction) { pendingPopStash = stash }
            }
        }
    }

    if (showCreateBranchDialog) {
        CreateBranchDialog(busyAction, onDismiss = { showCreateBranchDialog = false }) { name, checkout ->
            showCreateBranchDialog = false
            runMutation("创建分支失败") { manager.createBranch(workspaceId, name, checkout) }
        }
    }

    if (showStashPushDialog) {
        StashPushDialog(busyAction, onDismiss = { showStashPushDialog = false }) { msg ->
            showStashPushDialog = false
            runMutation("暂存失败") { manager.stashPush(workspaceId, msg) }
        }
    }

    pendingCheckoutBranch?.let { branch ->
        ConfirmDeleteDialog(
            title = "切换分支",
            message = if (branch.isRemote) "将基于远程分支 ${branch.name} 创建并切换到本地追踪分支。" else "确认切换到分支 ${branch.name}？",
            confirmLabel = "确认切换",
            busy = busyAction,
            destructive = false,
            onDismiss = { pendingCheckoutBranch = null },
            onConfirm = {
                pendingCheckoutBranch = null
                runMutation("切换分支失败") { manager.checkoutBranch(workspaceId, branch.name, branch.isRemote) }
            },
        )
    }

    pendingPopStash?.let { stash ->
        ConfirmDeleteDialog(
            title = "恢复暂存 ${stash.ref}？",
            message = "将执行 git stash pop ${stash.ref}，把暂存改动应用回当前工作区。",
            confirmLabel = "恢复",
            busy = busyAction,
            destructive = false,
            onDismiss = { pendingPopStash = null },
            onConfirm = {
                pendingPopStash = null
                runMutation("恢复暂存失败") { manager.stashPop(workspaceId, stash.ref) }
            },
        )
    }
}

@Composable
private fun SectionActionHeader(title: String, buttonLabel: String, icon: ImageVector, enabled: Boolean, onClick: () -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        OutlinedButton(enabled = enabled, onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            Text(buttonLabel, fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
        }
    }
}

@Composable
private fun BranchRowItem(branch: GitBranchInfo, enabled: Boolean, onClick: () -> Unit) {
    val borderColor = if (branch.isCurrent) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    Surface(
        color = if (branch.isCurrent) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, borderColor),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (branch.isCurrent) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "当前分支",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
            }
            Text(
                text = branch.name,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = if (branch.isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = when {
                    branch.isCurrent -> "当前"
                    branch.isRemote -> "远程"
                    else -> "切换"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (branch.isCurrent) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun StashRowItem(stash: GitStashEntry, enabled: Boolean, onPop: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stash.ref,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (stash.branch.isNotBlank()) {
                        Text(
                            text = stash.branch,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    text = stash.message.ifBlank { "(无备注)" },
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(enabled = enabled, onClick = onPop, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(14.dp))
                Text("Pop", fontSize = 12.sp, modifier = Modifier.padding(start = 3.dp))
            }
        }
    }
}
