package com.fish.codeagent.memory

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.StatusBadgeChip
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryEditorDialog(
    initial: MemoryEntry?,
    hasProjectWorkspace: Boolean,
    workspaceId: String,
    isSaving: Boolean = false,
    errorMsg: String? = null,
    onSave: (name: String, description: String, type: MemoryType, scope: MemoryScope, content: String) -> Unit,
    onRequestDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name.orEmpty()) }
    var description by remember(initial?.id) { mutableStateOf(initial?.description.orEmpty()) }
    var type by remember(initial?.id) { mutableStateOf(initial?.type ?: MemoryType.FEEDBACK) }
    var scope by remember(initial?.id) {
        mutableStateOf(initial?.scope ?: if (hasProjectWorkspace) type.defaultScope else MemoryScope.GLOBAL)
    }
    var userPickedScope by remember(initial?.id) { mutableStateOf(initial != null) }
    var content by remember(initial?.id) { mutableStateOf(initial?.content.orEmpty()) }

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        title = { Text(if (initial == null) "新建持久化记忆" else "编辑记忆", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("记忆类型", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    MemoryType.entries.forEach { candidate ->
                        FilterChip(
                            selected = type == candidate,
                            onClick = {
                                type = candidate
                                if (!userPickedScope) scope = if (hasProjectWorkspace) candidate.defaultScope else MemoryScope.GLOBAL
                            },
                            label = { Text(candidate.displayName) },
                        )
                    }
                }
                Text(type.hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("作用范围", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = scope == MemoryScope.GLOBAL,
                        onClick = {
                            scope = MemoryScope.GLOBAL
                            userPickedScope = true
                        },
                        label = { Text("全局") },
                    )
                    if (hasProjectWorkspace) {
                        FilterChip(
                            selected = scope == MemoryScope.PROJECT,
                            onClick = {
                                scope = MemoryScope.PROJECT
                                userPickedScope = true
                            },
                            label = { Text("项目 · $workspaceId") },
                        )
                    }
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("标题 / 标识") },
                    placeholder = { Text("例如：简洁中文回复 / release-freeze") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("一句话摘要（写入 MEMORY.md 索引）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("记忆正文（Markdown）") },
                    placeholder = { Text("记录偏好、规则或项目决策，切勿保存 API Key 或密码...") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 220.dp),
                )
                initial?.let { existing ->
                    Text(
                        text = "文件：${existing.fileName} · ID：${existing.id}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                errorMsg?.takeIf { it.isNotBlank() }?.let { err ->
                    Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isSaving && name.isNotBlank() && content.isNotBlank(),
                onClick = { onSave(name, description, type, scope, content) },
            ) {
                Text(if (isSaving) "保存中..." else "保存")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                onRequestDelete?.let {
                    TextButton(enabled = !isSaving, onClick = it) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
                TextButton(enabled = !isSaving, onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
internal fun MemoryIndexDialog(
    workspaceId: String,
    globalIndex: String,
    projectIndex: String,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("MEMORY.md 自动索引", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                IndexPreviewBlock("全局 · memories/global/MEMORY.md", globalIndex.ifBlank { "（尚未生成全局索引）" })
                IndexPreviewBlock("项目「$workspaceId」· .codeagent/memory/MEMORY.md", projectIndex.ifBlank { "（当前项目尚未生成索引）" })
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
private fun IndexPreviewBlock(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.labelMedium, fontFamily = FontFamily.Monospace)
        Box(
            modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                .clip(RoundedCornerShape(8.dp)).background(Color(0xFF0F172A))
                .verticalScroll(rememberScrollState()).padding(8.dp),
        ) {
            Text(body, color = Color(0xFFE2E8F0), fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 16.sp)
        }
    }
}

@Composable
internal fun MemoryEntryCard(entry: MemoryEntry, onClick: () -> Unit, onDelete: () -> Unit) {
    val (badgeBg, badgeFg) = typeBadgeColors(entry.type)
    ManagerItemCard(onClick = onClick) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatusBadgeChip(entry.type.displayName, containerColor = badgeBg, contentColor = badgeFg, fontSize = 11.sp)
                    StatusBadgeChip(
                        entry.scope.displayName,
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 11.sp,
                    )
                    Text(
                        text = formatUpdatedDate(entry.updatedAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                    Icon(
                        imageVector = Icons.Default.DeleteOutline,
                        contentDescription = "删除记忆",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(17.dp),
                    )
                }
            }
            Text(
                text = entry.name,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.description.isNotBlank()) {
                Text(
                    text = entry.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = entry.content,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun typeBadgeColors(type: MemoryType): Pair<Color, Color> = when (type) {
    MemoryType.FEEDBACK -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
    MemoryType.USER -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
    MemoryType.PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
    MemoryType.REFERENCE -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
}

private val UPDATED_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MM-dd HH:mm", Locale.US)

private fun formatUpdatedDate(epochMs: Long): String =
    if (epochMs <= 0L) "" else UPDATED_DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
