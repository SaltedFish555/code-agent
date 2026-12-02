package com.fish.codeagent.chat.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.CallSplit
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Compress
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.goal.GoalAuditDividerCard
import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.hooks.HookEngine

@Composable
fun MessageItem(
    message: MessageEntity,
    isBusy: Boolean = false,
    onEditUserMessage: ((MessageEntity) -> Unit)? = null,
    onRegenerateAssistant: ((MessageEntity) -> Unit)? = null,
    onForkFromMessage: ((MessageEntity) -> Unit)? = null,
) {
    when (message.role) {
        MessageRole.USER -> when {
            GoalPromptPolicy.isSelfAuditMessage(message.content) -> GoalAuditDividerCard(messageContent = message.content)
            HookEngine.isStopHookAuditMessage(message.content) -> StopHookAuditDividerCard(message)
            else -> UserBubble(
                message = message,
                isBusy = isBusy,
                onEdit = onEditUserMessage?.let { cb -> { cb(message) } },
                onFork = onForkFromMessage?.let { cb -> { cb(message) } },
            )
        }
        MessageRole.TOOL -> ToolCallCard(message)
        MessageRole.COMPACT -> CompactDividerCard(message)
        else -> {
            val toolOnlyFinished = message.toolCallsJson.isNotBlank() &&
                message.content.isBlank() &&
                message.reasoning.isBlank() &&
                message.status == MessageStatus.DONE
            if (!toolOnlyFinished) {
                AssistantMessageBlock(
                    message = message,
                    isBusy = isBusy,
                    onRegenerate = onRegenerateAssistant?.let { cb -> { cb(message) } },
                    onFork = onForkFromMessage?.let { cb -> { cb(message) } },
                )
            }
        }
    }
}

@Composable
private fun UserBubble(message: MessageEntity, isBusy: Boolean, onEdit: (() -> Unit)?, onFork: (() -> Unit)?) {
    val context = LocalContext.current
    val imagePaths = remember(message.attachmentsJson) { ImageAttachmentHelper.decodePathsJson(message.attachmentsJson) }
    var previewPath by remember(message.id) { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)),
            shape = RoundedCornerShape(16.dp, 16.dp, 4.dp, 16.dp),
            modifier = Modifier.widthIn(max = 316.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (imagePaths.isNotEmpty()) {
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        imagePaths.forEach { path -> LocalImageThumbnail(path = path, size = 76.dp, onClick = { previewPath = path }) }
                    }
                }
                if (message.content.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            text = message.content,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
        if (!isBusy) {
            Row(
                modifier = Modifier.padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (message.content.isNotBlank()) {
                    MessageActionIcon(Icons.Default.ContentCopy, "复制", 24.dp, 13.dp) {
                        copyWithToast(context, message.content, "内容已复制")
                    }
                }
                onEdit?.let { MessageActionIcon(Icons.Default.Edit, "编辑并重发", 24.dp, 13.dp, it) }
                onFork?.let { MessageActionIcon(Icons.AutoMirrored.Filled.CallSplit, "从此处分叉新会话", 24.dp, 13.dp, it) }
            }
        }
    }
    previewPath?.let { ImagePreviewDialog(path = it, onDismiss = { previewPath = null }) }
}

@Composable
private fun AssistantMessageBlock(message: MessageEntity, isBusy: Boolean, onRegenerate: (() -> Unit)?, onFork: (() -> Unit)?) {
    val context = LocalContext.current
    var showReasoning by remember(message.id) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.reasoning.isNotBlank()) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { showReasoning = !showReasoning }
                        .padding(vertical = 2.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.AutoAwesome,
                        contentDescription = null,
                        modifier = Modifier.size(13.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val thinkingLabel = if (message.status == MessageStatus.STREAMING && message.content.isBlank()) {
                        "正在思考..."
                    } else {
                        "思考了 ${message.reasoning.length} 字"
                    }
                    Text(
                        text = thinkingLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = if (showReasoning) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (showReasoning) {
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(start = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.width(2.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
                        SelectionContainer {
                            Text(
                                text = message.reasoning,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (message.status == MessageStatus.ERROR) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f)),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = message.content,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
                if (!isBusy && onRegenerate != null) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onRegenerate) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(14.dp))
                            Text("重新生成", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxWidth()) {
                val renderedContent = remember(message.content) { GoalPromptPolicy.stripCompletionMarker(message.content) }
                if (renderedContent.isNotBlank()) {
                    SelectionContainer {
                        RichMarkdownContent(markdown = renderedContent, onCopyCode = { copyWithToast(context, it, "代码已复制") })
                    }
                } else if (message.status == MessageStatus.STREAMING) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.padding(vertical = 4.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                        Text("正在生成...", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (message.content.isNotBlank() || message.status == MessageStatus.STOPPED) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = when (message.status) {
                                MessageStatus.STREAMING -> "生成中..."
                                MessageStatus.STOPPED -> "已停止生成"
                                else -> ""
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (message.status != MessageStatus.STREAMING) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (!isBusy && onRegenerate != null) {
                                    MessageActionIcon(Icons.Default.Refresh, "重新生成", 26.dp, 14.dp, onRegenerate)
                                }
                                if (!isBusy && onFork != null) {
                                    MessageActionIcon(Icons.AutoMirrored.Filled.CallSplit, "从此处分叉新会话", 26.dp, 14.dp, onFork)
                                }
                                if (renderedContent.isNotBlank()) {
                                    MessageActionIcon(Icons.Default.ContentCopy, "复制", 26.dp, 14.dp) {
                                        copyWithToast(context, renderedContent, "内容已复制")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageActionIcon(icon: ImageVector, description: String, buttonSize: Dp, iconSize: Dp, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(buttonSize)) {
        Icon(icon, contentDescription = description, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(iconSize))
    }
}

@Composable
internal fun CompactDividerCard(message: MessageEntity) {
    SystemAuditDividerChip(
        key = message.id,
        icon = Icons.Default.Compress,
        iconTint = MaterialTheme.colorScheme.primary,
        headline = message.content.lineSequence().firstOrNull()?.trim().orEmpty().ifBlank { "已压缩早期上下文" },
        dialogTitle = "上下文压缩摘要",
        detailBody = message.content.substringAfter("\n\n", "").trim(),
    )
}

@Composable
internal fun StopHookAuditDividerCard(message: MessageEntity) {
    val cleanedLines = remember(message.content) {
        message.content.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("<!--") }
    }
    SystemAuditDividerChip(
        key = message.id,
        icon = Icons.Default.Shield,
        iconTint = MaterialTheme.colorScheme.tertiary,
        headline = cleanedLines.firstOrNull()?.removePrefix("[")?.removeSuffix("]")?.take(36)?.ifBlank { null } ?: "Stop Hook 拦截复核",
        dialogTitle = "Stop Hook 复核详情",
        detailBody = cleanedLines.joinToString("\n"),
    )
}

@Composable
private fun SystemAuditDividerChip(
    key: Long,
    icon: ImageVector,
    iconTint: Color,
    headline: String,
    dialogTitle: String,
    detailBody: String,
) {
    var showDetail by remember(key) { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier.clickable(enabled = detailBody.isNotBlank()) { showDetail = true },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(13.dp), tint = iconTint)
                Text(headline, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        HorizontalDivider(modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }

    if (showDetail && detailBody.isNotBlank()) {
        AlertDialog(
            onDismissRequest = { showDetail = false },
            title = { Text(dialogTitle, style = MaterialTheme.typography.titleMedium) },
            text = {
                Box(modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    SelectionContainer { Text(detailBody, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(onClick = { showDetail = false }) { Text("关闭") } },
        )
    }
}

private fun copyWithToast(context: Context, text: String, toast: String) {
    val msg = when {
        text.length > MAX_BINDER_TEXT_CHARS -> "内容过长，无法直接复制到剪贴板"
        copyTextBounded(context, "code-agent", text) -> toast
        else -> "复制失败（剪贴板容量受限）"
    }
    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
}
