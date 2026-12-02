package com.fish.codeagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * In-memory cumulative token & prompt-cache telemetry for a single conversation session.
 */
data class SessionUsageStats(
    val promptTokens: Long = 0L,
    val completionTokens: Long = 0L,
    val cachedTokens: Long = 0L,
    val requestCount: Int = 0,
    val lastPromptTokens: Int = 0,
    val lastCachedTokens: Int = 0,
) {
    val totalTokens: Long
        get() = promptTokens + completionTokens

    val cacheHitRatio: Float
        get() = if (promptTokens > 0L) {
            (cachedTokens.toFloat() / promptTokens.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }

    val cacheHitPercent: Int
        get() = (cacheHitRatio * 100f).roundToInt().coerceIn(0, 100)
}

/**
 * Thread-safe per-conversation tracker for cumulative prompt, completion, and cached tokens.
 */
class SessionUsageTracker {
    private val _usageByConversation = MutableStateFlow<Map<Long, SessionUsageStats>>(emptyMap())
    val usageByConversation: StateFlow<Map<Long, SessionUsageStats>> = _usageByConversation.asStateFlow()

    fun record(
        conversationId: Long,
        promptTokens: Int,
        completionTokens: Int,
        cachedTokens: Int = 0,
        updateLastPrompt: Boolean = true,
    ): SessionUsageStats {
        val safePrompt = promptTokens.coerceAtLeast(0)
        val safeCompletion = completionTokens.coerceAtLeast(0)
        val safeCached = cachedTokens.coerceAtLeast(0).coerceAtMost(safePrompt)

        var updatedStats = SessionUsageStats()
        _usageByConversation.update { current ->
            val prev = current[conversationId] ?: SessionUsageStats()
            updatedStats = prev.copy(
                promptTokens = prev.promptTokens + safePrompt.toLong(),
                completionTokens = prev.completionTokens + safeCompletion.toLong(),
                cachedTokens = prev.cachedTokens + safeCached.toLong(),
                requestCount = prev.requestCount + 1,
                lastPromptTokens = if (updateLastPrompt) safePrompt else prev.lastPromptTokens,
                lastCachedTokens = if (updateLastPrompt) safeCached else prev.lastCachedTokens,
            )
            current + (conversationId to updatedStats)
        }
        return updatedStats
    }

    fun get(conversationId: Long): SessionUsageStats =
        _usageByConversation.value[conversationId] ?: SessionUsageStats()

    fun clearConversation(conversationId: Long) {
        _usageByConversation.update { current ->
            if (conversationId in current) current - conversationId else current
        }
    }
}
