package com.fish.codeagent.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackgroundTasksSheet(
    taskManager: BackgroundTaskManager,
    activeConversationId: Long? = null,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val allTasks by taskManager.tasks.collectAsStateWithLifecycle()

    var currentConvOnly by remember { mutableStateOf(false) }
    var expandedTaskId by remember { mutableStateOf<String?>(null) }
    var stoppingIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var isStoppingAll by remember { mutableStateOf(false) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }

    val visibleTasks = remember(allTasks, currentConvOnly, activeConversationId) {
        if (currentConvOnly && activeConversationId != null) allTasks.filter { it.conversationId == activeConversationId } else allTasks
    }
    val runningCount = allTasks.count { it.status == BackgroundTaskStatus.RUNNING }
    val visibleRunningCount = visibleTasks.count { it.status == BackgroundTaskStatus.RUNNING }
    val visibleIdsKey = remember(visibleTasks) { visibleTasks.map { it.taskId } }

    LaunchedEffect(visibleIdsKey) {
        if (expandedTaskId == null || visibleTasks.none { it.taskId == expandedTaskId }) {
            expandedTaskId = visibleTasks.firstOrNull { it.status == BackgroundTaskStatus.RUNNING }?.taskId
                ?: visibleTasks.firstOrNull()?.taskId
        }
    }
    LaunchedEffect(runningCount > 0) {
        while (runningCount > 0) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = "后台任务（$runningCount 运行中 / ${allTasks.size}）",
                subtitle = "查看开发服务器、监听进程实时日志，支持发送 stdin 与一键停止",
            ) {
                if (visibleRunningCount > 0) {
                    val scopedConvId = if (currentConvOnly) activeConversationId else null
                    TextButton(
                        enabled = !isStoppingAll,
                        onClick = {
                            if (isStoppingAll) return@TextButton
                            isStoppingAll = true
                            scope.launch {
                                try {
                                    if (scopedConvId != null) taskManager.stopAllForConversation(scopedConvId)
                                    else taskManager.stopAllRunning()
                                } finally {
                                    isStoppingAll = false
                                }
                            }
                        },
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text(
                            when {
                                isStoppingAll -> "停止中..."
                                scopedConvId != null -> "停止当前会话"
                                else -> "全部停止"
                            },
                        )
                    }
                }
            }

            if (activeConversationId != null && allTasks.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !currentConvOnly, onClick = { currentConvOnly = false }, label = { Text("全部任务（${allTasks.size}）") })
                    val convCount = allTasks.count { it.conversationId == activeConversationId }
                    FilterChip(selected = currentConvOnly, onClick = { currentConvOnly = true }, label = { Text("当前会话（$convCount）") })
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (visibleTasks.isEmpty()) {
                ManagerEmptyState(
                    title = "暂无后台任务",
                    message = "Agent 可通过 run_command(background=true) 启动长期进程，启动后会在此实时显示状态与日志。",
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(visibleTasks, key = { it.taskId }) { task ->
                        val isExpanded = expandedTaskId == task.taskId
                        val isStopping = task.taskId in stoppingIds
                        BackgroundTaskCard(
                            task = task,
                            taskManager = taskManager,
                            nowMs = nowMs,
                            isExpanded = isExpanded,
                            isStopping = isStopping,
                            onToggleExpand = { expandedTaskId = if (isExpanded) null else task.taskId },
                            onStop = {
                                if (isStopping) return@BackgroundTaskCard
                                stoppingIds = stoppingIds + task.taskId
                                scope.launch {
                                    try {
                                        taskManager.stopTask(task.taskId)
                                    } finally {
                                        stoppingIds = stoppingIds - task.taskId
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }
    }
}
