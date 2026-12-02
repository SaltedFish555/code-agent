package com.fish.codeagent.chat.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fish.codeagent.chat.ChatViewModel
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.goal.TodoProgressBar
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.review.CodeReviewEngine
import com.fish.codeagent.settings.SettingsStore
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.subagent.SubagentActivityCard
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.tasks.BackgroundTaskSnapshot
import com.fish.codeagent.tasks.BackgroundTaskStatus
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    workspaceManager: WorkspaceManager,
    gitWorkspaceManager: GitWorkspaceManager,
    codeReviewEngine: CodeReviewEngine,
    settingsStore: SettingsStore,
    onOpenSettings: () -> Unit,
    skillManager: SkillManager? = null,
    memoryStore: MemoryStore? = null,
    hookStore: HookStore? = null,
    permissionStore: PermissionStore? = null,
    backgroundTaskManager: BackgroundTaskManager? = null,
    subagentStore: SubagentStore? = null,
    customCommandStore: CustomCommandStore? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val reviewState by viewModel.reviewState.collectAsStateWithLifecycle()
    val emptyBgTasksFlow = remember { MutableStateFlow<List<BackgroundTaskSnapshot>>(emptyList()) }
    val backgroundTasks by (backgroundTaskManager?.tasks ?: emptyBgTasksFlow).collectAsStateWithLifecycle()
    val runningBgTaskCount = backgroundTasks.count { it.status == BackgroundTaskStatus.RUNNING }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var inputText by rememberSaveable { mutableStateOf("") }
    var activeOverlay by remember { mutableStateOf<ChatOverlay?>(null) }

    val mediaActions = rememberComposerMediaActions(
        onImagesPicked = { uris -> viewModel.addImageAttachments(context, uris) },
        onDictationText = { spoken ->
            inputText = when {
                inputText.isBlank() -> spoken
                inputText.last().isWhitespace() -> inputText + spoken
                else -> "$inputText $spoken"
            }
        },
    )
    val sessionTransferActions = rememberSessionTransferActions(
        viewModel = viewModel,
        onImported = { scope.launch { drawerState.close() } },
    )

    fun startCodeReview() {
        activeOverlay = ChatOverlay.CodeReview
        viewModel.startCodeReview(codeReviewEngine)
    }

    LaunchedEffect(state.toastMessage) {
        val msg = state.toastMessage ?: return@LaunchedEffect
        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        viewModel.consumeToast()
    }

    val pendingForThisConv = state.agentState.pendingApproval?.takeIf {
        it.conversationId == state.activeConversationId
    }
    val pendingQuestionForThisConv = state.agentState.pendingQuestion?.takeIf {
        it.conversationId == state.activeConversationId
    }
    val runningToolForThisConv = state.agentState.takeIf {
        it.isRunning &&
            it.conversationId == state.activeConversationId &&
            it.activeToolName != null &&
            it.pendingApproval == null &&
            it.pendingQuestion == null
    }
    val activeStatusBanner = state.agentState.statusBanner?.takeIf {
        state.agentState.conversationId == state.activeConversationId
    } ?: state.pureChatStatusBanner ?: if (state.isCompacting) "正在总结并压缩早期对话上下文..." else null

    fun dispatchSlash(cmd: SlashCommand) {
        if (cmd.agentOnly && !state.agentMode) {
            viewModel.showToast("纯对话模式不支持 ${cmd.command}，请先升级为 Agent 模式")
            return
        }
        when (cmd) {
            SlashCommand.GOAL -> {
                if (state.goalState?.active == true) viewModel.cancelGoal()
                else activeOverlay = ChatOverlay.GoalLaunch
            }
            SlashCommand.PLAN -> viewModel.togglePlanMode()
            SlashCommand.COMPACT -> viewModel.compactNow()
            SlashCommand.CHANGES -> activeOverlay = ChatOverlay.GitChanges
            SlashCommand.CHECKPOINTS -> activeOverlay = ChatOverlay.Checkpoints
            SlashCommand.REVIEW -> startCodeReview()
            SlashCommand.RULES -> activeOverlay = ChatOverlay.Rules
            SlashCommand.COMMANDS -> activeOverlay = ChatOverlay.Commands
            SlashCommand.SKILLS -> activeOverlay = ChatOverlay.Skills
            SlashCommand.AGENTS -> activeOverlay = ChatOverlay.Agents
            SlashCommand.MEMORY -> activeOverlay = ChatOverlay.Memory
            SlashCommand.HOOKS -> activeOverlay = ChatOverlay.Hooks
            SlashCommand.PERMISSIONS -> activeOverlay = ChatOverlay.Permissions
            SlashCommand.TASKS -> activeOverlay = ChatOverlay.BackgroundTasks
            SlashCommand.NEW -> activeOverlay = ChatOverlay.NewConversation
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ConversationDrawer(
                conversations = state.conversations,
                pinnedIds = state.pinnedConversationIds,
                activeConversationId = state.activeConversationId,
                onSelect = { id ->
                    viewModel.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onCreateNew = {
                    scope.launch { drawerState.close() }
                    activeOverlay = ChatOverlay.NewConversation
                },
                onTogglePin = viewModel::togglePinConversation,
                onRename = viewModel::renameConversation,
                onCopyMarkdown = { id ->
                    viewModel.exportConversationMarkdown(id) { title, markdown ->
                        val ok = copyTextBounded(context, title, markdown)
                        viewModel.showToast(if (ok) "已复制 Markdown 到剪贴板" else "内容过大，请导出为 JSON 文件")
                    }
                },
                onShareMarkdown = { id ->
                    viewModel.exportConversationMarkdown(id) { title, markdown ->
                        if (!shareTextBounded(context, "text/plain", "$title.md", markdown, "导出会话为 Markdown")) {
                            viewModel.showToast("内容过大或无法分享，请导出为 JSON 文件")
                        }
                    }
                },
                onExportJson = { id ->
                    viewModel.exportConversationJson(id) { title, jsonText ->
                        activeOverlay = ChatOverlay.JsonExport(SessionJsonExportPayload(title, jsonText))
                    }
                },
                onImportJsonClick = {
                    scope.launch { drawerState.close() }
                    activeOverlay = ChatOverlay.JsonImport
                },
                onSearchMessages = viewModel::searchConversationSnippets,
                onDelete = viewModel::deleteConversation,
            )
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .imePadding(),
        ) {
            ChatTopBar(
                state = state,
                onOpenDrawer = { scope.launch { drawerState.open() } },
                onSelectModelProfile = viewModel::selectModelProfile,
                onOpenSettings = onOpenSettings,
                onOpenGitChanges = { activeOverlay = ChatOverlay.GitChanges },
                onOpenCheckpoints = { activeOverlay = ChatOverlay.Checkpoints },
                onNewConversation = { activeOverlay = ChatOverlay.NewConversation },
            )

            AgentStatusStrip(
                agentMode = state.agentMode,
                planMode = state.planMode,
                sandboxMode = state.effectiveSandboxMode,
                workspaceId = state.activeWorkspaceId,
                rulesFileName = state.projectRulesFileName,
                usageRatio = state.contextUsageRatio,
                isStreaming = state.isStreaming,
                onClickMode = {
                    if (!state.agentMode) {
                        activeOverlay = ChatOverlay.UpgradeToAgent
                    } else {
                        viewModel.showToast("Agent 会话不可切回纯对话，如需纯对话请点右上角「+」新建")
                    }
                },
                onTogglePlanMode = viewModel::togglePlanMode,
                onClickSandbox = { activeOverlay = ChatOverlay.Sandbox },
                onClickWorkspace = { activeOverlay = ChatOverlay.Workspace },
                onClickRules = { activeOverlay = ChatOverlay.Rules },
                onClickContext = { activeOverlay = ChatOverlay.ContextInspector },
                enabledSkillCount = state.enabledSkillCount,
                onClickSkills = skillManager?.let { { activeOverlay = ChatOverlay.Skills } },
                reasoningEffort = state.reasoningEffort,
                onSelectReasoningEffort = viewModel::updateReasoningEffort,
                runningBgTaskCount = runningBgTaskCount,
                onClickBgTasks = backgroundTaskManager?.let { { activeOverlay = ChatOverlay.BackgroundTasks } },
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (!state.isApiConfigured) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "尚未配置 API Key，配置后即可开始对话",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                        TextButton(onClick = onOpenSettings) { Text("去设置") }
                    }
                }
            }

            if (activeStatusBanner != null) {
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 1.8.dp)
                        Text(
                            text = activeStatusBanner,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                        )
                    }
                }
            }

            if (state.todos.isNotEmpty() || state.goalState?.active == true) {
                TodoProgressBar(state.todos, state.goalState, state.isStreaming, viewModel::cancelGoal, viewModel::clearTodos)
            }
            if (state.subagentRuns.isNotEmpty()) {
                SubagentActivityCard(runs = state.subagentRuns, onClearCompleted = viewModel::clearSubagentRuns)
            }

            ChatMessageListPane(
                state = state,
                runningToolForThisConv = runningToolForThisConv,
                pendingForThisConv = pendingForThisConv,
                pendingQuestionForThisConv = pendingQuestionForThisConv,
                onEditUserMessage = { activeOverlay = ChatOverlay.EditMessage(it) },
                onRegenerateAssistant = { viewModel.regenerateMessage(it.id) },
                onForkFromMessage = { viewModel.forkFromMessage(it.id) },
                onApprovalDecision = viewModel::respondApproval,
                onAnswerQuestion = viewModel::respondUserQuestion,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )

            val hasCompletedReply = state.messages.lastOrNull()?.let {
                it.role == MessageRole.ASSISTANT && it.status == MessageStatus.DONE && it.content.isNotBlank()
            } == true
            val showPlanApproval = state.agentMode && state.planMode && !state.isStreaming && !state.isCompacting && hasCompletedReply
            if (showPlanApproval) PlanApprovalBanner(viewModel::approvePlanAndExecute, viewModel::togglePlanMode)
            if (state.queuedSteeringMessages.isNotEmpty()) {
                SteeringQueueBar(state.queuedSteeringMessages, viewModel::removeSteeringMessage, viewModel::clearSteeringQueue)
            }

            ComposerDock(
                inputText = inputText,
                onInputChange = { inputText = it },
                agentMode = state.agentMode,
                planMode = state.planMode,
                isStreaming = state.isStreaming,
                isCompacting = state.isCompacting,
                workspaceFiles = state.workspaceFiles,
                pendingAttachments = state.pendingAttachments,
                onPickImages = mediaActions.openImagePicker,
                onRemoveAttachment = viewModel::removeImageAttachment,
                onVoiceInput = mediaActions.startDictation,
                onSend = {
                    val toSend = inputText.trim()
                    val isEmptyInput = toSend.isEmpty() && state.pendingAttachments.isEmpty()
                    if (isEmptyInput || state.isStreaming || state.isCompacting) return@ComposerDock
                    if (state.pendingAttachments.isEmpty()) {
                        SlashCommand.fromExactInput(toSend)?.let { cmd ->
                            if (!cmd.agentOnly || state.agentMode) {
                                inputText = ""
                                dispatchSlash(cmd)
                            } else {
                                viewModel.showToast("纯对话模式不支持 ${cmd.command}，请先升级为 Agent 模式")
                            }
                            return@ComposerDock
                        }
                    }
                    if (viewModel.sendMessage(toSend)) inputText = ""
                },
                onStop = viewModel::stopStreaming,
                onSlashCommand = ::dispatchSlash,
                customCommands = state.customCommands,
                onSelectCustomCommand = { inputText = "/${it.name} " },
                invocableSkills = state.availableSkills,
                onSelectSkillSlash = { inputText = "/${it.name} " },
                onQueueSteering = {
                    val toQueue = inputText.trim()
                    if (toQueue.isNotEmpty()) {
                        inputText = ""
                        viewModel.enqueueSteeringMessage(toQueue)
                    }
                },
            )
        }
    }

    val overlayDeps = remember(
        workspaceManager, gitWorkspaceManager, settingsStore, skillManager,
        memoryStore, hookStore, permissionStore, backgroundTaskManager, subagentStore, customCommandStore,
    ) {
        ChatOverlayDeps(
            workspaceManager, gitWorkspaceManager, settingsStore, skillManager,
            memoryStore, hookStore, permissionStore, backgroundTaskManager, subagentStore, customCommandStore,
        )
    }
    ChatScreenOverlays(
        activeOverlay = activeOverlay,
        state = state,
        reviewState = reviewState,
        viewModel = viewModel,
        deps = overlayDeps,
        onOpenSettings = onOpenSettings,
        onStartReview = ::startCodeReview,
        onInvokeSkill = { inputText = "/${it.name} " },
        onInsertCommand = { inputText = it },
        onSaveJsonToFile = sessionTransferActions.saveJsonToDocument,
        onPickJsonFile = sessionTransferActions.openJsonDocument,
        onDismiss = { activeOverlay = null },
    )
}
