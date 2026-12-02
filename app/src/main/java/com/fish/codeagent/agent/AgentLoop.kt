package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ToolExposureOptions
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.subagent.SubagentStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class AgentLoop(
    private val dao: ChatDao,
    private val llmClient: OpenAiCompatClient,
    private val toolRegistry: ToolRegistry,
    private val checkpointManager: CheckpointManager,
    private val resolveWorkspaceHostDir: (workspaceId: String) -> File,
    private val resolveWorkspaceGuestPath: (workspaceId: String) -> String,
    private val isLinuxReady: () -> Boolean,
    private val contextCompactor: ContextCompactor = ContextCompactor(dao, llmClient),
    private val memoryStore: MemoryStore? = null,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit = { _, _ -> },
    private val onAgentEvent: (AgentNotificationEvent) -> Unit = {},
    private val resolveSkillsCatalog: (workspaceHostDir: File) -> String = { "" },
    private val guardianReviewer: GuardianReviewer = GuardianReviewer(llmClient),
    private val todoStore: TodoStore? = null,
    private val sessionUsageTracker: SessionUsageTracker? = null,
    private val steeringQueue: SteeringQueue = SteeringQueue(),
    private val toolOutputSpillStore: ToolOutputSpillStore? = null,
    private val hookEngine: HookEngine? = null,
    private val subagentStore: SubagentStore? = null,
    private val permissionRuleEngine: PermissionRuleEngine? = null,
    private val resolveToolExposureOptions: suspend () -> ToolExposureOptions = { ToolExposureOptions() },
    private val hasBackgroundTasksForConversation: (Long) -> Boolean = { false },
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val sessionAutoApproved = ConcurrentHashMap.newKeySet<Long>()

    private val _state = MutableStateFlow(AgentRuntimeState())
    val state: StateFlow<AgentRuntimeState> = _state.asStateFlow()

    private val toolExecutor = AgentToolExecutor(
        dao = dao,
        checkpointManager = checkpointManager,
        guardianReviewer = guardianReviewer,
        sessionAutoApproved = sessionAutoApproved,
        json = json,
        state = _state,
        onForegroundStatus = onForegroundStatus,
        onAgentEvent = onAgentEvent,
        toolOutputSpillStore = toolOutputSpillStore,
        hookEngine = hookEngine,
        subagentStore = subagentStore,
        permissionRuleEngine = permissionRuleEngine,
    )
    private val exitCoordinator = AgentTurnExitCoordinator(
        dao = dao,
        steeringQueue = steeringQueue,
        hookEngine = hookEngine,
        state = _state,
        onForegroundStatus = onForegroundStatus,
        onAgentEvent = onAgentEvent,
    )
    private val stepStreamer = AgentStepStreamer(
        dao = dao,
        llmClient = llmClient,
        contextCompactor = contextCompactor,
        sessionUsageTracker = sessionUsageTracker,
        json = json,
        state = _state,
        onForegroundStatus = onForegroundStatus,
        onAgentEvent = onAgentEvent,
    )
    private val turnContextBuilder = AgentTurnContextBuilder(
        dao = dao,
        toolRegistry = toolRegistry,
        checkpointManager = checkpointManager,
        resolveWorkspaceHostDir = resolveWorkspaceHostDir,
        resolveWorkspaceGuestPath = resolveWorkspaceGuestPath,
        isLinuxReady = isLinuxReady,
        memoryStore = memoryStore,
        resolveSkillsCatalog = resolveSkillsCatalog,
        defaultTodoStore = todoStore,
        hookEngine = hookEngine,
        subagentStore = subagentStore,
        resolveToolExposureOptions = resolveToolExposureOptions,
        exitCoordinator = exitCoordinator,
    )

    fun clearSessionAutoApproval(conversationId: Long) {
        sessionAutoApproved.remove(conversationId)
    }

    fun respondApproval(decision: ApprovalDecision) {
        val pending = _state.value.pendingApproval ?: return
        if (decision == ApprovalDecision.APPROVE_SESSION && !pending.isEscalation) {
            sessionAutoApproved.add(pending.conversationId)
        }
        pending.respond(decision)
    }

    fun respondUserQuestion(answer: String) {
        val pending = _state.value.pendingQuestion ?: return
        val cleaned = answer.trim()
        if (cleaned.isNotEmpty()) pending.respond(cleaned)
    }

    suspend fun runTurn(
        conversationId: Long,
        workspaceId: String,
        config: LlmConfig,
        approvalPolicy: ApprovalPolicy,
        maxSteps: Int = 20,
        contextWindowTokens: Int = DEFAULT_CONTEXT_WINDOW,
        autoCompactEnabled: Boolean = true,
        planMode: Boolean = false,
        sandboxConfig: SandboxConfig = SandboxConfig(autoApproveInSandbox = false, protectSensitiveFiles = false),
        goalMode: Boolean = false,
        maxGoalAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
        todoStore: TodoStore? = this.todoStore,
        toolExposureOptions: ToolExposureOptions? = null,
    ) {
        val ctx = turnContextBuilder.build(
            conversationId, workspaceId, planMode, sandboxConfig, goalMode, maxGoalAuditRounds, todoStore, toolExposureOptions,
        )
        var hasBgTasksExposed = hasBackgroundTasksForConversation(conversationId)
        var exposedTools = ctx.selectExposedTools(config.model, hasBgTasksExposed)
        var toolDefs = exposedTools.map { it.definition() }
        var (effectiveConfig, staticOverheadTokens) = ctx.buildEffectiveConfig(config, 1, exposedTools, toolDefs)

        val boundedMaxSteps = maxSteps.coerceIn(1, 50)
        var effectiveMaxSteps = boundedMaxSteps
        val maxAllowedSteps = boundedMaxSteps + MAX_STEERING_EXTRA_STEPS + HookEngine.MAX_STOP_HOOK_RETRIES
        val safeContextWindow = contextWindowTokens.coerceIn(8_000, 2_000_000)

        suspend fun loadHistorySnapshot() = dao.getConversation(conversationId).let { conv ->
            val rows = dao.getMessages(conversationId)
            val history = withContext(Dispatchers.IO) {
                buildSanitizedHistory(rows, conv?.compactedSummary.orEmpty(), conv?.compactedBeforeMessageId ?: 0L, safeContextWindow)
            }
            Triple(conv, rows, history)
        }

        _state.value = AgentRuntimeState(
            isRunning = true,
            conversationId = conversationId,
            currentStep = 1,
            maxSteps = effectiveMaxSteps,
            goalMode = ctx.effectiveGoalMode,
            goalAuditRound = if (ctx.effectiveGoalMode) 1 else 0,
            goalMaxAuditRounds = if (ctx.effectiveGoalMode) ctx.boundedMaxAuditRounds else 0,
        )
        onForegroundStatus(
            conversationId,
            if (ctx.effectiveGoalMode) "Goal 第 1/${ctx.boundedMaxAuditRounds} 轮启动中..." else "Agent 启动中...",
        )

        try {
            var stopHookRetries = 0
            var auditRound = 1
            while (auditRound <= ctx.boundedMaxAuditRounds) {
                if (auditRound > 1) {
                    val refreshed = ctx.buildEffectiveConfig(config, auditRound, exposedTools, toolDefs)
                    effectiveConfig = refreshed.first
                    staticOverheadTokens = refreshed.second
                }
                var autoCompactedThisRound = false
                var step = 0
                var continueNextAuditRound = false
                while (step < effectiveMaxSteps) {
                    step++
                    val steeredBeforeStep = exitCoordinator.drainSteeringMessages(conversationId)
                    _state.update {
                        it.copy(
                            currentStep = step,
                            maxSteps = effectiveMaxSteps,
                            activeToolName = null,
                            activeToolTitle = null,
                            streamingToolOutput = "",
                            statusBanner = if (steeredBeforeStep > 0) "已插入 $steeredBeforeStep 条排队指令，正在调整下一步..." else null,
                            pendingApproval = null,
                            pendingQuestion = null,
                            goalMode = ctx.effectiveGoalMode,
                            goalAuditRound = if (ctx.effectiveGoalMode) auditRound else 0,
                            goalMaxAuditRounds = if (ctx.effectiveGoalMode) ctx.boundedMaxAuditRounds else 0,
                        )
                    }

                    var (conv, allRows, history) = loadHistorySnapshot()
                    val activeMsgCount = allRows.count {
                        it.id > (conv?.compactedBeforeMessageId ?: 0L) && it.role != MessageRole.COMPACT
                    }
                    val estimatedPromptTokens = staticOverheadTokens + TokenEstimator.estimateMessages(history)
                    val effectivePromptEstimate = maxOf(estimatedPromptTokens, conv?.lastPromptTokens ?: 0)
                    if (autoCompactEnabled && !autoCompactedThisRound && activeMsgCount >= 4 &&
                        effectivePromptEstimate >= (safeContextWindow * AUTO_COMPACT_RATIO).toInt()
                    ) {
                        _state.update { it.copy(statusBanner = "上下文已达窗口 80%，正在自动压缩...") }
                        onForegroundStatus(conversationId, "上下文达 80%，正在自动压缩...")
                        val compacted = contextCompactor.compact(
                            conversationId = conversationId,
                            config = effectiveConfig,
                            toolDefs = toolDefs,
                            contextWindowTokens = safeContextWindow,
                            preserveLatestUnansweredUser = true,
                        )
                        autoCompactedThisRound = true
                        if (compacted.isSuccess) {
                            val reloaded = loadHistorySnapshot()
                            conv = reloaded.first
                            allRows = reloaded.second
                            history = reloaded.third
                        }
                        _state.update { it.copy(statusBanner = null) }
                    }

                    onForegroundStatus(
                        conversationId,
                        when {
                            ctx.effectiveGoalMode -> "Goal 第 $auditRound/${ctx.boundedMaxAuditRounds} 轮 · 第 $step/$effectiveMaxSteps 步：等待模型推理..."
                            planMode -> "Plan 规划第 $step/$effectiveMaxSteps 步：等待模型推理..."
                            else -> "第 $step/$effectiveMaxSteps 步：等待模型推理..."
                        },
                    )

                    val stepResult = when (
                        val streamOutcome = stepStreamer.streamStep(
                            conversationId = conversationId,
                            convTitle = ctx.convTitle,
                            effectiveConfig = effectiveConfig,
                            history = history,
                            toolDefs = toolDefs,
                            staticOverheadTokens = staticOverheadTokens,
                            safeContextWindow = safeContextWindow,
                            canReactiveCompact = !autoCompactedThisRound,
                            effectiveGoalMode = ctx.effectiveGoalMode,
                            activeTodoStore = ctx.activeTodoStore,
                            onCompactionAttempted = { autoCompactedThisRound = true },
                        )
                    ) {
                        StepStreamOutcome.RetryAfterReactiveCompaction -> {
                            step--
                            continue
                        }
                        StepStreamOutcome.FailedAndTerminated -> return
                        is StepStreamOutcome.Success -> streamOutcome
                    }

                    if (stepResult.calls.isEmpty()) {
                        when (
                            val decision = exitCoordinator.handleNoToolCallsExit(
                                conversationId = conversationId,
                                convTitle = ctx.convTitle,
                                workspaceId = workspaceId,
                                hostDir = ctx.hostDir,
                                guestPath = ctx.guestPath,
                                effectiveSandboxMode = ctx.effectiveSandboxMode,
                                sandboxConfig = sandboxConfig,
                                planMode = planMode,
                                effectiveGoalMode = ctx.effectiveGoalMode,
                                goalObjective = ctx.goalObjective,
                                auditRound = auditRound,
                                boundedMaxAuditRounds = ctx.boundedMaxAuditRounds,
                                activeTodoStore = ctx.activeTodoStore,
                                step = step,
                                effectiveMaxSteps = effectiveMaxSteps,
                                maxAllowedSteps = maxAllowedSteps,
                                stopHookRetries = stopHookRetries,
                                contentBuf = stepResult.contentBuf,
                                persistAssistant = stepResult.persistAssistant,
                            )
                        ) {
                            is TurnExitDecision.ContinueStep -> {
                                effectiveMaxSteps = decision.effectiveMaxSteps
                                stopHookRetries = decision.stopHookRetries
                                continue
                            }
                            is TurnExitDecision.ContinueNextAuditRound -> {
                                auditRound = decision.nextAuditRound
                                continueNextAuditRound = true
                                break
                            }
                            TurnExitDecision.Finish -> return
                        }
                    }

                    toolExecutor.executeBatch(
                        conversationId = conversationId,
                        conversationTitle = ctx.convTitle,
                        turnId = ctx.turnId,
                        workspaceId = workspaceId,
                        hostDir = ctx.hostDir,
                        guestPath = ctx.guestPath,
                        pathGuard = ctx.pathGuard,
                        turnTools = ctx.turnTools,
                        calls = stepResult.calls,
                        config = config,
                        recentUserGoal = AgentTurnContextBuilder.findLatestUserPrompt(allRows).take(600),
                        approvalPolicy = approvalPolicy,
                        effectiveSandboxMode = ctx.effectiveSandboxMode,
                        sandboxConfig = sandboxConfig,
                        step = step,
                        maxSteps = effectiveMaxSteps,
                        planMode = planMode,
                    )
                    if (!hasBgTasksExposed && hasBackgroundTasksForConversation(conversationId)) {
                        hasBgTasksExposed = true
                        exposedTools = ctx.selectExposedTools(config.model, hasBackgroundTasks = true)
                        toolDefs = exposedTools.map { it.definition() }
                        val refreshed = ctx.buildEffectiveConfig(config, auditRound, exposedTools, toolDefs)
                        effectiveConfig = refreshed.first
                        staticOverheadTokens = refreshed.second
                    }
                }

                if (!continueNextAuditRound) {
                    if (ctx.effectiveGoalMode) ctx.activeTodoStore?.finishGoal(conversationId, completed = false)
                    val capMsg = "已达到单次任务最大步数上限（$effectiveMaxSteps 步），已暂停执行。你可以继续回复「继续」接着往下做。"
                    dao.insertMessage(
                        MessageEntity(
                            conversationId = conversationId,
                            role = MessageRole.ASSISTANT,
                            content = capMsg,
                            status = MessageStatus.DONE,
                            createdAt = System.currentTimeMillis(),
                        ),
                    )
                    onAgentEvent(AgentNotificationEvent.Completed(conversationId, ctx.convTitle, capMsg, isPlanReady = false))
                    return
                }
            }
        } catch (e: CancellationException) {
            if (ctx.effectiveGoalMode) withContext(NonCancellable) { ctx.activeTodoStore?.cancelGoal(conversationId) }
            throw e
        } finally {
            _state.value.pendingApproval?.deferred?.cancel()
            _state.value.pendingQuestion?.deferred?.cancel()
            _state.value = AgentRuntimeState()
            onForegroundStatus(null, null)
        }
    }

    internal fun buildSanitizedHistory(
        rows: List<MessageEntity>,
        compactedSummary: String = "",
        compactedBeforeMessageId: Long = 0L,
        contextWindowTokens: Int = DEFAULT_CONTEXT_WINDOW,
    ): List<LlmMessage> = ConversationHistoryBuilder.buildHistory(
        rows, compactedSummary, compactedBeforeMessageId, contextWindowTokens, includeToolTurns = true, includeImages = true,
    )

    companion object {
        const val DEFAULT_CONTEXT_WINDOW = 256_000
        const val AUTO_COMPACT_RATIO = 0.80
        private const val MAX_STEERING_EXTRA_STEPS = 5
    }
}
