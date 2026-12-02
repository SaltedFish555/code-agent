package com.fish.codeagent.chat.llm

import kotlinx.serialization.json.Json

/**
 * Incremental SSE parser for OpenAI-compatible chat completion streams,
 * supporting text content, reasoning tokens, streamed tool_calls, and finish reasons.
 */
class SseParser(
    private val json: Json = Json { ignoreUnknownKeys = true },
) {
    private val lineBuffer = StringBuilder()

    fun feedChunk(chunk: String): List<ChatDelta> {
        lineBuffer.append(chunk)
        val events = mutableListOf<ChatDelta>()
        while (true) {
            val nlIndex = lineBuffer.indexOf("\n")
            if (nlIndex < 0) break
            val line = lineBuffer.substring(0, nlIndex).trimEnd('\r')
            lineBuffer.delete(0, nlIndex + 1)
            events += parseLine(line)
        }
        return events
    }

    fun flush(): List<ChatDelta> {
        if (lineBuffer.isEmpty()) return emptyList()
        val remaining = lineBuffer.toString().trimEnd('\r')
        lineBuffer.clear()
        return parseLine(remaining)
    }

    fun parseLine(rawLine: String): List<ChatDelta> {
        val line = rawLine.trim()
        if (line.isEmpty() || line.startsWith(":")) return emptyList()
        if (!line.startsWith("data:")) return emptyList()

        val payload = line.removePrefix("data:").trim()
        if (payload.isEmpty()) return emptyList()
        if (payload == "[DONE]") return listOf(ChatDelta.Done)

        val chunk = try {
            json.decodeFromString<ChatStreamChunk>(payload)
        } catch (e: Exception) {
            throw LlmException(null, "解析流式响应失败：${e.message}", e)
        }

        if (chunk.error != null) {
            throw LlmException(null, chunk.error.message ?: "服务端返回错误")
        }

        val out = mutableListOf<ChatDelta>()
        chunk.usage?.let { u ->
            val cached = u.resolvedCachedTokens()
            if (u.promptTokens > 0 || u.completionTokens > 0 || u.totalTokens > 0 || cached > 0) {
                out += ChatDelta.Usage(
                    promptTokens = u.promptTokens,
                    completionTokens = u.completionTokens,
                    totalTokens = if (u.totalTokens > 0) u.totalTokens else u.promptTokens + u.completionTokens,
                    cachedTokens = cached,
                )
            }
        }

        val choice = chunk.choices.firstOrNull() ?: return out

        val reasoning = choice.delta.reasoningContent ?: choice.delta.reasoning
        if (!reasoning.isNullOrEmpty()) {
            out += ChatDelta.Reasoning(reasoning)
        }

        val content = choice.delta.content
        if (!content.isNullOrEmpty()) {
            out += ChatDelta.Content(content)
        }

        choice.delta.toolCalls?.forEach { tc ->
            out += ChatDelta.ToolCallChunk(
                index = tc.index,
                id = tc.id,
                name = tc.function?.name,
                argumentsDelta = tc.function?.arguments,
            )
        }

        val finish = choice.finishReason
        if (!finish.isNullOrBlank()) {
            out += ChatDelta.Finish(finish)
        }
        return out
    }

    /**
     * Parses a non-streaming JSON body returned on an HTTP 200 response (e.g. proxies that ignore
     * `stream: true` or return a JSON error envelope with HTTP 200).
     */
    fun parseNonStreamJson(rawBody: String): List<ChatDelta> {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return emptyList()
        val parsed = try {
            json.decodeFromString<ChatCompletionResponse>(trimmed)
        } catch (e: Exception) {
            val errMsg = runCatching {
                val env = json.decodeFromString<ApiErrorEnvelope>(trimmed)
                env.error?.message ?: env.message ?: env.detail
            }.getOrNull()?.takeIf { it.isNotBlank() }
            if (errMsg != null) {
                throw LlmException(null, errMsg)
            }
            throw LlmException(null, "解析响应失败：${e.message}", e)
        }
        if (parsed.error != null) {
            throw LlmException(null, parsed.error.message ?: "服务端返回错误")
        }
        val out = mutableListOf<ChatDelta>()
        parsed.usage?.let { u ->
            val cached = u.resolvedCachedTokens()
            if (u.promptTokens > 0 || u.completionTokens > 0 || u.totalTokens > 0 || cached > 0) {
                out += ChatDelta.Usage(
                    promptTokens = u.promptTokens,
                    completionTokens = u.completionTokens,
                    totalTokens = if (u.totalTokens > 0) u.totalTokens else u.promptTokens + u.completionTokens,
                    cachedTokens = cached,
                )
            }
        }
        val choice = parsed.choices.firstOrNull()
        val msg = choice?.message
        val reasoning = msg?.reasoning
        if (!reasoning.isNullOrEmpty()) {
            out += ChatDelta.Reasoning(reasoning)
        }
        val content = msg?.content
        if (!content.isNullOrEmpty()) {
            out += ChatDelta.Content(content)
        }
        msg?.toolCalls?.forEachIndexed { idx, tc ->
            out += ChatDelta.ToolCallChunk(
                index = idx,
                id = tc.id,
                name = tc.function.name,
                argumentsDelta = tc.function.arguments,
            )
        }
        val finish = choice?.finishReason
        if (!finish.isNullOrBlank()) {
            out += ChatDelta.Finish(finish)
        }
        return out
    }
}
