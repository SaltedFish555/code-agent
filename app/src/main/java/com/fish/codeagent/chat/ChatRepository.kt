package com.fish.codeagent.chat

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.AgentRuntimeState
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.CompactionOutcome
import com.fish.codeagent.agent.ContextCompactor
import com.fish.codeagent.agent.QueuedSteeringMessage
import com.fish.codeagent.agent.RollbackSummary
import com.fish.codeagent.agent.SessionUsageStats
import com.fish.codeagent.agent.SessionUsageTracker
import com.fish.codeagent.agent.SteeringQueue
import com.fish.codeagent.agent.TurnCheckpoint
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.subagent.SubagentRunSnapshot
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

class ChatRepository(
    private val dao: ChatDao,
    private val llmClient: OpenAiCompatClient,
    private val agentLoop: AgentLoop,
    private val checkpointManager: CheckpointManager,
    private val workspaceManager: WorkspaceManager,
    private val contextCompactor: ContextCompactor = ContextCompactor(dao, llmClient),
    private val todoStore: TodoStore? = null,
    private val sessionUsageTracker: SessionUsageTracker? = null,
    private val steeringQueue: SteeringQueue = SteeringQueue(),
    private val backgroundTaskManager: BackgroundTaskManager? = null,
    private val subagentRunner: SubagentRunner? = null,
    private val toolOutputSpillStore: ToolOutputSpillStore? = null,
    private val onClearConversationAlerts: (Long) -> Unit = {},
) {
    private val pureChatStreamer = PureChatStreamer(dao, llmClient, sessionUsageTracker)

    val agentState: StateFlow<AgentRuntimeState> = agentLoop.state
    val pureChatStatusBanner: StateFlow<Pair<Long, String>?> = pureChatStreamer.statusBanner
    val checkpointsByConversation: StateFlow<Map<Long, List<TurnCheckpoint>>> = checkpointManager.checkpointsByConversation
    val todosByConversation: StateFlow<Map<Long, List<TodoItem>>> = todoStore?.todos ?: MutableStateFlow(emptyMap())
    val goalsByConversation: StateFlow<Map<Long, GoalState>> = todoStore?.goals ?: MutableStateFlow(emptyMap())
    val usageByConversation: StateFlow<Map<Long, SessionUsageStats>> =
        sessionUsageTracker?.usageByConversation ?: MutableStateFlow(emptyMap())
    val steeringQueuesByConversation: StateFlow<Map<Long, List<QueuedSteeringMessage>>> =
        steeringQueue.queuesByConversation
    val subagentRuns: StateFlow<List<SubagentRunSnapshot>> = subagentRunner?.runs ?: MutableStateFlow(emptyList())

    fun observeConversations(): Flow<List<ConversationEntity>> = dao.observeConversations()
    suspend fun getConversation(conversationId: Long): ConversationEntity? = dao.getConversation(conversationId)
    fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> = dao.observeMessages(conversationId)
    suspend fun recoverInterruptedStreams() = dao.markOrphanStreaming()

    suspend fun createConversation(
        title: String = DEFAULT_TITLE,
        workspaceId: String = workspaceManager.activeWorkspaceId.value,
        agentMode: Boolean = true,
    ): Long {
        val now = System.currentTimeMillis()
        return dao.insertConversation(
            ConversationEntity(
                title = title,
                createdAt = now,
                updatedAt = now,
                workspaceId = workspaceId,
                agentMode = agentMode,
            ),
        )
    }

    suspend fun updateConversationWorkspace(conversationId: Long, workspaceId: String) =
        dao.updateConversationWorkspace(conversationId, workspaceId)

    suspend fun updateConversationAgentMode(conversationId: Long, agentMode: Boolean) =
        dao.updateConversationAgentMode(conversationId, agentMode)

    suspend fun updateConversationPlanMode(conversationId: Long, planMode: Boolean) =
        dao.updateConversationPlanMode(conversationId, planMode)

    suspend fun renameConversation(conversationId: Long, newTitle: String): Boolean {
        val cleaned = newTitle.replace('\n', ' ').trim().take(48)
        if (cleaned.isEmpty()) return false
        dao.updateConversationHeader(conversationId, cleaned, System.currentTimeMillis())
        return true
    }

    suspend fun searchMessages(query: String): List<MessageEntity> =
        query.trim().takeIf { it.isNotEmpty() }?.let { dao.searchMessages(it) } ?: emptyList()

    suspend fun exportConversationMarkdown(conversationId: Long): Result<Pair<String, String>> = SafeFileIo.safeRunCatching {
        val conv = dao.getConversation(conversationId) ?: error("会话不存在")
        conv.title.ifBlank { DEFAULT_TITLE } to ConversationMarkdownExporter.format(conv, dao.getMessages(conversationId))
    }

    suspend fun exportConversationJson(conversationId: Long, pinned: Boolean = false): Result<Pair<String, String>> =
        SafeFileIo.safeRunCatching {
            val conv = dao.getConversation(conversationId) ?: error("会话不存在")
            val meta = SessionExportMeta(pinned = pinned, sourceConversationId = conv.id)
            conv.title.ifBlank { DEFAULT_TITLE } to SessionTransferHelper.exportJsonBundle(conv, dao.getMessages(conversationId), meta)
        }

    suspend fun importConversationJson(rawJson: String): Result<Long> =
        SessionTransferHelper.importJsonBundle(rawJson, this)

    internal suspend fun importConversationJsonWithMeta(rawJson: String): Result<Pair<Long, Boolean>> {
        val bundle = SessionTransferHelper.parseJsonBundle(rawJson).getOrElse { return Result.failure(it) }
        return SafeFileIo.safeRunCatching { importSessionBundle(bundle) to bundle.meta.pinned }
    }

    suspend fun importSessionBundle(bundle: SessionBundle): Long {
        val now = System.currentTimeMillis()
        val src = bundle.conversation
        val conversation = ConversationEntity(
            title = src.title.ifBlank { DEFAULT_TITLE },
            createdAt = src.createdAt.takeIf { it > 0L } ?: now,
            updatedAt = now,
            workspaceId = src.workspaceId.ifBlank { workspaceManager.activeWorkspaceId.value },
            agentMode = src.agentMode,
            planMode = src.agentMode && src.planMode,
            lastPromptTokens = src.lastPromptTokens.coerceAtLeast(0),
            totalPromptTokens = src.totalPromptTokens.coerceAtLeast(0L),
            totalCompletionTokens = src.totalCompletionTokens.coerceAtLeast(0L),
        )
        val entities = bundle.messages.mapIndexed { index, msg ->
            MessageEntity(
                conversationId = 0L,
                role = msg.role,
                content = msg.content,
                reasoning = msg.reasoning,
                status = msg.status,
                createdAt = msg.createdAt.takeIf { it > 0L } ?: (now + index),
                toolCallsJson = msg.toolCallsJson,
                toolCallId = msg.toolCallId,
                toolName = msg.toolName,
                toolDiff = msg.toolDiff,
                toolSuccess = msg.toolSuccess,
                attachmentsJson = "",
            )
        }
        return dao.insertImportedSessionAtomic(
            conversation = conversation,
            messages = entities,
            compactedBeforeIndex = src.compactedBeforeMessageIndex,
            compactedSummary = src.compactedSummary,
            estimatedPromptTokens = src.lastPromptTokens.coerceAtLeast(0),
            updatedAt = now,
        )
    }

    suspend fun deleteConversation(conversationId: Long) {
        val attachmentPaths = dao.getMessages(conversationId).flatMap { ImageAttachmentHelper.decodePathsJson(it.attachmentsJson) }
        agentLoop.clearSessionAutoApproval(conversationId)
        backgroundTaskManager?.stopAllForConversation(conversationId)
        checkpointManager.clearConversation(conversationId)
        todoStore?.clearConversation(conversationId)
        sessionUsageTracker?.clearConversation(conversationId)
        steeringQueue.clear(conversationId)
        subagentRunner?.clearCompletedRuns(conversationId)
        onClearConversationAlerts(conversationId)
        dao.deleteConversation(conversationId)
        withContext(Dispatchers.IO) {
            toolOutputSpillStore?.clearConversation(conversationId)
            if (attachmentPaths.isNotEmpty()) ImageAttachmentHelper.deleteAttachmentFiles(attachmentPaths)
        }
    }

    fun enqueueSteeringMessage(conversationId: Long, text: String): QueuedSteeringMessage? =
        steeringQueue.enqueue(conversationId, text)

    fun removeSteeringMessage(conversationId: Long, messageId: String): Boolean =
        steeringQueue.remove(conversationId, messageId)

    fun clearSteeringQueue(conversationId: Long) = steeringQueue.clear(conversationId)
    fun respondApproval(decision: ApprovalDecision) = agentLoop.respondApproval(decision)
    fun respondUserQuestion(answer: String) = agentLoop.respondUserQuestion(answer)
    suspend fun refreshCheckpoints(conversationId: Long) = checkpointManager.refreshConversation(conversationId)
    suspend fun refreshGoalState(conversationId: Long) { todoStore?.refreshConversation(conversationId) }
    suspend fun startGoal(conversationId: Long, objective: String, maxAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS) {
        todoStore?.startGoal(conversationId, objective, maxAuditRounds)
    }
    suspend fun cancelGoal(conversationId: Long) { todoStore?.cancelGoal(conversationId) }
    suspend fun clearTodos(conversationId: Long) { todoStore?.clearConversation(conversationId) }
    fun clearCompletedSubagentRuns(conversationId: Long) { subagentRunner?.clearCompletedRuns(conversationId) }
    suspend fun listCheckpoints(conversationId: Long): List<TurnCheckpoint> = checkpointManager.listCheckpoints(conversationId)

    suspend fun rollbackLastTurn(conversationId: Long): Result<RollbackSummary> =
        checkpointManager.rollbackLastTurn(conversationId, workspaceManager::hostDirFor)

    suspend fun rollbackToTurn(conversationId: Long, targetTurnId: String): Result<RollbackSummary> =
        checkpointManager.rollbackToTurn(conversationId, targetTurnId, workspaceManager::hostDirFor)

    suspend fun rollbackSingleFile(conversationId: Long, turnId: String, relativePath: String): Result<RollbackSummary> =
        checkpointManager.rollbackSingleFile(conversationId, turnId, relativePath, workspaceManager::hostDirFor)

    suspend fun compactConversation(
        conversationId: Long,
        config: LlmConfig,
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
    ): Result<CompactionOutcome> = contextCompactor.compact(
        conversationId = conversationId,
        config = config,
        contextWindowTokens = contextWindowTokens,
    )

    suspend fun sendUserMessageAndStream(
        conversationId: Long,
        userText: String,
        config: LlmConfig,
        agentMode: Boolean = true,
        planMode: Boolean = false,
        workspaceId: String = workspaceManager.activeWorkspaceId.value,
        approvalPolicy: ApprovalPolicy = ApprovalPolicy.TIERED,
        maxSteps: Int = 20,
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
        autoCompactEnabled: Boolean = true,
        attachmentPaths: List<String> = emptyList(),
        sandboxConfig: SandboxConfig = SandboxConfig(autoApproveInSandbox = false, protectSensitiveFiles = false),
        goalMode: Boolean = false,
        maxGoalAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
        onUserMessagePersisted: () -> Unit = {},
    ) {
        val trimmed = userText.trim()
        if (trimmed.isEmpty() && attachmentPaths.isEmpty()) return
        val effectiveText = trimmed.ifEmpty { "请查看附件图片" }
        val now = System.currentTimeMillis()
        val isFirstMessage = dao.getMessages(conversationId).none { it.role == MessageRole.USER }
        dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.USER,
                content = effectiveText,
                status = MessageStatus.DONE,
                createdAt = now,
                attachmentsJson = ImageAttachmentHelper.encodePathsJson(attachmentPaths),
            ),
        )
        onUserMessagePersisted()
        if (isFirstMessage) dao.updateConversationHeader(conversationId, effectiveText.replace('\n', ' ').take(24), now)
        else dao.touchConversation(conversationId, now)

        streamAssistantResponse(
            conversationId, config, agentMode, planMode, workspaceId, approvalPolicy,
            maxSteps, contextWindowTokens, autoCompactEnabled, sandboxConfig, goalMode, maxGoalAuditRounds,
        )
    }

    suspend fun editUserMessageAndStream(
        conversationId: Long,
        messageId: Long,
        newText: String,
        config: LlmConfig,
        agentMode: Boolean = true,
        planMode: Boolean = false,
        workspaceId: String = workspaceManager.activeWorkspaceId.value,
        approvalPolicy: ApprovalPolicy = ApprovalPolicy.TIERED,
        maxSteps: Int = 20,
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
        autoCompactEnabled: Boolean = true,
        sandboxConfig: SandboxConfig = SandboxConfig(autoApproveInSandbox = false, protectSensitiveFiles = false),
    ) {
        val trimmed = newText.trim()
        val rows = dao.getMessages(conversationId)
        val target = rows.firstOrNull { it.id == messageId && it.role == MessageRole.USER } ?: return
        if (trimmed.isEmpty() && target.attachmentsJson.isBlank()) return
        val effectiveText = trimmed.ifEmpty { "请查看附件图片" }
        val deletedAttachments = rows.filter { it.id > messageId }.flatMap { ImageAttachmentHelper.decodePathsJson(it.attachmentsJson) }
        dao.applyUserEditAtomic(
            conversationId = conversationId,
            updatedTarget = target.copy(content = effectiveText, status = MessageStatus.DONE),
            isFirstUser = rows.firstOrNull { it.role == MessageRole.USER }?.id == messageId,
            autoTitle = effectiveText.replace('\n', ' ').take(24),
            now = System.currentTimeMillis(),
        )
        deleteAttachmentFilesIfAny(deletedAttachments)
        streamAssistantResponse(
            conversationId, config, agentMode, planMode, workspaceId, approvalPolicy,
            maxSteps, contextWindowTokens, autoCompactEnabled, sandboxConfig,
        )
    }

    suspend fun regenerateAssistantTurn(
        conversationId: Long,
        assistantMessageId: Long,
        config: LlmConfig,
        agentMode: Boolean = true,
        planMode: Boolean = false,
        workspaceId: String = workspaceManager.activeWorkspaceId.value,
        approvalPolicy: ApprovalPolicy = ApprovalPolicy.TIERED,
        maxSteps: Int = 20,
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
        autoCompactEnabled: Boolean = true,
        sandboxConfig: SandboxConfig = SandboxConfig(autoApproveInSandbox = false, protectSensitiveFiles = false),
    ) {
        val rows = dao.getMessages(conversationId)
        val anchorUser = rows.lastOrNull { it.id < assistantMessageId && it.role == MessageRole.USER } ?: return
        val deletedAttachments = rows.filter { it.id > anchorUser.id }.flatMap { ImageAttachmentHelper.decodePathsJson(it.attachmentsJson) }
        dao.applyRegenerateRewindAtomic(conversationId, anchorUser.id, System.currentTimeMillis())
        deleteAttachmentFilesIfAny(deletedAttachments)
        streamAssistantResponse(
            conversationId, config, agentMode, planMode, workspaceId, approvalPolicy,
            maxSteps, contextWindowTokens, autoCompactEnabled, sandboxConfig,
        )
    }

    suspend fun forkConversation(sourceConversationId: Long, upToMessageId: Long): Long? {
        val source = dao.getConversation(sourceConversationId) ?: return null
        val rows = dao.getMessages(sourceConversationId).filter { it.id <= upToMessageId }
        if (rows.isEmpty()) return null
        val clonedRows = withContext(Dispatchers.IO) {
            rows.map { row ->
                if (row.attachmentsJson.isBlank()) row
                else row.copy(attachmentsJson = ImageAttachmentHelper.cloneAttachmentsJsonForFork(row.attachmentsJson))
            }
        }
        val baseTitle = source.title.removeSuffix(" · 分支").trim().ifBlank { DEFAULT_TITLE }
        return dao.forkConversationAtomic(
            source = source,
            rows = clonedRows,
            forkedTitle = "${baseTitle.take(18)} · 分支",
            upToMessageId = upToMessageId,
            now = System.currentTimeMillis(),
        )
    }

    private suspend fun deleteAttachmentFilesIfAny(paths: List<String>) {
        if (paths.isNotEmpty()) withContext(Dispatchers.IO) { ImageAttachmentHelper.deleteAttachmentFiles(paths) }
    }

    private suspend fun streamAssistantResponse(
        conversationId: Long,
        config: LlmConfig,
        agentMode: Boolean,
        planMode: Boolean,
        workspaceId: String,
        approvalPolicy: ApprovalPolicy,
        maxSteps: Int,
        contextWindowTokens: Int,
        autoCompactEnabled: Boolean,
        sandboxConfig: SandboxConfig,
        goalMode: Boolean = false,
        maxGoalAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
    ) {
        if (agentMode) {
            agentLoop.runTurn(
                conversationId = conversationId,
                workspaceId = workspaceId,
                config = config,
                approvalPolicy = approvalPolicy,
                maxSteps = maxSteps,
                contextWindowTokens = contextWindowTokens,
                autoCompactEnabled = autoCompactEnabled,
                planMode = planMode,
                sandboxConfig = sandboxConfig,
                goalMode = goalMode,
                maxGoalAuditRounds = maxGoalAuditRounds,
                todoStore = todoStore,
            )
        } else {
            pureChatStreamer.streamResponse(conversationId, config, contextWindowTokens)
        }
    }

    companion object {
        const val DEFAULT_TITLE = "新对话"
    }
}
