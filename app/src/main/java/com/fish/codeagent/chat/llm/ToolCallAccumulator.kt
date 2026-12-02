package com.fish.codeagent.chat.llm

/**
 * Reassembles streamed OpenAI `tool_calls` deltas keyed by chunk index.
 * Tolerates providers that omit ids or split function names/arguments across arbitrary chunks.
 */
class ToolCallAccumulator {
    private class Entry(val slotIndex: Int) {
        var id: String? = null
        val name = StringBuilder()
        val arguments = StringBuilder()
    }

    private val entries = linkedMapOf<Int, Entry>()
    private val activeSlotByRawIndex = hashMapOf<Int, Int>()
    private val slotById = hashMapOf<String, Int>()

    fun append(chunk: ChatDelta.ToolCallChunk) {
        val incomingId = chunk.id?.trim()?.takeIf { it.isNotEmpty() }
        val slot = resolveSlot(chunk.index, incomingId)
        val entry = entries.getOrPut(slot) { Entry(slot) }
        if (incomingId != null) {
            entry.id = incomingId
            slotById[incomingId] = slot
        }
        if (!chunk.name.isNullOrEmpty()) {
            entry.name.append(chunk.name)
        }
        if (!chunk.argumentsDelta.isNullOrEmpty()) {
            entry.arguments.append(chunk.argumentsDelta)
        }
    }

    private fun resolveSlot(rawIndex: Int, incomingId: String?): Int {
        if (incomingId != null) {
            slotById[incomingId]?.let { existingSlot ->
                activeSlotByRawIndex[rawIndex] = existingSlot
                return existingSlot
            }
            val currentSlot = activeSlotByRawIndex[rawIndex] ?: rawIndex
            val existing = entries[currentSlot]
            if (existing != null && existing.id != null && existing.id != incomingId) {
                val nextSlot = ((entries.keys.maxOrNull() ?: -1) + 1).coerceAtLeast(rawIndex + 1)
                activeSlotByRawIndex[rawIndex] = nextSlot
                return nextSlot
            }
            activeSlotByRawIndex[rawIndex] = currentSlot
            return currentSlot
        }
        return activeSlotByRawIndex[rawIndex] ?: rawIndex.also { activeSlotByRawIndex[rawIndex] = it }
    }

    fun isNotEmpty(): Boolean = entries.values.any { it.name.isNotBlank() }

    fun build(): List<ToolCallPayload> = entries.values
        .sortedBy { it.slotIndex }
        .filter { it.name.isNotBlank() }
        .map { entry ->
            val rawArgs = entry.arguments.toString().trim()
            ToolCallPayload(
                id = entry.id ?: "call_${entry.slotIndex}",
                type = "function",
                function = ToolFunctionCall(
                    name = entry.name.toString().trim(),
                    arguments = if (rawArgs.isEmpty()) "{}" else rawArgs,
                ),
            )
        }
}
