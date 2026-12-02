package com.fish.codeagent.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode

@Composable
internal fun SandboxSettingsCard(
    isLoaded: Boolean,
    config: SandboxConfig,
    onUpdateMode: (SandboxMode) -> Unit,
    onUpdateNetworkMode: (SandboxNetworkMode) -> Unit,
    onUpdateAllowedDomains: (List<String>, String) -> Unit,
    onUpdateProtectSensitiveFiles: (Boolean) -> Unit,
    onUpdateAutoApprove: (Boolean) -> Unit,
) {
    var domainsDraft by remember { mutableStateOf(SandboxConfig.formatDomainsText(config.allowedDomains)) }
    var initialized by remember { mutableStateOf(false) }

    LaunchedEffect(isLoaded, config.allowedDomains) {
        if (isLoaded && !initialized) {
            domainsDraft = SandboxConfig.formatDomainsText(config.allowedDomains)
            initialized = true
        }
    }

    SettingsSectionCard(title = "执行沙箱与网络控制（Sandbox）") {
        Text(
            text = "由 PRoot 路径隔离 + 内核 Landlock（支持的机型自动启用）+ 访客态 LD_PRELOAD + 本地域名白名单代理共同提供纵深隔离。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text("默认沙箱档位", style = MaterialTheme.typography.labelLarge)
        ChipOptionRow(SandboxMode.entries, config.mode, { it.displayName }, onUpdateMode)
        Text(
            text = when (config.mode) {
                SandboxMode.READ_ONLY -> "只读沙箱：禁止写入文件，允许运行只读终端诊断命令（Plan 模式也会自动锁定此档位）。"
                SandboxMode.WORKSPACE_WRITE -> "工作区沙箱：仅当前项目和独立 /tmp 可写，其他项目完全隐藏，系统目录受保护。"
                SandboxMode.FULL_ACCESS -> "完全访问：放开完整 Debian 环境与联网，适合安装系统依赖（仍受分级审批保护）。"
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (config.mode != SandboxMode.FULL_ACCESS) {
            Text("沙箱网络策略", style = MaterialTheme.typography.labelLarge)
            ChipOptionRow(SandboxNetworkMode.entries, config.networkMode, { it.displayName }, onUpdateNetworkMode)
            if (config.networkMode == SandboxNetworkMode.ALLOWLIST_PROXY) {
                OutlinedTextField(
                    value = domainsDraft,
                    onValueChange = { domainsDraft = it },
                    label = { Text("允许访问的域名白名单（每行一个，支持 *.domain）") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val parsed = SandboxConfig.parseDomainsText(domainsDraft)
                            onUpdateAllowedDomains(parsed, "已保存 ${parsed.size} 条白名单域名")
                        },
                    ) { Text("保存白名单") }
                    OutlinedButton(
                        onClick = {
                            val defaults = SandboxConfig.DEFAULT_ALLOWED_DOMAINS
                            domainsDraft = SandboxConfig.formatDomainsText(defaults)
                            onUpdateAllowedDomains(defaults, "已恢复默认开发源白名单")
                        },
                    ) { Text("恢复默认") }
                }
            }
        }

        SettingsSwitchRow(
            title = "敏感文件保护",
            description = "在只读/工作区沙箱中默认隐藏 .env、*.key、*.pem、私钥与凭证文件",
            checked = config.protectSensitiveFiles,
            onCheckedChange = onUpdateProtectSensitiveFiles,
        )
        SettingsSwitchRow(
            title = "沙箱内自动执行（Codex 风格）",
            description = "工作区沙箱内常规修改与测试免弹窗自动运行（靠一键回滚兜底）；高危命令与提权申请始终弹窗确认",
            checked = config.autoApproveInSandbox,
            onCheckedChange = onUpdateAutoApprove,
        )
    }
}
