package com.fish.codeagent.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fish.codeagent.mcp.McpServerConfig
import com.fish.codeagent.mcp.McpServerStatus
import com.fish.codeagent.mcp.McpTransport
import com.fish.codeagent.ui.components.StatusBadgeChip

@Composable
internal fun McpServersCard(
    servers: List<McpServerConfig>,
    statuses: Map<String, McpServerStatus>,
    onSave: (McpServerConfig) -> Unit,
    onToggle: (serverId: String, enabled: Boolean) -> Unit,
    onDelete: (serverId: String) -> Unit,
    onTest: (McpServerConfig) -> Unit,
) {
    var editingServer by remember { mutableStateOf<McpServerConfig?>(null) }

    SettingsSectionCard(
        title = "MCP 外部工具服务",
        headerAction = {
            OutlinedButton(onClick = { editingServer = McpServerConfig() }) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Text("添加服务")
            }
        },
    ) {
        Text(
            text = "支持远程 Streamable HTTP 与内置 Debian 本地 stdio（如 npx / python3 MCP 服务）。启用后工具将自动注入 Agent，默认按分级审批保护。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (servers.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "尚未添加 MCP 服务。点击右上角「添加服务」可接入 Context7、GitHub、本地 SQLite 等外部工具生态。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(12.dp),
                )
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                servers.forEach { server ->
                    McpServerRow(
                        server = server,
                        status = statuses[server.id] ?: McpServerStatus.Idle,
                        onToggle = { onToggle(server.id, it) },
                        onTest = { onTest(server) },
                        onEdit = { editingServer = server },
                        onDelete = { onDelete(server.id) },
                    )
                }
            }
        }
    }

    editingServer?.let { draft ->
        McpServerEditorDialog(
            initial = draft,
            onSave = {
                editingServer = null
                onSave(it)
            },
            onDismiss = { editingServer = null },
        )
    }
}

@Composable
private fun McpServerRow(
    server: McpServerConfig,
    status: McpServerStatus,
    onToggle: (Boolean) -> Unit,
    onTest: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = server.name.ifBlank { "MCP 服务" },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    StatusBadgeChip(
                        text = if (server.transport == McpTransport.STREAMABLE_HTTP) "HTTP" else "stdio",
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.primary,
                        fontFamily = FontFamily.Monospace,
                    )
                    if (server.readOnlyHint) {
                        StatusBadgeChip(
                            text = "只读",
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                            horizontalPadding = 5.dp,
                        )
                    }
                }
                Switch(checked = server.enabled, onCheckedChange = onToggle)
            }

            Text(
                text = if (server.transport == McpTransport.STREAMABLE_HTTP) server.url.ifBlank { "(未填写 URL)" }
                else server.command.ifBlank { "(未填写启动命令)" },
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            when (status) {
                is McpServerStatus.Connecting -> Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.6.dp)
                    Text("正在握手并发现工具...", style = MaterialTheme.typography.labelSmall)
                }
                is McpServerStatus.Connected -> {
                    val suffix = if (status.toolNames.size > 5) " 等 ${status.toolNames.size} 个" else ""
                    Text(
                        text = if (status.toolNames.isEmpty()) "已连接（未暴露工具）"
                        else "已连接 · 工具：${status.toolNames.take(5).joinToString(", ")}$suffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                is McpServerStatus.Error -> Text(
                    text = "连接失败：${status.message}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                McpServerStatus.Idle -> Unit
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onTest, enabled = status !is McpServerStatus.Connecting) { Text("测试并发现工具") }
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.Edit, contentDescription = "编辑", modifier = Modifier.size(17.dp))
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "删除",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(17.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun McpServerEditorDialog(
    initial: McpServerConfig,
    onSave: (McpServerConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var transport by remember(initial.id) { mutableStateOf(initial.transport) }
    var url by remember(initial.id) { mutableStateOf(initial.url) }
    var bearerToken by remember(initial.id) { mutableStateOf(initial.bearerToken) }
    var showToken by remember { mutableStateOf(false) }
    var customHeaders by remember(initial.id) { mutableStateOf(initial.customHeaders) }
    var command by remember(initial.id) { mutableStateOf(initial.command) }
    var envVars by remember(initial.id) { mutableStateOf(initial.envVars) }
    var readOnlyHint by remember(initial.id) { mutableStateOf(initial.readOnlyHint) }

    val canSave = name.isNotBlank() && when (transport) {
        McpTransport.STREAMABLE_HTTP -> url.isNotBlank()
        McpTransport.STDIO -> command.isNotBlank()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.name.isBlank()) "添加 MCP 服务" else "编辑 MCP 服务", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(
                modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("服务名称（如 context7 / github）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("传输协议", style = MaterialTheme.typography.labelMedium)
                ChipOptionRow(McpTransport.entries, transport, { it.displayName }, { transport = it })

                if (transport == McpTransport.STREAMABLE_HTTP) {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("MCP Endpoint URL") },
                        placeholder = { Text("https://example.com/mcp") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    SettingsSecretField(
                        value = bearerToken,
                        onValueChange = { bearerToken = it },
                        label = "Bearer Token（可选，加密存储）",
                        visible = showToken,
                        onToggleVisible = { showToken = !showToken },
                    )
                    OutlinedTextField(
                        value = customHeaders,
                        onValueChange = { customHeaders = it },
                        label = { Text("自定义请求头（可选，每行 Key: Value）") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = command,
                        onValueChange = { command = it },
                        label = { Text("Debian 内启动命令") },
                        placeholder = { Text("python3 /root/my_mcp.py 或 npx -y ...") },
                        minLines = 2,
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = envVars,
                        onValueChange = { envVars = it },
                        label = { Text("环境变量（可选，每行 KEY=VALUE）") },
                        minLines = 2,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                SettingsSwitchRow(
                    title = "只读服务提示",
                    description = "开启后该服务的工具免弹窗审批，且允许在 Plan 只读模式使用",
                    checked = readOnlyHint,
                    onCheckedChange = { readOnlyHint = it },
                    compact = true,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = canSave,
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            transport = transport,
                            url = url.trim(),
                            bearerToken = bearerToken.trim(),
                            customHeaders = customHeaders.trim(),
                            command = command.trim(),
                            envVars = envVars.trim(),
                            readOnlyHint = readOnlyHint,
                        ),
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
