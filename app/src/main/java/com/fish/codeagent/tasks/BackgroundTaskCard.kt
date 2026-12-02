package com.fish.codeagent.tasks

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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.StatusBadgeChip
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
internal fun BackgroundTaskCard(
    task: BackgroundTaskSnapshot,
    taskManager: BackgroundTaskManager,
    nowMs: Long,
    isExpanded: Boolean,
    isStopping: Boolean,
    onToggleExpand: () -> Unit,
    onStop: () -> Unit,
) {
    val isRunning = task.status == BackgroundTaskStatus.RUNNING
    val elapsedMs = ((task.endedAt ?: nowMs) - task.startedAt).coerceAtLeast(0L)

    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isRunning) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else MaterialTheme.colorScheme.outlineVariant,
        ),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable(onClick = onToggleExpand),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    TaskStatusPill(task.status, task.exitCode)
                    Text(
                        text = task.taskId,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "· ${formatDuration(elapsedMs)} · ${formatSize(task.outputBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isRunning) {
                        OutlinedButton(
                            onClick = onStop,
                            enabled = !isStopping,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "停止任务", modifier = Modifier.size(14.dp))
                            Text(if (isStopping) "停止中" else "停止", fontSize = 11.5.sp, modifier = Modifier.padding(start = 2.dp))
                        }
                    }
                    IconButton(onClick = onToggleExpand, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                            contentDescription = if (isExpanded) "收起日志" else "展开日志",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Text(
                text = "$ ${task.command}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Medium,
                maxLines = if (isExpanded) 4 else 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${task.sandboxModeLabel} · ${task.cwd}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isExpanded) LiveTaskLogPanel(task, taskManager)
        }
    }
}

@Composable
private fun LiveTaskLogPanel(task: BackgroundTaskSnapshot, taskManager: BackgroundTaskManager) {
    val scope = rememberCoroutineScope()
    val scrollState = rememberScrollState()
    var logContent by remember(task.taskId) { mutableStateOf(task.tailPreview) }
    var stdinDraft by remember(task.taskId) { mutableStateOf("") }
    var stdinFeedback by remember(task.taskId) { mutableStateOf<String?>(null) }
    val isNearBottom by remember(scrollState) { derivedStateOf { scrollState.maxValue - scrollState.value <= 80 } }

    LaunchedEffect(task.taskId, task.outputBytes, task.status) {
        taskManager.readOutput(task.taskId, tailLines = 120).getOrNull()?.let { logContent = it.content }
    }
    LaunchedEffect(logContent, task.outputBytes) {
        if (isNearBottom && scrollState.maxValue > 0) scrollState.scrollTo(scrollState.maxValue)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (task.blockedDomains.isNotEmpty()) {
            ManagerErrorBanner("沙箱已拦截外连域名：${task.blockedDomains.joinToString(", ")}")
        }
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp, max = 210.dp),
        ) {
            SelectionContainer {
                Text(
                    text = logContent.ifEmpty { "(暂无输出)" },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().verticalScroll(scrollState).padding(10.dp),
                )
            }
        }
        if (task.status == BackgroundTaskStatus.RUNNING) {
            fun submitStdin() {
                val raw = stdinDraft
                if (raw.isEmpty()) return
                val payload = if (raw.endsWith("\n")) raw else "$raw\n"
                stdinDraft = ""
                scope.launch {
                    taskManager.sendInput(task.taskId, payload).fold(
                        onSuccess = { stdinFeedback = "已发送 stdin" },
                        onFailure = { stdinFeedback = "发送失败：${it.message}" },
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedTextField(
                    value = stdinDraft,
                    onValueChange = {
                        stdinDraft = it
                        stdinFeedback = null
                    },
                    placeholder = { Text("发送 stdin 输入...", fontSize = 12.sp) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submitStdin() }),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = ::submitStdin, enabled = stdinDraft.isNotEmpty()) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Send,
                        contentDescription = "发送 stdin",
                        tint = if (stdinDraft.isNotEmpty()) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            stdinFeedback?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun TaskStatusPill(status: BackgroundTaskStatus, exitCode: Int?) {
    val (bg, fg, label) = when (status) {
        BackgroundTaskStatus.RUNNING -> Triple(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary, "● 运行中")
        BackgroundTaskStatus.EXITED -> if (exitCode == 0) {
            Triple(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant, "● 已退出·0")
        } else {
            Triple(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error, "● 已退出·${exitCode ?: "?"}")
        }
        BackgroundTaskStatus.KILLED -> Triple(
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
            "● 已终止",
        )
        BackgroundTaskStatus.FAILED -> Triple(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error, "● 启动失败")
    }
    StatusBadgeChip(
        text = label,
        containerColor = bg,
        contentColor = fg,
        fontWeight = FontWeight.SemiBold,
        fontSize = 10.5.sp,
        horizontalPadding = 7.dp,
    )
}

private fun formatDuration(elapsedMs: Long): String {
    val totalSec = (elapsedMs / 1000L).coerceAtLeast(0L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return when {
        hours > 0 -> String.format(Locale.US, "%dh %02dm", hours, mins)
        mins > 0 -> String.format(Locale.US, "%02d:%02d", mins, secs)
        else -> "${secs}s"
    }
}

private fun formatSize(bytes: Long): String = when {
    bytes < 1024L -> "${bytes}B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
}
