package com.fish.codeagent.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.tools.EditToolMode
import com.fish.codeagent.agent.tools.SearchProvider

@Composable
internal fun SettingsSectionCard(
    title: String,
    spacing: Dp = 10.dp,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(spacing)) {
            if (headerAction != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    headerAction()
                }
            } else {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            }
            content()
        }
    }
}

@Composable
internal fun SettingsSwitchRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    compact: Boolean = false,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = if (compact) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = description,
                style = if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
internal fun SettingsSecretField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    visible: Boolean,
    onToggleVisible: () -> Unit,
    toggleDescription: String? = null,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = onToggleVisible) {
                Icon(
                    imageVector = if (visible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = toggleDescription,
                )
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> ChipOptionRow(
    items: List<T>,
    selected: T?,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    spacing: Dp = 8.dp,
) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(spacing)) {
        items.forEach { item ->
            FilterChip(
                selected = selected == item,
                onClick = { onSelect(item) },
                label = { Text(label(item)) },
            )
        }
    }
}

@Composable
internal fun SettingsManagerEntryCard(
    title: String,
    description: String,
    summary: String,
    buttonLabel: String,
    onClick: () -> Unit,
) {
    SettingsSectionCard(title = title) {
        Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (summary.isNotBlank()) {
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        OutlinedButton(onClick = onClick) { Text(buttonLabel) }
    }
}

@Composable
internal fun AgentBehaviorSettingsCard(
    settings: AppSettings,
    onUpdateApprovalPolicy: (ApprovalPolicy) -> Unit,
    onUpdateAutoCompact: (Boolean) -> Unit,
    onUpdateMaxAgentSteps: (Int) -> Unit,
    onUpdateEditToolMode: (EditToolMode) -> Unit,
    onUpdateEnableCodeIntelTools: (Boolean) -> Unit,
) {
    SettingsSectionCard(title = "Agent 行为与上下文管理") {
        Text(
            text = "工具审批策略（分级审批下只读/搜索自动放行，写文件与终端命令需确认）",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChipOptionRow(ApprovalPolicy.entries, settings.approvalPolicy, { it.displayName }, onUpdateApprovalPolicy)
        SettingsSwitchRow(
            title = "自动上下文压缩",
            description = "当上下文达到窗口 80% 时自动总结早期对话（始终保留 UI 历史记录）",
            checked = settings.autoCompactEnabled,
            onCheckedChange = onUpdateAutoCompact,
        )
        Text("单次任务最大步数", style = MaterialTheme.typography.labelLarge)
        ChipOptionRow(listOf(10, 20, 40), settings.maxAgentSteps, { "$it 步" }, onUpdateMaxAgentSteps)
        HorizontalDivider()
        Text("文件编辑工具策略（精简上下文，避免重复工具）", style = MaterialTheme.typography.labelLarge)
        Text(
            text = "自动模式仿 OpenCode：GPT-5/Codex/o3/o4 暴露 apply_patch，其余模型暴露 edit_file + write_file。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ChipOptionRow(EditToolMode.entries, settings.editToolMode, { it.displayName }, onUpdateEditToolMode)
        SettingsSwitchRow(
            title = "代码智能扩展工具",
            description = "开启后额外暴露 repo_map（多语言符号地图）与 diagnostics（离线编译诊断），默认关闭以保持精简工具集",
            checked = settings.enableCodeIntelTools,
            onCheckedChange = onUpdateEnableCodeIntelTools,
        )
    }
}

@Composable
internal fun WebSearchSettingsCard(
    searchProvider: SearchProvider,
    searchKey: String,
    showSearchKey: Boolean,
    testingSearch: Boolean,
    searchTestMessage: String?,
    onSelectProvider: (SearchProvider) -> Unit,
    onSearchKeyChange: (String) -> Unit,
    onToggleShowKey: () -> Unit,
    onSave: () -> Unit,
    onTest: () -> Unit,
) {
    SettingsSectionCard(title = "联网搜索（web_search 工具）") {
        ChipOptionRow(SearchProvider.entries, searchProvider, { it.displayName }, onSelectProvider)
        if (searchProvider.requiresKey) {
            SettingsSecretField(
                value = searchKey,
                onValueChange = onSearchKeyChange,
                label = "${searchProvider.displayName} Key（加密存储）",
                visible = showSearchKey,
                onToggleVisible = onToggleShowKey,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onSave) { Text("保存搜索配置") }
            OutlinedButton(onClick = onTest, enabled = !testingSearch) {
                if (testingSearch) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                else Text("测试搜索")
            }
        }
        searchTestMessage?.takeIf { it.isNotBlank() }?.let { msg ->
            Text(
                text = msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (msg.startsWith("测试成功")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
    }
}
