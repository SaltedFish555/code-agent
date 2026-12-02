package com.fish.codeagent.chat.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.SaveAlt
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fish.codeagent.chat.ChatViewModel
import com.fish.codeagent.chat.SessionTransferHelper
import com.fish.codeagent.common.SafeFileIo

internal data class SessionJsonExportPayload(val title: String, val jsonText: String)

internal data class SessionTransferActions(
    val saveJsonToDocument: (title: String, jsonText: String) -> Unit,
    val openJsonDocument: () -> Unit,
)

@Composable
internal fun rememberSessionTransferActions(
    viewModel: ChatViewModel,
    onImported: (Long) -> Unit,
): SessionTransferActions {
    val context = LocalContext.current
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) viewModel.clearPendingJsonSave() else viewModel.writeStagedJsonToUri(context, uri)
    }
    val openLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.importConversationJsonFromUri(context, uri, onImported)
    }
    return remember(viewModel, saveLauncher, openLauncher) {
        SessionTransferActions(
            saveJsonToDocument = { title, jsonText ->
                viewModel.stagePendingJsonSave(jsonText)
                SafeFileIo.safeRunCatching { saveLauncher.launch(SessionTransferHelper.sanitizeFileName(title)) }
                    .onFailure {
                        viewModel.clearPendingJsonSave()
                        viewModel.showToast("无法打开文件保存器：${it.message}")
                    }
            },
            openJsonDocument = {
                SafeFileIo.safeRunCatching { openLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                    .onFailure { viewModel.showToast("无法打开文件选择器：${it.message}") }
            },
        )
    }
}

@Composable
internal fun SessionJsonExportDialog(
    payload: SessionJsonExportPayload,
    onSaveToFile: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出会话 (JSON)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "会话「${payload.title}」已打包为标准 JSON 会话包（${payload.jsonText.length} 字符），可用于备份或跨设备导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TransferActionButton("保存为 .json 文件", Icons.Default.SaveAlt, Modifier.fillMaxWidth()) {
                    onDismiss()
                    onSaveToFile()
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TransferActionButton("复制", Icons.Default.ContentCopy, Modifier.weight(1f)) {
                        onDismiss()
                        onCopy()
                    }
                    TransferActionButton("分享", Icons.Default.Share, Modifier.weight(1f)) {
                        onDismiss()
                        onShare()
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}

@Composable
internal fun SessionJsonImportDialog(
    onPickFile: () -> Unit,
    onImportJson: (String) -> Unit,
    onToast: (String) -> Unit = {},
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var draftJson by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导入会话 (JSON)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "从本地 .json 会话包文件导入，或直接粘贴 JSON 内容，将创建为一个全新的独立会话。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TransferActionButton("选择文件", Icons.Default.FileOpen, Modifier.weight(1f)) {
                        onDismiss()
                        onPickFile()
                    }
                    TransferActionButton("粘贴剪贴板", Icons.Default.ContentPaste, Modifier.weight(1f)) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clip = SafeFileIo.safeRunCatching {
                            cm?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                        }.getOrNull()
                        when {
                            clip.isNullOrBlank() -> onToast("剪贴板为空")
                            clip.length > SessionTransferHelper.MAX_IMPORT_CHARS -> onToast("剪贴板内容过大，请改用「选择文件」导入")
                            else -> draftJson = clip
                        }
                    }
                }
                OutlinedTextField(
                    value = draftJson,
                    onValueChange = { draftJson = it },
                    label = { Text("会话 JSON 内容") },
                    placeholder = { Text("{\"schemaVersion\": 1, ...}") },
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = draftJson.isNotBlank(),
                onClick = {
                    val payload = draftJson
                    onDismiss()
                    onImportJson(payload)
                },
            ) { Text("确认导入") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun TransferActionButton(label: String, icon: ImageVector, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
        Text(label, modifier = Modifier.padding(start = 4.dp))
    }
}
