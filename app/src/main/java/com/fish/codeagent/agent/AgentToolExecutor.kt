package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.parseArgumentsObject
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coordinates tool-call batch execution inside [AgentLoop]: delegates pure READ_ONLY parallel
 * batches to [ParallelReadOnlyBatchRunner], policy assessment to [ToolPolicyGate], and approvals/
 * questions to [ToolApprovalCoordinator].
 */
internal class AgentToolExecutor(
    private val dao: ChatDao,
    private val checkpointManager: CheckpointManager,
    guardianReviewer: GuardianReviewer,
    private val sessionAutoApproved: Set<Long>,
    private val json: Json,
    private val state: MutableStateFlow<AgentRuntimeState>,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit,
    onAgentEvent: (AgentNotificationEvent) -> Unit,
    private val toolOutputSpillStore: ToolOutputSpillStore? = null,
    private val hookEngine: HookEngine? = null,
    private val subagentStore: SubagentStore? = null,
    private val permissionRuleEngine: PermissionRuleEngine? = null,
) {
    private val approvalCoordinator = ToolApprovalCoordinator(guardianReviewer, state, onForegroundStatus, onAgentEvent, permissionRuleEngine)
    private val parallelRunner = ParallelReadOnlyBatchRunner(
        checkpointManager, json, state, onForegroundStatus, toolOutputSpillStore, hookEngine, subagentStore, permissionRuleEngine,
    )

    internal fun partitionBatches(
        calls: List<ToolCallPayload>,
        turnTools: Map<String, AgentTool>,
        hostDir: File? = null,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    ): List<ToolBatch> = parallelRunner.partitionBatches(calls, turnTools, hostDir, pathGuard, sandboxMode)

    internal fun isParallelizableReadOnly(
        call: ToolCallPayload,
        turnTools: Map<String, AgentTool>,
        hostDir: File? = null,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    ): Boolean = parallelRunner.isParallelizableReadOnly(call, turnTools, hostDir, pathGuard, sandboxMode)

    suspend fun executeBatch(
        conversationId: Long,
        conversationTitle: String,
        turnId: String,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        pathGuard: WorkspacePathGuard,
        turnTools: Map<String, AgentTool>,
        calls: List<ToolCallPayload>,
        config: LlmConfig,
        recentUserGoal: String,
        approvalPolicy: ApprovalPolicy,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        step: Int,
        maxSteps: Int,
        planMode: Boolean = effectiveSandboxMode == SandboxMode.READ_ONLY,
    ) {
        val batches = withContext(Dispatchers.IO) { partitionBatches(calls, turnTools, hostDir, pathGuard, effectiveSandboxMode) }
        val persistedCallIds = HashSet<String>(calls.size * 2)

        try {
            for (batch in batches) {
                if (batch.parallelReadOnly) {
                    parallelRunner.executeBatch(
                        conversationId = conversationId,
                        turnId = turnId,
                        workspaceId = workspaceId,
                        hostDir = hostDir,
                        guestPath = guestPath,
                        pathGuard = pathGuard,
                        turnTools = turnTools,
                        batch = batch.calls,
                        config = config,
                        effectiveSandboxMode = effectiveSandboxMode,
                        sandboxConfig = sandboxConfig,
                        step = step,
                        maxSteps = maxSteps,
                        persistedCallIds = persistedCallIds,
                        insertToolMessage = { c, content, diff, success, status ->
                            insertToolMessage(conversationId, c, content, diff, success, status)
                        },
                        planMode = planMode,
                    )
                } else {
                    for (call in batch.calls) {
                        executeSingle(
                            conversationId = conversationId,
                            conversationTitle = conversationTitle,
                            turnId = turnId,
                            workspaceId = workspaceId,
                            hostDir = hostDir,
                            guestPath = guestPath,
                            pathGuard = pathGuard,
                            turnTools = turnTools,
                            call = call,
                            config = config,
                            recentUserGoal = recentUserGoal,
                            approvalPolicy = approvalPolicy,
                            effectiveSandboxMode = effectiveSandboxMode,
                            sandboxConfig = sandboxConfig,
                            step = step,
                            maxSteps = maxSteps,
                            persistedCallIds = persistedCallIds,
                            planMode = planMode,
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                for (call in calls) {
                    if (persistedCallIds.add(call.id)) {
                        insertToolMessage(conversationId, call, "Tool execution was cancelled by user.", "", false, MessageStatus.STOPPED)
                    }
                }
            }
            throw e
        }
    }

    suspend fun execute(
        conversationId: Long, conversationTitle: String, turnId: String, workspaceId: String,
        hostDir: File, guestPath: String, pathGuard: WorkspacePathGuard,
        turnTools: Map<String, AgentTool>, call: ToolCallPayload, config: LlmConfig,
        recentUserGoal: String, approvalPolicy: ApprovalPolicy,
        effectiveSandboxMode: SandboxMode, sandboxConfig: SandboxConfig, step: Int, maxSteps: Int,
        planMode: Boolean = effectiveSandboxMode == SandboxMode.READ_ONLY,
    ) = executeSingle(
        conversationId, conversationTitle, turnId, workspaceId, hostDir, guestPath, pathGuard,
        turnTools, call, config, recentUserGoal, approvalPolicy, effectiveSandboxMode, sandboxConfig,
        step, maxSteps, HashSet(), planMode,
    )

    private suspend fun executeSingle(
        conversationId: Long,
        conversationTitle: String,
        turnId: String,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        pathGuard: WorkspacePathGuard,
        turnTools: Map<String, AgentTool>,
        call: ToolCallPayload,
        config: LlmConfig,
        recentUserGoal: String,
        approvalPolicy: ApprovalPolicy,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        step: Int,
        maxSteps: Int,
        persistedCallIds: MutableSet<String>,
        planMode: Boolean,
    ) {
        suspend fun recordOnce(content: String, diff: String, success: Boolean, status: String) {
            if (persistedCallIds.add(call.id)) insertToolMessage(conversationId, call, content, diff, success, status)
        }

        val toolName = call.function.name
        val tool = turnTools[toolName]
        if (tool == null) {
            recordOnce("Unknown tool: $toolName", "", false, MessageStatus.ERROR)
            return
        }
        val parsedArgs = parseArgumentsObject(json, call.function.arguments).getOrElse { err ->
            recordOnce("Invalid JSON arguments for $toolName: ${err.message}. Please retry with valid JSON.", "", false, MessageStatus.ERROR)
            return
        }

        val policy = withContext(Dispatchers.IO) {
            ToolPolicyGate.assess(toolName, tool, parsedArgs, hostDir, pathGuard, effectiveSandboxMode, subagentStore, permissionRuleEngine)
        }
        if (policy.readOnlyRejection != null) {
            recordOnce(policy.readOnlyRejection, "", false, MessageStatus.REJECTED)
            return
        }
        if (policy.isDeniedByRule) {
            recordOnce(policy.permissionEval?.reason ?: "权限规则拒绝执行", "", false, MessageStatus.REJECTED)
            state.update { it.copy(activeToolName = null, activeToolTitle = null) }
            return
        }

        val preHookResult = ToolOutputAndHookHelper.evaluatePreToolHook(
            hookEngine, conversationId, workspaceId, hostDir, guestPath, toolName,
            call.function.arguments, parsedArgs, effectiveSandboxMode, sandboxConfig, planMode,
        )
        if (preHookResult != null && preHookResult.isBlocked) {
            recordOnce(ToolOutputAndHookHelper.formatBlockedMessage(preHookResult), "", false, MessageStatus.REJECTED)
            state.update { it.copy(activeToolName = null, activeToolTitle = null) }
            return
        }

        val streamBuf = StringBuilder()
        var lastStreamEmit = 0L
        val toolFinished = AtomicBoolean(false)
        val baseCtx = ToolContext(
            conversationId, turnId, workspaceId, hostDir, guestPath, pathGuard, checkpointManager,
            effectiveSandboxMode, sandboxConfig, escalationApproved = false,
            onStreamOutput = { chunk ->
                if (!toolFinished.get()) {
                    synchronized(streamBuf) {
                        if (toolFinished.get()) return@synchronized
                        streamBuf.append(chunk)
                        if (streamBuf.length > STREAM_PREVIEW_LIMIT) streamBuf.delete(0, streamBuf.length - STREAM_PREVIEW_LIMIT)
                        val now = System.currentTimeMillis()
                        if (now - lastStreamEmit >= 120L) {
                            lastStreamEmit = now
                            val snapshot = streamBuf.toString()
                            state.update { cur -> if (toolFinished.get()) cur else cur.copy(streamingToolOutput = snapshot) }
                        }
                    }
                }
            },
            onAskUser = { question, options, allowCustom ->
                approvalCoordinator.awaitUserQuestion(conversationId, conversationTitle, call.id, question, options, allowCustom, step, maxSteps)
            },
            toolOutputSpillStore = toolOutputSpillStore,
            llmConfig = config,
        )

        val preview = SafeFileIo.safeRunCatching { tool.preview(parsedArgs, baseCtx) }.getOrElse { ToolPreview(toolName, it.message ?: "") }
        var guardianAuditNote: String? = null
        if (policy.needsApproval(toolName, conversationId, approvalPolicy, effectiveSandboxMode, sandboxConfig, sessionAutoApproved)) {
            val suggestedAllowRule = policy.suggestAllowRule(permissionRuleEngine, toolName, parsedArgs, pathGuard)
            when (
                val gate = approvalCoordinator.authorizeToolCall(
                    conversationId = conversationId,
                    conversationTitle = conversationTitle,
                    call = call,
                    toolName = toolName,
                    effectiveToolRisk = policy.effectiveToolRisk,
                    preview = preview,
                    config = config,
                    approvalPolicy = approvalPolicy,
                    effectiveSandboxMode = effectiveSandboxMode,
                    justification = policy.justification,
                    recentUserGoal = recentUserGoal,
                    cmdRisk = policy.cmdRisk,
                    wantsEscalation = policy.wantsEscalation,
                    step = step,
                    maxSteps = maxSteps,
                    hostDir = hostDir,
                    permissionAskRule = policy.permissionAskRule,
                    suggestedAllowRule = suggestedAllowRule,
                )
            ) {
                is ApprovalGateResult.Rejected -> {
                    state.update { it.copy(activeToolName = null, activeToolTitle = null, pendingApproval = null) }
                    recordOnce(gate.content, gate.diff, false, MessageStatus.REJECTED)
                    return
                }
                is ApprovalGateResult.Approved -> guardianAuditNote = gate.guardianAuditNote
            }
        }

        val execCtx = if (policy.wantsEscalation) baseCtx.copy(escalationApproved = true) else baseCtx
        state.update { it.copy(activeToolName = toolName, activeToolTitle = preview.title, streamingToolOutput = "", pendingApproval = null) }
        onForegroundStatus(conversationId, "第 $step/$maxSteps 步：执行 $toolName")

        val result = try {
            tool.execute(parsedArgs, execCtx)
        } catch (e: CancellationException) {
            toolFinished.set(true)
            withContext(NonCancellable) { recordOnce("Tool execution was cancelled by user.", "", false, MessageStatus.STOPPED) }
            throw e
        } catch (e: Exception) {
            ToolResult(false, "Tool error (${e.javaClass.simpleName}): ${e.message}", "执行失败")
        } finally {
            toolFinished.set(true)
        }

        val postHookResult = ToolOutputAndHookHelper.evaluatePostToolHook(
            hookEngine, conversationId, workspaceId, hostDir, guestPath, toolName,
            call.function.arguments, parsedArgs, result.output, result.success, effectiveSandboxMode, sandboxConfig, planMode,
        )
        val finalOutput = ToolOutputAndHookHelper.composeFinalToolOutputIo(
            toolOutputSpillStore, conversationId, toolName, result.output, guardianAuditNote, preHookResult, postHookResult,
        )
        withContext(NonCancellable) {
            recordOnce(finalOutput, result.diff, result.success, if (result.success) MessageStatus.DONE else MessageStatus.ERROR)
        }
        state.update { it.copy(activeToolName = null, activeToolTitle = null, streamingToolOutput = "", pendingQuestion = null) }
    }

    private suspend fun insertToolMessage(
        conversationId: Long,
        call: ToolCallPayload,
        content: String,
        diff: String,
        success: Boolean,
        status: String,
    ) {
        val now = System.currentTimeMillis()
        dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.TOOL,
                content = content,
                status = status,
                createdAt = now,
                toolCallId = call.id,
                toolName = call.function.name,
                toolDiff = diff,
                toolSuccess = success,
            ),
        )
        dao.touchConversation(conversationId, now)
    }

    companion object {
        const val MAX_PARALLEL_READ_ONLY_TOOLS = 4
        private const val STREAM_PREVIEW_LIMIT = 4096
    }
}
