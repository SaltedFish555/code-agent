package com.fish.codeagent.mcp

import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

enum class McpTransport(val id: String, val displayName: String) {
    STREAMABLE_HTTP("http", "Streamable HTTP"),
    STDIO("stdio", "本地 stdio（内置 Debian）");

    companion object {
        fun fromId(id: String?): McpTransport = entries.firstOrNull { it.id == id } ?: STREAMABLE_HTTP
    }
}

data class McpServerConfig(
    val id: String = newId(),
    val name: String = "",
    val enabled: Boolean = true,
    val transport: McpTransport = McpTransport.STREAMABLE_HTTP,
    val url: String = "",
    val bearerToken: String = "",
    val customHeaders: String = "",
    val command: String = "",
    val envVars: String = "",
    val readOnlyHint: Boolean = false,
) {
    fun parsedHeaders(): Map<String, String> = parseKeyValueLines(customHeaders, ':')

    fun parsedEnvVars(): Map<String, String> = parseKeyValueLines(envVars, '=')

    fun sanitizedSlug(): String =
        name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
            .ifBlank { id.take(8).lowercase().replace(Regex("[^a-z0-9]"), "") }
            .ifBlank { "srv" }
            .take(20)

    companion object {
        private val ENV_VAR_NAME_REGEX = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        fun newId(): String = "mcp_${UUID.randomUUID().toString().take(8)}"

        fun isValidEnvVarName(name: String): Boolean = ENV_VAR_NAME_REGEX.matches(name)

        fun isValidHeaderName(name: String): Boolean = NetworkSafety.isValidHeaderName(name)

        fun isValidHeaderValue(value: String): Boolean = NetworkSafety.isValidHeaderValue(value)

        private fun parseKeyValueLines(raw: String, separator: Char): Map<String, String> = buildMap {
            raw.lineSequence().forEach { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
                val idx = trimmed.indexOf(separator)
                if (idx <= 0) return@forEach
                val k = trimmed.substring(0, idx).trim()
                if (k.isNotEmpty()) put(k, trimmed.substring(idx + 1).trim())
            }
        }
    }
}

@Serializable
internal data class StoredMcpServer(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val transport: String = McpTransport.STREAMABLE_HTTP.id,
    val url: String = "",
    val bearerTokenEnc: String = "",
    val customHeadersEnc: String = "",
    val command: String = "",
    val envVarsEnc: String = "",
    val readOnlyHint: Boolean = false,
)

object McpConfigCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(servers: List<McpServerConfig>, encrypt: (String) -> String): String =
        json.encodeToString(
            servers.map { s ->
                StoredMcpServer(
                    id = s.id,
                    name = s.name,
                    enabled = s.enabled,
                    transport = s.transport.id,
                    url = s.url,
                    bearerTokenEnc = s.bearerToken.takeIf { it.isNotBlank() }?.let(encrypt).orEmpty(),
                    customHeadersEnc = s.customHeaders.takeIf { it.isNotBlank() }?.let(encrypt).orEmpty(),
                    command = s.command,
                    envVarsEnc = s.envVars.takeIf { it.isNotBlank() }?.let(encrypt).orEmpty(),
                    readOnlyHint = s.readOnlyHint,
                )
            },
        )

    fun decode(rawJson: String?, decrypt: (String) -> String): List<McpServerConfig> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val storedList = SafeFileIo.safeRunCatching { json.decodeFromString<List<StoredMcpServer>>(rawJson) }.getOrDefault(emptyList())
        return storedList.map { s ->
            McpServerConfig(
                id = s.id,
                name = s.name,
                enabled = s.enabled,
                transport = McpTransport.fromId(s.transport),
                url = s.url,
                bearerToken = safeDecrypt(s.bearerTokenEnc, decrypt),
                customHeaders = safeDecrypt(s.customHeadersEnc, decrypt),
                command = s.command,
                envVars = safeDecrypt(s.envVarsEnc, decrypt),
                readOnlyHint = s.readOnlyHint,
            )
        }
    }

    private fun safeDecrypt(ciphertext: String, decrypt: (String) -> String): String =
        if (ciphertext.isBlank()) "" else SafeFileIo.safeRunCatching { decrypt(ciphertext) }.getOrDefault("")
}
