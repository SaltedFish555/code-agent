package com.fish.codeagent.chat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.RollbackSummary
import com.fish.codeagent.agent.TokenEstimator
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.review.CodeReviewEngine
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.settings.ModelProfile
import com.fish.codeagent.settings.SettingsStore
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val repository: ChatRepository,
    private val settingsStore: SettingsStore,
    private val workspaceManager: WorkspaceManager,
    private val gitWorkspaceManager: GitWorkspaceManager,
    private val metadataStore: ConversationMetadataStore? = null,
    private val skillManager: SkillManager? = null,
    private val customCommandStore: CustomCommandStore? = null,
    private val codeReviewEngine: CodeReviewEngine? = null,
) : ViewModel() {
    private val activeId = MutableStateFlow<Long?>(null)
    private val compacting = MutableStateFlow(false)
    private val planApproving = MutableStateFlow(false)
    private val toast = MutableStateFlow<String?>(null)

    private val signalCoordinator = ChatWorkspaceSignalCoordinator(
        workspaceManager = workspaceManager,
        gitWorkspaceManager = gitWorkspaceManager,
        skillManager = skillManager,
        customCommandStore = customCommandStore,
    )
    private val turnLauncher = ChatTurnLauncher(
        repository = repository,
        settingsFlow = settingsStore.settings,
        workspaceManager = workspaceManager,
        signalCoordinator = signalCoordinator,
        skillManager = skillManager,
        customCommandStore = customCommandStore,
        onToast = { toast.value = it },
    )
    private val sessionCoordinator = ChatSessionCoordinator(
        repository = repository,
        settingsFlow = settingsStore.settings,
        workspaceManager = workspaceManager,
        metadataStore = metadataStore,
        signalCoordinator = signalCoordinator,
        activeId = activeId,
        onStopStreaming = { turnLauncher.stop() },
        onToast = { toast.value = it },
        onStopStreamingAndJoin = { turnLauncher.stopAndJoin(it) },
    )

    val reviewState: StateFlow<CodeReviewUiState> = sessionCoordinator.reviewState

    private val pinnedIdsFlow = metadataStore?.pinnedIds ?: flowOf(emptySet())
    private val conversationsFlow = combine(
        repository.observeConversations(),
        pinnedIdsFlow,
    ) { conversations, pinned ->
        val sorted = metadataStore?.sortWithPins(conversations, pinned) ?: conversations
        sorted to pinned
    }
    private val effectiveActiveIdFlow = combine(activeId, conversationsFlow) { selected, (list, _) ->
        selected ?: list.firstOrNull()?.id
    }.distinctUntilChanged()

    private val messagesFlow = effectiveActiveIdFlow.flatMapLatest { id ->
        if (id == null) flowOf(null to emptyList())
        else repository.observeMessages(id).map { id to it }
    }

    val uiState: StateFlow<ChatUiState> = buildChatUiStateFlow(
        conversationsFlow = conversationsFlow,
        effectiveActiveIdFlow = effectiveActiveIdFlow,
        messagesFlow = messagesFlow,
        streamingFlow = turnLauncher.streaming,
        compactingFlow = compacting,
        settingsFlow = settingsStore.settings,
        repository = repository,
        workspaceManager = workspaceManager,
        rulesFileNameFlow = signalCoordinator.rulesFileName,
        gitChangesFlow = signalCoordinator.gitChanges,
        workspaceFilesFlow = signalCoordinator.workspaceFiles,
        invocableSkillsFlow = signalCoordinator.invocableSkills,
        enabledSkillCountFlow = signalCoordinator.enabledSkillCount,
        availableCommandsFlow = signalCoordinator.availableCommands,
        pendingAttachmentsFlow = sessionCoordinator.pendingAttachments,
        toastFlow = toast,
    ).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ChatUiState(),
    )

    init {
        sessionCoordinator.initialize(viewModelScope)
    }

    private fun launchSafe(errorPrefix: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            SafeFileIo.safeRunCatching { block() }
                .onFailure { e -> toast.value = "$errorPrefix：${e.message ?: e.javaClass.simpleName}" }
        }
    }

    private fun launchGuarded(flag: MutableStateFlow<Boolean>, errorPrefix: String, block: suspend () -> Unit) {
        if (!flag.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                SafeFileIo.safeRunCatching { block() }
                    .onFailure { e -> toast.value = "$errorPrefix：${e.message ?: e.javaClass.simpleName}" }
            } finally {
                flag.value = false
            }
        }
    }

    fun consumeToast() { toast.value = null }
    fun showToast(message: String) { toast.value = message }
    fun refreshWorkspaceSignals(workspaceId: String = uiState.value.activeWorkspaceId) =
        signalCoordinator.refresh(viewModelScope, workspaceId)
    fun addImageAttachments(context: Context, uris: List<Uri>) = sessionCoordinator.addImageAttachments(viewModelScope, context, uris)
    fun removeImageAttachment(path: String) = sessionCoordinator.removeImageAttachment(viewModelScope, path)
    fun newConversation(agentMode: Boolean = true) = sessionCoordinator.newConversation(viewModelScope, agentMode)
    fun selectConversation(id: Long) = sessionCoordinator.selectConversation(viewModelScope, id, stopActiveStream = true)
    fun openConversationFromNotification(id: Long) = sessionCoordinator.selectConversation(viewModelScope, id, stopActiveStream = false)
    fun deleteConversation(id: Long) = sessionCoordinator.deleteConversation(viewModelScope, id)
    fun exportConversationMarkdown(id: Long, onReady: (String, String) -> Unit) =
        sessionCoordinator.exportMarkdown(viewModelScope, id, onReady)
    suspend fun searchConversationSnippets(query: String): Map<Long, String> = sessionCoordinator.searchConversationSnippets(query)
    fun exportConversationJson(id: Long, onReady: (String, String) -> Unit) = sessionCoordinator.exportJson(viewModelScope, id, onReady)
    fun stagePendingJsonSave(jsonText: String) = sessionCoordinator.stagePendingJsonSave(jsonText)
    fun clearPendingJsonSave() = sessionCoordinator.clearPendingJsonSave()
    fun writeStagedJsonToUri(context: Context, uri: Uri) = sessionCoordinator.writeStagedJsonToUri(viewModelScope, context, uri)
    fun importConversationJsonFromUri(context: Context, uri: Uri, onImported: (Long) -> Unit = {}) =
        sessionCoordinator.importJsonFromUri(viewModelScope, context, uri, onImported)
    fun importConversationJson(rawJson: String, onImported: (Long) -> Unit = {}) =
        sessionCoordinator.importJson(viewModelScope, rawJson, onImported)
    fun startCodeReview(engine: CodeReviewEngine? = codeReviewEngine) =
        sessionCoordinator.startCodeReview(viewModelScope, engine, uiState.value.activeWorkspaceId)

    fun togglePinConversation(id: Long) {
        val store = metadataStore ?: return
        launchSafe("更新置顶状态失败") {
            toast.value = if (store.togglePinAsync(id)) "已置顶会话" else "已取消置顶"
        }
    }

    fun renameConversation(id: Long, newTitle: String) = launchSafe("重命名失败") {
        if (repository.renameConversation(id, newTitle)) toast.value = "会话已重命名"
    }

    fun upgradeToAgentMode() {
        val convId = activeId.value ?: return
        if (uiState.value.agentMode) return
        launchSafe("切换 Agent 模式失败") {
            repository.updateConversationAgentMode(convId, true)
            toast.value = "已升级为 Agent 模式"
            refreshWorkspaceSignals()
        }
    }

    fun togglePlanMode() {
        val convId = activeId.value ?: return
        if (!uiState.value.agentMode || turnLauncher.isStreamingNow()) return
        val next = !uiState.value.planMode
        launchSafe("切换 Plan 模式失败") {
            repository.updateConversationPlanMode(convId, next)
            toast.value = if (next) "已切换为 Plan 只读规划模式" else "已切回 Agent 执行模式"
        }
    }

    fun approvePlanAndExecute() {
        val convId = activeId.value ?: return
        if (!uiState.value.agentMode || !uiState.value.planMode || turnLauncher.isStreamingNow() || compacting.value) return
        launchGuarded(planApproving, "批准计划失败") {
            repository.updateConversationPlanMode(convId, false)
            if (activeId.value != convId) return@launchGuarded
            turnLauncher.launchSend(
                scope = viewModelScope,
                resolveOrCreateConversationId = { convId },
                trimmedInput = "计划已批准，请严格按照上述实施方案逐步修改并验证。",
                attachments = emptyList(),
                planModeOverride = false,
                isCompacting = { compacting.value },
            )
        }
    }

    fun selectModelProfile(profileId: String) {
        if (turnLauncher.isStreamingNow()) return
        launchSafe("切换模型失败") {
            settingsStore.selectActiveProfile(profileId)
            uiState.value.profiles.firstOrNull { it.id == profileId }?.let { toast.value = "已切换模型：${it.displayLabel()}" }
        }
    }

    fun updateReasoningEffort(effort: String) {
        if (turnLauncher.isStreamingNow()) return
        val normalized = ModelProfile.normalizeReasoningEffort(effort)
        launchSafe("切换推理强度失败") {
            settingsStore.updateActiveReasoningEffort(normalized)
            toast.value = if (normalized.isEmpty()) "已恢复默认推理强度" else "推理强度已切换为 ${normalized.uppercase()}"
        }
    }

    fun enqueueSteeringMessage(text: String) {
        val item = activeId.value?.let { repository.enqueueSteeringMessage(it, text) } ?: return
        toast.value = "已加入排队，将在下一步注入：${item.text.take(20)}"
    }

    fun removeSteeringMessage(messageId: String) { activeId.value?.let { repository.removeSteeringMessage(it, messageId) } }
    fun clearSteeringQueue() { activeId.value?.let { repository.clearSteeringQueue(it) } }

    fun selectSandboxMode(mode: SandboxMode) {
        if (turnLauncher.isStreamingNow()) return
        launchSafe("切换沙箱失败") {
            settingsStore.saveSandboxMode(mode)
            toast.value = "沙箱已切换为：${mode.displayName}"
        }
    }

    fun selectWorkspace(workspaceId: String) {
        if (turnLauncher.isStreamingNow()) return
        sessionCoordinator.resetReviewIfWorkspaceChanged(workspaceId)
        val convId = activeId.value
        signalCoordinator.selectWorkspaceSerialized(
            scope = viewModelScope,
            workspaceId = workspaceId,
            onPersistConversationWorkspace = { if (convId != null) repository.updateConversationWorkspace(convId, workspaceId) },
            onError = { e -> toast.value = "切换工作区失败：${e.message ?: e.javaClass.simpleName}" },
        )
    }

    fun respondApproval(decision: ApprovalDecision) = repository.respondApproval(decision)
    fun respondUserQuestion(answer: String) = repository.respondUserQuestion(answer)

    fun compactNow() {
        val convId = activeId.value ?: return
        if (turnLauncher.isStreamingNow()) return
        launchGuarded(compacting, "压缩失败") {
            val settings = settingsStore.settings.first()
            repository.compactConversation(convId, settings.toLlmConfig(), settings.contextWindowTokens).fold(
                onSuccess = { out ->
                    toast.value = "已压缩 ${out.compactedCount} 条记录（节省约 ${TokenEstimator.formatCompact(out.estimatedSavedTokens)} tokens）"
                },
                onFailure = { err -> toast.value = "压缩失败：${err.message}" },
            )
        }
    }

    fun rollbackLastTurn() = runRollback("撤销") { repository.rollbackLastTurn(it) }
    fun rollbackToTurn(turnId: String) = runRollback("回滚") { repository.rollbackToTurn(it, turnId) }

    fun rollbackSingleFile(turnId: String, relativePath: String) = runRollback("还原", onSuccessMsg = {
        "${if (it.deletedNewCount > 0) "已删除新建文件" else "已还原文件"}：$relativePath"
    }) { repository.rollbackSingleFile(it, turnId, relativePath) }

    private fun runRollback(
        verb: String,
        onSuccessMsg: (RollbackSummary) -> String = { "已$verb：还原 ${it.restoredCount} 个文件，删除 ${it.deletedNewCount} 个新建文件" },
        action: suspend (Long) -> Result<RollbackSummary>,
    ) {
        val convId = activeId.value ?: return
        if (turnLauncher.isStreamingNow()) return
        launchSafe("${verb}失败") {
            action(convId).fold(
                onSuccess = { summary ->
                    toast.value = onSuccessMsg(summary)
                    refreshWorkspaceSignals()
                },
                onFailure = { err -> toast.value = "${verb}失败：${err.message}" },
            )
        }
    }

    fun sendMessage(text: String, planModeOverride: Boolean? = null): Boolean {
        val trimmed = text.trim()
        val attachments = sessionCoordinator.pendingAttachments.value
        if ((trimmed.isEmpty() && attachments.isEmpty()) || turnLauncher.isStreamingNow() || compacting.value) return false
        if (attachments.isEmpty()) {
            when {
                trimmed.equals("/compact", ignoreCase = true) -> {
                    compactNow()
                    return true
                }
                trimmed.equals("/plan", ignoreCase = true) -> {
                    if (!uiState.value.agentMode) {
                        toast.value = "纯对话模式不支持 /plan，请先升级为 Agent 模式"
                        return false
                    }
                    togglePlanMode()
                    return true
                }
                trimmed.equals("/goal", ignoreCase = true) -> {
                    if (!uiState.value.agentMode) {
                        toast.value = "纯对话模式不支持 /goal，请先升级为 Agent 模式"
                        return false
                    }
                    if (uiState.value.goalState?.active == true) cancelGoal()
                    else toast.value = "请输入目标描述，例如：/goal 完成重构并跑通全部测试"
                    return true
                }
            }
        }
        if (trimmed.length > 5 && trimmed.startsWith("/goal", ignoreCase = true) && trimmed[5].isWhitespace()) {
            val objective = trimmed.substring(5).trim()
            if (objective.isNotEmpty()) return startGoal(objective)
        }
        return turnLauncher.launchSend(
            scope = viewModelScope,
            resolveOrCreateConversationId = { activeId.value ?: repository.createConversation().also { activeId.value = it } },
            trimmedInput = trimmed,
            attachments = attachments,
            planModeOverride = planModeOverride,
            isCompacting = { compacting.value },
            initialConversationId = activeId.value,
            onAttachmentsClaimed = sessionCoordinator::consumePendingAttachments,
            onAttachmentsReleased = ::releaseUncommittedAttachments,
        )
    }

    fun editAndResendMessage(messageId: Long, newText: String) {
        activeId.value?.let { turnLauncher.launchEditAndResend(viewModelScope, it, messageId, newText) { compacting.value } }
    }

    fun regenerateMessage(assistantMessageId: Long) {
        activeId.value?.let { turnLauncher.launchRegenerate(viewModelScope, it, assistantMessageId) { compacting.value } }
    }

    fun forkFromMessage(upToMessageId: Long) {
        val convId = activeId.value ?: return
        if (turnLauncher.isStreamingNow() || compacting.value) return
        sessionCoordinator.forkFromMessage(viewModelScope, convId, upToMessageId)
    }

    fun startGoal(objective: String, maxAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS): Boolean {
        val cleanObjective = objective.trim()
        if (cleanObjective.isEmpty() || turnLauncher.isStreamingNow() || compacting.value) return false
        if (activeId.value != null && !uiState.value.agentMode) {
            toast.value = "纯对话模式不支持 /goal，请先升级为 Agent 模式"
            return false
        }
        return turnLauncher.launchGoal(
            scope = viewModelScope,
            resolveOrCreateAgentConversationId = {
                activeId.value ?: repository.createConversation(agentMode = true).also { activeId.value = it }
            },
            cleanObjective = cleanObjective,
            maxAuditRounds = maxAuditRounds,
            attachments = sessionCoordinator.pendingAttachments.value,
            isCompacting = { compacting.value },
            initialConversationId = activeId.value,
            onAttachmentsClaimed = sessionCoordinator::consumePendingAttachments,
            onAttachmentsReleased = ::releaseUncommittedAttachments,
        )
    }

    private fun releaseUncommittedAttachments(paths: List<String>, convId: Long?) =
        sessionCoordinator.restoreOrDeletePendingAttachments(viewModelScope, convId, paths)

    fun cancelGoal() {
        val convId = activeId.value
        stopStreaming()
        if (convId != null) {
            launchSafe("终止 Goal 失败") {
                repository.cancelGoal(convId)
                toast.value = "已终止 Goal 自主验收"
            }
        }
    }

    fun clearTodos() {
        val convId = activeId.value ?: return
        if (!turnLauncher.isStreamingNow()) launchSafe("清空待办失败") { repository.clearTodos(convId) }
    }

    fun clearSubagentRuns() { activeId.value?.let { repository.clearCompletedSubagentRuns(it) } }
    fun stopStreaming() = turnLauncher.stop()

    companion object {
        fun factory(
            repository: ChatRepository,
            settingsStore: SettingsStore,
            workspaceManager: WorkspaceManager,
            gitWorkspaceManager: GitWorkspaceManager,
            metadataStore: ConversationMetadataStore? = null,
            skillManager: SkillManager? = null,
            customCommandStore: CustomCommandStore? = null,
            codeReviewEngine: CodeReviewEngine? = null,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(ChatViewModel::class.java)) {
                    "Unknown ViewModel class: ${modelClass.name}"
                }
                return ChatViewModel(
                    repository = repository,
                    settingsStore = settingsStore,
                    workspaceManager = workspaceManager,
                    gitWorkspaceManager = gitWorkspaceManager,
                    metadataStore = metadataStore,
                    skillManager = skillManager,
                    customCommandStore = customCommandStore,
                    codeReviewEngine = codeReviewEngine,
                ) as T
            }
        }
    }
}
