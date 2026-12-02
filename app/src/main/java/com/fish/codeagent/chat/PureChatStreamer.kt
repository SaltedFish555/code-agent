package com.fish.codeagent.chat

import com.fish.codeagent.agent.ConversationHistoryBuilder
import com.fish.codeagent.agent.SessionUsageTracker
import com.fish.codeagent.agent.TokenEstimator
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.ChatDelta
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Handles lightweight Pure Chat streaming (no tool calls) with off-main-thread history/image
 * encoding, retry banner reporting, usage tracking, and cancellation persistence.
 */
internal class PureChatStreamer(
    private val dao: ChatDao,
    private val llmClient: OpenAiCompatClient,
    private val sessionUsageTracker: SessionUsageTracker? = null,
) {
    private val _statusBanner = MutableStateFlow<Pair<Long, String>?>(null)
    val statusBanner: StateFlow<Pair<Long, String>?> = _statusBanner.asStateFlow()

    suspend fun streamResponse(
        conversationId: Long,
        config: LlmConfig,
        contextWindowTokens: Int,
    ) {
        val conv = dao.getConversation(conversationId)
        val rows = dao.getMessages(conversationId)
        val contextMessages = withContext(Dispatchers.IO) {
            ConversationHistoryBuilder.buildHistory(
                rows = rows,
                compactedSummary = conv?.compactedSummary.orEmpty(),
                compactedBeforeMessageId = conv?.compactedBeforeMessageId ?: 0L,
                contextWindowTokens = contextWindowTokens,
                includeToolTurns = false,
                includeImages = true,
            )
        }

        val assistantCreatedAt = System.currentTimeMillis()
        val assistantId = dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.ASSISTANT,
                content = "",
                reasoning = "",
                status = MessageStatus.STREAMING,
                createdAt = assistantCreatedAt,
            ),
        )

        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        var reportedUsage: ChatDelta.Usage? = null
        var lastFlushMs = 0L

        suspend fun persist(status: String) {
            dao.updateMessage(
                MessageEntity(
                    id = assistantId,
                    conversationId = conversationId,
                    role = MessageRole.ASSISTANT,
                    content = contentBuf.toString(),
                    reasoning = reasoningBuf.toString(),
                    status = status,
                    createdAt = assistantCreatedAt,
                ),
            )
            dao.touchConversation(conversationId, System.currentTimeMillis())
        }

        try {
            llmClient.streamChat(config, contextMessages).collect { delta ->
                when (delta) {
                    is ChatDelta.Content -> {
                        clearBannerIfOwned(conversationId)
                        contentBuf.append(delta.text)
                    }
                    is ChatDelta.Reasoning -> {
                        clearBannerIfOwned(conversationId)
                        reasoningBuf.append(delta.text)
                    }
                    is ChatDelta.Usage -> reportedUsage = delta
                    is ChatDelta.RetryNotice -> {
                        _statusBanner.value = conversationId to LlmRetryPolicy.formatStatusBanner(delta)
                    }
                    is ChatDelta.ToolCallChunk, is ChatDelta.Finish, ChatDelta.Done -> Unit
                }
                val ts = System.currentTimeMillis()
                if (ts - lastFlushMs >= FLUSH_INTERVAL_MS) {
                    persist(MessageStatus.STREAMING)
                    lastFlushMs = ts
                }
            }
            persist(MessageStatus.DONE)
            val pTokens = reportedUsage?.promptTokens?.takeIf { it > 0 }
                ?: (TokenEstimator.estimateText(config.systemPrompt) + TokenEstimator.estimateMessages(contextMessages))
            val cTokens = reportedUsage?.completionTokens?.takeIf { it > 0 }
                ?: TokenEstimator.estimateText(contentBuf.toString() + reasoningBuf.toString())
            val cached = reportedUsage?.cachedTokens ?: 0
            dao.recordConversationUsage(conversationId, pTokens, pTokens.toLong(), cTokens.toLong())
            sessionUsageTracker?.record(conversationId, pTokens, cTokens, cached)
        } catch (e: CancellationException) {
            withContext(NonCancellable) {
                persist(MessageStatus.STOPPED)
            }
            throw e
        } catch (e: Exception) {
            if (contentBuf.isEmpty()) {
                contentBuf.append(e.message ?: "请求失败")
            } else {
                contentBuf.append("\n\n[错误] ${e.message ?: "请求中断"}")
            }
            persist(MessageStatus.ERROR)
        } finally {
            clearBannerIfOwned(conversationId)
        }
    }

    private fun clearBannerIfOwned(conversationId: Long) {
        if (_statusBanner.value?.first == conversationId) {
            _statusBanner.value = null
        }
    }

    companion object {
        private const val FLUSH_INTERVAL_MS = 300L
    }
}
