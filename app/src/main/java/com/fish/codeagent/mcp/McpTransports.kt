package com.fish.codeagent.mcp

import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface McpClientSession {
    suspend fun initialize(): Result<Unit>
    suspend fun listTools(): Result<List<McpToolInfo>>
    suspend fun callTool(name: String, arguments: JsonObject): Result<McpCallResult>
    fun close()
}

internal class McpSessionExpiredException(message: String) : IOException(message)

internal class McpTimeoutException(message: String) : IOException(message)

/** MCP Streamable HTTP client (JSON + streaming SSE responses, Mcp-Session-Id persistence). */
class StreamableHttpMcpSession(
    private val config: McpServerConfig,
    private val httpClient: OkHttpClient,
) : McpClientSession {
    private val nextId = AtomicInteger(1)
    private val mutex = Mutex()

    @Volatile
    private var sessionId: String? = null

    override suspend fun initialize(): Result<Unit> = SafeFileIo.safeRunCatching {
        mutex.withLock {
            val id = nextId.getAndIncrement()
            val envelope = postJsonRpc(McpProtocol.buildInitializeRequest(id), expectResponse = true, expectedId = id)
                ?: error("MCP initialize 未返回响应")
            McpProtocol.unwrapResult(envelope)
            SafeFileIo.safeRunCatching {
                postJsonRpc(McpProtocol.buildInitializedNotification(), expectResponse = false, expectedId = null)
            }
        }
    }

    override suspend fun listTools(): Result<List<McpToolInfo>> = SafeFileIo.safeRunCatching {
        mutex.withLock {
            McpProtocol.collectPaginatedTools(config) { cursor ->
                val id = nextId.getAndIncrement()
                val envelope = postJsonRpc(McpProtocol.buildToolsListRequest(id, cursor), expectResponse = true, expectedId = id)
                    ?: error("MCP tools/list 未返回响应")
                McpProtocol.unwrapResult(envelope)
            }
        }
    }

    override suspend fun callTool(name: String, arguments: JsonObject): Result<McpCallResult> =
        SafeFileIo.safeRunCatching {
            val id = nextId.getAndIncrement()
            val envelope = postJsonRpc(McpProtocol.buildToolsCallRequest(id, name, arguments), expectResponse = true, expectedId = id)
                ?: error("MCP tools/call 未返回响应")
            McpProtocol.parseToolCallResult(McpProtocol.unwrapResult(envelope))
        }

    override fun close() {
        val sid = sessionId ?: return
        sessionId = null
        val url = config.url.trim().ifEmpty { return }
        val req = SafeFileIo.safeRunCatching { buildBaseRequest(url, sid).delete().build() }.getOrNull() ?: return
        // Fire-and-forget async DELETE so close() never blocks Main thread.
        SafeFileIo.safeRunCatching { httpClient.newCall(req).enqueue(NO_OP_CALLBACK) }
    }

    private suspend fun postJsonRpc(payload: JsonObject, expectResponse: Boolean, expectedId: Int?): JsonObject? {
        val url = config.url.trim()
        if (url.isEmpty()) error("MCP HTTP URL 不能为空")
        val sentSessionId = sessionId
        val request = buildBaseRequest(url, sentSessionId).post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build()
        val call = httpClient.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val parsed = response.use { resp ->
                                resp.header("Mcp-Session-Id")?.takeIf { it.isNotBlank() }?.let { sessionId = it }
                                val contentType = resp.header("Content-Type")
                                if (!resp.isSuccessful) {
                                    val snippet = readErrorSnippet(resp)
                                    if ((resp.code == 404 || resp.code == 410) && !sentSessionId.isNullOrBlank()) {
                                        throw McpSessionExpiredException("HTTP ${resp.code}: $snippet")
                                    }
                                    throw IOException("HTTP ${resp.code}: $snippet")
                                }
                                if (!expectResponse || resp.code == 202 || resp.code == 204) return@use null
                                if (contentType?.contains("text/event-stream", ignoreCase = true) == true) {
                                    val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), StandardCharsets.UTF_8))
                                    return@use McpProtocol.extractJsonRpcFromSseReader(reader, expectedId, MAX_HTTP_RESPONSE_BYTES)
                                }
                                val bytes = SafeFileIo.readUpToBytes(resp.body.byteStream(), MAX_HTTP_RESPONSE_BYTES + 1)
                                if (bytes.size > MAX_HTTP_RESPONSE_BYTES) {
                                    throw IOException("MCP HTTP 响应超过最大限制（${MAX_HTTP_RESPONSE_BYTES / 1024}KB）")
                                }
                                val rawBody = bytes.toString(StandardCharsets.UTF_8)
                                if (rawBody.isBlank()) null else McpProtocol.extractJsonRpcResponse(rawBody, contentType, expectedId)
                            }
                            if (cont.isActive) cont.resume(parsed)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(e)
                        }
                    }
                },
            )
        }
    }

    private fun readErrorSnippet(response: Response): String =
        SafeFileIo.safeRunCatching {
            SafeFileIo.readUpToBytes(response.body.byteStream(), ERROR_SNIPPET_READ_BYTES)
                .toString(StandardCharsets.UTF_8).trim().take(ERROR_SNIPPET_MAX_CHARS)
        }.getOrDefault("").ifBlank { response.message }

    private fun buildBaseRequest(url: String, sid: String?): Request.Builder {
        val parsedUrl = url.toHttpUrlOrNull() ?: error("无效的 MCP HTTP URL：$url")
        val builder = Request.Builder()
            .url(parsedUrl)
            .header("Accept", "application/json, text/event-stream")
            .header("Content-Type", "application/json")
            .header("MCP-Protocol-Version", McpProtocol.PROTOCOL_VERSION)
        val cleanToken = config.bearerToken.trim()
        if (cleanToken.isNotEmpty() && NetworkSafety.isValidHeaderValue(cleanToken)) {
            builder.header("Authorization", "Bearer $cleanToken")
        }
        if (!sid.isNullOrBlank() && NetworkSafety.isValidHeaderValue(sid)) {
            builder.header("Mcp-Session-Id", sid)
        }
        NetworkSafety.sanitizeHeaders(config.parsedHeaders()).forEach { (k, v) -> builder.header(k, v) }
        return builder
    }

    companion object {
        private const val MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024
        private const val ERROR_SNIPPET_READ_BYTES = 4096
        private const val ERROR_SNIPPET_MAX_CHARS = 240
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val NO_OP_CALLBACK = object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) { response.close() }
        }
    }
}
