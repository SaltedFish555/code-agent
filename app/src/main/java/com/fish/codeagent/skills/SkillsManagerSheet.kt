package com.fish.codeagent.skills

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import com.fish.codeagent.ui.components.StatusBadgeChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

private enum class SkillScopeFilter(val label: String, val scope: SkillScope?) {
    ALL("全部", null),
    PROJECT("项目", SkillScope.PROJECT),
    GLOBAL("全局", SkillScope.GLOBAL),
    BUNDLED("内置", SkillScope.BUNDLED),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsManagerSheet(
    skillManager: SkillManager,
    workspaceId: String? = null,
    workspaceHostDir: File? = null,
    onInvokeSkill: ((SkillDescriptor) -> Unit)? = null,
    onChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val coroutineScope = rememberCoroutineScope()

    var filter by remember { mutableStateOf(SkillScopeFilter.ALL) }
    var effectiveSkills by remember { mutableStateOf<List<SkillDescriptor>>(emptyList()) }
    var allSkills by remember { mutableStateOf<List<SkillDescriptor>>(emptyList()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var inspectingSkill by remember { mutableStateOf<SkillDescriptor?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var reloadJob by remember { mutableStateOf<Job?>(null) }
    val toggleMutex = remember { Mutex() }

    fun reloadSkills() {
        reloadJob?.cancel()
        reloadJob = coroutineScope.launch {
            withContext(Dispatchers.IO) {
                SafeFileIo.safeRunCatching {
                    val all = skillManager.discoverAllSkills(workspaceHostDir)
                    val effByName = linkedMapOf<String, SkillDescriptor>()
                    all.forEach { effByName.putIfAbsent(it.name.lowercase(), it) }
                    effByName.values.toList() to all
                }
            }.fold(
                onSuccess = { (eff, all) ->
                    effectiveSkills = eff
                    allSkills = all
                },
                onFailure = { statusMessage = "加载技能失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    LaunchedEffect(workspaceHostDir) { reloadSkills() }

    val effectiveByName = remember(effectiveSkills) { effectiveSkills.associateBy { it.name.lowercase() } }
    val visibleSkills = remember(filter, effectiveSkills, allSkills) {
        val scope = filter.scope
        if (scope == null) effectiveSkills else allSkills.filter { it.scope == scope }
    }
    val enabledCount = remember(effectiveSkills) { effectiveSkills.count { it.enabled } }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = "Agent 技能（SKILL.md）",
                subtitle = "已启用 $enabledCount / ${effectiveSkills.size} · 渐进式按需加载",
            ) { ManagerAddButton("新建技能", onClick = { showCreateDialog = true }) }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SkillScopeFilter.entries.forEach { item ->
                    val count = if (item == SkillScopeFilter.ALL) effectiveSkills.size else allSkills.count { it.scope == item.scope }
                    FilterChip(selected = filter == item, onClick = { filter = item }, label = { Text("${item.label} ($count)") })
                }
            }

            Text(
                text = if (workspaceId != null) "优先级：项目（$workspaceId/.agents/skills）> 全局 > 内置；输入 /<技能名> 可直接触发。"
                else "优先级：项目（.agents/skills）> 全局 > 内置；仅启用技能的元信息会注入提示词。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            statusMessage?.takeIf { it.isNotBlank() }?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (visibleSkills.isEmpty()) {
                ManagerEmptyState(
                    message = when (filter) {
                        SkillScopeFilter.PROJECT -> "当前工作区尚未配置项目级技能，可点右上角「新建技能」创建。"
                        SkillScopeFilter.GLOBAL -> "暂无自定义全局技能，可新建或将内置技能复制到全局进行定制。"
                        else -> "暂无可用技能"
                    },
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visibleSkills, key = { "${it.scope.name}:${it.name}:${it.sourcePath}" }) { skill ->
                        val shadowedBy = effectiveByName[skill.name.lowercase()]?.takeIf { it.scope != skill.scope }?.scope
                        SkillCardItem(
                            skill = skill,
                            shadowedBy = shadowedBy,
                            onClick = { inspectingSkill = skill },
                            onToggleEnabled = { nextEnabled ->
                                coroutineScope.launch {
                                    val res = toggleMutex.withLock {
                                        withContext(Dispatchers.IO) {
                                            SafeFileIo.safeRunCatching { skillManager.setEnabled(skill.name, nextEnabled) }
                                        }
                                    }
                                    res.fold(
                                        onSuccess = {
                                            reloadSkills()
                                            onChanged()
                                        },
                                        onFailure = { statusMessage = "更新技能状态失败：${it.message ?: "未知错误"}" },
                                    )
                                }
                            },
                        )
                    }
                }
            }
        }
    }

    inspectingSkill?.let { activeInspect ->
        SkillDetailDialog(
            skill = activeInspect,
            skillManager = skillManager,
            workspaceHostDir = workspaceHostDir,
            onInvokeSkill = onInvokeSkill?.let { invoker ->
                { chosen ->
                    inspectingSkill = null
                    onDismiss()
                    invoker(chosen)
                }
            },
            onSaved = { msg ->
                inspectingSkill = null
                statusMessage = msg
                reloadSkills()
                onChanged()
            },
            onDeleted = { msg ->
                inspectingSkill = null
                statusMessage = msg
                reloadSkills()
                onChanged()
            },
            onDismiss = { inspectingSkill = null },
        )
    }

    if (showCreateDialog) {
        CreateSkillDialog(
            skillManager = skillManager,
            workspaceId = workspaceId,
            workspaceHostDir = workspaceHostDir,
            onCreated = { created ->
                showCreateDialog = false
                statusMessage = "已创建${created.scope.displayName}技能 /${created.name}"
                reloadSkills()
                onChanged()
            },
            onDismiss = { showCreateDialog = false },
        )
    }
}

@Composable
private fun SkillCardItem(
    skill: SkillDescriptor,
    shadowedBy: SkillScope?,
    onClick: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
) {
    ManagerItemCard(onClick = onClick, enabled = skill.enabled) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "/${skill.name}",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (skill.enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    SkillScopeBadge(skill.scope)
                    val tag = when {
                        shadowedBy != null -> "被${shadowedBy.displayName}覆盖"
                        skill.disableModelInvocation -> "仅手动"
                        !skill.userInvocable -> "仅后台"
                        else -> null
                    }
                    tag?.let { StatusBadgeChip(it, fontWeight = FontWeight.Normal, horizontalPadding = 5.dp) }
                }
                Text(
                    text = skill.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(checked = skill.enabled, onCheckedChange = onToggleEnabled)
        }
    }
}

@Composable
internal fun SkillScopeBadge(scope: SkillScope) {
    val (bg, fg) = when (scope) {
        SkillScope.PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        SkillScope.GLOBAL -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        SkillScope.BUNDLED -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    StatusBadgeChip(scope.displayName, containerColor = bg, contentColor = fg, fontSize = 10.5.sp)
}
