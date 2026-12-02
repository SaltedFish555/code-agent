package com.fish.codeagent.memory

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryManagerSheet(
    memoryStore: MemoryStore,
    workspaceId: String,
    workspaceHostDir: File?,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var selectedScope by remember { mutableStateOf<MemoryScope?>(null) }
    var selectedType by remember { mutableStateOf<MemoryType?>(null) }
    var reloadTick by remember { mutableIntStateOf(0) }
    var entries by remember { mutableStateOf<List<MemoryEntry>>(emptyList()) }
    var editingEntry by remember { mutableStateOf<MemoryEntry?>(null) }
    var creatingNew by remember { mutableStateOf(false) }
    var savingEditor by remember { mutableStateOf(false) }
    var editorError by remember { mutableStateOf<String?>(null) }
    var sheetError by remember { mutableStateOf<String?>(null) }
    var deletingEntry by remember { mutableStateOf<MemoryEntry?>(null) }
    var deletingBusy by remember { mutableStateOf(false) }
    var showIndexDialog by remember { mutableStateOf(false) }
    var indexSnapshot by remember { mutableStateOf("" to "") }

    LaunchedEffect(query, selectedScope, selectedType, workspaceHostDir, reloadTick) {
        withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching {
                if (query.isBlank()) memoryStore.list(workspaceHostDir, selectedScope, selectedType)
                else memoryStore.search(query, workspaceHostDir, selectedScope, selectedType, limit = 50)
            }
        }.fold(
            onSuccess = {
                entries = it
                sheetError = null
            },
            onFailure = { sheetError = "加载记忆失败：${it.message}" },
        )
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = "持久化记忆（${entries.size}）",
                subtitle = "全局偏好 + 项目「$workspaceId」跨会话自动注入",
            ) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            indexSnapshot = withContext(Dispatchers.IO) {
                                memoryStore.readIndex(MemoryScope.GLOBAL) to memoryStore.readIndex(MemoryScope.PROJECT, workspaceHostDir)
                            }
                            showIndexDialog = true
                        }
                    },
                ) {
                    Icon(Icons.Default.Description, contentDescription = null, modifier = Modifier.size(15.dp))
                    Text("索引", modifier = Modifier.padding(start = 4.dp))
                }
                ManagerAddButton("新建", onClick = { creatingNew = true })
            }

            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("搜索记忆名称、摘要或正文...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Default.Close, contentDescription = "清除搜索", modifier = Modifier.size(16.dp))
                        }
                    }
                } else null,
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(
                    selected = selectedScope == null,
                    onClick = { selectedScope = null },
                    label = { Text("全部范围") },
                )
                FilterChip(
                    selected = selectedScope == MemoryScope.GLOBAL,
                    onClick = { selectedScope = MemoryScope.GLOBAL },
                    label = { Text("全局") },
                )
                if (workspaceHostDir != null) {
                    FilterChip(
                        selected = selectedScope == MemoryScope.PROJECT,
                        onClick = { selectedScope = MemoryScope.PROJECT },
                        label = { Text("当前项目") },
                    )
                }
            }

            Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = selectedType == null, onClick = { selectedType = null }, label = { Text("全部类型") })
                MemoryType.entries.forEach { memType ->
                    FilterChip(
                        selected = selectedType == memType,
                        onClick = { selectedType = if (selectedType == memType) null else memType },
                        label = { Text(memType.displayName) },
                    )
                }
            }

            sheetError?.let { ManagerErrorBanner(it, onDismiss = { sheetError = null }) }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (entries.isEmpty()) {
                ManagerEmptyState(
                    title = if (query.isBlank()) "暂无持久化记忆" else "没有匹配的记忆",
                    message = "对话中 Agent 会自动记录你的偏好与项目决策，也可以点右上角「新建」手动添加。",
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(entries, key = { it.id }) { entry ->
                        MemoryEntryCard(entry = entry, onClick = { editingEntry = entry }, onDelete = { deletingEntry = entry })
                    }
                }
            }
        }
    }

    if (creatingNew || editingEntry != null) {
        MemoryEditorDialog(
            initial = editingEntry,
            hasProjectWorkspace = workspaceHostDir != null,
            workspaceId = workspaceId,
            isSaving = savingEditor,
            errorMsg = editorError,
            onSave = { name, description, type, targetScope, content ->
                val prevId = editingEntry?.id
                scope.launch {
                    savingEditor = true
                    editorError = null
                    val res = try {
                        withContext(Dispatchers.IO) {
                            SafeFileIo.safeRunCatching {
                                memoryStore.save(name, description, type, targetScope, content, workspaceHostDir, prevId)
                            }
                        }
                    } finally {
                        savingEditor = false
                    }
                    res.fold(
                        onSuccess = {
                            creatingNew = false
                            editingEntry = null
                            editorError = null
                            sheetError = null
                            reloadTick++
                        },
                        onFailure = { editorError = "保存失败：${it.message}" },
                    )
                }
            },
            onRequestDelete = editingEntry?.let { current ->
                {
                    editingEntry = null
                    editorError = null
                    deletingEntry = current
                }
            },
            onDismiss = {
                if (!savingEditor) {
                    creatingNew = false
                    editingEntry = null
                    editorError = null
                }
            },
        )
    }

    deletingEntry?.let { target ->
        ConfirmDeleteDialog(
            title = "删除这条记忆？",
            message = "将永久删除「${target.name}」（${target.scope.displayName} · ${target.fileName}）并同步更新 MEMORY.md 索引。",
            busy = deletingBusy,
            onDismiss = { deletingEntry = null },
            onConfirm = {
                scope.launch {
                    deletingBusy = true
                    val res = try {
                        withContext(Dispatchers.IO) {
                            SafeFileIo.safeRunCatching { memoryStore.delete(target.id, workspaceHostDir, target.scope) }
                        }
                    } finally {
                        deletingBusy = false
                        deletingEntry = null
                    }
                    res.fold(
                        onSuccess = {
                            sheetError = null
                            reloadTick++
                        },
                        onFailure = { sheetError = "删除失败：${it.message}" },
                    )
                }
            },
        )
    }

    if (showIndexDialog) {
        MemoryIndexDialog(workspaceId, indexSnapshot.first, indexSnapshot.second, onDismiss = { showIndexDialog = false })
    }
}
