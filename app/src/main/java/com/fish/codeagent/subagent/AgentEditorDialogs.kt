package com.fish.codeagent.subagent

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import com.fish.codeagent.ui.components.ManagerErrorBanner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private fun <T> CoroutineScope.runBusyIo(
    isBusy: () -> Boolean,
    setBusy: (Boolean) -> Unit,
    fallbackError: String,
    setError: (String) -> Unit,
    onSuccess: (T) -> Unit,
    action: () -> Result<T>,
) {
    if (isBusy()) return
    setBusy(true)
    launch {
        try {
            withContext(Dispatchers.IO) { action() }.fold(
                onSuccess = onSuccess,
                onFailure = { setError(it.message ?: fallbackError) },
            )
        } finally {
            setBusy(false)
        }
    }
}

@Composable
internal fun AgentDetailDialog(
    profile: SubagentProfile,
    subagentStore: SubagentStore,
    onSaved: (String) -> Unit,
    onDeleted: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var rawContent by remember(profile.sourcePath, profile.name) { mutableStateOf("") }
    var errorMsg by remember(profile.sourcePath, profile.name) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(profile.sourcePath, profile.name) { mutableStateOf(false) }
    var isBusy by remember(profile.sourcePath, profile.name) { mutableStateOf(false) }

    LaunchedEffect(profile.sourcePath, profile.name) {
        rawContent = withContext(Dispatchers.IO) { subagentStore.readRawContent(profile) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = profile.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                AgentScopeBadge(profile.scope)
                AgentPermissionBadge(profile.readOnly)
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = if (profile.isEditable) {
                        "直接编辑 Markdown 与顶部 YAML frontmatter（支持 name、description、read_only、tools、max_steps）。"
                    } else {
                        "内置或 .claude 发现的子代理为只读；如需自定义，可复制到全局目录后修改。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = rawContent,
                    onValueChange = { if (profile.isEditable) rawContent = it },
                    readOnly = !profile.isEditable,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 320.dp),
                )
                errorMsg?.takeIf { it.isNotBlank() }?.let { ManagerErrorBanner(it) }
                if (!profile.isEditable) {
                    OutlinedButton(
                        enabled = !isBusy,
                        onClick = {
                            scope.runBusyIo(
                                isBusy = { isBusy }, setBusy = { isBusy = it },
                                fallbackError = "复制失败", setError = { errorMsg = it },
                                onSuccess = { onSaved("已复制 ${it.name} 到全局子代理，现在可直接编辑") },
                            ) { subagentStore.copyToGlobal(profile) }
                        },
                    ) { Text(if (isBusy) "复制中..." else "复制到全局自定义") }
                }
            }
        },
        confirmButton = {
            if (profile.isEditable) {
                TextButton(
                    enabled = !isBusy && rawContent.isNotBlank(),
                    onClick = {
                        scope.runBusyIo(
                            isBusy = { isBusy }, setBusy = { isBusy = it },
                            fallbackError = "保存失败", setError = { errorMsg = it },
                            onSuccess = { onSaved("已保存子代理 ${it.name}") },
                        ) { subagentStore.updateAgentRaw(profile, rawContent) }
                    },
                ) { Text(if (isBusy) "保存中..." else "保存") }
            } else {
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
        dismissButton = {
            if (profile.isEditable) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = !isBusy, onClick = { confirmDelete = true }) {
                        Text("删除", color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(enabled = !isBusy, onClick = onDismiss) { Text("取消") }
                }
            }
        },
    )

    if (confirmDelete) {
        ConfirmDeleteDialog(
            title = "删除子代理 ${profile.name}？",
            message = "将删除该${profile.scope.displayName}子代理配置文件。若存在更低优先级同名配置（如内置版本），将自动恢复生效。",
            busy = isBusy,
            onConfirm = {
                confirmDelete = false
                scope.runBusyIo(
                    isBusy = { isBusy }, setBusy = { isBusy = it },
                    fallbackError = "删除失败", setError = { errorMsg = it },
                    onSuccess = { onDeleted("已删除子代理 ${profile.name}") },
                ) { subagentStore.deleteAgent(profile) }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreateAgentDialog(
    subagentStore: SubagentStore,
    workspaceId: String?,
    workspaceHostDir: File?,
    onCreated: (SubagentProfile) -> Unit,
    onDismiss: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val canCreateProject = workspaceHostDir != null
    var targetScope by remember { mutableStateOf(if (canCreateProject) SubagentScope.PROJECT else SubagentScope.GLOBAL) }
    var nameInput by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var readOnly by remember { mutableStateOf(true) }
    var maxSteps by remember { mutableIntStateOf(SubagentProfile.DEFAULT_MAX_STEPS) }
    var selectedTools by remember { mutableStateOf(SubagentProfile.DEFAULT_READ_ONLY_TOOLS.toSet()) }
    var systemPrompt by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    val slugPreview = remember(nameInput) { SubagentParser.normalizeAgentName(nameInput) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建自定义子代理", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canCreateProject) {
                        FilterChip(
                            selected = targetScope == SubagentScope.PROJECT,
                            onClick = { targetScope = SubagentScope.PROJECT },
                            label = { Text("项目（${workspaceId ?: "当前"}）") },
                        )
                    }
                    FilterChip(
                        selected = targetScope == SubagentScope.GLOBAL,
                        onClick = { targetScope = SubagentScope.GLOBAL },
                        label = { Text("全局（所有项目）") },
                    )
                }

                OutlinedTextField(
                    value = nameInput,
                    onValueChange = {
                        nameInput = it
                        errorMsg = null
                    },
                    label = { Text("子代理名称（如 security-auditor）") },
                    supportingText = {
                        if (slugPreview.isNotEmpty()) {
                            val prefix = if (targetScope == SubagentScope.PROJECT) ".codeagent/agents" else "agents"
                            Text("$prefix/$slugPreview.md", fontFamily = FontFamily.Monospace)
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = {
                        description = it
                        errorMsg = null
                    },
                    label = { Text("职责描述（主 Agent 据此判断是否委派）") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("只读安全模式（禁止修改文件）", style = MaterialTheme.typography.bodySmall)
                    Switch(
                        checked = readOnly,
                        onCheckedChange = { next ->
                            readOnly = next
                            if (next) selectedTools = selectedTools - SubagentProfile.ALWAYS_MUTATING_TOOLS
                        },
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("最大步数上限", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(5, 8, 12, 15).forEach { count ->
                            FilterChip(selected = maxSteps == count, onClick = { maxSteps = count }, label = { Text("$count 步") })
                        }
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("允许工具（已自动禁止递归与 ask_user）", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        SubagentProfile.ALL_SELECTABLE_TOOLS.forEach { toolName ->
                            val blocked = readOnly && toolName in SubagentProfile.ALWAYS_MUTATING_TOOLS
                            val checked = !blocked && toolName in selectedTools
                            FilterChip(
                                selected = checked,
                                enabled = !blocked,
                                onClick = { selectedTools = if (checked) selectedTools - toolName else selectedTools + toolName },
                                label = { Text(toolName, fontFamily = FontFamily.Monospace) },
                            )
                        }
                    }
                }

                if (systemPrompt.isBlank()) {
                    OutlinedButton(onClick = {
                        systemPrompt = SubagentStore.defaultTemplatePrompt(slugPreview.ifBlank { "custom-agent" }, readOnly)
                    }) { Text("填入系统提示词模板") }
                }

                OutlinedTextField(
                    value = systemPrompt,
                    onValueChange = { systemPrompt = it },
                    label = { Text("系统提示词正文（Markdown）") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 200.dp),
                )
                errorMsg?.takeIf { it.isNotBlank() }?.let { ManagerErrorBanner(it) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isBusy && slugPreview.isNotEmpty() && description.isNotBlank(),
                onClick = {
                    coroutineScope.runBusyIo(
                        isBusy = { isBusy }, setBusy = { isBusy = it },
                        fallbackError = "创建失败", setError = { errorMsg = it },
                        onSuccess = onCreated,
                    ) {
                        subagentStore.createAgent(
                            scope = targetScope,
                            name = slugPreview,
                            description = description,
                            systemPrompt = systemPrompt.ifBlank { SubagentStore.defaultTemplatePrompt(slugPreview, readOnly) },
                            readOnly = readOnly,
                            allowedTools = selectedTools.toList(),
                            maxSteps = maxSteps,
                            workspaceHostDir = workspaceHostDir,
                            explicitTools = true,
                        )
                    }
                },
            ) { Text(if (isBusy) "创建中..." else "创建") }
        },
        dismissButton = { TextButton(enabled = !isBusy, onClick = onDismiss) { Text("取消") } },
    )
}
