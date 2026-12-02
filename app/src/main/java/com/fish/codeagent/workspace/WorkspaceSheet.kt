package com.fish.codeagent.workspace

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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class SheetTab { PROJECTS, FILES }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceSheet(
    workspaceManager: WorkspaceManager,
    activeWorkspaceId: String,
    onSelectWorkspace: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val workspaces by workspaceManager.workspaces.collectAsState()
    val scope = rememberCoroutineScope()

    var tab by remember { mutableStateOf(SheetTab.PROJECTS) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var showCloneDialog by remember { mutableStateOf(false) }
    var pendingDeleteWorkspace by remember { mutableStateOf<WorkspaceInfo?>(null) }
    var busyDeleting by remember { mutableStateOf(false) }
    var busyCreating by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isStatusError by remember { mutableStateOf(false) }
    var browseRelPath by remember(activeWorkspaceId) { mutableStateOf("") }
    var entries by remember(activeWorkspaceId) { mutableStateOf<List<FileEntryInfo>>(emptyList()) }
    var editingFilePath by remember(activeWorkspaceId) { mutableStateOf<String?>(null) }

    LaunchedEffect(tab, activeWorkspaceId) {
        if (tab == SheetTab.PROJECTS) withContext(Dispatchers.IO) { SafeFileIo.safeRunCatching { workspaceManager.refreshWorkspaces() } }
    }

    LaunchedEffect(tab, activeWorkspaceId, browseRelPath) {
        if (tab == SheetTab.FILES) {
            withContext(Dispatchers.IO) {
                SafeFileIo.safeRunCatching { workspaceManager.listEntries(activeWorkspaceId, browseRelPath) }
            }.fold(
                onSuccess = { entries = it },
                onFailure = {
                    entries = emptyList()
                    statusMsg = "读取目录失败：${it.message}"
                    isStatusError = true
                },
            )
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(title = "工作区 · $activeWorkspaceId") {
                FilterChip(selected = tab == SheetTab.PROJECTS, onClick = { tab = SheetTab.PROJECTS }, label = { Text("项目") })
                FilterChip(selected = tab == SheetTab.FILES, onClick = { tab = SheetTab.FILES }, label = { Text("文件") })
            }

            statusMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isStatusError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
            }

            if (tab == SheetTab.PROJECTS) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ManagerAddButton("新建项目", onClick = { showCreateDialog = true })
                    OutlinedButton(onClick = { showCloneDialog = true }) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Text("Git 克隆", modifier = Modifier.padding(start = 4.dp))
                    }
                }
                HorizontalDivider()
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(workspaces, key = { it.id }) { ws ->
                        val isActive = ws.id == activeWorkspaceId
                        ListItem(
                            headlineContent = { Text(ws.id, fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal) },
                            supportingContent = {
                                Text(
                                    text = "${ws.guestPath}${if (ws.isGitRepo) " · Git" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            },
                            leadingContent = {
                                Icon(
                                    imageVector = if (isActive) Icons.Default.Check else Icons.Default.Folder,
                                    contentDescription = null,
                                    tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            trailingContent = {
                                if (ws.id != WorkspaceManager.DEFAULT_ID) {
                                    IconButton(enabled = !busyDeleting, onClick = { pendingDeleteWorkspace = ws }) {
                                        Icon(Icons.Default.DeleteOutline, contentDescription = "删除项目")
                                    }
                                }
                            },
                            modifier = Modifier.clickable {
                                onSelectWorkspace(ws.id)
                                onDismiss()
                            },
                        )
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (browseRelPath.isNotEmpty()) {
                        IconButton(onClick = { browseRelPath = browseRelPath.substringBeforeLast('/', "") }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回上级")
                        }
                    }
                    Text("/$browseRelPath", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                if (entries.isEmpty()) {
                    ManagerEmptyState("当前目录为空")
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 340.dp)) {
                        items(entries, key = { it.relativePath }) { entry ->
                            ListItem(
                                headlineContent = { Text(entry.name) },
                                supportingContent = { if (!entry.isDirectory) Text("${entry.sizeBytes} B") },
                                leadingContent = {
                                    Icon(
                                        imageVector = if (entry.isDirectory) Icons.Default.Folder else Icons.Default.Description,
                                        contentDescription = null,
                                    )
                                },
                                modifier = Modifier.clickable {
                                    if (entry.isDirectory) browseRelPath = entry.relativePath else editingFilePath = entry.relativePath
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    pendingDeleteWorkspace?.let { target ->
        ConfirmDeleteDialog(
            title = "确认删除项目「${target.id}」？",
            message = "将永久删除该项目目录下的全部文件，此操作不可撤销。",
            busy = busyDeleting,
            onDismiss = { pendingDeleteWorkspace = null },
            onConfirm = {
                scope.launch {
                    busyDeleting = true
                    val result = try {
                        workspaceManager.deleteProject(target.id)
                    } finally {
                        busyDeleting = false
                        pendingDeleteWorkspace = null
                    }
                    result.fold(
                        onSuccess = {
                            statusMsg = "已删除项目 ${target.id}"
                            isStatusError = false
                            if (target.id == activeWorkspaceId) onSelectWorkspace(WorkspaceManager.DEFAULT_ID)
                        },
                        onFailure = {
                            statusMsg = "删除失败：${it.message}"
                            isStatusError = true
                        },
                    )
                }
            },
        )
    }

    if (showCreateDialog) {
        CreateProjectDialog(
            busy = busyCreating,
            onDismiss = { if (!busyCreating) showCreateDialog = false },
            onCreate = { name ->
                if (busyCreating) return@CreateProjectDialog
                scope.launch {
                    busyCreating = true
                    val res = try {
                        withContext(Dispatchers.IO) { workspaceManager.createProject(name) }
                    } finally {
                        busyCreating = false
                    }
                    res.fold(
                        onSuccess = { ws ->
                            onSelectWorkspace(ws.id)
                            showCreateDialog = false
                            onDismiss()
                        },
                        onFailure = {
                            statusMsg = it.message
                            isStatusError = true
                            showCreateDialog = false
                        },
                    )
                }
            },
        )
    }

    if (showCloneDialog) {
        CloneRepoDialog(
            workspaceManager = workspaceManager,
            onDismiss = { showCloneDialog = false },
            onCloned = { ws ->
                onSelectWorkspace(ws.id)
                showCloneDialog = false
                onDismiss()
            },
        )
    }

    editingFilePath?.let { path ->
        CodeEditorDialog(
            workspaceManager = workspaceManager,
            workspaceId = activeWorkspaceId,
            relativePath = path,
            onSaved = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        SafeFileIo.safeRunCatching { workspaceManager.listEntries(activeWorkspaceId, browseRelPath) }
                    }.onSuccess { entries = it }
                    statusMsg = "已保存 $path"
                    isStatusError = false
                }
            },
            onDismiss = { editingFilePath = null },
        )
    }
}
