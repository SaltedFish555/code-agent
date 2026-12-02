package com.fish.codeagent.commands

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private enum class CommandScopeFilter(val label: String, val scope: CommandScope?) {
    ALL("全部", null),
    PROJECT("项目", CommandScope.PROJECT),
    CLAUDE(".claude", CommandScope.PROJECT_CLAUDE),
    GLOBAL("全局", CommandScope.GLOBAL),
    BUILTIN("内置", CommandScope.BUILTIN),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommandsManagerSheet(
    commandStore: CustomCommandStore,
    workspaceId: String? = null,
    workspaceHostDir: File? = null,
    onInsertCommand: ((String) -> Unit)? = null,
    onChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()

    var filter by remember { mutableStateOf(CommandScopeFilter.ALL) }
    var discovery by remember { mutableStateOf(CommandDiscoveryResult(emptyList(), emptyList())) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var inspectingCommand by remember { mutableStateOf<CustomCommand?>(null) }
    var editingCommand by remember { mutableStateOf<CustomCommand?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var reloadJob by remember { mutableStateOf<Job?>(null) }
    val toggleMutex = remember { Mutex() }

    fun reloadCommands() {
        reloadJob?.cancel()
        reloadJob = coroutineScope.launch {
            withContext(Dispatchers.IO) { SafeFileIo.safeRunCatching { commandStore.discover(workspaceHostDir) } }.fold(
                onSuccess = { discovery = it },
                onFailure = { statusMessage = "加载命令失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    LaunchedEffect(workspaceHostDir) { reloadCommands() }

    val effectiveByName = remember(discovery.effectiveCommands) { discovery.effectiveCommands.associateBy { it.name.lowercase() } }
    val visibleCommands = remember(filter, discovery) {
        val targetScope = filter.scope
        if (targetScope == null) discovery.effectiveCommands else discovery.allCommands.filter { it.scope == targetScope }
    }
    val enabledCount = remember(discovery.effectiveCommands) { discovery.effectiveCommands.count { it.enabled } }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = "自定义斜杠命令（commands/*.md）",
                subtitle = "已启用 $enabledCount / ${discovery.effectiveCommands.size} · 支持 \$ARGUMENTS 与 \$1..\$9 占位符",
            ) { ManagerAddButton("新建命令", onClick = { showCreateDialog = true }) }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                CommandScopeFilter.entries.forEach { item ->
                    val count = if (item == CommandScopeFilter.ALL) discovery.effectiveCommands.size
                    else discovery.allCommands.count { it.scope == item.scope }
                    if (item == CommandScopeFilter.CLAUDE && count == 0 && filter != item) return@forEach
                    FilterChip(selected = filter == item, onClick = { filter = item }, label = { Text("${item.label} ($count)") })
                }
            }

            val projPrefix = workspaceId?.let { "$it/.codeagent/commands" } ?: ".codeagent/commands"
            Text(
                text = "优先级：项目（$projPrefix）> .claude > 全局 > 内置；子目录映射为 /目录:名称。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (discovery.warnings.isNotEmpty()) {
                ManagerErrorBanner(
                    title = "已跳过 ${discovery.warnings.size} 个与系统保留指令同名的文件",
                    message = discovery.warnings.take(3).joinToString("\n") { "• ${it.message}" },
                )
            }

            statusMessage?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (visibleCommands.isEmpty()) {
                ManagerEmptyState(
                    message = when (filter) {
                        CommandScopeFilter.PROJECT -> "当前工作区尚未创建项目级命令，可点右上角「新建命令」创建。"
                        CommandScopeFilter.GLOBAL -> "暂无自定义全局命令，可新建或将内置命令复制到全局后定制。"
                        else -> "暂无可用命令模板"
                    },
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visibleCommands, key = { "${it.scope.name}:${it.name}:${it.sourcePath}" }) { command ->
                        val shadowedBy = effectiveByName[command.name.lowercase()]?.takeIf { it.scope != command.scope }?.scope
                        CommandCardItem(
                            command = command,
                            shadowedBy = shadowedBy,
                            onClick = { inspectingCommand = command },
                            onToggleEnabled = { nextEnabled ->
                                coroutineScope.launch {
                                    val res = toggleMutex.withLock {
                                        withContext(Dispatchers.IO) {
                                            SafeFileIo.safeRunCatching { commandStore.setEnabled(command.name, nextEnabled) }
                                        }
                                    }
                                    res.fold(
                                        onSuccess = {
                                            reloadCommands()
                                            onChanged()
                                        },
                                        onFailure = { statusMessage = "更新命令状态失败：${it.message ?: "未知错误"}" },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    inspectingCommand?.let { activeInspect ->
        CommandPreviewDialog(
            command = activeInspect,
            commandStore = commandStore,
            onInsertCommand = onInsertCommand?.let { inserter ->
                { draft ->
                    inspectingCommand = null
                    onDismiss()
                    inserter(draft)
                }
            },
            onEdit = if (activeInspect.isEditable) {
                {
                    inspectingCommand = null
                    editingCommand = activeInspect
                }
            } else null,
            onCopiedToGlobal = { copied ->
                inspectingCommand = null
                statusMessage = "已复制 /${copied.name} 到全局命令，现在可直接编辑"
                reloadCommands()
                onChanged()
                editingCommand = copied
            },
            onDismiss = { inspectingCommand = null },
        )
    }

    if (showCreateDialog || editingCommand != null) {
        val activeEdit = editingCommand
        CommandEditorDialog(
            commandStore = commandStore,
            existingCommand = activeEdit,
            workspaceId = workspaceId,
            workspaceHostDir = workspaceHostDir,
            onSaved = { saved ->
                editingCommand = null
                showCreateDialog = false
                statusMessage = "已${if (activeEdit != null) "保存" else "创建"}${saved.scope.displayName}命令 /${saved.name}"
                reloadCommands()
                onChanged()
            },
            onDeleted = { deletedName ->
                editingCommand = null
                statusMessage = "已删除命令 /$deletedName"
                reloadCommands()
                onChanged()
            },
            onDismiss = {
                editingCommand = null
                showCreateDialog = false
            },
        )
    }
}

@Composable
private fun CommandCardItem(
    command: CustomCommand,
    shadowedBy: CommandScope?,
    onClick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
) {
    ManagerItemCard(onClick = onClick, enabled = command.enabled) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "/${command.name}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (command.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    CommandScopeBadge(command.scope)
                    command.mode?.takeIf { it != CommandMode.AGENT }?.let { CommandModeBadge(it) }
                    shadowedBy?.let { CommandTagBadge("被${it.displayName}覆盖") }
                }
                if (command.argumentHint.isNotBlank()) {
                    Text(
                        text = command.argumentHint,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = command.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(checked = command.enabled, onCheckedChange = onToggleEnabled)
        }
    }
}
