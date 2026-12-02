package com.fish.codeagent.subagent

import com.fish.codeagent.agent.SessionUsageTracker
import com.fish.codeagent.agent.TokenEstimator
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.chat.llm.ChatDelta
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolCallAccumulator
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.UUID

data class SubagentRequest(
    val agentType: String,
    val description: String,
    val prompt: String,
    val maxSteps: Int? = null,
    val parentContext: ToolContext,
    val llmConfig: LlmConfig,
)

/**
 * Executes isolated, in-memory multi-turn ReAct loops for subagents with strict recursion,
 * sandbox, permission, hook, sensitive-file, checkpoint, and cancellation enforcement.
 */
class SubagentRunner(
    private val llmClient: OpenAiCompatClient,
    private val subagentStore: SubagentStore,
    private val toolProvider: suspend () -> Map<String, AgentTool>,
    private val isLinuxReady: () -> Boolean = { false },
    private val maxStoredRuns: Int = DEFAULT_MAX_STORED_RUNS,
    private val permissionRuleEngine: PermissionRuleEngine? = null,
    private val hookEngine: HookEngine? = null,
    private val sessionUsageTracker: SessionUsageTracker? = null,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val toolGate = SubagentToolGate(json, isLinuxReady, permissionRuleEngine, hookEngine)

    private val _runs = MutableStateFlow<List<SubagentRunSnapshot>>(emptyList())
    val runs: StateFlow<List<SubagentRunSnapshot>> = _runs.asStateFlow()

    fun clearCompletedRuns(conversationId: Long? = null) {
        _runs.update { current ->
            current.filter { !it.status.isTerminal || (conversationId != null && it.conversationId != conversationId) }
        }
    }

    suspend fun run(request: SubagentRequest): SubagentExecutionResult {
        currentCoroutineContext().ensureActive()
        val parentCtx = request.parentContext
        val cleanType = request.agentType.trim()
        val cleanDesc = request.description.trim().ifEmpty { cleanType.ifEmpty { "子代理任务" } }
        val cleanPrompt = request.prompt.trim()
        val runId = "sub_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"

        if (cleanPrompt.isEmpty()) {
            return failedResult(runId, cleanType.ifEmpty { "unknown" }, cleanDesc, true, "Subagent prompt must not be empty.")
        }

        val profile = withContext(Dispatchers.IO) {
            subagentStore.resolveAgent(cleanType, parentCtx.workspaceHostDir)
        } ?: run {
            val available = withContext(Dispatchers.IO) {
                subagentStore.discoverAgents(parentCtx.workspaceHostDir).joinToString(", ") { it.name }
            }
            return failedResult(
                runId = runId,
                agentName = cleanType.ifEmpty { "unknown" },
                description = cleanDesc,
                readOnly = true,
                message = "Unknown subagent type '$cleanType'. Available agents: $available",
            )
        }

        // Hard security invariant: mutating subagents are never allowed in read-only / Plan mode.
        if (!profile.readOnly && parentCtx.sandboxMode == SandboxMode.READ_ONLY) {
            return failedResult(
                runId, profile.name, cleanDesc, false,
                "Plan/read-only sandbox mode blocks mutating subagent '${profile.name}'. Use a read-only agent (such as 'explore' or 'reviewer') or exit Plan/read-only mode.",
            )
        }

        val childSandboxMode = if (profile.readOnly) SandboxMode.READ_ONLY else SandboxMode.WORKSPACE_WRITE
        val childPathGuard = if (parentCtx.sandboxConfig.protectSensitiveFiles) {
            WorkspacePathGuard(parentCtx.workspaceHostDir, parentCtx.workspaceGuestPath, protectSensitiveFiles = true)
        } else {
            parentCtx.pathGuard
        }

        val allowedTools = withContext(Dispatchers.IO) {
            toolGate.resolveAllowedTools(toolProvider(), profile, request.llmConfig.model)
        }
        val toolDefs = allowedTools.values.map { it.definition() }
        val boundedMaxSteps = (request.maxSteps ?: profile.maxSteps).coerceIn(1, SubagentProfile.MAX_STEPS_CAP)

        registerRun(
            SubagentRunSnapshot(
                runId = runId,
                conversationId = parentCtx.conversationId,
                agentName = profile.name,
                description = cleanDesc,
                readOnly = profile.readOnly,
                status = SubagentRunStatus.RUNNING,
                currentStep = 1,
                maxSteps = boundedMaxSteps,
                startedAt = System.currentTimeMillis(),
            ),
        )

        val childConfig = request.llmConfig.copy(
            systemPrompt = toolGate.buildSystemPrompt(profile, parentCtx, childSandboxMode, allowedTools.keys.toList()),
        )
        val history = mutableListOf(LlmMessage(role = "user", content = cleanPrompt))
        val toolsUsed = linkedSetOf<String>()
        val modifiedFiles = linkedSetOf<String>()
        val diffs = mutableListOf<String>()
        var lastAssistantText = ""
        var stepsExecuted = 0

        fun completeRun(
            status: SubagentRunStatus,
            success: Boolean,
            output: String,
            summary: String,
            preview: String,
        ): SubagentExecutionResult {
            val usedList = toolsUsed.toList()
            updateRun(runId) {
                it.copy(
                    status = status,
                    activeTool = null,
                    summary = summary.take(160),
                    transcriptPreview = preview.take(PREVIEW_LIMIT),
                    toolsUsed = usedList,
                    endedAt = System.currentTimeMillis(),
                )
            }
            return SubagentExecutionResult(
                runId = runId,
                agentName = profile.name,
                description = cleanDesc,
                readOnly = profile.readOnly,
                success = success,
                output = output,
                summary = summary.take(120),
                stepsTaken = stepsExecuted,
                toolsUsed = usedList,
                modifiedFiles = modifiedFiles.toList(),
                diff = combineDiffs(diffs),
            )
        }

        try {
            while (stepsExecuted < boundedMaxSteps) {
                currentCoroutineContext().ensureActive()
                stepsExecuted++
                updateRun(runId) { it.copy(currentStep = stepsExecuted, activeTool = null) }

                val contentBuf = StringBuilder()
                val accumulator = ToolCallAccumulator()
                var reportedUsage: ChatDelta.Usage? = null
                val streamResult = SafeFileIo.safeRunCatching {
                    llmClient.streamChat(childConfig, history.toList(), toolDefs).collect { delta ->
                        when (delta) {
                            is ChatDelta.RetryNotice -> updateRun(runId) { it.copy(activeTool = "重试 ${delta.attempt}/${delta.maxAttempts}") }
                            is ChatDelta.Content -> contentBuf.append(delta.text)
                            is ChatDelta.ToolCallChunk -> accumulator.append(delta)
                            is ChatDelta.Usage -> reportedUsage = delta
                            is ChatDelta.Reasoning, is ChatDelta.Finish, ChatDelta.Done -> Unit
                        }
                    }
                }
                streamResult.onFailure { e ->
                    val errMsg = e.message?.ifBlank { null } ?: "子代理模型请求失败"
                    return completeRun(
                        status = SubagentRunStatus.FAILED,
                        success = false,
                        output = "Subagent '${profile.name}' failed on step $stepsExecuted: $errMsg",
                        summary = errMsg,
                        preview = lastAssistantText.ifBlank { errMsg },
                    )
                }

                val calls = accumulator.build()
                val assistantText = contentBuf.toString().trim()
                if (assistantText.isNotEmpty()) lastAssistantText = assistantText
                recordSubagentUsage(parentCtx.conversationId, reportedUsage, childConfig.systemPrompt, history, assistantText)

                history += LlmMessage("assistant", assistantText.ifEmpty { null }, toolCalls = calls.takeIf { it.isNotEmpty() })

                if (calls.isEmpty()) {
                    val finalText = assistantText.ifBlank { lastAssistantText.ifBlank { "(子代理未输出正文)" } }
                    return completeRun(SubagentRunStatus.COMPLETED, true, finalText, firstMeaningfulLine(finalText), finalText)
                }

                for (call in calls) {
                    currentCoroutineContext().ensureActive()
                    val toolName = call.function.name
                    updateRun(runId) { it.copy(activeTool = toolName) }

                    val toolOutcome = toolGate.executeToolCall(
                        toolName, call.function.arguments, profile, allowedTools, parentCtx, childSandboxMode, childPathGuard,
                    )
                    if (toolOutcome.executed) toolsUsed += toolName
                    modifiedFiles.addAll(toolOutcome.modifiedPaths)
                    if (toolOutcome.result.diff.isNotBlank()) diffs += toolOutcome.result.diff

                    history += LlmMessage("tool", truncateToolOutput(toolOutcome.result.output), toolCallId = call.id, name = toolName)
                    val previewSnippet = lastAssistantText.ifBlank { toolOutcome.result.summary }
                    updateRun(runId) { it.copy(toolsUsed = toolsUsed.toList(), transcriptPreview = previewSnippet.take(PREVIEW_LIMIT)) }
                }
            }

            val capOutput = buildString {
                if (lastAssistantText.isNotBlank()) {
                    appendLine(lastAssistantText)
                    appendLine()
                }
                append("[Note] Subagent '${profile.name}' reached max steps ($boundedMaxSteps).")
            }.trim()
            return completeRun(SubagentRunStatus.COMPLETED, true, capOutput, "达到步数上限 ($boundedMaxSteps 步)", capOutput)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                updateRun(runId) {
                    it.copy(
                        status = SubagentRunStatus.CANCELLED,
                        activeTool = null,
                        summary = "已取消",
                        toolsUsed = toolsUsed.toList(),
                        endedAt = System.currentTimeMillis(),
                    )
                }
            }
            throw e
        }
    }

    private fun recordSubagentUsage(
        conversationId: Long,
        reportedUsage: ChatDelta.Usage?,
        systemPrompt: String,
        history: List<LlmMessage>,
        assistantText: String,
    ) {
        val tracker = sessionUsageTracker ?: return
        val promptTokens = reportedUsage?.promptTokens?.takeIf { it > 0 }
            ?: (TokenEstimator.estimateText(systemPrompt) + TokenEstimator.estimateMessages(history))
        val completionTokens = reportedUsage?.completionTokens?.takeIf { it > 0 } ?: TokenEstimator.estimateText(assistantText)
        tracker.record(conversationId, promptTokens, completionTokens, reportedUsage?.cachedTokens ?: 0, updateLastPrompt = false)
    }

    private fun registerRun(snapshot: SubagentRunSnapshot) {
        _runs.update { trimStoredRuns(it + snapshot) }
    }

    private fun updateRun(runId: String, transform: (SubagentRunSnapshot) -> SubagentRunSnapshot) {
        _runs.update { current -> trimStoredRuns(current.map { if (it.runId == runId) transform(it) else it }) }
    }

    private fun trimStoredRuns(list: List<SubagentRunSnapshot>): List<SubagentRunSnapshot> {
        if (list.size <= maxStoredRuns) return list
        val active = list.filter { !it.status.isTerminal }
        val recentTerminal = list.filter { it.status.isTerminal }.takeLast((maxStoredRuns - active.size).coerceAtLeast(0))
        return (recentTerminal + active).sortedBy { it.startedAt }
    }

    private fun failedResult(
        runId: String,
        agentName: String,
        description: String,
        readOnly: Boolean,
        message: String,
    ): SubagentExecutionResult = SubagentExecutionResult(
        runId = runId,
        agentName = agentName,
        description = description,
        readOnly = readOnly,
        success = false,
        output = message,
        summary = message.take(100),
        stepsTaken = 0,
        toolsUsed = emptyList(),
    )

    private fun firstMeaningfulLine(text: String): String =
        text.lineSequence().map { it.trim().trimStart('#', '-', '*', ' ') }.firstOrNull { it.isNotEmpty() }?.take(120) ?: "已完成"

    private fun truncateToolOutput(output: String): String =
        if (output.length <= MAX_TOOL_OUTPUT_CHARS) output
        else output.take(MAX_TOOL_OUTPUT_CHARS) + "\n... [output truncated to $MAX_TOOL_OUTPUT_CHARS chars]"

    private fun combineDiffs(diffs: List<String>): String {
        if (diffs.isEmpty()) return ""
        val combined = diffs.joinToString("\n")
        return if (combined.length <= MAX_COMBINED_DIFF_CHARS) combined else combined.take(MAX_COMBINED_DIFF_CHARS) + "\n... [diff truncated]"
    }

    companion object {
        private const val DEFAULT_MAX_STORED_RUNS = 20
        private const val PREVIEW_LIMIT = 600
        private const val MAX_TOOL_OUTPUT_CHARS = 8_000
        private const val MAX_COMBINED_DIFF_CHARS = 12_000
    }
}
