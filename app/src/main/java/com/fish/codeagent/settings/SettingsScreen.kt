package com.fish.codeagent.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.hooks.HookScope
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.hooks.HooksManagerSheet
import com.fish.codeagent.memory.MemoryManagerSheet
import com.fish.codeagent.memory.MemoryScope
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.permissions.PermissionsManagerSheet
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.skills.SkillsManagerSheet
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    skillManager: SkillManager? = null,
    memoryStore: MemoryStore? = null,
    hookStore: HookStore? = null,
    permissionStore: PermissionStore? = null,
    activeWorkspaceId: String = WorkspaceManager.DEFAULT_ID,
    activeWorkspaceHostDir: File? = null,
    onSkillsChanged: () -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var searchProvider by remember { mutableStateOf(uiState.settings.searchProvider) }
    var searchKey by remember { mutableStateOf(uiState.settings.searchApiKey) }
    var showSearchKey by remember { mutableStateOf(false) }
    var searchInitialized by remember { mutableStateOf(false) }
    var showSkillsSheet by remember { mutableStateOf(false) }
    var skillsVersion by remember { mutableIntStateOf(0) }
    var skillsSummary by remember { mutableStateOf("") }
    var showMemorySheet by remember { mutableStateOf(false) }
    var memorySummary by remember { mutableStateOf("") }
    var showHooksSheet by remember { mutableStateOf(false) }
    var hooksVersion by remember { mutableIntStateOf(0) }
    var hooksSummary by remember { mutableStateOf("") }
    var showPermissionsSheet by remember { mutableStateOf(false) }
    var permissionsVersion by remember { mutableIntStateOf(0) }
    var permissionsSummary by remember { mutableStateOf("") }

    LaunchedEffect(skillManager, activeWorkspaceHostDir, skillsVersion) {
        if (skillManager != null) {
            SafeFileIo.safeRunCatching {
                val skills = withContext(Dispatchers.IO) { skillManager.discoverSkills(activeWorkspaceHostDir) }
                skillsSummary = "已启用 ${skills.count { it.enabled }} / ${skills.size} 个技能"
            }
        }
    }

    LaunchedEffect(memoryStore, activeWorkspaceHostDir, showMemorySheet) {
        if (memoryStore != null && !showMemorySheet) {
            SafeFileIo.safeRunCatching {
                memorySummary = withContext(Dispatchers.IO) {
                    val globalCount = memoryStore.list(scope = MemoryScope.GLOBAL).size
                    val projectCount = activeWorkspaceHostDir?.let {
                        memoryStore.list(workspaceHostDir = it, scope = MemoryScope.PROJECT).size
                    } ?: 0
                    "全局 $globalCount 条 · 当前项目「$activeWorkspaceId」$projectCount 条"
                }
            }
        }
    }

    LaunchedEffect(hookStore, activeWorkspaceHostDir, hooksVersion, showHooksSheet) {
        if (hookStore != null && !showHooksSheet) {
            SafeFileIo.safeRunCatching {
                hooksSummary = withContext(Dispatchers.IO) {
                    val rules = hookStore.loadEffectiveRules(activeWorkspaceHostDir)
                    "已启用 ${rules.count { it.enabled }} / ${rules.size} 条（全局 ${rules.count { it.scope == HookScope.GLOBAL }} · 项目 ${rules.count { it.scope == HookScope.PROJECT }}）"
                }
            }
        }
    }

    LaunchedEffect(permissionStore, activeWorkspaceHostDir, permissionsVersion, showPermissionsSheet) {
        if (permissionStore != null && !showPermissionsSheet) {
            SafeFileIo.safeRunCatching {
                permissionsSummary = withContext(Dispatchers.IO) {
                    val rules = permissionStore.loadEffectiveRules(activeWorkspaceHostDir)
                    val allow = rules.count { it.enabled && it.effect == PermissionEffect.ALLOW }
                    val ask = rules.count { it.enabled && it.effect == PermissionEffect.ASK }
                    val deny = rules.count { it.enabled && it.effect == PermissionEffect.DENY }
                    "已启用 ${rules.count { it.enabled }} / ${rules.size} 条（ALLOW $allow · ASK $ask · DENY $deny）"
                }
            }
        }
    }

    LaunchedEffect(uiState.isLoaded, uiState.settings.searchProvider, uiState.settings.searchApiKey) {
        if (uiState.isLoaded && !searchInitialized) {
            searchProvider = uiState.settings.searchProvider
            searchKey = uiState.settings.searchApiKey
            searchInitialized = true
        }
    }

    LaunchedEffect(uiState.toastMessage) {
        val msg = uiState.toastMessage ?: return@LaunchedEffect
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        viewModel.consumeToast()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(windowInsets = WindowInsets(0), title = { Text("设置", fontWeight = FontWeight.SemiBold) })
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            ModelProfilesCard(
                uiState = uiState,
                onSaveProfile = viewModel::saveProfile,
                onSelectActive = viewModel::selectActiveProfile,
                onDeleteProfile = viewModel::deleteProfile,
                onTestConnection = viewModel::testConnection,
                onClearConnectionProbe = viewModel::clearConnectionProbe,
            )
            SandboxSettingsCard(
                isLoaded = uiState.isLoaded,
                config = uiState.settings.toSandboxConfig(),
                onUpdateMode = viewModel::updateSandboxMode,
                onUpdateNetworkMode = viewModel::updateSandboxNetworkMode,
                onUpdateAllowedDomains = viewModel::updateSandboxAllowedDomains,
                onUpdateProtectSensitiveFiles = viewModel::updateSandboxProtectSensitiveFiles,
                onUpdateAutoApprove = viewModel::updateSandboxAutoApprove,
            )
            AgentBehaviorSettingsCard(
                settings = uiState.settings,
                onUpdateApprovalPolicy = viewModel::updateApprovalPolicy,
                onUpdateAutoCompact = viewModel::updateAutoCompact,
                onUpdateMaxAgentSteps = viewModel::updateMaxAgentSteps,
                onUpdateEditToolMode = viewModel::updateEditToolMode,
                onUpdateEnableCodeIntelTools = viewModel::updateEnableCodeIntelTools,
            )
            if (skillManager != null) {
                SettingsManagerEntryCard(
                    title = "Agent 技能（SKILL.md）",
                    description = "遵循 Codex / OpenCode / Claude Code 标准的渐进式技能体系：提示词仅注入已启用技能的元信息，执行时通过 load_skill 按需加载完整正文。",
                    summary = skillsSummary.ifBlank { "已启用 0 / 0 个技能" },
                    buttonLabel = "管理技能",
                    onClick = { showSkillsSheet = true },
                )
            }
            if (memoryStore != null) {
                SettingsManagerEntryCard(
                    title = "持久化记忆（Memory）",
                    description = "跨会话自动保存你的偏好、行为反馈与项目关键决策，以 Markdown + MEMORY.md 索引存储。",
                    summary = memorySummary,
                    buttonLabel = "管理持久化记忆",
                    onClick = { showMemorySheet = true },
                )
            }
            if (hookStore != null) {
                SettingsManagerEntryCard(
                    title = "生命周期 Hooks（拦截与自动检查）",
                    description = "类似 Claude Code 的 PreToolUse / PostToolUse / Stop / SessionStart 钩子，支持零延迟原生正则守护与 Debian 沙箱 Shell 脚本，聊天中输入 /hooks 也可快速管理。",
                    summary = hooksSummary,
                    buttonLabel = "管理生命周期 Hooks",
                    onClick = { showHooksSheet = true },
                )
            }
            if (permissionStore != null) {
                SettingsManagerEntryCard(
                    title = "细粒度权限规则（Allow / Ask / Deny）",
                    description = "Claude Code 风格声明式权限规则：DENY 始终拦截，ASK 强制人工确认，ALLOW 按命令或路径 Glob 自动放行（永不绕过只读/敏感文件/提权保护）。聊天中输入 /permissions 也可快速管理。",
                    summary = permissionsSummary,
                    buttonLabel = "管理权限规则",
                    onClick = { showPermissionsSheet = true },
                )
            }
            WebSearchSettingsCard(
                searchProvider = searchProvider,
                searchKey = searchKey,
                showSearchKey = showSearchKey,
                testingSearch = uiState.testingSearch,
                searchTestMessage = uiState.searchTestMessage,
                onSelectProvider = { searchProvider = it },
                onSearchKeyChange = { searchKey = it },
                onToggleShowKey = { showSearchKey = !showSearchKey },
                onSave = { viewModel.saveSearch(searchProvider, searchKey) },
                onTest = { viewModel.testSearch(searchProvider, searchKey) },
            )
            McpServersCard(
                servers = uiState.settings.mcpServers,
                statuses = uiState.mcpStatuses,
                onSave = viewModel::saveMcpServer,
                onToggle = viewModel::toggleMcpServer,
                onDelete = viewModel::deleteMcpServer,
                onTest = viewModel::testMcpServer,
            )
            LinuxEnvSettingsCard(
                uiState = uiState,
                onSaveRootfsUrl = viewModel::saveRootfsUrl,
                onSelectMirror = viewModel::selectMirror,
                onInstall = { url -> viewModel.startInstall(url) },
                onImportLocal = { uri -> viewModel.importLocalRootfs(context, uri) },
                onSelfCheck = viewModel::runSelfCheck,
                onReset = viewModel::resetEnvironment,
            )
        }
    }

    if (showSkillsSheet && skillManager != null) {
        SkillsManagerSheet(
            skillManager = skillManager,
            workspaceId = activeWorkspaceId,
            workspaceHostDir = activeWorkspaceHostDir,
            onChanged = {
                skillsVersion++
                onSkillsChanged()
            },
            onDismiss = { showSkillsSheet = false },
        )
    }
    if (showMemorySheet && memoryStore != null) {
        MemoryManagerSheet(
            memoryStore = memoryStore,
            workspaceId = activeWorkspaceId,
            workspaceHostDir = activeWorkspaceHostDir,
            onDismiss = { showMemorySheet = false },
        )
    }
    if (showHooksSheet && hookStore != null) {
        HooksManagerSheet(
            hookStore = hookStore,
            workspaceId = activeWorkspaceId,
            workspaceHostDir = activeWorkspaceHostDir,
            onChanged = { hooksVersion++ },
            onDismiss = { showHooksSheet = false },
        )
    }
    if (showPermissionsSheet && permissionStore != null) {
        PermissionsManagerSheet(
            permissionStore = permissionStore,
            workspaceId = activeWorkspaceId,
            workspaceHostDir = activeWorkspaceHostDir,
            onChanged = { permissionsVersion++ },
            onDismiss = { showPermissionsSheet = false },
        )
    }
}
