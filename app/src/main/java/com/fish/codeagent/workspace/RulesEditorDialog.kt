package com.fish.codeagent.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun RulesEditorDialog(
    workspaceId: String,
    workspaceHostDir: File,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var content by remember(workspaceId, workspaceHostDir) { mutableStateOf("") }
    var loading by remember(workspaceId, workspaceHostDir) { mutableStateOf(true) }
    var saving by remember(workspaceId, workspaceHostDir) { mutableStateOf(false) }
    var errorMsg by remember(workspaceId, workspaceHostDir) { mutableStateOf<String?>(null) }

    LaunchedEffect(workspaceId, workspaceHostDir) {
        loading = true
        errorMsg = null
        val loaded = withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching { ProjectRulesLoader.readAgentsMdRaw(workspaceHostDir) }
        }
        loading = false
        loaded.fold(onSuccess = { content = it }, onFailure = { errorMsg = "读取失败：${it.message}" })
    }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("项目规则 · $workspaceId/AGENTS.md", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Agent 每次执行任务时都会自动读取该文件并注入系统提示词（留空保存即删除）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在加载规则文件...", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    if (content.isBlank()) {
                        OutlinedButton(enabled = !saving, onClick = { content = ProjectRulesLoader.defaultTemplate(workspaceId) }) {
                            Text("填入推荐模板")
                        }
                    }
                    OutlinedTextField(
                        value = content,
                        onValueChange = {
                            content = it
                            errorMsg = null
                        },
                        readOnly = saving,
                        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        placeholder = { Text("编写项目目录结构、测试命令与编码约定...") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 180.dp, max = 320.dp),
                    )
                }
                errorMsg?.takeIf { it.isNotBlank() }?.let { msg ->
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !loading && !saving,
                onClick = {
                    val snapshot = content
                    scope.launch {
                        saving = true
                        errorMsg = null
                        val res = try {
                            withContext(Dispatchers.IO) {
                                SafeFileIo.safeRunCatching { ProjectRulesLoader.saveAgentsMd(workspaceHostDir, snapshot) }
                            }
                        } finally {
                            saving = false
                        }
                        res.fold(
                            onSuccess = {
                                onSaved()
                                onDismiss()
                            },
                            onFailure = { errorMsg = "保存失败：${it.message}" },
                        )
                    }
                },
            ) { Text(if (saving) "保存中..." else "保存") }
        },
        dismissButton = { TextButton(enabled = !saving, onClick = onDismiss) { Text("取消") } },
    )
}
