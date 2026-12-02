package com.fish.codeagent.subagent

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.fish.codeagent.ui.components.ManagerAddButton
import com.fish.codeagent.ui.components.ManagerEmptyState
import com.fish.codeagent.ui.components.ManagerErrorBanner
import com.fish.codeagent.ui.components.ManagerItemCard
import com.fish.codeagent.ui.components.ManagerSheetTopBar
import com.fish.codeagent.ui.components.StatusBadgeChip
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private enum class AgentScopeFilter(val label: String, val scope: SubagentScope?) {
    ALL("全部", null),
    PROJECT("项目", SubagentScope.PROJECT),
    PROJECT_CLAUDE(".claude", SubagentScope.PROJECT_CLAUDE),
    GLOBAL("全局", SubagentScope.GLOBAL),
    BUILTIN("内置", SubagentScope.BUILTIN),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentsManagerSheet(
    subagentStore: SubagentStore,
    workspaceId: String? = null,
    workspaceHostDir: File? = null,
    onChanged: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var filter by remember { mutableStateOf(AgentScopeFilter.ALL) }
    var effectiveAgents by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var allAgents by remember { mutableStateOf<List<SubagentProfile>>(emptyList()) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var inspectingAgent by remember { mutableStateOf<SubagentProfile?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var reloadVersion by remember { mutableIntStateOf(0) }

    LaunchedEffect(workspaceHostDir, reloadVersion) {
        val (eff, all) = withContext(Dispatchers.IO) {
            subagentStore.discoverAgents(workspaceHostDir) to subagentStore.discoverAllAgents(workspaceHostDir)
        }
        effectiveAgents = eff
        allAgents = all
    }

    val effectiveByName = remember(effectiveAgents) { effectiveAgents.associateBy { it.name.lowercase() } }
    val visibleAgents = remember(filter, effectiveAgents, allAgents) {
        filter.scope?.let { target -> allAgents.filter { it.scope == target } } ?: effectiveAgents
    }
    val customCount = remember(effectiveAgents) { effectiveAgents.count { it.scope != SubagentScope.BUILTIN } }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = MaterialTheme.colorScheme.surface) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            ManagerSheetTopBar(
                title = "子代理角色（Subagents）",
                subtitle = "共 ${effectiveAgents.size} 个生效 · 其中自定义 $customCount 个",
            ) {
                ManagerAddButton("新建子代理", onClick = { showCreateDialog = true })
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AgentScopeFilter.entries.forEach { item ->
                    val count = if (item == AgentScopeFilter.ALL) effectiveAgents.size else allAgents.count { it.scope == item.scope }
                    FilterChip(selected = filter == item, onClick = { filter = item }, label = { Text("${item.label} ($count)") })
                }
            }

            Text(
                text = "优先级：项目（${workspaceId?.let { "$it/" }.orEmpty()}.codeagent/agents）> .claude/agents（只读）> 全局 > 内置。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            statusMessage?.takeIf { it.isNotBlank() }?.let { msg ->
                ManagerErrorBanner(message = msg, isError = false, onDismiss = { statusMessage = null })
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (visibleAgents.isEmpty()) {
                ManagerEmptyState(
                    message = when (filter) {
                        AgentScopeFilter.PROJECT -> "当前工作区尚未创建 .codeagent/agents/*.md 子代理，可点击右上角「新建子代理」。"
                        AgentScopeFilter.PROJECT_CLAUDE -> "当前工作区未发现 .claude/agents/*.md 只读配置。"
                        AgentScopeFilter.GLOBAL -> "暂无自定义全局子代理，可新建或将内置角色复制到全局定制。"
                        else -> "暂无可用子代理"
                    },
                )
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(visibleAgents, key = { "${it.scope.name}:${it.name}:${it.sourcePath}" }) { profile ->
                        val shadowedBy = effectiveByName[profile.name.lowercase()]?.takeIf { it.scope != profile.scope }?.scope
                        AgentCardItem(profile, shadowedBy, onClick = { inspectingAgent = profile })
                    }
                }
            }
        }
    }

    inspectingAgent?.let { activeInspect ->
        fun onMutated(msg: String) {
            inspectingAgent = null
            statusMessage = msg
            reloadVersion++
            onChanged()
        }
        AgentDetailDialog(
            profile = activeInspect,
            subagentStore = subagentStore,
            onSaved = ::onMutated,
            onDeleted = ::onMutated,
            onDismiss = { inspectingAgent = null },
        )
    }

    if (showCreateDialog) {
        CreateAgentDialog(
            subagentStore = subagentStore,
            workspaceId = workspaceId,
            workspaceHostDir = workspaceHostDir,
            onCreated = { created ->
                showCreateDialog = false
                statusMessage = "已创建${created.scope.displayName}子代理 ${created.name}"
                reloadVersion++
                onChanged()
            },
            onDismiss = { showCreateDialog = false },
        )
    }
}

@Composable
private fun AgentCardItem(profile: SubagentProfile, shadowedBy: SubagentScope?, onClick: () -> Unit) {
    val toolsPreview = remember(profile) { profile.effectiveAllowedTools().joinToString(", ") }
    ManagerItemCard(onClick = onClick) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = profile.name,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                AgentScopeBadge(profile.scope)
                AgentPermissionBadge(profile.readOnly)
                if (shadowedBy != null) StatusBadgeChip("被${shadowedBy.displayName}覆盖", horizontalPadding = 5.dp)
            }
            Text(
                text = profile.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "最多 ${profile.maxSteps} 步 · 工具：$toolsPreview",
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun AgentScopeBadge(scope: SubagentScope) {
    val (bg, fg) = when (scope) {
        SubagentScope.PROJECT -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        SubagentScope.PROJECT_CLAUDE -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        SubagentScope.GLOBAL -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.primary
        SubagentScope.BUILTIN -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    StatusBadgeChip(scope.displayName, containerColor = bg, contentColor = fg, fontSize = 10.5.sp)
}

@Composable
internal fun AgentPermissionBadge(readOnly: Boolean) {
    val dark = isSystemInDarkTheme()
    val (bg, fg) = when {
        readOnly -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        dark -> Color(0xFF451A03) to Color(0xFFFCD34D)
        else -> Color(0xFFFEF3C7) to Color(0xFFB45309)
    }
    StatusBadgeChip(if (readOnly) "只读" else "可写", containerColor = bg, contentColor = fg, horizontalPadding = 5.dp)
}
