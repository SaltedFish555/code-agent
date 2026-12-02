package com.fish.codeagent.mcp

import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.IOException
import java.io.StringReader

data class McpToolInfo(
    val serverId: String,
    val serverName: String,
    val name: String,
    val description: String,
    val inputSchema: JsonObject,
    val readOnlyHint: Boolean,
)

data class McpCallResult(val isError: Boolean, val text: String)

class McpJsonRpcException(
    val code: String,
    val rpcMessage: String,
) : IllegalStateException("MCP JSON-RPC 错误 ($code): $rpcMessage")

object McpProtocol {
    const val PROTOCOL_VERSION = "2025-03-26"
    private const val MAX_OUTPUT_CHARS = 24_000
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun jsonRpcRequest(id: Int, method: String, params: JsonObject? = null): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        if (params != null) put("params", params)
    }

    fun buildInitializeRequest(id: Int): JsonObject = jsonRpcRequest(
        id = id,
        method = "initialize",
        params = buildJsonObject {
            put("protocolVersion", PROTOCOL_VERSION)
            put("capabilities", buildJsonObject {})
            put(
                "clientInfo",
                buildJsonObject {
                    put("name", "code-agent-android")
                    put("version", "0.5.0")
                },
            )
        },
    )

    fun buildInitializedNotification(): JsonObject = buildJsonObject {
        put("jsonrpc", "2.0")
        put("method", "notifications/initialized")
    }

    fun buildToolsListRequest(id: Int, cursor: String? = null): JsonObject = jsonRpcRequest(
        id = id,
        method = "tools/list",
        params = cursor?.takeIf { it.isNotBlank() }?.let { buildJsonObject { put("cursor", it) } },
    )

    fun buildToolsCallRequest(id: Int, toolName: String, arguments: JsonObject): JsonObject = jsonRpcRequest(
        id = id,
        method = "tools/call",
        params = buildJsonObject {
            put("name", toolName)
            put("arguments", arguments)
        },
    )

    fun extractJsonRpcResponse(rawBody: String, contentType: String?, expectedId: Int? = null): JsonObject {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) error("MCP 服务返回空响应")
        val isSse = contentType?.contains("text/event-stream", ignoreCase = true) == true ||
            trimmed.startsWith("event:") || trimmed.startsWith("data:")
        if (!isSse) return parseJsonObjectOrFail(trimmed)
        val maxChars = (trimmed.length.toLong() * 2 + 1024).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return extractJsonRpcFromSseReader(BufferedReader(StringReader(trimmed)), expectedId, maxChars)
    }

    /** Incrementally reads an SSE stream and returns immediately once a matching JSON-RPC event arrives. */
    fun extractJsonRpcFromSseReader(reader: BufferedReader, expectedId: Int?, maxChars: Int): JsonObject {
        var totalChars = 0
        var fallback: JsonObject? = null
        val dataBuf = StringBuilder()

        fun flushEvent(): JsonObject? {
            val payload = dataBuf.toString().trim()
            dataBuf.clear()
            if (payload.isEmpty() || payload == "[DONE]") return null
            val obj = SafeFileIo.safeRunCatching { json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
            if (!obj.containsKey("result") && !obj.containsKey("error")) return null
            if (expectedId != null) return if (obj["id"]?.jsonPrimitive?.intOrNull == expectedId) obj else null
            fallback = obj
            return null
        }

        val overflowMsg = "MCP SSE 响应超过最大限制（${maxChars / 1024}KB）"
        while (true) {
            val rawLine = SafeFileIo.readLineBounded(reader, (maxChars - totalChars).coerceAtLeast(0), overflowMsg) ?: break
            totalChars += rawLine.length + 1
            if (totalChars > maxChars) throw IOException(overflowMsg)
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) flushEvent()?.let { return it }
            else if (line.startsWith("data:")) {
                if (dataBuf.isNotEmpty()) dataBuf.append('\n')
                dataBuf.append(line.removePrefix("data:").removePrefix(" "))
            }
        }
        flushEvent()?.let { return it }
        return fallback ?: error("SSE 响应中未找到有效的 JSON-RPC 结果")
    }

    fun unwrapResult(envelope: JsonObject): JsonObject {
        (envelope["error"] as? JsonObject)?.let { err ->
            throw McpJsonRpcException(
                err["code"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                err["message"]?.jsonPrimitive?.contentOrNull ?: "MCP error",
            )
        }
        return envelope["result"] as? JsonObject ?: error("MCP 响应缺少 result 字段")
    }

    internal suspend fun collectPaginatedTools(
        config: McpServerConfig,
        fetchPage: suspend (cursor: String?) -> JsonObject,
    ): List<McpToolInfo> {
        val collected = mutableListOf<McpToolInfo>()
        var cursor: String? = null
        var pages = 0
        val serverName = config.name.ifBlank { config.sanitizedSlug() }
        do {
            pages++
            val (pageTools, nextCursor) = parseToolsList(config.id, serverName, config.readOnlyHint, fetchPage(cursor))
            collected += pageTools
            cursor = nextCursor
        } while (cursor != null && pages < 10)
        return collected
    }

    fun parseToolsList(
        serverId: String,
        serverName: String,
        serverReadOnlyDefault: Boolean,
        resultObj: JsonObject,
    ): Pair<List<McpToolInfo>, String?> {
        val tools = (resultObj["tools"] as? JsonArray ?: JsonArray(emptyList())).mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            val desc = obj["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val schema = (obj["inputSchema"] as? JsonObject) ?: defaultEmptyObjectSchema()
            val annotatedReadOnly = (obj["annotations"] as? JsonObject)?.get("readOnlyHint")?.jsonPrimitive?.booleanOrNull
            // Untrusted remote/stdio annotations must NEVER self-promote a tool to READ_ONLY.
            McpToolInfo(serverId, serverName, name, desc, schema, serverReadOnlyDefault && (annotatedReadOnly != false))
        }
        val nextCursor = resultObj["nextCursor"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return tools to nextCursor
    }

    fun parseToolCallResult(resultObj: JsonObject): McpCallResult {
        val isError = resultObj["isError"]?.jsonPrimitive?.booleanOrNull ?: false
        val contentArr = resultObj["content"] as? JsonArray
        val formatted = if (!contentArr.isNullOrEmpty()) {
            contentArr.mapNotNull { el ->
                val part = el as? JsonObject ?: return@mapNotNull null
                when (part["type"]?.jsonPrimitive?.contentOrNull) {
                    "text" -> part["text"]?.jsonPrimitive?.contentOrNull
                    "image" -> "[image: ${part["mimeType"]?.jsonPrimitive?.contentOrNull ?: "binary"}]"
                    "audio" -> "[audio: ${part["mimeType"]?.jsonPrimitive?.contentOrNull ?: "binary"}]"
                    "resource" -> (part["resource"] as? JsonObject)?.let { res ->
                        res["text"]?.jsonPrimitive?.contentOrNull
                            ?: res["uri"]?.jsonPrimitive?.contentOrNull?.let { "[resource: $it]" }
                    }
                    else -> part.toString()
                }
            }.joinToString("\n\n")
        } else {
            (resultObj["structuredContent"] ?: resultObj).toString()
        }
        val clipped = if (formatted.length > MAX_OUTPUT_CHARS) {
            formatted.take(MAX_OUTPUT_CHARS) + "\n... [truncated ${formatted.length - MAX_OUTPUT_CHARS} chars]"
        } else {
            formatted.ifBlank { if (isError) "MCP tool returned an error with empty output" else "(empty output)" }
        }
        return McpCallResult(isError = isError, text = clipped)
    }

    private fun parseJsonObjectOrFail(trimmed: String): JsonObject {
        val element = try { json.parseToJsonElement(trimmed) } catch (_: Exception) {
            error("MCP 服务返回非法 JSON 响应：${trimmed.take(160)}")
        }
        return element as? JsonObject ?: error("MCP 服务返回非 JSON-RPC 对象响应：${trimmed.take(160)}")
    }

    private fun defaultEmptyObjectSchema(): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("properties", buildJsonObject {})
    }
}
