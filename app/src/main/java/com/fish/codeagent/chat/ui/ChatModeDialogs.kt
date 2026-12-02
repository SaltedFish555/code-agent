package com.fish.codeagent.chat.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode

@Composable
internal fun NewConversationModeDialog(onCreate: (agentMode: Boolean) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建会话", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "选择会话模式（纯对话之后可单向升级为 Agent，Agent 不可切回纯对话）：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModeOptionCard("Agent 会话（推荐）", "启用文件读写、搜索、联网与 Debian 终端工具，适合写代码与改项目", highlighted = true) {
                    onCreate(true)
                }
                ModeOptionCard("纯对话会话", "不发送工具定义、省 Token，适合纯问答或讨论思路（可随时升级为 Agent）", highlighted = false) {
                    onCreate(false)
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun ModeOptionCard(title: String, subtitle: String, highlighted: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        color = if (highlighted) cs.primaryContainer.copy(alpha = 0.6f) else cs.surface,
        border = BorderStroke(1.dp, if (highlighted) cs.primary.copy(alpha = 0.4f) else cs.outlineVariant),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = if (highlighted) cs.primary else cs.onSurface,
            )
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant)
        }
    }
}

@Composable
internal fun PlanApprovalBanner(onApproveAndExecute: () -> Unit, onSwitchToExecute: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        color = cs.tertiaryContainer.copy(alpha = 0.72f),
        border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.45f)),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Default.Checklist, contentDescription = null, tint = cs.tertiary, modifier = Modifier.size(16.dp))
                Text(
                    text = "Plan 只读规划模式 · 确认方案后可一键切换执行",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onTertiaryContainer,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(onClick = onApproveAndExecute, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text("批准计划并开始执行", style = MaterialTheme.typography.labelLarge)
                }
                TextButton(onClick = onSwitchToExecute) { Text("仅切回执行") }
            }
        }
    }
}

@Composable
internal fun EditMessageDialog(
    initialText: String,
    hasAttachments: Boolean,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draft by remember(initialText) { mutableStateOf(initialText) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑并重发消息", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "保存后将删除此消息之后的后续回复，并基于修改后的内容重新生成。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    minLines = 2,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = draft.isNotBlank() || hasAttachments, onClick = { onConfirm(draft) }) {
                Text("保存并重发")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
internal fun SandboxQuickSwitchDialog(
    currentMode: SandboxMode,
    planModeLocked: Boolean,
    networkMode: SandboxNetworkMode,
    onSelectMode: (SandboxMode) -> Unit,
    onOpenSettings: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("切换执行沙箱（Sandbox）", style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = if (planModeLocked) "当前处于 Plan 规划模式，运行时已强制锁定为「只读沙箱」；下方的档位会在退出 Plan 后生效。"
                    else "当前网络策略：${networkMode.displayName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (planModeLocked) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ModeOptionCard(
                    title = "只读沙箱（read-only）",
                    subtitle = "仅允许读取代码与运行只读终端诊断命令，禁止写入任何文件",
                    highlighted = currentMode == SandboxMode.READ_ONLY,
                ) { onSelectMode(SandboxMode.READ_ONLY) }
                ModeOptionCard(
                    title = "工作区沙箱（workspace-write · 推荐）",
                    subtitle = "仅当前项目可写、其他项目不可见、隐藏 .env/私钥、网络按白名单控制",
                    highlighted = currentMode == SandboxMode.WORKSPACE_WRITE,
                ) { onSelectMode(SandboxMode.WORKSPACE_WRITE) }
                ModeOptionCard(
                    title = "完全访问（full-access）",
                    subtitle = "放开完整 Debian 环境与联网（适合 apt install 系统包，写/命令按分级审批）",
                    highlighted = currentMode == SandboxMode.FULL_ACCESS,
                ) { onSelectMode(SandboxMode.FULL_ACCESS) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onOpenSettings()
                },
            ) { Text("网络与白名单设置") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
