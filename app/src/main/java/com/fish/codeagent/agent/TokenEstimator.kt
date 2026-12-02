package com.fish.codeagent.agent

import com.fish.codeagent.chat.llm.LlmMessage
import java.util.Locale
import kotlin.math.ceil

/**
 * Lightweight mixed CJK/ASCII token estimator used as a live fallback when an API does not return `usage`
 * and to compute pre-flight context window occupancy before invoking the LLM.
 */
object TokenEstimator {
    fun estimateText(text: String?): Int {
        if (text.isNullOrEmpty()) return 0
        var asciiChars = 0
        var nonAsciiChars = 0
        for (ch in text) {
            if (ch.code < 128) asciiChars++ else nonAsciiChars++
        }
        val asciiTokens = asciiChars / 4.0
        val nonAsciiTokens = nonAsciiChars / 1.5
        return ceil(asciiTokens + nonAsciiTokens).toInt().coerceAtLeast(1)
    }

    fun estimateMessage(msg: LlmMessage): Int {
        var total = 4 // per-message framing overhead
        total += estimateText(msg.content)
        total += msg.imageDataUrls.size * 765
        msg.toolCalls?.forEach { tc ->
            total += 8 + estimateText(tc.function.name) + estimateText(tc.function.arguments)
        }
        return total
    }

    fun estimateMessages(messages: List<LlmMessage>): Int =
        messages.sumOf { estimateMessage(it) } + 3

    fun formatCompact(tokens: Long): String = when {
        tokens >= 1_000_000L -> {
            val m = tokens / 1_000_000.0
            if (tokens % 1_000_000L == 0L) "${tokens / 1_000_000L}M" else String.format(Locale.US, "%.1fM", m)
        }
        tokens >= 1_000L -> {
            val k = tokens / 1_000.0
            if (tokens % 1_000L == 0L) "${tokens / 1_000L}k" else String.format(Locale.US, "%.1fk", k)
        }
        else -> tokens.toString()
    }

    fun formatCompact(tokens: Int): String = formatCompact(tokens.toLong())
}
