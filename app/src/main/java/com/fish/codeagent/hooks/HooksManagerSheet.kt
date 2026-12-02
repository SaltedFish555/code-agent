package com.fish.codeagent.hooks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.permissions.RuleManagerSheetScaffold
import com.fish.codeagent.permissions.RulePresetsCard
import com.fish.codeagent.permissions.RuleToggleCard
import com.fish.codeagent.permissions.rememberRuleStoreUiController
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.StatusBadgeChip
import java.io.File

private enum class HookScopeFilter(val label: String, val scope: HookScope?) {
    ALL("全部", null),
    GLOBAL("全局", HookScope.GLOBAL),
    PROJECT("项目", HookScope.PROJECT),
}

@Composable
fun HooksManagerSheet(
    hookStore: HookStore,
    workspaceId: String? = null,
    workspaceHostDir: File? = null,
    onChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val controller = rememberRuleStoreUiController(
        workspaceHostDir = workspaceHostDir,
        loadErrorLabel = "Hook 规则",
        loadRules = { hookStore.loadEffectiveRules(workspaceHostDir) },
        onChanged = onChanged,
    )
    var filter by remember { mutableStateOf(HookScopeFilter.ALL) }
    var editingRule by remember { mutableStateOf<HookRule?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingDeleteRule by remember { mutableStateOf<HookRule?>(null) }

    val rules = controller.rules
    val visibleRules = remember(filter, rules) {
        val target = filter.scope
        if (target == null) rules else rules.filter { it.scope == target }
    }
    val enabledCount = remember(rules) { rules.count { it.enabled } }
    val presetTargetScope = if (filter == HookScopeFilter.PROJECT && workspaceHostDir != null) {
        HookScope.PROJECT
    } else {
        HookScope.GLOBAL
    }

    RuleManagerSheetScaffold(
        title = "生命周期 Hooks",
        subtitle = "已启用 $enabledCount / ${rules.size} 条 · 工具拦截与自动检查",
        hintText = if (workspaceId != null) {
            "全局：hooks.json · 项目：$workspaceId/.codeagent/hooks.json（自动发现 .claude/settings.json，可单独开关禁用）"
        } else {
            "全局：hooks.json · 原生正则守护无需 Debian 环境，Shell Hook 在沙箱内运行。"
        },
        filters = HookScopeFilter.entries,
        selectedFilter = filter,
        filterLabel = { item ->
            val count = if (item.scope == null) rules.size else rules.count { it.scope == item.scope }
            "${item.label} ($count)"
        },
        onSelectFilter = { filter = it },
        showPresets = controller.showPresets,
        presetsLabel = "一键模板",
        onTogglePresets = { controller.showPresets = !controller.showPresets },
        statusMessage = controller.statusMessage,
        isErrorStatus = controller.isErrorStatus,
        onDismissStatus = { controller.statusMessage = null },
        onCreate = { showCreateDialog = true },
        onDismiss = onDismiss,
    ) {
        if (controller.showPresets) {
            item(key = "presets_section") {
                val installedIds = rules.filter { it.scope == presetTargetScope }.mapNotNull { it.presetId }.toSet()
                RulePresetsCard(
                    title = "内置一键模板（添加到${presetTargetScope.displayName}）",
                    presets = HookPresets.templates,
                    isAdded = { it.id in installedIds },
                    onAdd = { preset ->
                        controller.mutate(
                            successMessage = { saved -> "已添加${saved.scope.displayName}模板「${saved.name}」" },
                        ) { hookStore.addPreset(preset.id, presetTargetScope, workspaceHostDir) }
                    },
                ) { preset ->
                    Text(preset.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                    Text(
                        text = preset.description,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (visibleRules.isEmpty()) {
            item(key = "empty_placeholder") {
                ManagerEmptyState(
                    message = when (filter) {
                        HookScopeFilter.PROJECT -> "当前工作区尚未配置项目级 Hook，可点击「新建」或「一键模板」添加。"
                        HookScopeFilter.GLOBAL -> "暂无全局 Hook，可点击「一键模板」快速启用常见守护规则。"
                        HookScopeFilter.ALL -> "尚未配置任何 Hook 规则。默认不自动启用任何模板，请按需一键添加或自定义。"
                    },
                )
            }
        } else {
            items(items = visibleRules, key = { "${it.scope.name}:${it.readOnly}:${it.id}" }) { rule ->
                HookRuleCard(
                    rule = rule,
                    onClick = { editingRule = rule },
                    onToggleEnabled = { nextEnabled ->
                        controller.mutate {
                            if (rule.readOnly && workspaceHostDir != null) {
                                hookStore.setImportedRuleEnabled(workspaceHostDir, rule.id, nextEnabled)
                            } else {
                                hookStore.setRuleEnabled(rule.id, rule.scope, nextEnabled, workspaceHostDir)
                            }
                        }
                    },
                    onRequestDelete = { pendingDeleteRule = rule },
                )
            }
        }
    }

    if (showCreateDialog || editingRule != null) {
        HookEditorDialog(
            initialRule = editingRule,
            defaultScope = presetTargetScope,
            workspaceId = workspaceId,
            workspaceHostDir = workspaceHostDir,
            onSave = { updated, prevScope ->
                controller.mutate(
                    successMessage = { saved ->
                        showCreateDialog = false
                        editingRule = null
                        "已保存${saved.scope.displayName} Hook「${saved.name}」"
                    },
                ) { hookStore.saveRule(updated, workspaceHostDir, previousScope = prevScope) }
            },
            onDelete = { toDelete ->
                editingRule = null
                pendingDeleteRule = toDelete
            },
            onDismiss = {
                showCreateDialog = false
                editingRule = null
            },
        )
    }

    pendingDeleteRule?.let { target ->
        ConfirmDeleteDialog(
            title = "删除 Hook 规则？",
            message = "确定要删除「${target.name}」吗？",
            onConfirm = {
                pendingDeleteRule = null
                controller.mutate(successMessage = { "已删除 Hook「${target.name}」" }) {
                    hookStore.deleteRule(target.id, target.scope, workspaceHostDir)
                }
            },
            onDismiss = { pendingDeleteRule = null },
        )
    }
}

@Composable
private fun HookRuleCard(
    rule: HookRule,
    onClick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val isProject = rule.scope == HookScope.PROJECT
    RuleToggleCard(
        enabled = rule.enabled,
        readOnly = rule.readOnly,
        onClick = onClick,
        onToggleEnabled = onToggleEnabled,
        onRequestDelete = onRequestDelete,
        deleteContentDescription = "删除 Hook",
    ) {
        Text(
            text = rule.name,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (rule.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusBadgeChip(
                text = rule.event.shortLabel,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.primary,
            )
            StatusBadgeChip(text = rule.actionType.shortLabel)
            StatusBadgeChip(
                text = if (rule.readOnly) ".claude 只读" else rule.scope.displayName,
                containerColor = if (isProject) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                contentColor = if (isProject) MaterialTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val previewLine = buildString {
            if (rule.event.supportsToolMatcher) append("tool: ").append(rule.toolMatcher).append("  ")
            if (rule.actionType == HookActionType.REGEX_GUARD) {
                append('/').append(rule.argPattern).append('/')
            } else {
                append("$ ").append(rule.command.replace('\n', ' '))
            }
        }
        Text(
            text = previewLine,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
