package com.fish.codeagent.agent

import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.ToolCallPayload
import kotlinx.serialization.json.Json

/**
 * Shared append-only LLM history builder implementing Codex-style compacted history reconstruction:
 * - Never mutates historical messages in-place (preserving cloud Prefix Prompt Cache).
 * - After compaction, clears bulky historical tool outputs while preserving verbatim user messages
 *   within a recency token budget (`COMPACT_USER_MESSAGE_MAX_TOKENS`) plus a structured handoff summary.
 */
object ConversationHistoryBuilder {
    const val COMPACT_USER_MESSAGE_MAX_TOKENS = 20_000
    private val json = Json { ignoreUnknownKeys = true }

    const val SUMMARY_PREFIX =
        "Another language model started to solve this problem and produced a summary of its thinking process. " +
            "You also have access to the state of the tools that were used by that language model " +
            "(such as modified workspace files and installed packages). " +
            "Use this to build on the work that has already been done and avoid duplicating work. " +
            "Here is the summary produced by the other language model, use the information in this summary to continue solving the problem:"

    fun buildHistory(
        rows: List<MessageEntity>,
        compactedSummary: String = "",
        compactedBeforeMessageId: Long = 0L,
        contextWindowTokens: Int = AgentLoop.DEFAULT_CONTEXT_WINDOW,
        includeToolTurns: Boolean = true,
        includeImages: Boolean = true,
    ): List<LlmMessage> {
        val result = mutableListOf<LlmMessage>()

        if (compactedSummary.isNotBlank()) {
            val compactedRows = rows.filter {
                it.id <= compactedBeforeMessageId && it.role == MessageRole.USER
            }
            val userBudget = computeUserMessageBudget(contextWindowTokens)
            val preservedUsers = collectUserMessages(compactedRows, userBudget)
            val handoffContent = buildHandoffBlock(preservedUsers, compactedSummary)
            result += LlmMessage(role = "user", content = handoffContent)
        }

        val activeRows = rows.filter { it.id > compactedBeforeMessageId && it.role != MessageRole.COMPACT }
        result += buildSanitizedTail(
            rows = activeRows,
            includeToolTurns = includeToolTurns,
            includeImages = includeImages,
        )
        return result
    }

    /**
     * Codex-style `collect_user_messages`: walks backward from most recent compacted user turns,
     * keeping whole verbatim user messages until [maxTokens] is reached, then restores chronological order.
     */
    internal fun collectUserMessages(
        compactedUserRows: List<MessageEntity>,
        maxTokens: Int = COMPACT_USER_MESSAGE_MAX_TOKENS,
    ): List<String> {
        if (compactedUserRows.isEmpty() || maxTokens <= 0) return emptyList()
        var remaining = maxTokens
        val selectedReversed = mutableListOf<String>()

        for (row in compactedUserRows.asReversed()) {
            val formatted = formatCompactedUserRow(row)
            if (formatted.isBlank()) continue
            val cost = TokenEstimator.estimateText(formatted) + 8
            if (cost <= remaining) {
                selectedReversed += formatted
                remaining -= cost
            } else if (selectedReversed.isEmpty() && remaining >= 256) {
                // Ensure at least a clipped version of the most recent user message fits.
                val charLimit = (remaining * 2).coerceAtLeast(400)
                selectedReversed += formatted.take(charLimit) + "\n... [truncated]"
                break
            } else {
                break
            }
        }
        return selectedReversed.asReversed()
    }

    internal fun computeUserMessageBudget(contextWindowTokens: Int): Int {
        val proportional = (contextWindowTokens * 0.15).toInt()
        return proportional.coerceIn(2_000, COMPACT_USER_MESSAGE_MAX_TOKENS)
    }

    /**
     * Drops the oldest complete turn unit from a sanitized `LlmMessage` sequence so drain-retry
     * compaction never leaves an orphaned `tool` message without its preceding `assistant(tool_calls)`.
     */
    internal fun dropOldestTurnUnit(messages: List<LlmMessage>): List<LlmMessage> {
        if (messages.size <= 1) return emptyList()
        var idx = 1
        // If index 0 was an assistant message with tool_calls, also drop its paired trailing tool messages.
        if (messages[0].role == "assistant" && !messages[0].toolCalls.isNullOrEmpty()) {
            while (idx < messages.size && messages[idx].role == "tool") {
                idx++
            }
        } else {
            // Also never start the remaining list with an orphaned `tool` role message.
            while (idx < messages.size && messages[idx].role == "tool") {
                idx++
            }
        }
        return if (idx >= messages.size) emptyList() else messages.subList(idx, messages.size)
    }

    /**
     * Trims oversized tool outputs in a copy of [messages] used exclusively during drain-retry
     * when a compaction request itself triggers `context_length_exceeded`.
     */
    internal fun trimOversizedToolOutputs(messages: List<LlmMessage>, maxToolChars: Int = 2_000): List<LlmMessage> =
        messages.map { msg ->
            val content = msg.content
            if (msg.role == "tool" && content != null && content.length > maxToolChars) {
                val head = maxToolChars / 2
                val tail = maxToolChars - head
                msg.copy(
                    content = content.take(head) +
                        "\n... [trimmed ${content.length - maxToolChars} chars for compaction] ...\n" +
                        content.takeLast(tail),
                )
            } else {
                msg
            }
        }

    private fun formatCompactedUserRow(row: MessageEntity): String {
        val imgCount = ImageAttachmentHelper.decodePathsJson(row.attachmentsJson).size
        val imgNote = if (imgCount > 0) "[用户附带了 $imgCount 张图片] " else ""
        val text = row.content.trim()
        return (imgNote + text).trim()
    }

    private fun buildHandoffBlock(
        preservedUserMessages: List<String>,
        summary: String,
    ): String = buildString {
        if (preservedUserMessages.isNotEmpty()) {
            appendLine("<preserved_user_messages>")
            preservedUserMessages.forEachIndexed { idx, text ->
                appendLine("${idx + 1}. $text")
            }
            appendLine("</preserved_user_messages>")
            appendLine()
        }
        appendLine(SUMMARY_PREFIX)
        appendLine()
        append(summary.trim())
    }

    private fun buildSanitizedTail(
        rows: List<MessageEntity>,
        includeToolTurns: Boolean,
        includeImages: Boolean,
    ): List<LlmMessage> {
        val out = mutableListOf<LlmMessage>()
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            when (row.role) {
                MessageRole.USER -> {
                    val paths = ImageAttachmentHelper.decodePathsJson(row.attachmentsJson)
                    val dataUrls = if (includeImages && paths.isNotEmpty()) {
                        ImageAttachmentHelper.encodePathsAsDataUrls(paths)
                    } else {
                        emptyList()
                    }
                    val imgHint = if (!includeImages && paths.isNotEmpty()) "[attached ${paths.size} image(s)] " else ""
                    val body = (imgHint + row.content).trim()
                    if (body.isNotBlank() || dataUrls.isNotEmpty()) {
                        out += LlmMessage(
                            role = "user",
                            content = body.ifBlank { "请查看附件图片" },
                            imageDataUrls = dataUrls,
                        )
                    }
                    i++
                }
                MessageRole.ASSISTANT -> {
                    val calls = if (includeToolTurns) decodeToolCalls(row.toolCallsJson) else emptyList()
                    if (calls.isNotEmpty()) {
                        val expectedIds = calls.map { it.id }.toSet()
                        val seenIds = HashSet<String>(expectedIds.size * 2)
                        val toolMsgs = mutableListOf<LlmMessage>()
                        var j = i + 1
                        while (j < rows.size && rows[j].role == MessageRole.TOOL) {
                            val t = rows[j]
                            if (t.toolCallId in expectedIds && seenIds.add(t.toolCallId)) {
                                toolMsgs += LlmMessage(
                                    role = "tool",
                                    content = t.content,
                                    toolCallId = t.toolCallId,
                                    name = t.toolName.ifBlank { null },
                                )
                            }
                            j++
                        }
                        if (calls.size == expectedIds.size && seenIds.size == expectedIds.size) {
                            out += LlmMessage(
                                role = "assistant",
                                content = row.content.ifBlank { null },
                                toolCalls = calls,
                            )
                            out += toolMsgs
                        } else if (row.content.isNotBlank()) {
                            out += LlmMessage(role = "assistant", content = row.content)
                        }
                        i = j
                    } else {
                        if (row.status != MessageStatus.ERROR && row.content.isNotBlank()) {
                            out += LlmMessage(role = "assistant", content = row.content)
                        }
                        i++
                    }
                }
                else -> i++
            }
        }
        return out
    }

    private fun decodeToolCalls(raw: String): List<ToolCallPayload> {
        if (raw.isBlank()) return emptyList()
        return runCatching { json.decodeFromString<List<ToolCallPayload>>(raw) }.getOrDefault(emptyList())
    }
}
