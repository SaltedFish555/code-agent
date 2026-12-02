package com.fish.codeagent.permissions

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ConfirmDeleteDialog
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerSectionHeader
import com.fish.codeagent.ui.components.StatusBadgeChip
import java.io.File

private enum class PermissionScopeFilter(val label: String, val scope: PermissionScope?) {
    ALL("全部", null),
    GLOBAL("全局", PermissionScope.GLOBAL),
    PROJECT("项目", PermissionScope.PROJECT),
    CLAUDE(".claude 只读", PermissionScope.CLAUDE_IMPORT),
}

private val EFFECT_DISPLAY_ORDER = listOf(PermissionEffect.DENY, PermissionEffect.ASK, PermissionEffect.ALLOW)

internal fun effectColor(effect: PermissionEffect): Color = when (effect) {
    PermissionEffect.DENY -> Color(0xFFDC2626)
    PermissionEffect.ASK -> Color(0xFFD97706)
    PermissionEffect.ALLOW -> Color(0xFF059669)
}

@Composable
fun PermissionsManagerSheet(
    permissionStore: PermissionStore,
    workspaceId: String? = null,
    workspaceHostDir: File? = null,
    onChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val controller = rememberRuleStoreUiController(
        workspaceHostDir = workspaceHostDir,
        loadErrorLabel = "权限规则",
        loadRules = { permissionStore.loadEffectiveRules(workspaceHostDir) },
        onChanged = onChanged,
    )
    var filter by remember { mutableStateOf(PermissionScopeFilter.ALL) }
    var editingRule by remember { mutableStateOf<PermissionRule?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var pendingDeleteRule by remember { mutableStateOf<PermissionRule?>(null) }

    val rules = controller.rules
    val visibleRules = remember(filter, rules) {
        val target = filter.scope
        if (target == null) rules else rules.filter { it.scope == target }
    }
    val groupedRules = remember(visibleRules) {
        EFFECT_DISPLAY_ORDER.mapNotNull { effect ->
            visibleRules.filter { it.effect == effect }.takeIf { it.isNotEmpty() }?.let { effect to it }
        }
    }
    val enabledCount = remember(rules) { rules.count { it.enabled } }
    val presetTargetScope = if (filter == PermissionScopeFilter.PROJECT && workspaceHostDir != null) {
        PermissionScope.PROJECT
    } else {
        PermissionScope.GLOBAL
    }

    RuleManagerSheetScaffold(
        title = "权限规则（Allow / Ask / Deny）",
        subtitle = "已启用 $enabledCount / ${rules.size} 条 · 优先级 DENY > ASK > ALLOW",
        hintText = if (workspaceId != null) {
            "全局：permissions/rules.json · 项目：$workspaceId/.codeagent/permissions.json（自动只读导入 .claude/settings.json，可单独开关禁用）"
        } else {
            "全局：permissions/rules.json · ALLOW 永不绕过 Plan/只读、敏感文件、提权或通配高危命令。"
        },
        filters = PermissionScopeFilter.entries,
        selectedFilter = filter,
        filterLabel = { item ->
            val count = if (item.scope == null) rules.size else rules.count { it.scope == item.scope }
            "${item.label} ($count)"
        },
        onSelectFilter = { filter = it },
        showPresets = controller.showPresets,
        presetsLabel = "一键预设",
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
                    title = "安全一键预设（添加到${presetTargetScope.displayName}）",
                    presets = PermissionPresets.all,
                    isAdded = { it.id in installedIds },
                    onAdd = { preset ->
                        controller.mutate(
                            successMessage = { saved -> "已添加${saved.scope.displayName}预设「${preset.title}」" },
                        ) { permissionStore.addPreset(preset.id, presetTargetScope, workspaceHostDir) }
                    },
                ) { preset ->
                    val accent = effectColor(preset.effect)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusBadgeChip(preset.effect.shortLabel, containerColor = accent.copy(alpha = 0.14f), contentColor = accent)
                        Text(
                            text = preset.title,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = preset.displaySpec(),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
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

        if (groupedRules.isEmpty()) {
            item(key = "empty_placeholder") {
                ManagerEmptyState(
                    message = when (filter) {
                        PermissionScopeFilter.PROJECT -> "当前工作区尚未配置项目级权限规则，可点击「新建」或「一键预设」添加。"
                        PermissionScopeFilter.GLOBAL -> "暂无全局权限规则，可点击「一键预设」快速添加常用规则。"
                        PermissionScopeFilter.CLAUDE -> "当前工作区未发现 .claude/settings.json 权限配置。"
                        PermissionScopeFilter.ALL -> "尚未配置任何细粒度权限规则。可点「一键预设」或「新建」，也可在工具审批卡片中一键「始终允许同类」。"
                    },
                )
            }
        } else {
            groupedRules.forEach { (effect, group) ->
                item(key = "header_${effect.name}") {
                    val accent = effectColor(effect)
                    ManagerSectionHeader(
                        badgeText = "${effect.shortLabel} (${group.size})",
                        badgeContainerColor = accent.copy(alpha = 0.14f),
                        badgeContentColor = accent,
                        subtitle = when (effect) {
                            PermissionEffect.DENY -> "最高优先级 · 始终拦截"
                            PermissionEffect.ASK -> "高于 ALLOW · 强制人工确认"
                            PermissionEffect.ALLOW -> "跳过确认 · 不绕过安全底线"
                        },
                    )
                }
                items(items = group, key = { "${it.scope.name}:${it.id}" }) { rule ->
                    PermissionRuleCard(
                        rule = rule,
                        onClick = { editingRule = rule },
                        onToggleEnabled = { nextEnabled ->
                            controller.mutate {
                                permissionStore.setRuleEnabled(rule.id, rule.scope, nextEnabled, workspaceHostDir)
                            }
                        },
                        onRequestDelete = { pendingDeleteRule = rule },
                    )
                }
            }
        }
    }

    if (showCreateDialog || editingRule != null) {
        PermissionRuleEditorDialog(
            initialRule = editingRule,
            defaultScope = presetTargetScope,
            workspaceId = workspaceId,
            workspaceHostDir = workspaceHostDir,
            onSave = { updated, prevScope ->
                controller.mutate(
                    successMessage = { saved ->
                        showCreateDialog = false
                        editingRule = null
                        "已保存${saved.scope.displayName}规则 ${saved.toClaudeSpec()}"
                    },
                ) { permissionStore.saveRule(updated, workspaceHostDir, previousScope = prevScope) }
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
            title = "删除权限规则？",
            message = "确定要删除 ${target.effect.shortLabel} ${target.toClaudeSpec()} 吗？",
            onConfirm = {
                pendingDeleteRule = null
                controller.mutate(successMessage = { "已删除规则 ${target.toClaudeSpec()}" }) {
                    permissionStore.deleteRule(target.id, target.scope, workspaceHostDir)
                }
            },
            onDismiss = { pendingDeleteRule = null },
        )
    }
}

@Composable
private fun PermissionRuleCard(
    rule: PermissionRule,
    onClick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onRequestDelete: () -> Unit,
) {
    val accent = effectColor(rule.effect)
    val (scopeBg, scopeFg) = when (rule.scope) {
        PermissionScope.PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        PermissionScope.CLAUDE_IMPORT -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        PermissionScope.GLOBAL -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    RuleToggleCard(
        enabled = rule.enabled,
        readOnly = rule.readOnly,
        borderColor = if (rule.enabled) accent.copy(alpha = 0.35f) else MaterialTheme.colorScheme.outlineVariant,
        onClick = onClick,
        onToggleEnabled = onToggleEnabled,
        onRequestDelete = onRequestDelete,
        deleteContentDescription = "删除规则",
    ) {
        Text(
            text = rule.toClaudeSpec(),
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (rule.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusBadgeChip(rule.effect.shortLabel, containerColor = accent.copy(alpha = 0.14f), contentColor = accent)
            StatusBadgeChip(rule.scope.displayName, containerColor = scopeBg, contentColor = scopeFg)
        }
        if (rule.note.isNotBlank()) {
            Text(
                text = rule.note,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
