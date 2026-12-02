package com.fish.codeagent.hooks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.fish.codeagent.permissions.RuleEditorDismissButtons
import com.fish.codeagent.permissions.RuleEditorScopeChips
import com.fish.codeagent.permissions.RuleReadOnlyNotice
import com.fish.codeagent.ui.components.ManagerErrorBanner
import java.io.File
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HookEditorDialog(
    initialRule: HookRule?,
    defaultScope: HookScope,
    workspaceId: String?,
    workspaceHostDir: File?,
    onSave: (rule: HookRule, previousScope: HookScope?) -> Unit,
    onDelete: ((HookRule) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val isReadOnly = initialRule?.readOnly == true
    var name by remember(initialRule) { mutableStateOf(initialRule?.name.orEmpty()) }
    var scope by remember(initialRule, defaultScope, workspaceHostDir) {
        mutableStateOf(
            initialRule?.scope ?: if (defaultScope == HookScope.PROJECT && workspaceHostDir != null) {
                HookScope.PROJECT
            } else {
                HookScope.GLOBAL
            },
        )
    }
    var event by remember(initialRule) { mutableStateOf(initialRule?.event ?: HookEvent.PRE_TOOL_USE) }
    var actionType by remember(initialRule) { mutableStateOf(initialRule?.actionType ?: HookActionType.REGEX_GUARD) }
    var toolMatcher by remember(initialRule) { mutableStateOf(initialRule?.toolMatcher ?: "*") }
    var argPattern by remember(initialRule) { mutableStateOf(initialRule?.argPattern.orEmpty()) }
    var regexDecision by remember(initialRule) { mutableStateOf(initialRule?.regexDecision ?: HookDecision.BLOCK) }
    var blockMessage by remember(initialRule) {
        mutableStateOf(
            if (initialRule?.regexDecision == HookDecision.ALLOW) {
                initialRule.additionalContext.ifBlank { initialRule.blockMessage }
            } else {
                initialRule?.blockMessage.orEmpty()
            },
        )
    }
    var command by remember(initialRule) { mutableStateOf(initialRule?.command.orEmpty()) }
    var timeoutText by remember(initialRule) {
        mutableStateOf((initialRule?.timeoutSeconds ?: HookRule.DEFAULT_TIMEOUT_SECONDS).toString())
    }
    var errorMessage by remember(initialRule) { mutableStateOf<String?>(null) }

    val monoStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = MaterialTheme.typography.bodySmall.fontSize)
    val matcherInvalid = event.supportsToolMatcher &&
        toolMatcher.trim().let { it.isNotEmpty() && it != "*" && !HookEngine.isValidRegex(it) }
    val patternInvalid = actionType == HookActionType.REGEX_GUARD &&
        argPattern.isNotBlank() && !HookEngine.isValidRegex(argPattern)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = when {
                    isReadOnly -> "查看只读 Hook"
                    initialRule != null -> "编辑 Hook 规则"
                    else -> "新建 Hook 规则"
                },
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (initialRule != null && initialRule.readOnly) {
                    RuleReadOnlyNotice(initialRule.sourceLabel, verb = "发现")
                }

                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        errorMessage = null
                    },
                    label = { Text("规则名称") },
                    placeholder = { Text("例如：拦截写入锁文件") },
                    singleLine = true,
                    enabled = !isReadOnly,
                    modifier = Modifier.fillMaxWidth(),
                )

                RuleEditorScopeChips(
                    isGlobal = scope == HookScope.GLOBAL,
                    isProject = scope == HookScope.PROJECT,
                    workspaceId = workspaceId,
                    hasWorkspace = workspaceHostDir != null,
                    readOnly = isReadOnly,
                    onSelectGlobal = { scope = HookScope.GLOBAL },
                    onSelectProject = { scope = HookScope.PROJECT },
                )

                Text("触发时机", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    HookEvent.entries.forEach { item ->
                        FilterChip(
                            selected = event == item,
                            onClick = { if (!isReadOnly) event = item },
                            enabled = !isReadOnly,
                            label = { Text("${item.displayName} (${item.shortLabel})") },
                        )
                    }
                }

                Text("执行方式", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HookActionType.entries.forEach { type ->
                        FilterChip(
                            selected = actionType == type,
                            onClick = {
                                if (!isReadOnly) {
                                    actionType = type
                                    errorMessage = null
                                }
                            },
                            enabled = !isReadOnly,
                            label = { Text(type.displayName) },
                        )
                    }
                }

                if (event.supportsToolMatcher) {
                    OutlinedTextField(
                        value = toolMatcher,
                        onValueChange = {
                            toolMatcher = it
                            errorMessage = null
                        },
                        label = { Text("工具匹配器（正则或 *）") },
                        placeholder = { Text("edit_file|write_file 或 run_command") },
                        singleLine = true,
                        enabled = !isReadOnly,
                        isError = matcherInvalid,
                        supportingText = { Text(if (matcherInvalid) "正则表达式语法无效" else "留空或 * 表示匹配全部工具") },
                        textStyle = monoStyle,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (actionType == HookActionType.REGEX_GUARD) {
                    OutlinedTextField(
                        value = argPattern,
                        onValueChange = {
                            argPattern = it
                            errorMessage = null
                        },
                        label = { Text("匹配正则（参数 / 路径 / 命令）") },
                        placeholder = { Text("""(?i)git\s+push\s+--force""") },
                        enabled = !isReadOnly,
                        isError = patternInvalid,
                        supportingText = {
                            Text(if (patternInvalid) "正则表达式语法无效" else "零延迟原生 Kotlin 正则，未安装 Debian 也可运行")
                        },
                        textStyle = monoStyle,
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Text("命中后动作", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = regexDecision == HookDecision.BLOCK,
                            onClick = { if (!isReadOnly) regexDecision = HookDecision.BLOCK },
                            enabled = !isReadOnly,
                            label = { Text("拦截操作 (BLOCK)") },
                        )
                        FilterChip(
                            selected = regexDecision == HookDecision.ALLOW,
                            onClick = { if (!isReadOnly) regexDecision = HookDecision.ALLOW },
                            enabled = !isReadOnly,
                            label = { Text("追加提示 (Context)") },
                        )
                    }

                    val isBlock = regexDecision == HookDecision.BLOCK
                    OutlinedTextField(
                        value = blockMessage,
                        onValueChange = { blockMessage = it },
                        label = { Text(if (isBlock) "拦截原因（反馈给 Agent）" else "追加上下文提示（附加给 Agent）") },
                        placeholder = { Text(if (isBlock) "例如：禁止直接修改锁文件" else "例如：请注意同步更新对应单元测试") },
                        enabled = !isReadOnly,
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = command,
                        onValueChange = {
                            command = it
                            errorMessage = null
                        },
                        label = { Text("Shell 命令（在 Debian 工作区运行）") },
                        placeholder = { Text("python3 -m py_compile ...") },
                        enabled = !isReadOnly,
                        supportingText = {
                            Text("可通过 \$CODEAGENT_HOOK_JSON 或 stdin 读取事件 JSON；exit 2 或输出 {\"decision\":\"block\",\"reason\":\"...\"} 将拦截")
                        },
                        textStyle = monoStyle,
                        minLines = 3,
                        maxLines = 5,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = timeoutText,
                        onValueChange = { timeoutText = it.filter(Char::isDigit).take(2) },
                        label = { Text("超时时间（秒，默认 15，最大 60）") },
                        singleLine = true,
                        enabled = !isReadOnly,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                errorMessage?.takeIf { it.isNotBlank() }?.let { ManagerErrorBanner(message = it) }
            }
        },
        confirmButton = {
            if (isReadOnly) {
                TextButton(onClick = onDismiss) { Text("关闭") }
            } else {
                TextButton(
                    onClick = {
                        val trimmedName = name.trim()
                        val trimmedMatcher = if (event.supportsToolMatcher) toolMatcher.trim().ifEmpty { "*" } else "*"
                        val validationError = when {
                            trimmedName.isEmpty() -> "请输入规则名称"
                            event.supportsToolMatcher && trimmedMatcher != "*" && !HookEngine.isValidRegex(trimmedMatcher) ->
                                "工具匹配器正则表达式无效"
                            actionType == HookActionType.REGEX_GUARD && argPattern.isBlank() ->
                                "请输入用于匹配参数或命令的正则表达式"
                            actionType == HookActionType.REGEX_GUARD && !HookEngine.isValidRegex(argPattern.trim()) ->
                                "匹配正则表达式语法无效"
                            actionType == HookActionType.SHELL_COMMAND && command.isBlank() ->
                                "请输入要执行的 Shell 命令"
                            else -> null
                        }
                        if (validationError != null) {
                            errorMessage = validationError
                            return@TextButton
                        }
                        val isRegex = actionType == HookActionType.REGEX_GUARD
                        val parsedTimeout = (timeoutText.toIntOrNull() ?: HookRule.DEFAULT_TIMEOUT_SECONDS)
                            .coerceIn(HookRule.MIN_TIMEOUT_SECONDS, HookRule.MAX_TIMEOUT_SECONDS)
                        val rule = HookRule(
                            id = initialRule?.id ?: "rule_${UUID.randomUUID().toString().take(8)}",
                            name = trimmedName,
                            event = event,
                            toolMatcher = trimmedMatcher,
                            actionType = actionType,
                            command = if (!isRegex) command.trim() else "",
                            argPattern = if (isRegex) argPattern.trim() else "",
                            blockMessage = if (isRegex && regexDecision == HookDecision.BLOCK) blockMessage.trim() else "",
                            enabled = initialRule?.enabled ?: true,
                            scope = scope,
                            timeoutSeconds = parsedTimeout,
                            regexDecision = regexDecision,
                            additionalContext = if (isRegex && regexDecision == HookDecision.ALLOW) blockMessage.trim() else "",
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
