package com.fish.codeagent.chat.llm

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException

@Serializable(with = LlmMessageSerializer::class)
data class LlmMessage(
    val role: String,
    val content: String? = null,
    val toolCalls: List<ToolCallPayload>? = null,
    val toolCallId: String? = null,
    val name: String? = null,
    val imageDataUrls: List<String> = emptyList(),
    val reasoning: String? = null,
)

/**
 * Serializes `content` as a plain JSON string for normal text messages (100% compatible with text-only APIs)
 * and as an OpenAI Vision content-parts array when `imageDataUrls` is non-empty.
 */
object LlmMessageSerializer : KSerializer<LlmMessage> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("LlmMessage")

    override fun serialize(encoder: Encoder, value: LlmMessage) {
        val jsonEncoder = encoder as JsonEncoder
        val obj = buildJsonObject {
            put("role", value.role)
            if (value.imageDataUrls.isNotEmpty()) {
                put(
                    "content",
                    buildJsonArray {
                        if (!value.content.isNullOrBlank()) {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", value.content)
                                },
                            )
                        }
                        value.imageDataUrls.forEach { dataUrl ->
                            add(
                                buildJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject { put("url", dataUrl) })
                                },
                            )
                        }
                    },
                )
            } else if (value.content != null) {
                put("content", value.content)
            }
            if (!value.toolCalls.isNullOrEmpty()) {
                put(
                    "tool_calls",
                    jsonEncoder.json.encodeToJsonElement(
                        ListSerializer(ToolCallPayload.serializer()),
                        value.toolCalls,
                    ),
                )
            }
            if (value.toolCallId != null) {
                put("tool_call_id", value.toolCallId)
            }
            if (value.name != null) {
                put("name", value.name)
            }
        }
        jsonEncoder.encodeJsonElement(obj)
    }

    override fun deserialize(decoder: Decoder): LlmMessage {
        val jsonDecoder = decoder as JsonDecoder
        val obj = jsonDecoder.decodeJsonElement() as JsonObject
        val role = obj["role"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val contentEl = obj["content"]
        val imageDataUrls = mutableListOf<String>()
        val textContent = when (contentEl) {
            is JsonPrimitive -> contentEl.contentOrNull
            is JsonArray -> {
                val textParts = mutableListOf<String>()
                for (part in contentEl) {
                    val partObj = part as? JsonObject ?: continue
                    val type = partObj["type"]?.jsonPrimitive?.contentOrNull
                    if (type == "image_url") {
                        val url = (partObj["image_url"] as? JsonObject)
                            ?.get("url")?.jsonPrimitive?.contentOrNull
                        if (!url.isNullOrBlank()) {
                            imageDataUrls += url
                        }
                    } else {
                        partObj["text"]?.jsonPrimitive?.contentOrNull?.let { textParts += it }
                    }
                }
                textParts.takeIf { it.isNotEmpty() }?.joinToString("\n")
            }
            else -> null
        }
        val toolCalls = obj["tool_calls"]?.let { el ->
            runCatching {
                jsonDecoder.json.decodeFromJsonElement(ListSerializer(ToolCallPayload.serializer()), el)
            }.getOrNull()
        }
        val toolCallId = obj["tool_call_id"]?.jsonPrimitive?.contentOrNull
        val name = obj["name"]?.jsonPrimitive?.contentOrNull
        val reasoning = obj["reasoning_content"]?.jsonPrimitive?.contentOrNull
            ?: obj["reasoning"]?.jsonPrimitive?.contentOrNull
        return LlmMessage(
            role = role,
            content = textContent,
            toolCalls = toolCalls,
            toolCallId = toolCallId,
            name = name,
            imageDataUrls = imageDataUrls,
            reasoning = reasoning,
        )
    }
}

@Serializable
data class ToolCallPayload(
    val id: String,
    val type: String = "function",
    val function: ToolFunctionCall,
)

@Serializable
data class ToolFunctionCall(
    val name: String,
    val arguments: String,
)

@Serializable
data class ToolDefinition(
    val type: String = "function",
    val function: FunctionDefinition,
)

@Serializable
data class FunctionDefinition(
    val name: String,
    val description: String,
    val parameters: JsonObject,
)

@Serializable
data class StreamOptions(
    @SerialName("include_usage") val includeUsage: Boolean = true,
)

@Serializable
data class PromptTokensDetails(
    @SerialName("cached_tokens") val cachedTokens: Int = 0,
)

@Serializable
data class TokenUsage(
    @SerialName("prompt_tokens") val promptTokens: Int = 0,
    @SerialName("completion_tokens") val completionTokens: Int = 0,
    @SerialName("total_tokens") val totalTokens: Int = 0,
    @SerialName("prompt_tokens_details") val promptTokensDetails: PromptTokensDetails? = null,
    @SerialName("prompt_cache_hit_tokens") val promptCacheHitTokens: Int? = null,
) {
    fun resolvedCachedTokens(): Int {
        val fromDetails = promptTokensDetails?.cachedTokens ?: 0
        val fromCacheHit = promptCacheHitTokens ?: 0
        return maxOf(fromDetails, fromCacheHit).coerceAtLeast(0)
    }
}

@Serializable
data class ChatCompletionRequest(
    val model: String,
    val messages: List<LlmMessage>,
    val stream: Boolean = true,
    val temperature: Double? = null,
    val tools: List<ToolDefinition>? = null,
    @SerialName("tool_choice") val toolChoice: String? = null,
    @SerialName("stream_options") val streamOptions: StreamOptions? = null,
    @SerialName("reasoning_effort") val reasoningEffort: String? = null,
    @SerialName("max_tokens") val maxTokens: Int? = null,
)

@Serializable
data class ChatCompletionResponse(
    val choices: List<NonStreamChoice> = emptyList(),
    val usage: TokenUsage? = null,
    val error: ApiErrorBody? = null,
)

@Serializable
data class NonStreamChoice(
    val message: LlmMessage? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class ChatStreamChunk(
    val choices: List<StreamChoice> = emptyList(),
    val usage: TokenUsage? = null,
    val error: ApiErrorBody? = null,
)

@Serializable
data class StreamChoice(
    val delta: StreamDelta = StreamDelta(),
    @SerialName("finish_reason") val finishReason: String? = null,
)

@Serializable
data class StreamDelta(
    val content: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
    val reasoning: String? = null,
    @SerialName("tool_calls") val toolCalls: List<StreamToolCallDelta>? = null,
)

@Serializable
data class StreamToolCallDelta(
    val index: Int = 0,
    val id: String? = null,
    val type: String? = null,
    val function: StreamToolFunctionDelta? = null,
)

@Serializable
data class StreamToolFunctionDelta(
    val name: String? = null,
    val arguments: String? = null,
)

@Serializable
data class ApiErrorEnvelope(
    val error: ApiErrorBody? = null,
    val message: String? = null,
    val detail: String? = null,
)

@Serializable
data class ApiErrorBody(
    val message: String? = null,
    val type: String? = null,
    val code: JsonElement? = null,
)

@Serializable
data class ModelsResponse(
    val data: List<ModelItem> = emptyList(),
)

@Serializable
data class ModelItem(
    val id: String,
)

sealed interface ChatDelta {
    data class Content(val text: String) : ChatDelta
    data class Reasoning(val text: String) : ChatDelta
    data class ToolCallChunk(
        val index: Int,
        val id: String?,
        val name: String?,
        val argumentsDelta: String?,
    ) : ChatDelta
    data class Usage(
        val promptTokens: Int,
        val completionTokens: Int,
        val totalTokens: Int,
        val cachedTokens: Int = 0,
    ) : ChatDelta
    data class RetryNotice(
        val attempt: Int,
        val maxAttempts: Int,
        val delayMs: Long,
        val reason: String,
    ) : ChatDelta
    data class Finish(val reason: String) : ChatDelta
    data object Done : ChatDelta
}

data class LlmConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val systemPrompt: String = "",
    val temperature: Double = 0.7,
    val reasoningEffort: String = "",
    val maxOutputTokens: Int? = null,
    val customHeaders: Map<String, String> = emptyMap(),
) {
    fun normalizedBaseUrl(): String = baseUrl.trim().trimEnd('/')

    fun normalizedReasoningEffort(): String? =
        reasoningEffort.trim().lowercase().takeIf { it in VALID_REASONING_EFFORTS }

    fun normalizedMaxOutputTokens(): Int? =
        maxOutputTokens?.takeIf { it > 0 }

    companion object {
        val VALID_REASONING_EFFORTS: Set<String> = setOf("low", "medium", "high")
    }
}

class LlmException(
    val statusCode: Int?,
    override val message: String,
    cause: Throwable? = null,
) : IOException(message, cause) {
    fun isContextWindowExceeded(): Boolean {
        if (statusCode != 400 && statusCode != 413 && statusCode != 422) return false
        val lower = message.lowercase()
        return lower.contains("context_length_exceeded") ||
            lower.contains("context length") ||
            lower.contains("maximum context") ||
            lower.contains("too many tokens") ||
            lower.contains("prompt is too long") ||
            lower.contains("input is too long") ||
            lower.contains("exceeds the context") ||
            lower.contains("token limit")
    }
}
