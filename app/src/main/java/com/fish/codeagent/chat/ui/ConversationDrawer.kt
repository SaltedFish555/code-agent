package com.fish.codeagent.chat.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerEmptyState
import kotlinx.coroutines.delay

@Composable
fun ConversationDrawer(
    conversations: List<ConversationEntity>,
    pinnedIds: Set<Long> = emptySet(),
    activeConversationId: Long?,
    onSelect: (Long) -> Unit,
    onCreateNew: () -> Unit,
    onTogglePin: (Long) -> Unit = {},
    onRename: (Long, String) -> Unit = { _, _ -> },
    onCopyMarkdown: (Long) -> Unit = {},
    onShareMarkdown: (Long) -> Unit = {},
    onExportJson: (Long) -> Unit = {},
    onImportJsonClick: () -> Unit = {},
    onSearchMessages: suspend (String) -> Map<Long, String> = { emptyMap() },
    onDelete: (Long) -> Unit,
) {
    var searchQuery by remember { mutableStateOf("") }
    var contentSnippets by remember { mutableStateOf<Map<Long, String>>(emptyMap()) }
    var renamingTarget by remember { mutableStateOf<ConversationEntity?>(null) }
    var deletingTarget by remember { mutableStateOf<ConversationEntity?>(null) }

    LaunchedEffect(searchQuery) {
        val q = searchQuery.trim()
        contentSnippets = if (q.isEmpty()) emptyMap() else {
            delay(150)
            SafeFileIo.safeRunCatching { onSearchMessages(q) }.getOrDefault(emptyMap())
        }
    }

    val trimmedQuery = searchQuery.trim()
    val filtered = remember(conversations, trimmedQuery, contentSnippets) {
        if (trimmedQuery.isEmpty()) conversations
        else conversations.filter { it.title.contains(trimmedQuery, ignoreCase = true) || contentSnippets.containsKey(it.id) }
    }

    ModalDrawerSheet {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("会话列表", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = onImportJsonClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
                    Icon(Icons.Default.FileOpen, contentDescription = "导入会话 (JSON)", modifier = Modifier.size(16.dp))
                    Text("导入", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
                }
                Button(onClick = onCreateNew, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("新对话", fontSize = 12.sp, modifier = Modifier.padding(start = 3.dp))
                }
            }
        }

        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text("搜索会话标题或消息全文...", style = MaterialTheme.typography.bodySmall) },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索", modifier = Modifier.size(18.dp)) },
            trailingIcon = if (searchQuery.isNotEmpty()) {
                {
                    IconButton(onClick = { searchQuery = "" }) {
                        Icon(Icons.Default.Close, contentDescription = "清空搜索", modifier = Modifier.size(18.dp))
                    }
                }
            } else null,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        )

        Spacer(modifier = Modifier.height(6.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(6.dp))

        if (filtered.isEmpty()) {
            ManagerEmptyState(
                message = if (trimmedQuery.isEmpty()) "暂无会话" else "未找到匹配的会话或消息",
                centered = true,
                modifier = Modifier.padding(horizontal = 20.dp),
            )
        } else {
            val highlightFg = MaterialTheme.colorScheme.primary
            val highlightBg = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                items(filtered, key = { it.id }) { item ->
                    val isPinned = item.id in pinnedIds
                    val snippet = if (trimmedQuery.isNotEmpty()) contentSnippets[item.id] else null
                    var menuExpanded by remember(item.id) { mutableStateOf(false) }

                    NavigationDrawerItem(
                        label = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (isPinned) {
                                        Icon(
                                            imageVector = Icons.Default.PushPin,
                                            contentDescription = "已置顶",
                                            tint = MaterialTheme.colorScheme.primary,
                                            modifier = Modifier.size(13.dp),
                                        )
                                    }
                                    Text(
                                        text = if (item.agentMode) "Agent" else "对话",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.agentMode) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
                                    Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                if (!snippet.isNullOrBlank()) {
                                    Text(
                                        text = buildHighlightedSnippet(snippet, trimmedQuery, highlightFg, highlightBg),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        },
                        selected = item.id == activeConversationId,
                        onClick = { onSelect(item.id) },
                        badge = {
                            Box {
                                IconButton(onClick = { menuExpanded = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "会话操作", modifier = Modifier.size(18.dp))
                                }
                                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                                    DrawerActionItem(if (isPinned) "取消置顶" else "置顶会话", Icons.Default.PushPin) {
                                        menuExpanded = false
                                        onTogglePin(item.id)
                                    }
                                    DrawerActionItem("重命名", Icons.Default.Edit) {
                                        menuExpanded = false
                                        renamingTarget = item
                                    }
                                    DrawerActionItem("复制 Markdown", Icons.Default.ContentCopy) {
                                        menuExpanded = false
                                        onCopyMarkdown(item.id)
                                    }
                                    DrawerActionItem("分享 Markdown", Icons.Default.Share) {
                                        menuExpanded = false
                                        onShareMarkdown(item.id)
                                    }
                                    DrawerActionItem("导出 JSON", Icons.Default.DataObject) {
                                        menuExpanded = false
                                        onExportJson(item.id)
                                    }
                                    HorizontalDivider()
                                    DrawerActionItem("删除会话", Icons.Default.DeleteOutline, destructive = true) {
                                        menuExpanded = false
                                        deletingTarget = item
                                    }
                                }
                            }
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }

    renamingTarget?.let { target ->
        RenameConversationDialog(
            initialTitle = target.title,
            onConfirm = { newTitle ->
                renamingTarget = null
                onRename(target.id, newTitle)
            },
            onDismiss = { renamingTarget = null },
        )
    }

    deletingTarget?.let { victim ->
        ConfirmDeleteDialog(
            title = "确认删除会话？",
            message = "将永久删除「${victim.title}」的所有消息、检查点快照与待办记录，且不可恢复。",
            onConfirm = {
                deletingTarget = null
                onDelete(victim.id)
            },
            onDismiss = { deletingTarget = null },
        )
    }
}

@Composable
private fun DrawerActionItem(
    label: String,
    icon: ImageVector,
    destructive: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified
    DropdownMenuItem(
        text = { Text(label, color = tint) },
        leadingIcon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (destructive) tint else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        },
        onClick = onClick,
    )
}

private fun buildHighlightedSnippet(
    snippet: String,
    query: String,
    highlightFg: Color,
    highlightBg: Color,
): AnnotatedString {
    if (query.isEmpty()) return AnnotatedString(snippet)
    return buildAnnotatedString {
        append(snippet)
        val style = SpanStyle(color = highlightFg, background = highlightBg, fontWeight = FontWeight.SemiBold)
        var startIndex = 0
        while (startIndex < snippet.length) {
            val found = snippet.indexOf(query, startIndex = startIndex, ignoreCase = true)
            if (found < 0) break
            val end = (found + query.length).coerceAtMost(snippet.length)
            if (end > found) addStyle(style, start = found, end = end)
            startIndex = maxOf(found + 1, end)
        }
    }
}

@Composable
private fun RenameConversationDialog(
    initialTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var titleDraft by remember(initialTitle) { mutableStateOf(initialTitle) }
    val trimmed = titleDraft.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名会话") },
        text = {
            OutlinedTextField(
                value = titleDraft,
                onValueChange = { if (it.length <= 48) titleDraft = it },
                label = { Text("会话标题") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(trimmed) }, enabled = trimmed.isNotEmpty()) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
