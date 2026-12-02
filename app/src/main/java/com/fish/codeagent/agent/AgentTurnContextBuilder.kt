package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolExposureContext
import com.fish.codeagent.agent.tools.ToolExposureOptions
import com.fish.codeagent.agent.tools.ToolExposurePolicy
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookEventInput
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.workspace.ProjectRules
import com.fish.codeagent.workspace.ProjectRulesLoader
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

internal data class TurnStaticContext(
    val projectRules: ProjectRules?,
    val skillsCatalog: String,
    val memoriesBlock: String,
    val subagentsCatalog: String,
)

internal class TurnExecutionContext(
    val turnId: String,
    val conversationId: Long,
    val workspaceId: String,
    val hostDir: File,
    val guestPath: String,
    val effectiveSandboxMode: SandboxMode,
    val sandboxConfig: SandboxConfig,
    val planMode: Boolean,
    val pathGuard: WorkspacePathGuard,
    val turnTools: Map<String, AgentTool>,
    val linuxReadyNow: Boolean,
    val staticCtx: TurnStaticContext,
    val exposureOptions: ToolExposureOptions,
    val sessionHooksContext: String,
    val activeTodoStore: TodoStore?,
    val effectiveGoalMode: Boolean,
    val boundedMaxAuditRounds: Int,
    val goalObjective: String,
    val convTitle: String,
) {
    fun selectExposedTools(modelName: String, hasBackgroundTasks: Boolean): List<AgentTool> =
        ToolExposurePolicy.selectExposedTools(
            allTools = turnTools,
            ctx = ToolExposureContext(
                modelName = modelName,
                effectiveSandboxMode = effectiveSandboxMode,
                linuxReady = linuxReadyNow,
                hasEnabledSkills = staticCtx.skillsCatalog.isNotBlank(),
                hasBackgroundTasks = hasBackgroundTasks,
                options = exposureOptions,
            ),
        )

    fun buildEffectiveConfig(
        baseConfig: LlmConfig,
        auditRound: Int,
        exposedTools: List<AgentTool>,
        toolDefs: List<ToolDefinition>,
    ): Pair<LlmConfig, Int> {
        val currentTodos = activeTodoStore?.getTodos(conversationId).orEmpty()
        val built = baseConfig.copy(
            systemPrompt = AgentSystemPrompt.build(
                userSystemPrompt = baseConfig.systemPrompt,
                workspaceId = workspaceId,
                workspaceGuestPath = guestPath,
                linuxReady = linuxReadyNow,
                projectRules = staticCtx.projectRules,
                planMode = planMode,
                sandboxConfig = sandboxConfig,
                skillsCatalog = staticCtx.skillsCatalog,
                memoriesBlock = staticCtx.memoriesBlock,
                subagentsCatalog = staticCtx.subagentsCatalog,
                goalMode = effectiveGoalMode,
                goalObjective = goalObjective,
                goalAuditRound = auditRound,
                goalMaxAuditRounds = boundedMaxAuditRounds,
                currentTodos = currentTodos,
                sessionHooksContext = sessionHooksContext,
                exposedToolNames = exposedTools.map { it.name }.toSet(),
            ),
        )
        val overhead = TokenEstimator.estimateText(built.systemPrompt) +
            toolDefs.sumOf { TokenEstimator.estimateText(it.function.description) + 45 }
        return built to overhead
    }
}

internal class AgentTurnContextBuilder(
    private val dao: ChatDao,
    private val toolRegistry: ToolRegistry,
    private val checkpointManager: CheckpointManager,
    private val resolveWorkspaceHostDir: (workspaceId: String) -> File,
    private val resolveWorkspaceGuestPath: (workspaceId: String) -> String,
    private val isLinuxReady: () -> Boolean,
    private val memoryStore: MemoryStore?,
    private val resolveSkillsCatalog: (workspaceHostDir: File) -> String,
    private val defaultTodoStore: TodoStore?,
    private val hookEngine: HookEngine?,
    private val subagentStore: SubagentStore?,
    private val resolveToolExposureOptions: suspend () -> ToolExposureOptions,
    private val exitCoordinator: AgentTurnExitCoordinator,
) {
    suspend fun build(
        conversationId: Long,
        workspaceId: String,
        planMode: Boolean,
        sandboxConfig: SandboxConfig,
        goalMode: Boolean,
        maxGoalAuditRounds: Int,
        overrideTodoStore: TodoStore?,
        overrideExposureOptions: ToolExposureOptions?,
    ): TurnExecutionContext {
        val turnId = "turn_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val initialMessages = dao.getMessages(conversationId)
        val triggerUserPrompt = findLatestUserPrompt(initialMessages)
        checkpointManager.registerTurnLabel(turnId, triggerUserPrompt)

        val guestPath = resolveWorkspaceGuestPath(workspaceId)
        val effectiveSandboxMode = sandboxConfig.effectiveMode(planMode)
        val protectSecrets = sandboxConfig.protectSensitiveFiles && effectiveSandboxMode != SandboxMode.FULL_ACCESS
        val (hostDir, linuxReadyNow, staticCtx) = withContext(Dispatchers.IO) {
            val resolvedHost = resolveWorkspaceHostDir(workspaceId)
            val ready = isLinuxReady()
            val ctx = TurnStaticContext(
                projectRules = ProjectRulesLoader.loadRules(resolvedHost),
                skillsCatalog = SafeFileIo.safeRunCatching { resolveSkillsCatalog(resolvedHost) }.getOrDefault(""),
                memoriesBlock = memoryStore?.buildPromptBlock(resolvedHost).orEmpty(),
                subagentsCatalog = subagentStore?.buildCustomAgentsCatalog(resolvedHost).orEmpty(),
            )
            Triple(resolvedHost, ready, ctx)
        }
        val pathGuard = WorkspacePathGuard(hostDir, guestPath, protectSensitiveFiles = protectSecrets)
        val turnTools = withContext(Dispatchers.IO) { toolRegistry.resolveAllTools() }

        val exposureOptions = overrideExposureOptions ?: resolveToolExposureOptions()
        val sessionHookResult = hookEngine?.evaluate(
            HookEventInput(
                event = HookEvent.SESSION_START,
                conversationId = conversationId,
                workspaceId = workspaceId,
                workspaceHostDir = hostDir,
                workspaceGuestPath = guestPath,
                sandboxMode = effectiveSandboxMode,
                sandboxConfig = sandboxConfig,
                planMode = planMode,
            ),
        )
        val sessionHooksContext = exitCoordinator.buildSessionHooksContext(sessionHookResult)
        val activeTodoStore = overrideTodoStore ?: defaultTodoStore
        activeTodoStore?.refreshConversation(conversationId)
        val effectiveGoalMode = goalMode && !planMode
        val boundedMaxAuditRounds = maxGoalAuditRounds.coerceIn(1, GoalState.MAX_AUDIT_ROUNDS_CAP)
        val goalObjective = resolveGoalObjective(
            conversationId = conversationId,
            messages = initialMessages,
            effectiveGoalMode = effectiveGoalMode,
            boundedMaxAuditRounds = boundedMaxAuditRounds,
            activeTodoStore = activeTodoStore,
        )
        val convTitle = dao.getConversation(conversationId)?.title?.ifBlank { "当前会话" } ?: "当前会话"

        return TurnExecutionContext(
            turnId = turnId,
            conversationId = conversationId,
            workspaceId = workspaceId,
            hostDir = hostDir,
            guestPath = guestPath,
            effectiveSandboxMode = effectiveSandboxMode,
            sandboxConfig = sandboxConfig,
            planMode = planMode,
            pathGuard = pathGuard,
            turnTools = turnTools,
            linuxReadyNow = linuxReadyNow,
            staticCtx = staticCtx,
            exposureOptions = exposureOptions,
            sessionHooksContext = sessionHooksContext,
            activeTodoStore = activeTodoStore,
            effectiveGoalMode = effectiveGoalMode,
            boundedMaxAuditRounds = boundedMaxAuditRounds,
            goalObjective = goalObjective,
            convTitle = convTitle,
        )
    }

    private suspend fun resolveGoalObjective(
        conversationId: Long,
        messages: List<MessageEntity>,
        effectiveGoalMode: Boolean,
        boundedMaxAuditRounds: Int,
        activeTodoStore: TodoStore?,
    ): String {
        if (!effectiveGoalMode) return ""
        val existingGoal = activeTodoStore?.getGoalState(conversationId)
        val inferredObjective = existingGoal?.takeIf { it.active && it.objective.isNotBlank() }?.objective
            ?: findLatestUserPrompt(messages).let { raw ->
                val trimmed = raw.trim()
                if (trimmed.length > 5 && trimmed.startsWith("/goal", ignoreCase = true) && trimmed[5].isWhitespace()) {
                    trimmed.substring(5).trim()
                } else {
                    trimmed
                }
            }
        if (existingGoal == null || !existingGoal.active || existingGoal.maxAuditRounds != boundedMaxAuditRounds) {
            activeTodoStore?.startGoal(conversationId, inferredObjective, boundedMaxAuditRounds)
        }
        return inferredObjective
    }

    companion object {
        internal fun findLatestUserPrompt(rows: List<MessageEntity>): String =
            rows.lastOrNull {
                it.role == MessageRole.USER &&
                    it.content.isNotBlank() &&
                    !GoalPromptPolicy.isSelfAuditMessage(it.content) &&
                    !HookEngine.isStopHookAuditMessage(it.content)
            }?.content.orEmpty()
    }
}
