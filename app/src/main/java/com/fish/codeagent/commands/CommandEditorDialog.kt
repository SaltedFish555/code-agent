package com.fish.codeagent.commands

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun CommandEditorDialog(
    commandStore: CustomCommandStore,
    existingCommand: CustomCommand?,
    workspaceId: String?,
    workspaceHostDir: File?,
    onSaved: (CustomCommand) -> Unit,
    onDeleted: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val isEditing = existingCommand != null
    val canSaveProject = workspaceHostDir != null

    var targetScope by remember(existingCommand) {
        mutableStateOf(existingCommand?.scope ?: if (canSaveProject) CommandScope.PROJECT else CommandScope.GLOBAL)
    }
    var nameInput by remember(existingCommand) { mutableStateOf(existingCommand?.name.orEmpty()) }
    var description by remember(existingCommand) { mutableStateOf(existingCommand?.description.orEmpty()) }
    var argumentHint by remember(existingCommand) { mutableStateOf(existingCommand?.argumentHint.orEmpty()) }
    var selectedMode by remember(existingCommand) { mutableStateOf(existingCommand?.mode) }
    var template by remember(existingCommand) { mutableStateOf(existingCommand?.template.orEmpty()) }
    var busy by remember(existingCommand) { mutableStateOf(false) }
    var errorMsg by remember(existingCommand) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(existingCommand) { mutableStateOf(false) }

    val validatedNameResult = remember(nameInput, existingCommand) {
        existingCommand?.let { Result.success(it.name) } ?: CustomCommandParser.validateCommandNameForStorage(nameInput)
    }
    val validatedName = validatedNameResult.getOrNull()
    val isReservedName = remember(validatedName) { validatedName != null && CustomCommandStore.isReservedCommand(validatedName) }
    val relativePathHint = remember(validatedName, targetScope) {
        validatedName?.let {
            val prefix = if (targetScope == CommandScope.PROJECT) ".codeagent/commands" else "commands"
            "$prefix/${CustomCommandParser.toRelativeFilePath(it)} -> /$it"
        }
    }
    val canSubmit = validatedName != null && !isReservedName && description.isNotBlank() && template.isNotBlank()

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            if (existingCommand != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "编辑 /${existingCommand.name}",
                        style = MaterialTheme.typography.titleMedium,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                    )
                    CommandScopeBadge(existingCommand.scope)
                }
            } else {
                Text("新建自定义斜杠命令", style = MaterialTheme.typography.titleMedium)
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isEditing) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (canSaveProject) {
                            FilterChip(
                                selected = targetScope == CommandScope.PROJECT,
                                onClick = { targetScope = CommandScope.PROJECT },
                                label = { Text("项目（${workspaceId ?: "当前"}）") },
                            )
                        }
                        FilterChip(
                            selected = targetScope == CommandScope.GLOBAL,
                            onClick = { targetScope = CommandScope.GLOBAL },
                            label = { Text("全局（所有项目）") },
                        )
                    }
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = {
                            nameInput = it
                            errorMsg = null
                        },
                        label = { Text("命令名称（如 fix-lint 或 git:pr）") },
                        supportingText = {
                            when {
                                nameInput.isBlank() -> Text("支持一级命名空间：git/pr 或 git:pr")
                                isReservedName -> Text("/$validatedName 为系统保留指令，不可覆盖", color = MaterialTheme.colorScheme.error)
                                validatedNameResult.isFailure -> Text(
                                    text = validatedNameResult.exceptionOrNull()?.message ?: "名称无效",
                                    color = MaterialTheme.colorScheme.error,
                                )
                                relativePathHint != null -> Text(relativePathHint, fontFamily = FontFamily.Monospace)
                            }
                        },
                        isError = nameInput.isNotBlank() && (validatedNameResult.isFailure || isReservedName),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                OutlinedTextField(
                    value = description,
                    onValueChange = {
                        description = it
                        errorMsg = null
                    },
                    label = { Text("命令描述（description）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = argumentHint,
                    onValueChange = { argumentHint = it },
                    label = { Text("参数提示（可选，如 <文件路径> <问题>）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "执行模式（frontmatter mode）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        FilterChip(selected = selectedMode == null, onClick = { selectedMode = null }, label = { Text("默认") })
                        CommandMode.entries.forEach { mode ->
                            FilterChip(selected = selectedMode == mode, onClick = { selectedMode = mode }, label = { Text(mode.displayName) })
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf("\$ARGUMENTS", "\$1", "\$2").forEach { token ->
                        OutlinedButton(
                            onClick = {
                                template = if (template.isEmpty() || template.endsWith("\n") || template.endsWith(" ")) {
                                    template + token
                                } else {
                                    "$template $token"
                                }
                            },
                        ) { Text("+$token", fontFamily = FontFamily.Monospace) }
                    }
                }

                OutlinedTextField(
                    value = template,
                    onValueChange = {
                        template = it
                        errorMsg = null
                    },
                    label = { Text("提示词模板正文（Markdown）") },
                    supportingText = { Text("未包含占位符时，用户输入的参数会自动追加到末尾。") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 240.dp),
                )
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && canSubmit,
                onClick = {
                    val saveName = validatedName ?: return@TextButton
                    val saveScope = targetScope
                    val saveDesc = description
                    val saveTpl = template
                    val saveHint = argumentHint
                    val saveMode = selectedMode
                    coroutineScope.launch {
                        busy = true
                        errorMsg = null
                        val res = try {
                            withContext(Dispatchers.IO) {
                                commandStore.saveCommand(
                                    scope = saveScope,
                                    name = saveName,
                                    description = saveDesc,
                                    template = saveTpl,
                                    argumentHint = saveHint,
                                    mode = saveMode,
                                    workspaceHostDir = workspaceHostDir,
                                    previousSourcePath = existingCommand?.sourcePath,
                                )
                            }
                        } finally {
                            busy = false
                        }
                        res.fold(onSuccess = onSaved, onFailure = { errorMsg = it.message ?: "保存失败" })
                    }
                },
            ) { Text(if (busy) "保存中..." else if (isEditing) "保存" else "创建") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (isEditing) {
                    TextButton(enabled = !busy, onClick = { confirmDelete = true }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                }
                TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }
            }
        },
    )

    if (confirmDelete && existingCommand != null) {
        ConfirmDeleteDialog(
            title = "删除命令 /${existingCommand.name}？",
            message = "将删除该${existingCommand.scope.displayName}命令的 Markdown 文件。若存在更低优先级同名命令（如内置模板），将自动恢复生效。",
            busy = busy,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                coroutineScope.launch {
                    busy = true
                    val res = try {
                        withContext(Dispatchers.IO) { commandStore.deleteCommand(existingCommand, workspaceHostDir) }
                    } finally { busy = false }
                    res.fold(onSuccess = { onDeleted(existingCommand.name) }, onFailure = { errorMsg = it.message ?: "删除失败" })
                }
            },
        )
    }
}
