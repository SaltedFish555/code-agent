package com.fish.codeagent.commands

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.StatusBadgeChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CommandPreviewDialog(
    command: CustomCommand,
    commandStore: CustomCommandStore,
    onInsertCommand: ((String) -> Unit)?,
    onEdit: (() -> Unit)?,
    onCopiedToGlobal: (CustomCommand) -> Unit,
    onDismiss: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    var testArgs by remember(command.name, command.scope) { mutableStateOf("") }
    var copying by remember(command.name, command.scope) { mutableStateOf(false) }
    var errorMsg by remember(command.name, command.scope) { mutableStateOf<String?>(null) }
    val renderedPreview = remember(command.template, testArgs) { CustomCommandExpander.expand(command.template, testArgs) }

    AlertDialog(
        onDismissRequest = { if (!copying) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "/${command.name}",
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                CommandScopeBadge(command.scope)
                command.mode?.let { CommandModeBadge(it) }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(command.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (command.argumentHint.isNotBlank()) {
                    Text(
                        text = "参数提示：${command.argumentHint}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = testArgs,
                    onValueChange = { testArgs = it },
                    label = { Text("测试参数（实时预览模板展开结果）") },
                    placeholder = { Text(command.argumentHint.ifBlank { "例如：\"LoginViewModel.kt\" 检查空指针" }) },
                    singleLine = true,
                    enabled = !copying,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("展开后提示词预览", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = renderedPreview.ifBlank { "(模板为空)" },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(10.dp),
                    )
                }
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onInsertCommand != null && command.enabled) {
                        OutlinedButton(
                            enabled = !copying,
                            onClick = {
                                val trimmedArgs = testArgs.trim()
                                onInsertCommand(if (trimmedArgs.isEmpty()) "/${command.name} " else "/${command.name} $trimmedArgs")
                            },
                        ) { Text("填入输入框") }
                    }
                    if (!command.isEditable) {
                        OutlinedButton(
                            enabled = !copying,
                            onClick = {
                                coroutineScope.launch {
                                    copying = true
                                    errorMsg = null
                                    val res = try {
                                        withContext(Dispatchers.IO) { commandStore.copyToGlobal(command) }
                                    } finally {
                                        copying = false
                                    }
                                    res.fold(onSuccess = onCopiedToGlobal, onFailure = { errorMsg = it.message ?: "复制失败" })
                                }
                            },
                        ) { Text(if (copying) "复制中..." else "复制到全局自定义") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !copying, onClick = onEdit ?: onDismiss) { Text(if (onEdit != null) "编辑" else "关闭") }
        },
        dismissButton = {
            if (onEdit != null) TextButton(enabled = !copying, onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
fun CommandTypeBadge() = StatusBadgeChip(
    text = "CMD",
    fontFamily = FontFamily.Monospace,
    fontWeight = FontWeight.SemiBold,
    horizontalPadding = 5.dp,
)

@Composable
fun CommandScopeBadge(scope: CommandScope) {
    val (bg, fg) = when (scope) {
        CommandScope.PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        CommandScope.PROJECT_CLAUDE -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        CommandScope.GLOBAL -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        CommandScope.BUILTIN -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    StatusBadgeChip(scope.displayName, containerColor = bg, contentColor = fg, fontSize = 10.5.sp)
}

@Composable
fun CommandModeBadge(mode: CommandMode) {
    val (bg, fg) = when (mode) {
        CommandMode.GOAL -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        CommandMode.PLAN -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        CommandMode.AGENT -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    StatusBadgeChip(mode.displayName, containerColor = bg, contentColor = fg, fontWeight = FontWeight.SemiBold, horizontalPadding = 5.dp)
}

@Composable
internal fun CommandTagBadge(text: String) = StatusBadgeChip(text, fontWeight = FontWeight.Normal, horizontalPadding = 5.dp)
