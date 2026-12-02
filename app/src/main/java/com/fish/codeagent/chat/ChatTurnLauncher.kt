package com.fish.codeagent.chat

import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.commands.CustomCommandExpander
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.settings.AppSettings
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Serializes streaming turn launches (send, edit, regenerate, goal) with synchronous busy guards,
 * job-identity-checked cleanup, and exception containment so ViewModel coroutines never race or crash.
 */
internal class ChatTurnLauncher(
    private val repository: ChatRepository,
    private val settingsFlow: Flow<AppSettings>,
    private val workspaceManager: WorkspaceManager,
    private val signalCoordinator: ChatWorkspaceSignalCoordinator,
    private val skillManager: SkillManager? = null,
    private val customCommandStore: CustomCommandStore? = null,
    private val onToast: (String) -> Unit,
) {
    private val _streaming = MutableStateFlow(false)
    val streaming: StateFlow<Boolean> = _streaming.asStateFlow()

    @Volatile
    private var streamJob: Job? = null
    @Volatile
    private var activeConversationId: Long? = null
    private val drainingJobs = LinkedHashMap<Job, Long?>()
    private val jobLock = Any()

    fun isStreamingNow(): Boolean =
        _streaming.value || streamJob?.isActive == true || repository.agentState.value.isRunning

    fun stop() {
        cancelActiveStream(conversationId = null)
    }

    suspend fun stopAndJoin(conversationId: Long? = null) {
        cancelActiveStream(conversationId)
        while (true) {
            val jobsToJoin = synchronized(jobLock) {
                drainingJobs.entries.removeAll { it.key.isCompleted }
                drainingJobs.entries
                    .filter { (_, conv) -> conversationId == null || conv == null || conv == conversationId }
                    .map { it.key }
            }
            if (jobsToJoin.isEmpty()) break
            jobsToJoin.joinAll()
        }
    }

    private fun cancelActiveStream(conversationId: Long?): Job? {
        val existing = synchronized(jobLock) {
            val current = streamJob ?: return@synchronized null
            val currentConv = activeConversationId
            if (conversationId != null && currentConv != null && currentConv != conversationId) return@synchronized null
            if (!current.isCompleted) drainingJobs[current] = currentConv
            streamJob = null
            activeConversationId = null
            _streaming.value = false
            current
        }
        if (existing != null) {
            repository.respondApproval(ApprovalDecision.REJECT)
            existing.cancel()
        }
        return existing
    }

    private fun recordJobConversationId(self: Job?, convId: Long) {
        if (self == null) return
        synchronized(jobLock) {
            when {
                streamJob === self -> activeConversationId = convId
                drainingJobs.containsKey(self) -> drainingJobs[self] = convId
            }
        }
    }

    private fun clearJobLocked(target: Job?) {
        if (streamJob === target) {
            streamJob = null
            activeConversationId = null
            _streaming.value = false
        }
        if (target != null) drainingJobs.remove(target)
    }

    private fun claimTurnSlot(isCompacting: () -> Boolean): Boolean =
        !isCompacting() && !isStreamingNow() && _streaming.compareAndSet(expect = false, update = true)

    private suspend fun loadTurnContext(convId: Long): Triple<ConversationEntity?, AppSettings, String> {
        val conv = repository.getConversation(convId)
        val settings = settingsFlow.first()
        val wsId = conv?.workspaceId ?: workspaceManager.activeWorkspaceId.value
        signalCoordinator.selectWorkspaceOffMain(wsId)
        return Triple(conv, settings, wsId)
    }

    fun launchSend(
        scope: CoroutineScope,
        resolveOrCreateConversationId: suspend () -> Long,
        trimmedInput: String,
        attachments: List<String>,
        planModeOverride: Boolean?,
        isCompacting: () -> Boolean,
        initialConversationId: Long? = null,
        onAttachmentsClaimed: () -> Unit = {},
        onAttachmentsReleased: (List<String>, Long?) -> Unit = { _, _ -> },
    ): Boolean = launchWithAttachments(
        scope = scope,
        errorPrefix = "发送失败",
        attachments = attachments,
        isCompacting = isCompacting,
        initialConversationId = initialConversationId,
        onAttachmentsClaimed = onAttachmentsClaimed,
        onAttachmentsReleased = onAttachmentsReleased,
        resolveConversationId = resolveOrCreateConversationId,
    ) { convId, markPersisted ->
        val (conv, settings, wsId) = loadTurnContext(convId)
        val baseAgentMode = conv?.agentMode ?: true
        val resolution = withContext(Dispatchers.IO) {
            val hostDir = workspaceManager.hostDirFor(wsId)
            CustomCommandExpander.resolveTurn(
                input = trimmedInput,
                commandStore = customCommandStore,
                workspaceHostDir = hostDir,
                fallbackPlanModeOverride = planModeOverride,
                fallbackSkillExpander = { skillManager?.expandSlashInvocation(trimmedInput, hostDir, baseAgentMode) },
            )
        }
        if (resolution.isGoalMode) {
            if (!baseAgentMode) {
                onToast("纯对话模式不支持 /goal 或 Goal 命令，请先升级为 Agent 模式")
                return@launchWithAttachments
            }
            if (conv?.planMode == true) repository.updateConversationPlanMode(convId, false)
            repository.startGoal(convId, resolution.goalObjective, GoalState.DEFAULT_MAX_AUDIT_ROUNDS)
        }
        val effectivePlanMode = baseAgentMode && (resolution.planModeOverride ?: (conv?.planMode ?: false))
        repository.sendUserMessageAndStream(
            conversationId = convId,
            userText = resolution.userText,
            config = settings.toLlmConfig(),
            agentMode = baseAgentMode,
            planMode = effectivePlanMode,
            workspaceId = wsId,
            approvalPolicy = settings.approvalPolicy,
            maxSteps = settings.maxAgentSteps,
            contextWindowTokens = settings.contextWindowTokens,
            autoCompactEnabled = settings.autoCompactEnabled,
            attachmentPaths = attachments,
            sandboxConfig = settings.toSandboxConfig(),
            goalMode = resolution.isGoalMode,
            maxGoalAuditRounds = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
            onUserMessagePersisted = markPersisted,
        )
        signalCoordinator.refresh(scope, wsId)
    }

    fun launchEditAndResend(
        scope: CoroutineScope,
        convId: Long,
        messageId: Long,
        newText: String,
        isCompacting: () -> Boolean,
    ): Boolean = launchExistingTurn(scope, convId, "重新发送失败", isCompacting) { conv, settings, wsId ->
        val agentMode = conv?.agentMode ?: true
        repository.editUserMessageAndStream(
            conversationId = convId,
            messageId = messageId,
            newText = newText,
            config = settings.toLlmConfig(),
            agentMode = agentMode,
            planMode = agentMode && (conv?.planMode ?: false),
            workspaceId = wsId,
            approvalPolicy = settings.approvalPolicy,
            maxSteps = settings.maxAgentSteps,
            contextWindowTokens = settings.contextWindowTokens,
            autoCompactEnabled = settings.autoCompactEnabled,
            sandboxConfig = settings.toSandboxConfig(),
        )
    }

    fun launchRegenerate(
        scope: CoroutineScope,
        convId: Long,
        assistantMessageId: Long,
        isCompacting: () -> Boolean,
    ): Boolean = launchExistingTurn(scope, convId, "重新生成失败", isCompacting) { conv, settings, wsId ->
        val agentMode = conv?.agentMode ?: true
        repository.regenerateAssistantTurn(
            conversationId = convId,
            assistantMessageId = assistantMessageId,
            config = settings.toLlmConfig(),
            agentMode = agentMode,
            planMode = agentMode && (conv?.planMode ?: false),
            workspaceId = wsId,
            approvalPolicy = settings.approvalPolicy,
            maxSteps = settings.maxAgentSteps,
            contextWindowTokens = settings.contextWindowTokens,
            autoCompactEnabled = settings.autoCompactEnabled,
            sandboxConfig = settings.toSandboxConfig(),
        )
    }

    fun launchGoal(
        scope: CoroutineScope,
        resolveOrCreateAgentConversationId: suspend () -> Long,
        cleanObjective: String,
        maxAuditRounds: Int,
        attachments: List<String>,
        isCompacting: () -> Boolean,
        initialConversationId: Long? = null,
        onAttachmentsClaimed: () -> Unit = {},
        onAttachmentsReleased: (List<String>, Long?) -> Unit = { _, _ -> },
    ): Boolean {
        if (cleanObjective.isEmpty()) return false
        return launchWithAttachments(
            scope = scope,
            errorPrefix = "启动 Goal 失败",
            attachments = attachments,
            isCompacting = isCompacting,
            initialConversationId = initialConversationId,
            onAttachmentsClaimed = onAttachmentsClaimed,
            onAttachmentsReleased = onAttachmentsReleased,
            resolveConversationId = resolveOrCreateAgentConversationId,
        ) { convId, markPersisted ->
            val (conv, settings, wsId) = loadTurnContext(convId)
            if (conv != null && !conv.agentMode) {
                onToast("纯对话模式不支持 /goal，请先升级为 Agent 模式")
                return@launchWithAttachments
            }
            if (conv?.planMode == true) repository.updateConversationPlanMode(convId, false)
            repository.startGoal(convId, cleanObjective, maxAuditRounds)
            repository.sendUserMessageAndStream(
                conversationId = convId,
                userText = "/goal $cleanObjective",
                config = settings.toLlmConfig(),
                agentMode = true,
                planMode = false,
                workspaceId = wsId,
                approvalPolicy = settings.approvalPolicy,
                maxSteps = settings.maxAgentSteps,
                contextWindowTokens = settings.contextWindowTokens,
                autoCompactEnabled = settings.autoCompactEnabled,
                attachmentPaths = attachments,
                sandboxConfig = settings.toSandboxConfig(),
                goalMode = true,
                maxGoalAuditRounds = maxAuditRounds,
                onUserMessagePersisted = markPersisted,
            )
            signalCoordinator.refresh(scope, wsId)
        }
    }

    private fun launchExistingTurn(
        scope: CoroutineScope,
        convId: Long,
        errorPrefix: String,
        isCompacting: () -> Boolean,
        run: suspend (ConversationEntity?, AppSettings, String) -> Unit,
    ): Boolean {
        if (!claimTurnSlot(isCompacting)) return false
        launchGuarded(scope, errorPrefix, initialConversationId = convId) { _ ->
            val (conv, settings, wsId) = loadTurnContext(convId)
            run(conv, settings, wsId)
            signalCoordinator.refresh(scope, wsId)
        }
        return true
    }

    private fun launchWithAttachments(
        scope: CoroutineScope,
        errorPrefix: String,
        attachments: List<String>,
        isCompacting: () -> Boolean,
        initialConversationId: Long?,
        onAttachmentsClaimed: () -> Unit,
        onAttachmentsReleased: (List<String>, Long?) -> Unit,
        resolveConversationId: suspend () -> Long,
        run: suspend (convId: Long, markPersisted: () -> Unit) -> Unit,
    ): Boolean {
        if (!claimTurnSlot(isCompacting)) return false
        onAttachmentsClaimed()
        val attachmentsHandled = AtomicBoolean(attachments.isEmpty())
        val resolvedConvId = AtomicReference<Long?>(initialConversationId)
        val releaseUncommitted = {
            if (attachmentsHandled.compareAndSet(false, true)) {
                onAttachmentsReleased(attachments, resolvedConvId.get())
            }
        }
        launchGuarded(scope, errorPrefix, initialConversationId, onFinally = releaseUncommitted) { self ->
            val convId = resolveConversationId()
            resolvedConvId.set(convId)
            recordJobConversationId(self, convId)
            run(convId) { attachmentsHandled.set(true) }
        }
        return true
    }

    private fun launchGuarded(
        scope: CoroutineScope,
        errorPrefix: String,
        initialConversationId: Long? = null,
        onFinally: () -> Unit = {},
        block: suspend (Job?) -> Unit,
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext[Job]
            try {
                SafeFileIo.safeRunCatching {
                    while (true) {
                        val priorJobs = synchronized(jobLock) {
                            drainingJobs.entries.removeAll { it.key.isCompleted }
                            drainingJobs.keys.filter { it !== self }
                        }
                        if (priorJobs.isEmpty()) break
                        priorJobs.joinAll()
                    }
                    block(self)
                }.onFailure { e -> onToast("$errorPrefix：${e.message ?: e.javaClass.simpleName}") }
            } finally {
                onFinally()
                synchronized(jobLock) { clearJobLocked(self) }
            }
        }
        synchronized(jobLock) {
            streamJob = job
            activeConversationId = initialConversationId
        }
        job.start()
        val completedImmediately = synchronized(jobLock) {
            if (job.isCompleted) {
                clearJobLocked(job)
                true
            } else false
        }
        if (completedImmediately) onFinally()
    }
}
