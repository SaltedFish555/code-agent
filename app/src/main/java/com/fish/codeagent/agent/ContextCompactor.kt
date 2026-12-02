package com.fish.codeagent.agent

import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmException
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CompactionOutcome(
    val compactedCount: Int,
    val estimatedSavedTokens: Int,
    val summary: String,
)

/**
 * Codex-aligned Local Context Compactor:
 * 1. Sends native multi-turn history + same systemPrompt + toolDefs (`tool_choice="none"`) with
 *    a trailing handoff compaction prompt so cloud providers hit Prefix Prompt Cache AND preserve
 *    native multimodal images and tool structures.
 * 2. Clears all compacted tool outputs while preserving verbatim user messages up to a token budget
 *    (`ConversationHistoryBuilder.collectUserMessages`) plus a structured handoff summary (`SUMMARY_PREFIX`).
 * 3. Includes a drain-retry loop if the compaction request itself triggers `context_length_exceeded`.
 */
class ContextCompactor(
    private val dao: ChatDao,
    private val llmClient: OpenAiCompatClient,
) {
    suspend fun compact(
        conversationId: Long,
        config: LlmConfig,
        toolDefs: List<ToolDefinition> = emptyList(),
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
        keepRecentMessages: Int = DEFAULT_KEEP_RECENT,
        preserveLatestUnansweredUser: Boolean = false,
    ): Result<CompactionOutcome> = try {
        val conv = dao.getConversation(conversationId) ?: error("会话不存在")
        val allRows = dao.getMessages(conversationId)
        val activeRows = allRows.filter {
            it.id > conv.compactedBeforeMessageId && it.role != MessageRole.COMPACT
        }
        if (activeRows.size < 2) {
            error("当前有效对话过短，暂无需压缩")
        }

        val effectiveKeepRecent = if (preserveLatestUnansweredUser && activeRows.lastOrNull()?.role == MessageRole.USER) {
            maxOf(keepRecentMessages, 1)
        } else {
            keepRecentMessages
        }

        val cutBeforeId = findSafeCutBeforeId(activeRows, effectiveKeepRecent)
            ?: error("当前消息轮次不足以安全切分压缩")

        val rowsUpToCut = allRows.filter { it.id <= cutBeforeId }
        val compactedCount = activeRows.count { it.id <= cutBeforeId }
        if (compactedCount <= 0) error("没有可压缩的早期消息")

        // Build exact native multi-turn history matching the regular turn prefix for Prefix Prompt Cache reuse.
        val nativeHistory = withContext(Dispatchers.IO) {
            ConversationHistoryBuilder.buildHistory(
                rows = rowsUpToCut,
                compactedSummary = conv.compactedSummary,
                compactedBeforeMessageId = conv.compactedBeforeMessageId,
                contextWindowTokens = contextWindowTokens,
                includeToolTurns = conv.agentMode,
                includeImages = true,
            )
        }
        if (nativeHistory.isEmpty()) error("没有可压缩的有效对话内容")

        val beforeTokens = TokenEstimator.estimateMessages(nativeHistory)

        // Reuse the exact same system prompt (and toolDefs with tool_choice="none") to maximize cache hit.
        val summary = executeCompactionWithDrainRetry(
            config = config,
            nativeHistory = nativeHistory,
            toolDefs = toolDefs,
        )

        // Avoid re-reading/base64-encoding images from disk just for token estimation.
        val rebuiltAfter = withContext(Dispatchers.IO) {
            ConversationHistoryBuilder.buildHistory(
                rows = allRows,
                compactedSummary = summary,
                compactedBeforeMessageId = cutBeforeId,
                contextWindowTokens = contextWindowTokens,
                includeToolTurns = conv.agentMode,
                includeImages = false,
            )
        }
        val remainingImageTokens = allRows
            .filter { it.id > cutBeforeId && it.role == MessageRole.USER }
            .sumOf { ImageAttachmentHelper.decodePathsJson(it.attachmentsJson).size * 765 }
        val afterHistoryTokens = TokenEstimator.estimateMessages(rebuiltAfter) + remainingImageTokens
        val saved = (beforeTokens - TokenEstimator.estimateText(summary)).coerceAtLeast(0)
        val newPromptEstimate = TokenEstimator.estimateText(config.systemPrompt) + afterHistoryTokens + 400

        val now = System.currentTimeMillis()
        dao.updateConversationCompaction(
            id = conversationId,
            summary = summary,
            beforeMessageId = cutBeforeId,
            estimatedPromptTokens = newPromptEstimate,
            updatedAt = now,
        )

        val bannerContent = "已压缩 $compactedCount 条早期记录（保留用户原话 + 交接摘要，节省约 ${TokenEstimator.formatCompact(saved)} tokens）\n\n$summary"
        dao.insertMessage(
            MessageEntity(
                conversationId = conversationId,
                role = MessageRole.COMPACT,
                content = bannerContent,
                status = MessageStatus.DONE,
                createdAt = now,
            ),
        )
        Result.success(
            CompactionOutcome(
                compactedCount = compactedCount,
                estimatedSavedTokens = saved,
                summary = summary,
            ),
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private suspend fun executeCompactionWithDrainRetry(
        config: LlmConfig,
        nativeHistory: List<LlmMessage>,
        toolDefs: List<ToolDefinition>,
    ): String {
        var currentHistory = nativeHistory
        var useToolsForCache = toolDefs.isNotEmpty()
        var imagesEnabled = true
        var trimmedToolsOnce = false
        var drainAttempts = 0

        while (true) {
            val requestMessages = currentHistory + LlmMessage("user", COMPACT_PROMPT)
            try {
                return llmClient.completeOnce(
                    config = config,
                    messages = requestMessages,
                    tools = if (useToolsForCache) toolDefs else emptyList(),
                    toolChoice = if (useToolsForCache) "none" else null,
                )
            } catch (e: LlmException) {
                // 1. Overflow drain-retry: first trim bulky tool outputs, then progressively drop oldest turn units.
                if (e.isContextWindowExceeded() && drainAttempts < MAX_DRAIN_ATTEMPTS) {
                    drainAttempts++
                    currentHistory = if (!trimmedToolsOnce) {
                        trimmedToolsOnce = true
                        ConversationHistoryBuilder.trimOversizedToolOutputs(currentHistory, maxToolChars = 1_600)
                    } else {
                        val dropped = ConversationHistoryBuilder.dropOldestTurnUnit(currentHistory)
                        if (dropped.isEmpty()) throw e
                        dropped
                    }
                    continue
                }
                // 2. Proxy rejects `tool_choice: "none"` or `tools` on non-stream call -> retry without tools.
                if (useToolsForCache && (e.statusCode == 400 || e.statusCode == 422)) {
                    useToolsForCache = false
                    continue
                }
                // 3. Text-only model rejects multimodal `image_url` parts -> strip images in place preserving drain state.
                if (imagesEnabled && (e.statusCode == 400 || e.statusCode == 422) &&
                    currentHistory.any { it.imageDataUrls.isNotEmpty() }
                ) {
                    imagesEnabled = false
                    currentHistory = stripImagesInPlace(currentHistory)
                    continue
                }
                throw e
            }
        }
    }

    private fun stripImagesInPlace(messages: List<LlmMessage>): List<LlmMessage> =
        messages.map { msg ->
            if (msg.imageDataUrls.isEmpty()) {
                msg
            } else {
                val hint = "[attached ${msg.imageDataUrls.size} image(s)] "
                val baseText = msg.content.orEmpty()
                val updatedContent = if (baseText.startsWith("[attached ")) baseText else (hint + baseText).trim()
                msg.copy(content = updatedContent, imageDataUrls = emptyList())
            }
        }

    /**
     * Picks the highest message id to compact while keeping at least [keepRecent] trailing messages
     * and never splitting an assistant `tool_calls` message from its corresponding `tool` result rows.
     * Supports `keepRecent = 0` (Codex mode: compact all completed turns, clearing old tool outputs).
     */
    internal fun findSafeCutBeforeId(activeRows: List<MessageEntity>, keepRecent: Int): Long? {
        if (activeRows.isEmpty()) return null
        val safeKeep = keepRecent.coerceAtLeast(0)
        if (activeRows.size <= safeKeep) return null
        val desiredCutIndex = (activeRows.size - safeKeep - 1).coerceAtLeast(0)

        // Walk backwards if needed so we don't split inside a tool-call group (assistant tool_calls + tool rows).
        var idx = desiredCutIndex
        while (idx >= 0) {
            val next = activeRows.getOrNull(idx + 1)
            val current = activeRows[idx]
            val splitsToolGroup = (current.role == MessageRole.ASSISTANT && current.toolCallsJson.isNotBlank()) ||
                (next != null && next.role == MessageRole.TOOL)
            if (!splitsToolGroup) {
                return current.id
            }
            idx--
        }
        // Fallback: walk forward to the end of the tool group without consuming a preserved trailing USER turn.
        val maxForwardIndex = if (safeKeep > 0 && activeRows.lastOrNull()?.role == MessageRole.USER) {
            activeRows.size - 2
        } else {
            activeRows.lastIndex
        }
        idx = desiredCutIndex + 1
        while (idx <= maxForwardIndex) {
            val next = activeRows.getOrNull(idx + 1)
            if (next == null || next.role != MessageRole.TOOL) {
                return activeRows[idx].id
            }
            idx++
        }
        return null
    }

    companion object {
        /** Codex mode: compact all completed turns, retaining verbatim user messages via budget. */
        const val DEFAULT_KEEP_RECENT = 0
        private const val MAX_DRAIN_ATTEMPTS = 6

        val COMPACT_PROMPT = """
            You are performing a CONTEXT CHECKPOINT COMPACTION. Create a handoff summary for another LLM that will resume the task.
            Write in the same language as the user, and clearly separate completed work from open items so the next model never repeats finished work or drops unresolved criteria:
            - **Completed Work (Do Not Redo)**: Current progress already finished, exact file paths modified, commands/tests verified, and key visual findings from any attached images/screenshots.
            - **Key Decisions & User Constraints**: Technical decisions made, rejected approaches to avoid, and explicit user preferences or rules.
            - **Remaining / Next Steps**: Unfinished work, unresolved issues, and clear actionable next steps.
            - **Critical Data & References**: Exact paths, symbols, commands, or data needed to continue seamlessly.

            Be concise, structured, factual, and focused on helping the next LLM seamlessly continue the work. Do not call any tools.
        """.trimIndent()
    }
}
