package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.AskUserTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.parseArgumentsObject
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.TodoWriteTool
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SpawnSubagentTool
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.TaskManageTool
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

internal data class ToolBatch(val calls: List<ToolCallPayload>, val parallelReadOnly: Boolean)

internal data class ToolExecutionOutcome(
    val call: ToolCallPayload,
    val content: String,
    val diff: String,
    val success: Boolean,
    val status: String,
)

/**
 * Partitions consecutive pure READ_ONLY calls (excluding interactive/mutating tools)
 * and runs them concurrently bounded by [AgentToolExecutor.MAX_PARALLEL_READ_ONLY_TOOLS],
 * persisting results strictly in original `tool_calls` order without duplicating IDs on cancel.
 */
internal class ParallelReadOnlyBatchRunner(
    private val checkpointManager: CheckpointManager,
    private val json: Json,
    private val state: MutableStateFlow<AgentRuntimeState>,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit,
    private val toolOutputSpillStore: ToolOutputSpillStore?,
    private val hookEngine: HookEngine?,
    private val subagentStore: SubagentStore?,
    private val permissionRuleEngine: PermissionRuleEngine?,
) {
    fun partitionBatches(
        calls: List<ToolCallPayload>,
        turnTools: Map<String, AgentTool>,
        hostDir: File? = null,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    ): List<ToolBatch> {
        if (calls.isEmpty()) return emptyList()
        val batches = mutableListOf<ToolBatch>()
        val pendingReadOnly = mutableListOf<ToolCallPayload>()
        fun flushReadOnly() {
            if (pendingReadOnly.isEmpty()) return
            batches += ToolBatch(pendingReadOnly.toList(), parallelReadOnly = pendingReadOnly.size > 1)
            pendingReadOnly.clear()
        }
        for (call in calls) {
            if (isParallelizableReadOnly(call, turnTools, hostDir, pathGuard, sandboxMode)) {
                pendingReadOnly += call
            } else {
                flushReadOnly()
                batches += ToolBatch(listOf(call), parallelReadOnly = false)
            }
        }
        flushReadOnly()
        return batches
    }

    fun isParallelizableReadOnly(
        call: ToolCallPayload,
        turnTools: Map<String, AgentTool>,
        hostDir: File? = null,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    ): Boolean {
        val toolName = call.function.name
        if (toolName == AskUserTool.NAME || toolName == TodoWriteTool.NAME) return false
        val tool = turnTools[toolName] ?: return false
        if (tool.risk != ToolRisk.READ_ONLY) return false

        val needsArgs = toolName == TaskManageTool.NAME || toolName == MemoryTool.NAME ||
            toolName == SpawnSubagentTool.NAME || (permissionRuleEngine != null && hostDir != null)
        val parsedArgs = if (needsArgs) parseArgumentsObject(json, call.function.arguments).getOrNull() ?: return false else null

        if (toolName == TaskManageTool.NAME && TaskManageTool.isMutatingAction(parsedArgs?.str("action")?.trim()?.lowercase())) return false
        if (toolName == MemoryTool.NAME && MemoryTool.isMutatingAction(parsedArgs?.str("action")?.trim()?.lowercase())) return false
        if (toolName == SpawnSubagentTool.NAME) {
            val agentType = parsedArgs?.str("agent_type")?.trim().orEmpty()
            if (agentType.isEmpty()) return false
            val readOnly = if (subagentStore != null && hostDir != null) {
                subagentStore.resolveAgent(agentType, hostDir)?.readOnly == true
            } else {
                agentType.equals("explore", ignoreCase = true) || agentType.equals("reviewer", ignoreCase = true)
            }
            if (!readOnly) return false
        }
        if (permissionRuleEngine != null && hostDir != null) {
            val eval = permissionRuleEngine.evaluate(
                toolName = toolName,
                args = parsedArgs ?: return false,
                workspaceHostDir = hostDir,
                pathGuard = pathGuard,
                sandboxMode = sandboxMode,
                isMutatingTool = false,
            )
            if (eval.effect == PermissionEffect.DENY || eval.effect == PermissionEffect.ASK) return false
        }
        return true
    }

    suspend fun executeBatch(
        conversationId: Long,
        turnId: String,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        pathGuard: WorkspacePathGuard,
        turnTools: Map<String, AgentTool>,
        batch: List<ToolCallPayload>,
        config: LlmConfig,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        step: Int,
        maxSteps: Int,
        persistedCallIds: MutableSet<String>,
        insertToolMessage: suspend (ToolCallPayload, String, String, Boolean, String) -> Unit,
        planMode: Boolean = effectiveSandboxMode == SandboxMode.READ_ONLY,
    ) {
        val summaryNames = batch.joinToString(", ") { it.function.name }
        state.update {
            it.copy(
                activeToolName = batch.first().function.name,
                activeToolTitle = "并行执行 ${batch.size} 个只读工具：$summaryNames",
                streamingToolOutput = "",
                pendingApproval = null,
                pendingQuestion = null,
            )
        }
        onForegroundStatus(conversationId, "第 $step/$maxSteps 步：并行执行 ${batch.size} 个只读工具")

        try {
            val semaphore = Semaphore(AgentToolExecutor.MAX_PARALLEL_READ_ONLY_TOOLS)
            val outcomes = coroutineScope {
                batch.map { call ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit {
                            executeSingleOutcome(
                                conversationId = conversationId,
                                turnId = turnId,
                                workspaceId = workspaceId,
                                hostDir = hostDir,
                                guestPath = guestPath,
                                pathGuard = pathGuard,
                                turnTools = turnTools,
                                call = call,
                                config = config,
                                effectiveSandboxMode = effectiveSandboxMode,
                                sandboxConfig = sandboxConfig,
                                planMode = planMode,
                            )
                        }
                    }
                }.awaitAll()
            }
            // Persist atomically under NonCancellable in original tool_calls order so cancellation never duplicates rows.
            withContext(NonCancellable) {
                for (o in outcomes) {
                    if (persistedCallIds.add(o.call.id)) insertToolMessage(o.call, o.content, o.diff, o.success, o.status)
                }
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                for (call in batch) {
                    if (persistedCallIds.add(call.id)) {
                        insertToolMessage(call, "Tool execution was cancelled by user.", "", false, MessageStatus.STOPPED)
                    }
                }
            }
            throw e
        } finally {
            state.update { it.copy(activeToolName = null, activeToolTitle = null, streamingToolOutput = "", pendingQuestion = null) }
        }
    }

    private suspend fun executeSingleOutcome(
        conversationId: Long,
        turnId: String,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        pathGuard: WorkspacePathGuard,
        turnTools: Map<String, AgentTool>,
        call: ToolCallPayload,
        config: LlmConfig,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        planMode: Boolean,
    ): ToolExecutionOutcome {
        val toolName = call.function.name
        val tool = turnTools[toolName]
            ?: return ToolExecutionOutcome(call, "Unknown tool: $toolName", "", false, MessageStatus.ERROR)
        val parsedArgs = parseArgumentsObject(json, call.function.arguments).getOrElse { err ->
            return ToolExecutionOutcome(
                call = call,
                content = "Invalid JSON arguments for $toolName: ${err.message}. Please retry with valid JSON.",
                diff = "",
                success = false,
                status = MessageStatus.ERROR,
            )
        }
        val preHookResult = ToolOutputAndHookHelper.evaluatePreToolHook(
            hookEngine, conversationId, workspaceId, hostDir, guestPath, toolName,
            call.function.arguments, parsedArgs, effectiveSandboxMode, sandboxConfig, planMode,
        )
        if (preHookResult != null && preHookResult.isBlocked) {
            return ToolExecutionOutcome(call, ToolOutputAndHookHelper.formatBlockedMessage(preHookResult), "", false, MessageStatus.REJECTED)
        }

        val execCtx = ToolContext(
            conversationId, turnId, workspaceId, hostDir, guestPath, pathGuard, checkpointManager,
            effectiveSandboxMode, sandboxConfig, escalationApproved = false, onStreamOutput = {},
            onAskUser = null, toolOutputSpillStore = toolOutputSpillStore, llmConfig = config,
        )
        val result = SafeFileIo.safeRunCatching { tool.execute(parsedArgs, execCtx) }.getOrElse { e ->
            ToolResult(false, "Tool error (${e.javaClass.simpleName}): ${e.message}", "执行失败")
        }
        val postHookResult = ToolOutputAndHookHelper.evaluatePostToolHook(
            hookEngine, conversationId, workspaceId, hostDir, guestPath, toolName,
            call.function.arguments, parsedArgs, result.output, result.success, effectiveSandboxMode, sandboxConfig, planMode,
        )
        val finalOutput = ToolOutputAndHookHelper.composeFinalToolOutputIo(
            toolOutputSpillStore, conversationId, toolName, result.output, null, preHookResult, postHookResult,
        )
        return ToolExecutionOutcome(
            call = call,
            content = finalOutput,
            diff = result.diff,
            success = result.success,
            status = if (result.success) MessageStatus.DONE else MessageStatus.ERROR,
        )
    }
}
