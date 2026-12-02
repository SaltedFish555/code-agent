package com.fish.codeagent.permissions

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerErrorBanner
import java.io.File
import java.util.UUID

private val QUICK_TOOL_CHOICES = listOf(
    "run_command", "edit_file", "write_file", "apply_patch",
    "delete_file", "move_file", "read_file", "web_fetch", "mcp__*", "*",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PermissionRuleEditorDialog(
    initialRule: PermissionRule?,
    defaultScope: PermissionScope,
    workspaceId: String?,
    workspaceHostDir: File?,
    onSave: (rule: PermissionRule, previousScope: PermissionScope?) -> Unit,
    onDelete: ((PermissionRule) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val isReadOnly = initialRule?.readOnly == true
    var effect by remember(initialRule) { mutableStateOf(initialRule?.effect ?: PermissionEffect.ALLOW) }
    var scope by remember(initialRule, defaultScope, workspaceHostDir) {
        mutableStateOf(
            when {
                initialRule != null -> initialRule.scope
                defaultScope == PermissionScope.PROJECT && workspaceHostDir != null -> PermissionScope.PROJECT
                else -> PermissionScope.GLOBAL
            },
        )
    }
    var quickSpec by remember(initialRule) { mutableStateOf("") }
    var toolName by remember(initialRule) { mutableStateOf(initialRule?.toolName ?: "run_command") }
    var pattern by remember(initialRule) { mutableStateOf(initialRule?.pattern ?: "*") }
    var note by remember(initialRule) { mutableStateOf(initialRule?.note.orEmpty()) }
    var errorMessage by remember(initialRule) { mutableStateOf<String?>(null) }

    val monoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodySmall.fontSize)
    val previewSpec = remember(toolName, pattern) {
        PermissionSpecCodec.format(toolName.ifBlank { "*" }, pattern.ifBlank { "*" })
    }
    val showWildcardSafetyNotice = effect == PermissionEffect.ALLOW &&
        (toolName.trim() == "*" || pattern.trim() == "*" || pattern.trim() == "**")

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = when {
                    isReadOnly -> "查看只读权限规则"
                    initialRule != null -> "编辑权限规则"
                    else -> "新建权限规则"
                },
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 470.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (initialRule != null && initialRule.readOnly) {
                    RuleReadOnlyNotice(initialRule.sourceLabel, verb = "导入")
                }

                if (!isReadOnly) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedTextField(
                            value = quickSpec,
                            onValueChange = {
                                quickSpec = it
                                errorMessage = null
                            },
                            label = { Text("Claude 简写快填（可选）") },
                            placeholder = { Text("Bash(pytest*) / Edit(src/**)") },
                            singleLine = true,
                            textStyle = monoStyle,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                val parsed = PermissionSpecCodec.parse(quickSpec)
                                if (parsed == null) {
                                    errorMessage = "无法解析简写格式，请使用如 Bash(pytest*) 或 Edit(src/**)"
                                } else {
                                    toolName = parsed.toolName
                                    pattern = parsed.pattern
                                    errorMessage = null
                                }
                            },
                            enabled = quickSpec.isNotBlank(),
                        ) { Text("解析") }
                    }
                }

                Text("规则效果", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PermissionEffect.entries.forEach { item ->
                        FilterChip(
                            selected = effect == item,
                            onClick = { if (!isReadOnly) effect = item },
                            enabled = !isReadOnly,
                            label = { Text(item.displayName) },
                        )
                    }
                }

                RuleEditorScopeChips(
                    isGlobal = scope == PermissionScope.GLOBAL,
                    isProject = scope == PermissionScope.PROJECT,
                    workspaceId = workspaceId,
                    hasWorkspace = workspaceHostDir != null,
                    readOnly = isReadOnly,
                    onSelectGlobal = { scope = PermissionScope.GLOBAL },
                    onSelectProject = { scope = PermissionScope.PROJECT },
                )

                OutlinedTextField(
                    value = toolName,
                    onValueChange = {
                        toolName = it
                        errorMessage = null
                    },
                    label = { Text("目标工具（支持通配符或 | 分隔）") },
                    placeholder = { Text("run_command / edit_file / mcp__* / *") },
                    singleLine = true,
                    enabled = !isReadOnly,
                    textStyle = monoStyle,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (!isReadOnly) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        QUICK_TOOL_CHOICES.forEach { choice ->
                            FilterChip(
                                selected = toolName.trim().equals(choice, ignoreCase = true),
                                onClick = {
                                    toolName = choice
                                    errorMessage = null
                                },
                                label = { Text(choice, fontFamily = FontFamily.Monospace, fontSize = 11.sp) },
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = pattern,
                    onValueChange = {
                        pattern = it
                        errorMessage = null
                    },
                    label = { Text("匹配模式（Glob：* / ** / ?）") },
                    placeholder = { Text("pytest *  /  src/**  /  **/*.lock  /  domain:docs.python.org") },
                    supportingText = { Text("run_command 匹配命令；文件工具匹配相对路径；web_fetch 支持 domain:域名；留空默认为 *") },
                    singleLine = true,
                    enabled = !isReadOnly,
                    textStyle = monoStyle,
                    modifier = Modifier.fillMaxWidth(),
                )

                Surface(
                    color = effectColor(effect).copy(alpha = 0.10f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "预览：${effect.shortLabel}  $previewSpec",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = effectColor(effect),
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }

                if (showWildcardSafetyNotice) {
                    Text(
                        text = "安全提示：通配 ALLOW 仍不会绕过 Plan/只读模式、SensitiveFileGuard、沙箱提权和高危命令（如 rm -rf / git push --force）。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注说明（可选）") },
                    placeholder = { Text("例如：允许自动跑单元测试，或禁止修改锁文件") },
                    enabled = !isReadOnly,
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                errorMessage?.takeIf { it.isNotBlank() }?.let { ManagerErrorBanner(message = it) }
            }
        },
        confirmButton = {
            if (isReadOnly) {
                TextButton(onClick = onDismiss) { Text("关闭") }
            } else {
                TextButton(
                    onClick = {
                        val trimmedTool = toolName.trim()
                        if (trimmedTool.isEmpty()) {
                            errorMessage = "请输入目标工具名称"
                            return@TextButton
                        }
                        val parsedFromTool = if (trimmedTool.contains('(')) PermissionSpecCodec.parse(trimmedTool) else null
                        if (trimmedTool.contains('(') && parsedFromTool == null) {
                            errorMessage = "工具简写格式无效，请检查括号是否成对"
                            return@TextButton
                        }
                        val finalTool = parsedFromTool?.toolName ?: PermissionSpecCodec.canonicalizeToolName(trimmedTool)
                        val finalPattern = parsedFromTool?.pattern ?: PermissionSpecCodec.normalizePattern(finalTool, pattern)
                        val rule = PermissionRule(
                            id = initialRule?.id ?: "perm_${UUID.randomUUID().toString().take(8)}",
                            effect = effect,
                            toolName = finalTool,
                            pattern = finalPattern,
                            note = note.trim(),
                            enabled = initialRule?.enabled ?: true,
                            scope = scope,
                            presetId = initialRule?.presetId,
                        )
                        onSave(rule, initialRule?.scope)
                    },
                ) { Text("保存") }
            }
        },
        dismissButton = {
            RuleEditorDismissButtons(
                showDelete = initialRule != null && !isReadOnly && onDelete != null,
                isReadOnly = isReadOnly,
                onDelete = { if (initialRule != null) onDelete?.invoke(initialRule) },
                onDismiss = onDismiss,
            )
        },
    )
}
