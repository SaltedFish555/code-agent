package com.fish.codeagent.agent

import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.ChatDelta
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmException
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolCallAccumulator
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.goal.TodoStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal sealed interface StepStreamOutcome {
    data class Success(
        val contentBuf: StringBuilder,
        val calls: List<ToolCallPayload>,
        val persistAssistant: suspend (status: String) -> Unit,
    ) : StepStreamOutcome

    data object RetryAfterReactiveCompaction : StepStreamOutcome

    data object FailedAndTerminated : StepStreamOutcome
}

/**
 * Executes a single streaming LLM inference step for [AgentLoop]: persists the streaming assistant
 * row, records usage, handles Codex-style reactive context-overflow compaction recovery (safely
 * re-inserting an ERROR row if recovery fails), and emits failure notifications.
 */
internal class AgentStepStreamer(
    private val dao: ChatDao,
    private val llmClient: OpenAiCompatClient,
    private val contextCompactor: ContextCompactor,
    private val sessionUsageTracker: SessionUsageTracker?,
    private val json: Json,
    private val state: MutableStateFlow<AgentRuntimeState>,
    private val onForegroundStatus: (conversationId: Long?, status: String?) -> Unit,
    private val onAgentEvent: (AgentNotificationEvent) -> Unit,
) {
    suspend fun streamStep(
        conversationId: Long,
        convTitle: String,
        effectiveConfig: LlmConfig,
        history: List<LlmMessage>,
        toolDefs: List<ToolDefinition>,
        staticOverheadTokens: Int,
        safeContextWindow: Int,
        canReactiveCompact: Boolean,
        effectiveGoalMode: Boolean,
        activeTodoStore: TodoStore?,
        onCompactionAttempted: () -> Unit,
    ): StepStreamOutcome {
        val assistantCreatedAt = System.currentTimeMillis()
        var assistantId = dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = "",
                reasoning = "",
                status = MessageStatus.STREAMING,
                createdAt = assistantCreatedAt,
            ),
        )
        var assistantRowDeleted = false

        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        val accumulator = ToolCallAccumulator()
        var reportedUsage: ChatDelta.Usage? = null
        var lastFlushMs = 0L

        suspend fun persistAssistant(status: String, toolCallsJson: String = "") {
            if (assistantRowDeleted) {
                assistantId = dao.insertMessage(
                    MessageEntity(
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = contentBuf.toString(),
                        reasoning = reasoningBuf.toString(),
                        status = status,
                        createdAt = assistantCreatedAt,
                        toolCallsJson = toolCallsJson,
                    ),
                )
                assistantRowDeleted = false
            } else {
                dao.updateMessage(
                    MessageEntity(
                        id = assistantId,
                        conversationId = conversationId,
                        role = MessageRole.ASSISTANT,
                        content = contentBuf.toString(),
                        reasoning = reasoningBuf.toString(),
                        status = status,
                        createdAt = assistantCreatedAt,
                        toolCallsJson = toolCallsJson,
                    ),
                )
            }
            dao.touchConversation(conversationId, System.currentTimeMillis())
        }

        try {
            llmClient.streamChat(effectiveConfig, history, toolDefs).collect { delta ->
                when (delta) {
                    is ChatDelta.RetryNotice -> {
                        val banner = LlmRetryPolicy.formatStatusBanner(delta)
                        state.update { it.copy(statusBanner = banner) }
                        onForegroundStatus(conversationId, banner)
                        return@collect
                    }
                    is ChatDelta.Content -> {
                        if (state.value.statusBanner != null) state.update { it.copy(statusBanner = null) }
                        contentBuf.append(delta.text)
                    }
                    is ChatDelta.Reasoning -> {
                        if (state.value.statusBanner != null) state.update { it.copy(statusBanner = null) }
                        reasoningBuf.append(delta.text)
                    }
                    is ChatDelta.ToolCallChunk -> {
                        if (state.value.statusBanner != null) state.update { it.copy(statusBanner = null) }
                        accumulator.append(delta)
                    }
                    is ChatDelta.Usage -> reportedUsage = delta
                    is ChatDelta.Finish, ChatDelta.Done -> Unit
                }
                val now = System.currentTimeMillis()
                if (now - lastFlushMs >= FLUSH_INTERVAL_MS) {
                    persistAssistant(MessageStatus.STREAMING)
                    lastFlushMs = now
                }
            }
            if (state.value.statusBanner != null) state.update { it.copy(statusBanner = null) }
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                persistAssistant(MessageStatus.STOPPED)
            }
            throw e
        } catch (e: Exception) {
            if (e is LlmException &&
                e.isContextWindowExceeded() &&
                canReactiveCompact &&
                contentBuf.isEmpty()
            ) {
                // Codex-style reactive overflow recovery: drop placeholder, compact, and retry step.
                dao.deleteMessageById(assistantId)
                assistantRowDeleted = true
                state.update { it.copy(statusBanner = "触发上下文上限，正在自动压缩并续跑...") }
                onForegroundStatus(conversationId, "触发上下文上限，正在自动压缩...")
                val recovered = contextCompactor.compact(
                    conversationId = conversationId,
                    config = effectiveConfig,
                    toolDefs = toolDefs,
                    contextWindowTokens = safeContextWindow,
                    preserveLatestUnansweredUser = true,
                )
                onCompactionAttempted()
                state.update { it.copy(statusBanner = null) }
                if (recovered.isSuccess) {
                    return StepStreamOutcome.RetryAfterReactiveCompaction
                }
            }
            val errMsg = e.message ?: "请求失败"
            if (contentBuf.isEmpty()) contentBuf.append(errMsg) else contentBuf.append("\n\n[错误] $errMsg")
            persistAssistant(MessageStatus.ERROR)
            if (effectiveGoalMode) {
                activeTodoStore?.finishGoal(conversationId, completed = false)
            }
            onAgentEvent(AgentNotificationEvent.Failed(conversationId, convTitle, errMsg))
            return StepStreamOutcome.FailedAndTerminated
        }

        val calls = accumulator.build()
        val callsJson = if (calls.isNotEmpty()) json.encodeToString(calls) else ""
        persistAssistant(MessageStatus.DONE, callsJson)

        val promptTokens = reportedUsage?.promptTokens?.takeIf { it > 0 }
            ?: (staticOverheadTokens + TokenEstimator.estimateMessages(history))
        val completionTokens = reportedUsage?.completionTokens?.takeIf { it > 0 }
            ?: TokenEstimator.estimateText(contentBuf.toString() + reasoningBuf.toString() + callsJson)
        val cachedTokens = reportedUsage?.cachedTokens ?: 0
        dao.recordConversationUsage(
            id = conversationId,
            lastPromptTokens = promptTokens,
            addPromptTokens = promptTokens.toLong(),
            addCompletionTokens = completionTokens.toLong(),
        )
        sessionUsageTracker?.record(
            conversationId = conversationId,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = cachedTokens,
        )

        return StepStreamOutcome.Success(
            contentBuf = contentBuf,
            calls = calls,
            persistAssistant = { status -> persistAssistant(status) },
        )
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 250L
    }
}
