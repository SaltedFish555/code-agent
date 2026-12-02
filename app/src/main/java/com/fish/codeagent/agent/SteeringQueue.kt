package com.fish.codeagent.agent

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * A user follow-up / steering instruction queued while an Agent run is in progress.
 */
data class QueuedSteeringMessage(
    val id: String = "steer_${UUID.randomUUID().toString().take(8)}",
    val conversationId: Long,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * Thread-safe per-conversation FIFO queue for mid-run Agent steering messages.
 *
 * Exposes both a map-level [queuesByConversation] flow for multi-conversation ViewModels
 * and per-conversation [observe] flows (`StateFlow<List<QueuedSteeringMessage>>`).
 */
class SteeringQueue(
    private val maxPerConversation: Int = DEFAULT_MAX_PER_CONVERSATION,
) {
    private val lock = Any()
    private val perConversationFlows = mutableMapOf<Long, MutableStateFlow<List<QueuedSteeringMessage>>>()
    private val _queuesByConversation = MutableStateFlow<Map<Long, List<QueuedSteeringMessage>>>(emptyMap())
    val queuesByConversation: StateFlow<Map<Long, List<QueuedSteeringMessage>>> =
        _queuesByConversation.asStateFlow()

    fun observe(conversationId: Long): StateFlow<List<QueuedSteeringMessage>> = synchronized(lock) {
        perConversationFlows.getOrPut(conversationId) {
            MutableStateFlow(_queuesByConversation.value[conversationId].orEmpty())
        }.asStateFlow()
    }

    fun enqueue(conversationId: Long, text: String): QueuedSteeringMessage? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        val item = QueuedSteeringMessage(
            conversationId = conversationId,
            text = cleaned,
        )
        synchronized(lock) {
            val current = _queuesByConversation.value[conversationId].orEmpty()
            val updated = (current + item).takeLast(maxPerConversation.coerceAtLeast(1))
            updateConversationLocked(conversationId, updated)
        }
        return item
    }

    fun remove(conversationId: Long, messageId: String): Boolean = synchronized(lock) {
        val current = _queuesByConversation.value[conversationId].orEmpty()
        if (current.isEmpty()) return false
        val updated = current.filterNot { it.id == messageId }
        if (updated.size == current.size) return false
        updateConversationLocked(conversationId, updated)
        true
    }

    fun drain(conversationId: Long): List<QueuedSteeringMessage> = synchronized(lock) {
        val current = _queuesByConversation.value[conversationId].orEmpty()
        if (current.isEmpty()) return emptyList()
        updateConversationLocked(conversationId, emptyList())
        current
    }

    fun peek(conversationId: Long): List<QueuedSteeringMessage> =
        _queuesByConversation.value[conversationId].orEmpty()

    fun hasPending(conversationId: Long): Boolean =
        !_queuesByConversation.value[conversationId].isNullOrEmpty()

    fun clear(conversationId: Long) {
        synchronized(lock) {
            updateConversationLocked(conversationId, emptyList())
            val flow = perConversationFlows[conversationId]
            if (flow != null && flow.subscriptionCount.value == 0) {
                perConversationFlows.remove(conversationId)
            }
        }
    }

    private fun updateConversationLocked(
        conversationId: Long,
        updated: List<QueuedSteeringMessage>,
    ) {
        val nextMap = if (updated.isEmpty()) {
            _queuesByConversation.value - conversationId
        } else {
            _queuesByConversation.value + (conversationId to updated)
        }
        _queuesByConversation.value = nextMap
        perConversationFlows[conversationId]?.value = updated
    }

    companion object {
        const val DEFAULT_MAX_PER_CONVERSATION = 20
    }
}
