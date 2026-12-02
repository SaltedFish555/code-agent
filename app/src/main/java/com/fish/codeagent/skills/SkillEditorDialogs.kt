package com.fish.codeagent.skills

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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
internal fun SkillDetailDialog(
    skill: SkillDescriptor,
    skillManager: SkillManager,
    workspaceHostDir: File? = null,
    onInvokeSkill: ((SkillDescriptor) -> Unit)?,
    onSaved: (String) -> Unit,
    onDeleted: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var rawContent by remember(skill.sourcePath) { mutableStateOf("") }
    var siblings by remember(skill.sourcePath) { mutableStateOf<List<String>>(emptyList()) }
    var busy by remember(skill.sourcePath) { mutableStateOf(false) }
    var errorMsg by remember(skill.sourcePath) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(skill.sourcePath) { mutableStateOf(false) }

    LaunchedEffect(skill.sourcePath) {
        val (loaded, files) = withContext(Dispatchers.IO) {
            skillManager.readRawSkillContent(skill) to skillManager.listSiblingFiles(skill)
        }
        rawContent = loaded
        siblings = files
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "/${skill.name}",
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                SkillScopeBadge(skill.scope)
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (skill.isEditable) "直接编辑 SKILL.md（保留顶部 YAML frontmatter 中的 name 与 description）。"
                    else "内置技能为只读；如需自定义，可点击下方按钮复制到全局技能后自由修改。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (siblings.isNotEmpty()) {
                    Text(
                        text = "附带资源：${siblings.joinToString(", ")}",
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                OutlinedTextField(
                    value = rawContent,
                    onValueChange = { if (skill.isEditable && !busy) rawContent = it },
                    readOnly = !skill.isEditable || busy,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 200.dp, max = 320.dp),
                )
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (onInvokeSkill != null && skill.enabled && skill.userInvocable) {
                        OutlinedButton(enabled = !busy, onClick = { onInvokeSkill(skill) }) { Text("立即使用 /${skill.name}") }
                    }
                    if (!skill.isEditable) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    errorMsg = null
                                    val res = try {
                                        withContext(Dispatchers.IO) { skillManager.copyToGlobal(skill) }
                                    } finally {
                                        busy = false
                                    }
                                    res.fold(
                                        onSuccess = { onSaved("已复制 /${it.name} 到全局技能，现在可直接编辑") },
                                        onFailure = { errorMsg = it.message ?: "复制失败" },
                                    )
                                }
                            },
                        ) { Text("复制到全局自定义") }
                    }
                }
            }
        },
        confirmButton = {
            if (skill.isEditable) {
                TextButton(
                    enabled = !busy && rawContent.isNotBlank(),
                    onClick = {
                        val contentToSave = rawContent
                        scope.launch {
                            busy = true
                            errorMsg = null
                            val res = try {
                                withContext(Dispatchers.IO) { skillManager.updateSkillRaw(skill, contentToSave, workspaceHostDir) }
                            } finally {
                                busy = false
                            }
                            res.fold(onSuccess = { onSaved("已保存技能 /${it.name}") }, onFailure = { errorMsg = it.message ?: "保存失败" })
                        }
                    },
                ) { Text(if (busy) "保存中..." else "保存") }
            } else {
                TextButton(enabled = !busy, onClick = onDismiss) { Text("关闭") }
            }
        },
        dismissButton = {
            if (skill.isEditable) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(enabled = !busy, onClick = { confirmDelete = true }) { Text("删除", color = MaterialTheme.colorScheme.error) }
                    TextButton(enabled = !busy, onClick = onDismiss) { Text("取消") }
                }
            }
        },
    )

    if (confirmDelete) {
        ConfirmDeleteDialog(
            title = "删除技能 /${skill.name}？",
            message = "将删除该${skill.scope.displayName}技能目录及 SKILL.md 文件。若存在更低优先级同名技能（如内置版本），将自动恢复生效。",
            busy = busy,
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    busy = true
                    val res = try {
                        withContext(Dispatchers.IO) { skillManager.deleteSkill(skill, workspaceHostDir) }
                    } finally { busy = false }
                    res.fold(onSuccess = { onDeleted("已删除技能 /${skill.name}") }, onFailure = { errorMsg = it.message ?: "删除失败" })
                }
            },
        )
    }
}

@Composable
internal fun CreateSkillDialog(
    skillManager: SkillManager,
    workspaceId: String?,
    workspaceHostDir: File?,
    onCreated: (SkillDescriptor) -> Unit,
    onDismiss: () -> Unit,
) {
    val coroutineScope = rememberCoroutineScope()
    val canCreateProject = workspaceHostDir != null
    var targetScope by remember { mutableStateOf(if (canCreateProject) SkillScope.PROJECT else SkillScope.GLOBAL) }
    var nameInput by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var userInvocable by remember { mutableStateOf(true) }
    var disableModelInvocation by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val slugPreview = remember(nameInput) { SkillParser.normalizeSkillName(nameInput) }

    AlertDialog(
        onDismissRequest = { if (!creating) onDismiss() },
        title = { Text("新建 Agent 技能", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (canCreateProject) {
                        FilterChip(
                            selected = targetScope == SkillScope.PROJECT,
                            onClick = { targetScope = SkillScope.PROJECT },
                            label = { Text("项目（${workspaceId ?: "当前"}）") },
                        )
                    }
                    FilterChip(
                        selected = targetScope == SkillScope.GLOBAL,
                        onClick = { targetScope = SkillScope.GLOBAL },
                        label = { Text("全局（所有项目）") },
                    )
                }
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = {
                        nameInput = it
                        errorMsg = null
                    },
                    label = { Text("技能名称（如 api-check）") },
                    supportingText = {
                        if (slugPreview.isNotEmpty()) {
                            val prefix = if (targetScope == SkillScope.PROJECT) ".agents/skills" else "skills"
                            Text("$prefix/$slugPreview/SKILL.md", fontFamily = FontFamily.Monospace)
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
                    label = { Text("触发描述（description，模型据此判断是否按需加载）") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                SkillToggleRow("允许在输入框用 /斜杠调用", userInvocable) { userInvocable = it }
                SkillToggleRow("禁止模型自动触发（仅手动调用）", disableModelInvocation) { disableModelInvocation = it }
                if (body.isBlank()) {
                    OutlinedButton(
                        onClick = { body = SkillManager.defaultTemplateBody(slugPreview.ifBlank { "custom-skill" }) },
                    ) { Text("填入指令模板") }
                }
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("SKILL.md 指令正文（Markdown）") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 130.dp, max = 220.dp),
                )
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !creating && slugPreview.isNotEmpty() && description.isNotBlank(),
                onClick = {
                    val saveSlug = slugPreview
                    val saveDesc = description
                    val saveBody = body.ifBlank { SkillManager.defaultTemplateBody(saveSlug) }
                    val saveScope = targetScope
                    val saveUser = userInvocable
                    val saveDisable = disableModelInvocation
                    coroutineScope.launch {
                        creating = true
                        errorMsg = null
                        val res = try {
                            withContext(Dispatchers.IO) {
                                skillManager.createSkill(
                                    scope = saveScope,
                                    name = saveSlug,
                                    description = saveDesc,
                                    body = saveBody,
                                    userInvocable = saveUser,
                                    disableModelInvocation = saveDisable,
                                    workspaceHostDir = workspaceHostDir,
                                )
                            }
                        } finally {
                            creating = false
                        }
                        res.fold(onSuccess = onCreated, onFailure = { errorMsg = it.message ?: "创建失败" })
                    }
                },
            ) { Text(if (creating) "创建中..." else "创建") }
        },
        dismissButton = { TextButton(enabled = !creating, onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun SkillToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
