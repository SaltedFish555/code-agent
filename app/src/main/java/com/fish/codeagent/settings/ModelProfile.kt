package com.fish.codeagent.settings

import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

data class ModelProfile(
    val id: String = DEFAULT_PROFILE_ID,
    val name: String = "默认配置",
    val baseUrl: String = AppSettings.DEFAULT_BASE_URL,
    val apiKey: String = "",
    val model: String = AppSettings.DEFAULT_MODEL,
    val temperature: Double = 0.7,
    val contextWindowTokens: Int = AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS,
    val reasoningEffort: String = "",
    val maxOutputTokens: Int? = null,
    val customHeaders: Map<String, String> = emptyMap(),
) {
    fun displayLabel(): String {
        val cleanName = name.trim()
        val cleanModel = model.trim()
        return when {
            cleanName.isBlank() -> cleanModel.ifBlank { "未命名模型" }
            cleanName.equals(cleanModel, ignoreCase = true) -> cleanModel
            cleanModel.isBlank() -> cleanName
            else -> "$cleanName · $cleanModel"
        }
    }

    fun toLlmConfig(systemPrompt: String): LlmConfig = LlmConfig(
        baseUrl = baseUrl,
        apiKey = apiKey,
        model = model,
        systemPrompt = systemPrompt,
        temperature = temperature,
        reasoningEffort = normalizeReasoningEffort(reasoningEffort),
        maxOutputTokens = normalizeMaxOutputTokens(maxOutputTokens),
        customHeaders = sanitizeHeaders(customHeaders),
    )

    fun normalized(): ModelProfile = copy(
        name = name.trim().ifBlank { model.trim().ifBlank { "未命名配置" } },
        baseUrl = baseUrl.trim(),
        apiKey = apiKey.trim(),
        model = model.trim(),
        temperature = temperature.coerceIn(0.0, 2.0),
        contextWindowTokens = contextWindowTokens.coerceIn(8_000, 2_000_000),
        reasoningEffort = normalizeReasoningEffort(reasoningEffort),
        maxOutputTokens = normalizeMaxOutputTokens(maxOutputTokens),
        customHeaders = sanitizeHeaders(customHeaders),
    )

    companion object {
        const val DEFAULT_PROFILE_ID = "default"
        const val MIN_MAX_OUTPUT_TOKENS = 1
        const val MAX_MAX_OUTPUT_TOKENS = 1_000_000

        val REASONING_EFFORT_OPTIONS: List<Pair<String, String>> = listOf(
            "" to "默认",
            "low" to "Low",
            "medium" to "Medium",
            "high" to "High",
        )

        fun normalizeReasoningEffort(raw: String?): String =
            raw?.trim()?.lowercase()?.takeIf { it in LlmConfig.VALID_REASONING_EFFORTS } ?: ""

        fun normalizeMaxOutputTokens(raw: Int?): Int? =
            raw?.takeIf { it > 0 }?.coerceIn(MIN_MAX_OUTPUT_TOKENS, MAX_MAX_OUTPUT_TOKENS)

        fun isValidHeaderName(name: String): Boolean = NetworkSafety.isValidHeaderName(name)
        fun isValidHeaderValue(value: String): Boolean = NetworkSafety.isValidHeaderValue(value)
        fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> = NetworkSafety.sanitizeHeaders(headers)

        fun parseHeadersText(raw: String): Map<String, String> {
            if (raw.isBlank()) return emptyMap()
            val out = linkedMapOf<String, String>()
            raw.lineSequence().forEach { line ->
                val trimmed = line.trim()
                val idx = if (trimmed.isEmpty() || trimmed.startsWith("#")) -1 else trimmed.indexOf(':')
                if (idx > 0) {
                    val key = trimmed.substring(0, idx).trim()
                    if (key.isNotEmpty()) out[key] = trimmed.substring(idx + 1).trim()
                }
            }
            return sanitizeHeaders(out)
        }

        fun formatHeadersText(headers: Map<String, String>): String =
            sanitizeHeaders(headers).entries.joinToString("\n") { (k, v) -> "$k: $v" }

        fun newEmpty(): ModelProfile = ModelProfile(
            id = "prof_${UUID.randomUUID().toString().take(8)}",
            name = "",
            model = "",
        )
    }
}

@Serializable
data class StoredModelProfile(
    val id: String,
    val name: String,
    val baseUrl: String,
    val encryptedApiKey: String = "",
    val model: String,
    val temperature: Double = 0.7,
    val contextWindowTokens: Int = AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS,
    val reasoningEffort: String = "",
    val maxOutputTokens: Int? = null,
    val encryptedCustomHeaders: String = "",
    val customHeaders: Map<String, String> = emptyMap(),
)

object ModelProfileCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(profiles: List<ModelProfile>, encrypt: (String) -> String): String =
        encodeStored(profiles.map { encodeSingleStored(it, encrypt) })

    fun encodeSingleStored(profile: ModelProfile, encrypt: (String) -> String): StoredModelProfile {
        val p = profile.normalized()
        return StoredModelProfile(
            id = p.id,
            name = p.name,
            baseUrl = p.baseUrl,
            encryptedApiKey = encrypt(p.apiKey),
            model = p.model,
            temperature = p.temperature,
            contextWindowTokens = p.contextWindowTokens,
            reasoningEffort = p.reasoningEffort,
            maxOutputTokens = p.maxOutputTokens,
            encryptedCustomHeaders = if (p.customHeaders.isNotEmpty()) encrypt(json.encodeToString(p.customHeaders)) else "",
            customHeaders = emptyMap(),
        )
    }

    fun encodeStored(profiles: List<StoredModelProfile>): String = json.encodeToString(profiles)

    fun decodeStoredOrMigrate(
        rawJson: String?,
        legacyBaseUrl: String,
        legacyEncryptedApiKey: String,
        legacyModel: String,
        legacyTemperature: Double,
        legacyContextWindow: Int,
    ): List<StoredModelProfile> = parseStoredList(rawJson) ?: listOf(
        StoredModelProfile(
            id = ModelProfile.DEFAULT_PROFILE_ID,
            name = legacyModel.ifBlank { "默认配置" },
            baseUrl = legacyBaseUrl,
            encryptedApiKey = legacyEncryptedApiKey,
            model = legacyModel,
            temperature = legacyTemperature.coerceIn(0.0, 2.0),
            contextWindowTokens = legacyContextWindow.coerceIn(8_000, 2_000_000),
        ),
    )

    fun upsertStoredProfile(
        current: List<StoredModelProfile>,
        profile: ModelProfile,
        encrypt: (String) -> String,
    ): Pair<List<StoredModelProfile>, StoredModelProfile> {
        val encoded = encodeSingleStored(profile, encrypt)
        val updated = if (current.any { it.id == encoded.id }) {
            current.map { if (it.id == encoded.id) encoded else it }
        } else {
            current + encoded
        }
        return updated to encoded
    }

    fun updateStoredReasoningEffort(
        current: List<StoredModelProfile>,
        activeId: String?,
        effort: String,
    ): Pair<List<StoredModelProfile>, StoredModelProfile>? {
        val normalized = ModelProfile.normalizeReasoningEffort(effort)
        val targetId = activeId ?: current.firstOrNull()?.id ?: return null
        val active = current.firstOrNull { it.id == targetId } ?: current.firstOrNull() ?: return null
        if (active.reasoningEffort == normalized) return null
        val updatedActive = active.copy(reasoningEffort = normalized)
        return current.map { if (it.id == active.id) updatedActive else it } to updatedActive
    }

    fun deleteStoredProfile(
        current: List<StoredModelProfile>,
        profileId: String,
        currentActiveId: String?,
    ): Pair<List<StoredModelProfile>, StoredModelProfile>? {
        if (current.size <= 1) return null
        val remaining = current.filterNot { it.id == profileId }
        if (remaining.size == current.size) return null
        val resolvedActiveId = currentActiveId ?: current.first().id
        val nextActive = remaining.firstOrNull { it.id == resolvedActiveId } ?: remaining.first()
        return remaining to nextActive
    }

    fun decodeOrMigrate(
        rawJson: String?,
        legacyBaseUrl: String,
        legacyApiKey: String,
        legacyModel: String,
        legacyTemperature: Double,
        legacyContextWindow: Int,
        decrypt: (String) -> String,
    ): List<ModelProfile> {
        parseStoredList(rawJson)?.let { parsed ->
            return parsed.map { s ->
                ModelProfile(
                    id = s.id,
                    name = s.name,
                    baseUrl = s.baseUrl,
                    apiKey = decrypt(s.encryptedApiKey),
                    model = s.model,
                    temperature = s.temperature.coerceIn(0.0, 2.0),
                    contextWindowTokens = s.contextWindowTokens.coerceIn(8_000, 2_000_000),
                    reasoningEffort = ModelProfile.normalizeReasoningEffort(s.reasoningEffort),
                    maxOutputTokens = ModelProfile.normalizeMaxOutputTokens(s.maxOutputTokens),
                    customHeaders = decodeHeaders(s, decrypt),
                )
            }
        }
        return listOf(
            ModelProfile(
                id = ModelProfile.DEFAULT_PROFILE_ID,
                name = legacyModel.ifBlank { "默认配置" },
                baseUrl = legacyBaseUrl,
                apiKey = legacyApiKey,
                model = legacyModel,
                temperature = legacyTemperature.coerceIn(0.0, 2.0),
                contextWindowTokens = legacyContextWindow.coerceIn(8_000, 2_000_000),
            ),
        )
    }

    private fun parseStoredList(rawJson: String?): List<StoredModelProfile>? =
        rawJson?.takeIf { it.isNotBlank() }?.let { raw ->
            SafeFileIo.safeRunCatching { json.decodeFromString<List<StoredModelProfile>>(raw) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        }

    private fun decodeHeaders(stored: StoredModelProfile, decrypt: (String) -> String): Map<String, String> {
        val decrypted = stored.encryptedCustomHeaders.takeIf { it.isNotBlank() }
            ?.let(decrypt)?.takeIf { it.isNotBlank() }
            ?.let { raw -> SafeFileIo.safeRunCatching { json.decodeFromString<Map<String, String>>(raw) }.getOrNull() }
        return ModelProfile.sanitizeHeaders(decrypted ?: stored.customHeaders)
    }
}
