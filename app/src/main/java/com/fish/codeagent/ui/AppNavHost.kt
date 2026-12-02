package com.fish.codeagent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.fish.codeagent.AppContainer
import com.fish.codeagent.chat.ChatViewModel
import com.fish.codeagent.chat.ui.ChatScreen
import com.fish.codeagent.runtime.InstallState
import com.fish.codeagent.settings.SettingsScreen
import com.fish.codeagent.settings.SettingsViewModel
import com.fish.codeagent.terminal.TerminalScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class TopTab(val route: String, val label: String, val icon: ImageVector) {
    Chat("chat", "对话", Icons.Default.ChatBubbleOutline),
    Terminal("terminal", "终端", Icons.Default.Terminal),
    Settings("settings", "设置", Icons.Default.Settings),
}

@Composable
fun AppNavHost(container: AppContainer) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    val chatFactory = remember(container) {
        ChatViewModel.factory(
            repository = container.chatRepository,
            settingsStore = container.settingsStore,
            workspaceManager = container.workspaceManager,
            gitWorkspaceManager = container.gitWorkspaceManager,
            metadataStore = container.conversationMetadataStore,
            skillManager = container.skillManager,
            customCommandStore = container.customCommandStore,
            codeReviewEngine = container.codeReviewEngine,
        )
    }
    val settingsFactory = remember(container) {
        SettingsViewModel.factory(
            settingsStore = container.settingsStore,
            llmClient = container.llmClient,
            webSearchTool = container.webSearchTool,
            mcpManager = container.mcpManager,
            installer = container.rootfsInstaller,
            runtime = container.linuxRuntime,
        )
    }
    val chatViewModel: ChatViewModel = viewModel(factory = chatFactory)
    val settingsViewModel: SettingsViewModel = viewModel(factory = settingsFactory)

    val installState by container.rootfsInstaller.state.collectAsStateWithLifecycle()
    val pendingOpenConvId by container.pendingOpenConversationId.collectAsStateWithLifecycle()
    val activeWorkspaceId by container.workspaceManager.activeWorkspaceId.collectAsStateWithLifecycle()
    val workspaces by container.workspaceManager.workspaces.collectAsStateWithLifecycle()
    val cachedHostDir = workspaces.firstOrNull { it.id == activeWorkspaceId }?.hostDir
    val activeWorkspaceHostDir by produceState(initialValue = cachedHostDir, activeWorkspaceId, cachedHostDir) {
        value = cachedHostDir ?: withContext(Dispatchers.IO) {
            container.workspaceManager.hostDirFor(activeWorkspaceId)
        }
    }

    fun navigateTo(tab: TopTab) {
        navController.navigate(tab.route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    LaunchedEffect(pendingOpenConvId) {
        val convId = pendingOpenConvId ?: return@LaunchedEffect
        chatViewModel.openConversationFromNotification(convId)
        navigateTo(TopTab.Chat)
        container.consumePendingOpenConversation()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            Column {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp,
                ) {
                    TopTab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = { navigateTo(tab) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            if (currentRoute == TopTab.Chat.route && installState is InstallState.NotInstalled) {
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Linux 终端环境尚未安装（不影响聊天与文件工具）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                        TextButton(onClick = { navigateTo(TopTab.Terminal) }) {
                            Text("去安装")
                        }
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = TopTab.Chat.route,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                composable(TopTab.Chat.route) {
                    ChatScreen(
                        viewModel = chatViewModel,
                        workspaceManager = container.workspaceManager,
                        gitWorkspaceManager = container.gitWorkspaceManager,
                        codeReviewEngine = container.codeReviewEngine,
                        settingsStore = container.settingsStore,
                        onOpenSettings = { navigateTo(TopTab.Settings) },
                        skillManager = container.skillManager,
                        memoryStore = container.memoryStore,
                        hookStore = container.hookStore,
                        permissionStore = container.permissionStore,
                        backgroundTaskManager = container.backgroundTaskManager,
                        subagentStore = container.subagentStore,
                        customCommandStore = container.customCommandStore,
                    )
                }
                composable(TopTab.Terminal.route) {
                    TerminalScreen(
                        paths = container.runtimePaths,
                        installer = container.rootfsInstaller,
                        workspaceManager = container.workspaceManager,
                        onInstallClick = { settingsViewModel.startInstall() },
                        onOpenSettings = { navigateTo(TopTab.Settings) },
                    )
                }
                composable(TopTab.Settings.route) {
                    SettingsScreen(
                        viewModel = settingsViewModel,
                        skillManager = container.skillManager,
                        memoryStore = container.memoryStore,
                        hookStore = container.hookStore,
                        permissionStore = container.permissionStore,
                        activeWorkspaceId = activeWorkspaceId,
                        activeWorkspaceHostDir = activeWorkspaceHostDir,
                        onSkillsChanged = { chatViewModel.refreshWorkspaceSignals() },
                    )
                }
            }
        }
    }
}
