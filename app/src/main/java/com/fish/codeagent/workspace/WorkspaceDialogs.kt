package com.fish.codeagent.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@Composable
internal fun CreateProjectDialog(busy: Boolean = false, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("新建空项目") },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("项目名称（如 my-app）") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onCreate(name) }, enabled = !busy && name.isNotBlank()) { Text(if (busy) "创建中..." else "创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !busy) { Text("取消") } },
    )
}

@Composable
internal fun CloneRepoDialog(
    workspaceManager: WorkspaceManager,
    onDismiss: () -> Unit,
    onCloned: (WorkspaceInfo) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    val logFlow = remember { MutableStateFlow("") }
    val log by logFlow.collectAsState()
    val logBuffer = remember { StringBuilder() }
    val logLock = remember { Any() }
    var error by remember { mutableStateOf<String?>(null) }
    var needsGit by remember { mutableStateOf(false) }

    fun resetLog(initial: String = "") = synchronized(logLock) {
        logBuffer.setLength(0)
        logBuffer.append(initial)
        logFlow.value = initial
    }

    fun appendLogChunk(chunk: String) = synchronized(logLock) {
        logBuffer.append(chunk)
        if (logBuffer.length > 2000) logBuffer.delete(0, logBuffer.length - 2000)
        logFlow.value = logBuffer.toString()
    }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text("克隆 Git 仓库") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("仓库地址（https://...）") },
                    singleLine = true,
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("本地目录名（可选，留空自动提取）") },
                    singleLine = true,
                    enabled = !running,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("HTTPS Token / PAT（私有仓库可选，不落盘）") },
                    singleLine = true,
                    enabled = !running,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (running) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("正在执行...", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (log.isNotBlank()) Text(log.takeLast(350), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                error?.takeIf { it.isNotBlank() }?.let { errText ->
                    Text(errText, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (needsGit && !running) {
                    Spacer(Modifier.height(2.dp))
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                running = true
                                error = null
                                resetLog()
                                val res = try {
                                    workspaceManager.installGit(::appendLogChunk)
                                } finally {
                                    running = false
                                }
                                res.fold(
                                    onSuccess = {
                                        needsGit = false
                                        resetLog("git 安装完成，请点击「开始克隆」")
                                    },
                                    onFailure = { error = it.message },
                                )
                            }
                        },
                    ) { Text("一键安装 git") }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !running && url.isNotBlank(),
                onClick = {
                    scope.launch {
                        running = true
                        error = null
                        resetLog()
                        needsGit = false
                        val res = try {
                            workspaceManager.cloneRepository(url, name, token, ::appendLogChunk)
                        } finally {
                            running = false
                        }
                        res.fold(
                            onSuccess = onCloned,
                            onFailure = { err ->
                                error = err.message
                                if (err.message?.contains("尚未安装 git") == true) needsGit = true
                            },
                        )
                    }
                },
            ) { Text("开始克隆") }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !running) { Text("取消") } },
    )
}
