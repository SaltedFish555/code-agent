package com.fish.codeagent.chat

import com.fish.codeagent.agent.AgentRuntimeState
import com.fish.codeagent.agent.QueuedSteeringMessage
import com.fish.codeagent.agent.SessionUsageStats
import com.fish.codeagent.agent.TurnCheckpoint
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.commands.CustomCommand
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.review.CodeReviewReport
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.settings.AppSettings
import com.fish.codeagent.settings.ModelProfile
import com.fish.codeagent.skills.SkillDescriptor
import com.fish.codeagent.subagent.SubagentRunSnapshot
import com.fish.codeagent.workspace.WorkspaceInfo
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

data class CodeReviewUiState(
    val workspaceId: String = "",
    val isLoading: Boolean = false,
    val report: CodeReviewReport? = null,
    val error: String? = null,
)

data class ChatUiState(
    val conversations: List<ConversationEntity> = emptyList(),
    val pinnedConversationIds: Set<Long> = emptySet(),
    val activeConversationId: Long? = null,
    val activeTitle: String = ChatRepository.DEFAULT_TITLE,
    val activeWorkspaceId: String = WorkspaceManager.DEFAULT_ID,
    val agentMode: Boolean = true,
    val planMode: Boolean = false,
    val sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val sandboxNetworkMode: SandboxNetworkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
    val messages: List<MessageEntity> = emptyList(),
    val messagesLoadedForId: Long? = null,
    val isStreaming: Boolean = false,
    val isCompacting: Boolean = false,
    val isApiConfigured: Boolean = false,
    val modelName: String = "",
    val activeProfileId: String = ModelProfile.DEFAULT_PROFILE_ID,
    val activeProfileLabel: String = "",
    val reasoningEffort: String = "",
    val profiles: List<ModelProfile> = emptyList(),
    val contextWindowTokens: Int = AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS,
    val autoCompactEnabled: Boolean = true,
    val lastPromptTokens: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val sessionUsage: SessionUsageStats = SessionUsageStats(),
    val compactedSummary: String = "",
    val projectRulesFileName: String? = null,
    val gitChangeCount: Int = 0,
    val agentState: AgentRuntimeState = AgentRuntimeState(),
    val pureChatStatusBanner: String? = null,
    val latestCheckpoint: TurnCheckpoint? = null,
    val checkpoints: List<TurnCheckpoint> = emptyList(),
    val workspaces: List<WorkspaceInfo> = emptyList(),
    val workspaceFiles: List<String> = emptyList(),
    val availableSkills: List<SkillDescriptor> = emptyList(),
    val enabledSkillCount: Int = 0,
    val customCommands: List<CustomCommand> = emptyList(),
    val pendingAttachments: List<String> = emptyList(),
    val queuedSteeringMessages: List<QueuedSteeringMessage> = emptyList(),
    val todos: List<TodoItem> = emptyList(),
    val goalState: GoalState? = null,
    val subagentRuns: List<SubagentRunSnapshot> = emptyList(),
    val toastMessage: String? = null,
) {
    val contextUsageRatio: Float
        get() = if (contextWindowTokens > 0) {
            (lastPromptTokens.toFloat() / contextWindowTokens.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val effectiveSandboxMode: SandboxMode
        get() = if (planMode) SandboxMode.READ_ONLY else sandboxMode
}

private data class RuntimeMetaSnapshot(
    val agentState: AgentRuntimeState,
    val checkpointsByConv: Map<Long, List<TurnCheckpoint>>,
    val pureChatBanner: Pair<Long, String>?,
    val fallbackWorkspaceId: String,
)

private data class MetaSnapshot(
    val isStreaming: Boolean,
    val isCompacting: Boolean,
    val settings: AppSettings,
    val runtime: RuntimeMetaSnapshot,
)

private data class RuntimeExtrasSnapshot(
    val todosByConv: Map<Long, List<TodoItem>>,
    val goalsByConv: Map<Long, GoalState>,
    val usageByConv: Map<Long, SessionUsageStats>,
    val steeringByConv: Map<Long, List<QueuedSteeringMessage>>,
    val subagentRuns: List<SubagentRunSnapshot>,
)

private data class InputExtrasSnapshot(
    val workspaceFiles: List<String>,
    val pendingAttachments: List<String>,
    val skills: Triple<List<SkillDescriptor>, Int, List<CustomCommand>>,
    val runtimeExtras: RuntimeExtrasSnapshot,
)

private data class SignalSnapshot(
    val workspaces: List<WorkspaceInfo>,
    val rulesFile: String?,
    val gitCount: Int,
    val extras: InputExtrasSnapshot,
    val toastMsg: String?,
)

internal fun buildChatUiStateFlow(
    conversationsFlow: Flow<Pair<List<ConversationEntity>, Set<Long>>>,
    effectiveActiveIdFlow: Flow<Long?>,
    messagesFlow: Flow<Pair<Long?, List<MessageEntity>>>,
    streamingFlow: StateFlow<Boolean>,
    compactingFlow: StateFlow<Boolean>,
    settingsFlow: Flow<AppSettings>,
    repository: ChatRepository,
    workspaceManager: WorkspaceManager,
    rulesFileNameFlow: StateFlow<String?>,
    gitChangesFlow: StateFlow<Int>,
    workspaceFilesFlow: StateFlow<List<String>>,
    invocableSkillsFlow: StateFlow<List<SkillDescriptor>>,
    enabledSkillCountFlow: StateFlow<Int>,
    availableCommandsFlow: StateFlow<List<CustomCommand>>,
    pendingAttachmentsFlow: StateFlow<List<String>>,
    toastFlow: StateFlow<String?>,
): Flow<ChatUiState> {
    val runtimeMetaFlow = combine(
        repository.agentState,
        repository.checkpointsByConversation,
        repository.pureChatStatusBanner,
        workspaceManager.activeWorkspaceId,
        ::RuntimeMetaSnapshot,
    )
    val metaFlow = combine(streamingFlow, compactingFlow, settingsFlow, runtimeMetaFlow, ::MetaSnapshot)
    val skillsFlow = combine(invocableSkillsFlow, enabledSkillCountFlow, availableCommandsFlow, ::Triple)
    val runtimeExtrasFlow = combine(
        repository.todosByConversation,
        repository.goalsByConversation,
        repository.usageByConversation,
        repository.steeringQueuesByConversation,
        repository.subagentRuns,
        ::RuntimeExtrasSnapshot,
    )
    val inputExtrasFlow = combine(workspaceFilesFlow, pendingAttachmentsFlow, skillsFlow, runtimeExtrasFlow, ::InputExtrasSnapshot)
    val signalsFlow = combine(workspaceManager.workspaces, rulesFileNameFlow, gitChangesFlow, inputExtrasFlow, toastFlow, ::SignalSnapshot)

    return combine(conversationsFlow, effectiveActiveIdFlow, messagesFlow, metaFlow, signalsFlow) {
        (conversations, pinnedIds), resolvedId, (msgConvId, rawMessages), meta, signals ->
        val conv = conversations.firstOrNull { it.id == resolvedId }
        val convCheckpoints = resolvedId?.let { meta.runtime.checkpointsByConv[it] }.orEmpty()
        val messagesReady = resolvedId != null && msgConvId == resolvedId
        val extras = signals.extras
        val rtExtras = extras.runtimeExtras
        val (availSkills, enabledSkills, commands) = extras.skills
        val hasAuthHeader = meta.settings.activeProfile.customHeaders.entries.any { (k, v) ->
            k.trim().equals("Authorization", ignoreCase = true) && v.trim().isNotBlank()
        }
        ChatUiState(
            conversations = conversations,
            pinnedConversationIds = pinnedIds,
            activeConversationId = resolvedId,
            activeTitle = conv?.title ?: ChatRepository.DEFAULT_TITLE,
            activeWorkspaceId = conv?.workspaceId ?: meta.runtime.fallbackWorkspaceId,
            agentMode = conv?.agentMode ?: true,
            planMode = (conv?.agentMode ?: true) && (conv?.planMode ?: false),
            sandboxMode = meta.settings.sandboxMode,
            sandboxNetworkMode = meta.settings.sandboxNetworkMode,
            messages = if (messagesReady) rawMessages else emptyList(),
            messagesLoadedForId = if (messagesReady) resolvedId else null,
            isStreaming = meta.isStreaming || meta.runtime.agentState.isRunning,
            isCompacting = meta.isCompacting,
            isApiConfigured = (meta.settings.apiKey.isNotBlank() || hasAuthHeader) && meta.settings.baseUrl.isNotBlank(),
            modelName = meta.settings.model,
            activeProfileId = meta.settings.activeProfileId,
            activeProfileLabel = meta.settings.activeProfile.displayLabel(),
            reasoningEffort = meta.settings.activeProfile.reasoningEffort,
            profiles = meta.settings.profiles,
            contextWindowTokens = meta.settings.contextWindowTokens,
            autoCompactEnabled = meta.settings.autoCompactEnabled,
            lastPromptTokens = conv?.lastPromptTokens ?: 0,
            totalPromptTokens = conv?.totalPromptTokens ?: 0L,
            totalCompletionTokens = conv?.totalCompletionTokens ?: 0L,
            sessionUsage = resolvedId?.let { rtExtras.usageByConv[it] } ?: SessionUsageStats(),
            compactedSummary = conv?.compactedSummary.orEmpty(),
            projectRulesFileName = signals.rulesFile,
            gitChangeCount = signals.gitCount,
            agentState = meta.runtime.agentState,
            pureChatStatusBanner = meta.runtime.pureChatBanner?.takeIf { it.first == resolvedId }?.second,
            latestCheckpoint = convCheckpoints.firstOrNull(),
            checkpoints = convCheckpoints,
            workspaces = signals.workspaces,
            workspaceFiles = extras.workspaceFiles,
            availableSkills = availSkills,
            enabledSkillCount = enabledSkills,
            customCommands = commands,
            pendingAttachments = extras.pendingAttachments,
            queuedSteeringMessages = resolvedId?.let { rtExtras.steeringByConv[it] }.orEmpty(),
            todos = resolvedId?.let { rtExtras.todosByConv[it] }.orEmpty(),
            goalState = resolvedId?.let { rtExtras.goalsByConv[it] },
            subagentRuns = if (resolvedId == null) emptyList()
            else rtExtras.subagentRuns.filter { it.conversationId == resolvedId || it.conversationId == 0L },
            toastMessage = signals.toastMsg,
        )
    }
}
