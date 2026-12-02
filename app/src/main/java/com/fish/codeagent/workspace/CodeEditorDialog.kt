package com.fish.codeagent.workspace

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SensitiveFileGuard
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.StatusBadgeChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val CODE_BG = Color(0xFF0B1120)
private val GUTTER_BG = Color(0xFF111827)
private val GUTTER_TEXT = Color(0xFF64748B)
private val CODE_FG = Color(0xFFE2E8F0)
private val CURSOR_COLOR = Color(0xFF38BDF8)

@Composable
fun CodeEditorDialog(
    workspaceManager: WorkspaceManager,
    workspaceId: String,
    relativePath: String,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val language = remember(relativePath) { CodeSyntaxHighlighter.detectLanguage(relativePath) }

    var loading by remember(workspaceId, relativePath) { mutableStateOf(true) }
    var snapshot by remember(workspaceId, relativePath) { mutableStateOf<EditableFileSnapshot?>(null) }
    var isSensitive by remember(workspaceId, relativePath) { mutableStateOf(SensitiveFileGuard.isSensitiveRelativePath(relativePath)) }
    var savedContent by remember(workspaceId, relativePath) { mutableStateOf("") }
    var draftContent by remember(workspaceId, relativePath) { mutableStateOf("") }
    var isEditing by remember(workspaceId, relativePath) { mutableStateOf(false) }
    var isSaving by remember(workspaceId, relativePath) { mutableStateOf(false) }
    var errorMsg by remember(workspaceId, relativePath) { mutableStateOf<String?>(null) }
    var showDiscardDialog by remember(workspaceId, relativePath) { mutableStateOf(false) }
    var showSensitiveSaveConfirm by remember(workspaceId, relativePath) { mutableStateOf(false) }

    LaunchedEffect(workspaceId, relativePath) {
        loading = true
        errorMsg = null
        val loaded = withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching {
                val snap = workspaceManager.readFileForEditor(workspaceId, relativePath)
                val sensitiveGuard = WorkspacePathGuard(
                    workspaceHostDir = workspaceManager.hostDirFor(workspaceId),
                    workspaceGuestPath = workspaceManager.guestPathFor(workspaceId),
                    protectSensitiveFiles = true,
                )
                val sensitive = SensitiveFileGuard.isSensitiveRelativePath(snap.relativePath) ||
                    sensitiveGuard.isSensitiveProtected(File(sensitiveGuard.rootDir(), snap.relativePath))
                snap to sensitive
            }
        }
        loading = false
        loaded.fold(
            onSuccess = { (snap, sensitive) ->
                snapshot = snap
                isSensitive = sensitive
                savedContent = snap.content
                draftContent = snap.content
            },
            onFailure = { errorMsg = it.message ?: "读取文件失败" },
        )
    }

    val currentSnapshot = snapshot
    val hasUnsavedChanges = draftContent != savedContent
    val canEdit = currentSnapshot != null && !currentSnapshot.isBinary && !currentSnapshot.isTruncated
    val lineCount = remember(draftContent) { if (draftContent.isEmpty()) 1 else draftContent.count { it == '\n' } + 1 }
    val lineNumbersText by produceState("1", lineCount) {
        value = if (lineCount <= 400) (1..lineCount).joinToString("\n")
        else withContext(Dispatchers.Default) { (1..lineCount).joinToString("\n") }
    }
    val highlightedText by produceState<AnnotatedString?>(null, draftContent, language, isEditing) {
        value = if (isEditing) null else withContext(Dispatchers.Default) { CodeSyntaxHighlighter.highlight(draftContent, language) }
    }

    fun performSave() {
        val contentToSave = draftContent
        scope.launch {
            isSaving = true
            errorMsg = null
            val res = try {
                withContext(Dispatchers.IO) { workspaceManager.writeFileAtomically(workspaceId, relativePath, contentToSave) }
            } finally {
                isSaving = false
            }
            res.fold(
                onSuccess = {
                    savedContent = contentToSave
                    isEditing = false
                    onSaved()
                },
                onFailure = { errorMsg = "保存失败：${it.message}" },
            )
        }
    }

    fun requestClose() = if (hasUnsavedChanges) showDiscardDialog = true else onDismiss()

    Dialog(onDismissRequest = { if (!isSaving) requestClose() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 4.dp,
            modifier = Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.84f),
        ) {
            Column(modifier = Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = currentSnapshot?.relativePath ?: relativePath,
                                style = MaterialTheme.typography.titleSmall,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false),
                            )
                            StatusBadgeChip(
                                text = language.badge,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.primary,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                horizontalPadding = 5.dp,
                            )
                        }
                        Text(
                            text = "$lineCount 行 · ${draftContent.length} 字符${if (hasUnsavedChanges) " · 未保存" else ""}",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasUnsavedChanges) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (canEdit) {
                        OutlinedButton(onClick = { isEditing = !isEditing }, enabled = !isSaving, shape = RoundedCornerShape(8.dp)) {
                            Icon(
                                imageVector = if (isEditing) Icons.Default.Visibility else Icons.Default.Edit,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(if (isEditing) "预览" else "编辑", fontSize = 12.sp, modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                }

                if (isSensitive) ManagerErrorBanner("敏感文件提醒：该文件可能包含密钥或凭据，编辑保存请谨慎。")
                if (currentSnapshot?.isTruncated == true) {
                    Text(
                        "文件超过 ${WorkspaceManager.MAX_EDITABLE_BYTES / 1024} KB，仅提供语法高亮只读预览。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                Box(modifier = Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(CODE_BG)) {
                    when {
                        loading -> CircularProgressIndicator(modifier = Modifier.align(Alignment.Center).size(28.dp))
                        currentSnapshot?.isBinary == true -> Text(
                            "[二进制文件，无法文本预览或编辑（${currentSnapshot.sizeBytes} 字节）]",
                            color = CODE_FG, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(14.dp),
                        )
                        else -> {
                            val codeStyle = TextStyle(color = CODE_FG, fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp)
                            val gutterWidth = when {
                                lineCount >= 1000 -> 44.dp
                                lineCount >= 100 -> 36.dp
                                else -> 30.dp
                            }
                            Row(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                                Box(modifier = Modifier.width(gutterWidth).background(GUTTER_BG).padding(horizontal = 6.dp, vertical = 10.dp)) {
                                    Text(
                                        text = lineNumbersText,
                                        style = codeStyle.copy(color = GUTTER_TEXT, textAlign = TextAlign.End),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = 10.dp, vertical = 10.dp),
                                ) {
                                    if (isEditing) {
                                        BasicTextField(
                                            value = draftContent,
                                            onValueChange = { if (!isSaving) draftContent = it },
                                            readOnly = isSaving,
                                            textStyle = codeStyle,
                                            cursorBrush = SolidColor(CURSOR_COLOR),
                                            modifier = Modifier.widthIn(min = 320.dp),
                                        )
                                    } else {
                                        SelectionContainer {
                                            Text(
                                                text = highlightedText ?: AnnotatedString(draftContent),
                                                style = codeStyle,
                                                softWrap = false,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = ::requestClose, enabled = !isSaving) { Text(if (hasUnsavedChanges) "取消" else "关闭") }
                    if (isEditing || hasUnsavedChanges) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { if (isSensitive) showSensitiveSaveConfirm = true else performSave() },
                            enabled = hasUnsavedChanges && !isSaving,
                            shape = RoundedCornerShape(8.dp),
                        ) {
                            if (isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                            } else {
                                Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(15.dp))
                            }
                            Text(if (isSaving) "保存中..." else "保存", modifier = Modifier.padding(start = 5.dp))
                        }
                    }
                }
            }
        }
    }

    if (showDiscardDialog) {
        ConfirmDeleteDialog(
            title = "放弃未保存的修改？",
            message = "文件 $relativePath 有尚未保存的改动，关闭后将丢失。",
            confirmLabel = "放弃并关闭",
            dismissLabel = "继续编辑",
            onDismiss = { showDiscardDialog = false },
            onConfirm = {
                showDiscardDialog = false
                onDismiss()
            },
        )
    }

    if (showSensitiveSaveConfirm) {
        ConfirmDeleteDialog(
            title = "确认保存敏感文件？",
            message = "即将覆写受保护文件 $relativePath。请确认内容无误后再保存。",
            confirmLabel = "确认保存",
            busy = isSaving,
            onDismiss = { showSensitiveSaveConfirm = false },
            onConfirm = {
                showSensitiveSaveConfirm = false
                performSave()
            },
        )
    }
}
