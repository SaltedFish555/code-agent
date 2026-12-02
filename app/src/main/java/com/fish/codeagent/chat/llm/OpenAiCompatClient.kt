package com.fish.codeagent.chat.llm

import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.MAX_ERROR_BODY_BYTES
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.MAX_NON_SSE_SNIPPET_CHARS
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.MAX_NON_STREAM_BODY_BYTES
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.MAX_SSE_LINE_BYTES
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.applyAuthAndCustomHeaders
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.mapHttpError
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.mapNetworkError
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.mentionsReasoningEffort
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.mentionsStreamOptions
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.prependSystemPrompt
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.readBoundedText
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.readBoundedUtf8Line
import com.fish.codeagent.chat.llm.OpenAiHttpHelpers.validateConfig
import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okio.BufferedSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference

class OpenAiCompatClient(
    private val httpClient: OkHttpClient,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
    },
    private val retryPolicy: LlmRetryPolicy = LlmRetryPolicy.DEFAULT,
) {
    fun streamChat(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<ToolDefinition> = emptyList(),
        includeUsage: Boolean = true,
    ): Flow<ChatDelta> = flow {
        val baseUrl = validateConfig(config, requireModel = true)
        val allMessages = prependSystemPrompt(config.systemPrompt, messages)
        var sendUsageOption = includeUsage
        var sendReasoningEffort = config.normalizedReasoningEffort() != null
        val maxOutputTokens = config.normalizedMaxOutputTokens()

        withCallCancellation { activeCallRef ->
            var retryAttempt = 0
            while (true) {
                val request = buildCompletionRequest(
                    baseUrl = baseUrl,
                    config = config,
                    messages = allMessages,
                    stream = true,
                    tools = tools,
                    toolChoice = if (tools.isNotEmpty()) "auto" else null,
                    sendUsageOption = sendUsageOption,
                    sendReasoningEffort = sendReasoningEffort,
                    maxOutputTokens = maxOutputTokens,
                )
                val response = try {
                    executeCall(activeCallRef, request)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (retryAttempt < retryPolicy.maxRetries && retryPolicy.isRetryableIoException(e)) {
                        retryAttempt = awaitIoRetry(retryAttempt, e, emitNotice = true)
                        continue
                    }
                    throw mapNetworkError(e)
                }

                if (!response.isSuccessful) {
                    val statusCode = response.code
                    val retryAfter = response.header("Retry-After")
                    val errBody = try {
                        readBoundedText(response.body, MAX_ERROR_BODY_BYTES)
                    } catch (_: IOException) {
                        currentCoroutineContext().ensureActive()
                        ""
                    } finally {
                        response.close()
                    }
                    // Resilient HTTP 400 fallbacks (never consume transient retry attempts).
                    if (statusCode == 400) {
                        if (sendReasoningEffort && mentionsReasoningEffort(errBody)) {
                            sendReasoningEffort = false
                            continue
                        }
                        if (sendUsageOption && mentionsStreamOptions(errBody)) {
                            sendUsageOption = false
                            continue
                        }
                    }
                    if (retryAttempt < retryPolicy.maxRetries && retryPolicy.isRetryableStatusCode(statusCode)) {
                        retryAttempt = awaitStatusRetry(retryAttempt, statusCode, retryAfter, emitNotice = true)
                        continue
                    }
                    throw mapHttpError(json, statusCode, errBody)
                }

                var emittedAnyToken = false
                try {
                    response.use { res ->
                        emittedAnyToken = collectStreamResponse(res)
                    }
                    return@withCallCancellation
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (!emittedAnyToken && retryAttempt < retryPolicy.maxRetries && retryPolicy.isRetryableIoException(e)) {
                        retryAttempt = awaitIoRetry(retryAttempt, e, emitNotice = true)
                        continue
                    }
                    if (e is LlmException) throw e
                    throw mapNetworkError(e)
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun completeOnce(
        config: LlmConfig,
        messages: List<LlmMessage>,
        tools: List<ToolDefinition> = emptyList(),
        toolChoice: String? = if (tools.isNotEmpty()) "none" else null,
    ): String = withContext(Dispatchers.IO) {
        val baseUrl = validateConfig(config, requireModel = true)
        val allMessages = prependSystemPrompt(config.systemPrompt, messages)
        var sendReasoningEffort = config.normalizedReasoningEffort() != null
        val maxOutputTokens = config.normalizedMaxOutputTokens()

        withCallCancellation { activeCallRef ->
            var retryAttempt = 0
            while (true) {
                val request = buildCompletionRequest(
                    baseUrl = baseUrl,
                    config = config,
                    messages = allMessages,
                    stream = false,
                    tools = tools,
                    toolChoice = if (tools.isNotEmpty()) toolChoice else null,
                    sendUsageOption = false,
                    sendReasoningEffort = sendReasoningEffort,
                    maxOutputTokens = maxOutputTokens,
                )
                val (statusCode, retryAfter, raw) = try {
                    executeCall(activeCallRef, request).use { res ->
                        Triple(res.code, res.header("Retry-After"), readBoundedText(res.body, MAX_NON_STREAM_BODY_BYTES))
                    }
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (retryAttempt < retryPolicy.maxRetries && retryPolicy.isRetryableIoException(e)) {
                        retryAttempt++
                        retryPolicy.delayFn(retryPolicy.computeDelayMs(retryAttempt))
                        currentCoroutineContext().ensureActive()
                        continue
                    }
                    throw mapNetworkError(e)
                }

                if (statusCode !in 200..299) {
                    if (statusCode == 400 && sendReasoningEffort && mentionsReasoningEffort(raw)) {
                        sendReasoningEffort = false
                        continue
                    }
                    if (retryAttempt < retryPolicy.maxRetries && retryPolicy.isRetryableStatusCode(statusCode)) {
                        retryAttempt++
                        retryPolicy.delayFn(retryPolicy.computeDelayMs(retryAttempt, retryAfter))
                        currentCoroutineContext().ensureActive()
                        continue
                    }
                    throw mapHttpError(json, statusCode, raw)
                }

                val parsed = try {
                    json.decodeFromString<ChatCompletionResponse>(raw)
                } catch (e: Exception) {
                    throw LlmException(statusCode, "解析响应失败：${e.message}", e)
                }
                if (parsed.error != null) throw LlmException(statusCode, parsed.error.message ?: "模型返回错误")
                return@withCallCancellation parsed.choices.firstOrNull()?.message?.content?.trim()
                    ?: throw LlmException(statusCode, "模型返回内容为空")
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    suspend fun testConnection(config: LlmConfig): Result<List<String>> = withContext(Dispatchers.IO) {
        withCallCancellation { activeCallRef ->
            SafeFileIo.safeRunCatching {
                val baseUrl = validateConfig(config, requireModel = false)
                val request = buildRequestSafely {
                    Request.Builder().url("$baseUrl/models").applyAuthAndCustomHeaders(config).get().build()
                }
                val response = try {
                    executeCall(activeCallRef, request)
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    throw mapNetworkError(e)
                }
                response.use { res ->
                    val body = try {
                        readBoundedText(res.body, MAX_NON_STREAM_BODY_BYTES)
                    } catch (_: IOException) {
                        currentCoroutineContext().ensureActive()
                        ""
                    }
                    if (!res.isSuccessful) throw mapHttpError(json, res.code, body)
                    val parsed = SafeFileIo.safeRunCatching { json.decodeFromString<ModelsResponse>(body) }.getOrNull()
                    parsed?.data?.map { it.id }?.sorted() ?: emptyList()
                }
            }
        }
    }

    private suspend fun FlowCollector<ChatDelta>.collectStreamResponse(res: Response): Boolean {
        val parser = SseParser(json)
        var emittedAnyToken = false
        suspend fun emitTracked(deltas: List<ChatDelta>): Boolean {
            for (delta in deltas) {
                if (delta is ChatDelta.Content || delta is ChatDelta.Reasoning || delta is ChatDelta.ToolCallChunk) {
                    emittedAnyToken = true
                }
                emit(delta)
                if (delta is ChatDelta.Done) return true
            }
            return false
        }

        val contentType = res.header("Content-Type").orEmpty().lowercase()
        if (contentType.contains("application/json")) {
            emitTracked(parser.parseNonStreamJson(readBoundedText(res.body, MAX_NON_STREAM_BODY_BYTES)))
            emit(ChatDelta.Done)
            return emittedAnyToken
        }

        val source = res.body.source()
        var done = false
        var sawDataLine = false
        val nonSseSnippet = StringBuilder()
        while (!done) {
            currentCoroutineContext().ensureActive()
            val line = readBoundedUtf8Line(source, MAX_SSE_LINE_BYTES) ?: break
            val trimmed = line.trim()
            if (trimmed.startsWith("data:")) {
                sawDataLine = true
            } else if (!sawDataLine && trimmed.isNotEmpty() && !trimmed.startsWith(":") &&
                nonSseSnippet.length < MAX_NON_SSE_SNIPPET_CHARS
            ) {
                val remaining = MAX_NON_SSE_SNIPPET_CHARS - nonSseSnippet.length
                if (line.length + 1 <= remaining) nonSseSnippet.append(line).append('\n')
                else nonSseSnippet.append(line, 0, remaining)
            }
            done = emitTracked(parser.parseLine(line))
        }
        if (!sawDataLine && nonSseSnippet.isNotBlank() && nonSseSnippet.trimStart().startsWith("{")) {
            emitTracked(parser.parseNonStreamJson(nonSseSnippet.toString()))
        }
        if (!done) emit(ChatDelta.Done)
        return emittedAnyToken
    }

    private suspend fun FlowCollector<ChatDelta>.awaitIoRetry(
        currentAttempt: Int,
        e: IOException,
        emitNotice: Boolean,
    ): Int {
        val next = currentAttempt + 1
        val delayMs = retryPolicy.computeDelayMs(next)
        if (emitNotice) emit(ChatDelta.RetryNotice(next, retryPolicy.maxRetries, delayMs, retryPolicy.reasonForIoException(e)))
        retryPolicy.delayFn(delayMs)
        currentCoroutineContext().ensureActive()
        return next
    }

    private suspend fun FlowCollector<ChatDelta>.awaitStatusRetry(
        currentAttempt: Int,
        statusCode: Int,
        retryAfter: String?,
        emitNotice: Boolean,
    ): Int {
        val next = currentAttempt + 1
        val delayMs = retryPolicy.computeDelayMs(next, retryAfter)
        if (emitNotice) emit(ChatDelta.RetryNotice(next, retryPolicy.maxRetries, delayMs, retryPolicy.reasonForStatus(statusCode)))
        retryPolicy.delayFn(delayMs)
        currentCoroutineContext().ensureActive()
        return next
    }

    private fun buildCompletionRequest(
        baseUrl: String,
        config: LlmConfig,
        messages: List<LlmMessage>,
        stream: Boolean,
        tools: List<ToolDefinition>,
        toolChoice: String?,
        sendUsageOption: Boolean,
        sendReasoningEffort: Boolean,
        maxOutputTokens: Int?,
    ): Request {
        val payload = json.encodeToString(
            ChatCompletionRequest(
                model = config.model.trim(),
                messages = messages,
                stream = stream,
                temperature = config.temperature,
                tools = tools.takeIf { it.isNotEmpty() },
                toolChoice = toolChoice,
                streamOptions = if (stream && sendUsageOption) StreamOptions(includeUsage = true) else null,
                reasoningEffort = if (sendReasoningEffort) config.normalizedReasoningEffort() else null,
                maxTokens = maxOutputTokens,
            ),
        )
        return buildRequestSafely {
            Request.Builder()
                .url("$baseUrl/chat/completions")
                .applyAuthAndCustomHeaders(config)
                .apply { if (stream) header("Accept", "text/event-stream") }
                .post(payload.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        }
    }

    private inline fun buildRequestSafely(block: () -> Request): Request = try {
        block()
    } catch (e: IllegalArgumentException) {
        throw LlmException(null, "请求配置无效（URL 或请求头含非法字符）：${e.message}", e)
    }

    private suspend fun executeCall(activeCallRef: AtomicReference<Call?>, request: Request): Response {
        currentCoroutineContext().ensureActive()
        val call = httpClient.newCall(request)
        activeCallRef.set(call)
        if (!currentCoroutineContext().isActive) {
            call.cancel()
            currentCoroutineContext().ensureActive()
        }
        return call.execute()
    }

    private suspend fun <T> withCallCancellation(
        block: suspend (activeCallRef: AtomicReference<Call?>) -> T,
    ): T {
        val activeCallRef = AtomicReference<Call?>(null)
        return try {
            NetworkSafety.withImmediateCancellation(onCancel = { activeCallRef.get()?.cancel() }) {
                block(activeCallRef)
            }
        } finally {
            activeCallRef.getAndSet(null)?.cancel()
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}

internal object OpenAiHttpHelpers {
    const val MAX_ERROR_BODY_BYTES = 256L * 1024L
    const val MAX_NON_STREAM_BODY_BYTES = 2L * 1024L * 1024L
    const val MAX_SSE_LINE_BYTES = 2L * 1024L * 1024L
    const val MAX_NON_SSE_SNIPPET_CHARS = 1024 * 1024

    fun validateConfig(config: LlmConfig, requireModel: Boolean): String {
        val baseUrl = config.normalizedBaseUrl()
        if (baseUrl.isBlank()) throw LlmException(null, "请先配置 Base URL")
        if (baseUrl.toHttpUrlOrNull() == null) {
            throw LlmException(null, "Base URL 格式无效，请使用 http:// 或 https:// 开头")
        }
        val apiKey = config.apiKey.trim()
        if (apiKey.isNotEmpty() && !NetworkSafety.isValidHeaderValue("Bearer $apiKey")) {
            throw LlmException(null, "API Key 包含非法控制字符或非 ASCII 字符，请重新粘贴")
        }
        val hasCustomAuth = NetworkSafety.sanitizeHeaders(config.customHeaders).entries.any { (k, v) ->
            k.equals("Authorization", ignoreCase = true) && v.isNotEmpty()
        }
        if (apiKey.isBlank() && !hasCustomAuth) throw LlmException(null, "请先配置 API Key")
        if (requireModel && config.model.isBlank()) throw LlmException(null, "请先配置模型名称")
        return baseUrl
    }

    fun prependSystemPrompt(systemPrompt: String, messages: List<LlmMessage>): List<LlmMessage> = buildList {
        if (systemPrompt.isNotBlank()) add(LlmMessage("system", systemPrompt.trim()))
        addAll(messages)
    }

    fun Request.Builder.applyAuthAndCustomHeaders(config: LlmConfig): Request.Builder {
        val apiKey = config.apiKey.trim()
        val hasApiKey = apiKey.isNotBlank()
        NetworkSafety.sanitizeHeaders(config.customHeaders).forEach { (key, value) ->
            if (!(key.equals("Authorization", ignoreCase = true) && hasApiKey)) header(key, value)
        }
        if (hasApiKey) header("Authorization", "Bearer $apiKey")
        return this
    }

    fun readBoundedText(body: ResponseBody, maxBytes: Long): String =
        SafeFileIo.readUpToBytes(body.byteStream(), maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .toString(Charsets.UTF_8)

    fun readBoundedUtf8Line(source: BufferedSource, maxBytes: Long = MAX_SSE_LINE_BYTES): String? {
        if (source.exhausted()) return null
        val newlineIdx = source.indexOf('\n'.code.toByte(), 0L, maxBytes + 1L)
        if (newlineIdx >= 0L) {
            if (newlineIdx > maxBytes) throw LlmException(null, "流式响应单行超过上限 (${maxBytes / (1024 * 1024)}MB)")
            val line = source.readUtf8(newlineIdx)
            source.skip(1L)
            return line.trimEnd('\r')
        }
        if (source.request(maxBytes + 1L)) {
            throw LlmException(null, "流式响应单行超过上限 (${maxBytes / (1024 * 1024)}MB)")
        }
        val remaining = source.buffer.size
        return if (remaining == 0L) null else source.readUtf8(remaining).trimEnd('\r')
    }

    fun mentionsStreamOptions(errBody: String): Boolean =
        errBody.contains("stream_options", ignoreCase = true) || errBody.contains("include_usage", ignoreCase = true)

    fun mentionsReasoningEffort(errBody: String): Boolean =
        errBody.contains("reasoning_effort", ignoreCase = true) || errBody.contains("reasoning effort", ignoreCase = true)

    fun mapHttpError(json: Json, code: Int, rawBody: String): LlmException {
        val serverMsg = SafeFileIo.safeRunCatching {
            val env = json.decodeFromString<ApiErrorEnvelope>(rawBody)
            env.error?.message ?: env.message ?: env.detail
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }?.take(300)
        val friendly = when (code) {
            401 -> "API Key 无效或未授权 (401)"
            403 -> "没有访问权限或余额不足 (403)"
            404 -> "接口地址或模型不存在 (404)"
            429 -> "请求频率超限或额度已用完 (429)"
            in 500..599 -> "模型服务端错误 ($code)"
            else -> "请求失败 (HTTP $code)"
        }
        return LlmException(code, if (serverMsg != null) "$friendly：$serverMsg" else friendly)
    }

    fun mapNetworkError(e: IOException): LlmException = LlmException(
        statusCode = null,
        message = when (e) {
            is SocketTimeoutException -> "网络请求超时，请检查网络或代理设置"
            is UnknownHostException -> "无法解析域名，请检查 Base URL 和网络连接"
            else -> "网络错误：${e.message ?: e.javaClass.simpleName}"
        },
        cause = e,
    )
}
