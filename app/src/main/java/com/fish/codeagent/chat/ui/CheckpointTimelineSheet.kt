package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.agent.FileSnapshotEntry
import com.fish.codeagent.agent.TurnCheckpoint
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import com.fish.codeagent.ui.components.StatusBadgeChip
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CheckpointTimelineSheet(
    checkpoints: List<TurnCheckpoint>,
    isBusy: Boolean,
    onRollbackToTurn: (turnId: String) -> Unit,
    onRollbackSingleFile: (turnId: String, relativePath: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var pendingTurnRollback by remember { mutableStateOf<Pair<TurnCheckpoint, Int>?>(null) }
    var pendingFileRollback by remember { mutableStateOf<Pair<TurnCheckpoint, FileSnapshotEntry>?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Default.History,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                ManagerSheetTopBar(
                    title = "检查点时间线",
                    subtitle = if (checkpoints.isEmpty()) "Agent 修改或新建文件时会自动保存每轮快照"
                    else "共 ${checkpoints.size} 轮文件快照 · 可单文件还原或回滚至任意轮次之前",
                )
            }
            HorizontalDivider()

            if (checkpoints.isEmpty()) {
                ManagerEmptyState(message = "当前会话暂无可回滚的检查点。")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(checkpoints, key = { _, item -> item.turnId }) { index, ckpt ->
                        CheckpointTurnCard(
                            checkpoint = ckpt,
                            turnNumber = checkpoints.size - index,
                            isLatest = index == 0,
                            isBusy = isBusy,
                            onRequestTurnRollback = { pendingTurnRollback = ckpt to index },
                            onRequestFileRollback = { entry -> pendingFileRollback = ckpt to entry },
                        )
                    }
                }
            }
        }
    }

    pendingTurnRollback?.let { (ckpt, index) ->
        val turnCount = index + 1
        val detail = if (turnCount == 1) "将撤销本轮涉及的 ${ckpt.entries.size} 个文件修改，恢复到本轮开始前的状态。"
        else "将按时间逆序依次撤销从最新一轮到该轮共 $turnCount 轮文件修改，恢复到该轮开始前的状态。"
        val prefix = ckpt.label.takeIf { it.isNotBlank() }?.let { "目标轮次：$it\n\n" }.orEmpty()
        ConfirmDeleteDialog(
            title = "确认回滚至此轮之前？",
            message = "$prefix$detail",
            confirmLabel = "确认回滚",
            onConfirm = {
                pendingTurnRollback = null
                onRollbackToTurn(ckpt.turnId)
            },
            onDismiss = { pendingTurnRollback = null },
        )
    }

    pendingFileRollback?.let { (ckpt, entry) ->
        ConfirmDeleteDialog(
            title = "确认还原单个文件？",
            message = if (entry.existedBefore) "将把 ${entry.relativePath} 恢复到该轮修改前的快照内容（不影响本轮其他文件）。"
            else "将删除该轮新建的文件 ${entry.relativePath}（不影响本轮其他文件）。",
            confirmLabel = "确认还原",
            onConfirm = {
                pendingFileRollback = null
                onRollbackSingleFile(ckpt.turnId, entry.relativePath)
            },
            onDismiss = { pendingFileRollback = null },
        )
    }
}

@Composable
private fun CheckpointTurnCard(
    checkpoint: TurnCheckpoint,
    turnNumber: Int,
    isLatest: Boolean,
    isBusy: Boolean,
    onRequestTurnRollback: () -> Unit,
    onRequestFileRollback: (FileSnapshotEntry) -> Unit,
) {
    val timeText = remember(checkpoint.createdAt) {
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(checkpoint.createdAt))
    }
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isLatest) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    if (isLatest) {
                        StatusBadgeChip(
                            text = "最新",
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.primary,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        text = checkpoint.label.ifBlank { "第 $turnNumber 轮文件变更" },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(timeText, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                checkpoint.entries.forEach { entry ->
                    CheckpointFileEntryRow(entry = entry, isBusy = isBusy, onRestore = { onRequestFileRollback(entry) })
                }
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                OutlinedButton(
                    enabled = !isBusy,
                    onClick = onRequestTurnRollback,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Undo,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp),
                    )
                    Text("回滚至此轮之前", fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun CheckpointFileEntryRow(entry: FileSnapshotEntry, isBusy: Boolean, onRestore: () -> Unit) {
    val isCreated = !entry.existedBefore
    val badgeColor = if (isCreated) Color(0xFF059669) else Color(0xFF0F62FE)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusBadgeChip(
            text = if (isCreated) "新建" else "修改",
            containerColor = badgeColor.copy(alpha = 0.14f),
            contentColor = badgeColor,
            fontWeight = FontWeight.SemiBold,
            horizontalPadding = 5.dp,
        )
        Text(
            text = entry.relativePath,
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(enabled = !isBusy, onClick = onRestore, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text(if (isCreated) "删除" else "还原", fontSize = 11.5.sp)
        }
    }
}
