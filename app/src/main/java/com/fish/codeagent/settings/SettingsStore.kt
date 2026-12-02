package com.fish.codeagent.settings

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.tools.EditToolMode
import com.fish.codeagent.agent.tools.SearchProvider
import com.fish.codeagent.agent.tools.SearchSettings
import com.fish.codeagent.agent.tools.ToolExposureOptions
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.mcp.McpConfigCodec
import com.fish.codeagent.mcp.McpServerConfig
import com.fish.codeagent.runtime.AptMirror
import com.fish.codeagent.runtime.RootfsSource
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.IOException

private val Context.settingsDataStore by preferencesDataStore(name = "code_agent_settings")

data class AppSettings(
    val profiles: List<ModelProfile> = listOf(ModelProfile()),
    val activeProfileId: String = ModelProfile.DEFAULT_PROFILE_ID,
    val systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    val autoCompactEnabled: Boolean = true,
    val rootfsUrl: String = RootfsSource.DEFAULT_URL,
    val aptMirror: AptMirror = AptMirror.USTC,
    val approvalPolicy: ApprovalPolicy = ApprovalPolicy.TIERED,
    val maxAgentSteps: Int = 20,
    val searchProvider: SearchProvider = SearchProvider.DUCKDUCKGO,
    val searchApiKey: String = "",
    val mcpServers: List<McpServerConfig> = emptyList(),
    val sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val sandboxNetworkMode: SandboxNetworkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
    val sandboxAllowedDomains: List<String> = SandboxConfig.DEFAULT_ALLOWED_DOMAINS,
    val sandboxProtectSensitiveFiles: Boolean = true,
    val sandboxAutoApproveInSandbox: Boolean = true,
    val editToolMode: EditToolMode = EditToolMode.AUTO,
    val enableCodeIntelTools: Boolean = false,
) {
    val activeProfile: ModelProfile
        get() = profiles.firstOrNull { it.id == activeProfileId } ?: profiles.firstOrNull() ?: ModelProfile()

    val baseUrl: String get() = activeProfile.baseUrl
    val apiKey: String get() = activeProfile.apiKey
    val model: String get() = activeProfile.model
    val temperature: Double get() = activeProfile.temperature
    val contextWindowTokens: Int get() = activeProfile.contextWindowTokens

    fun toLlmConfig(): LlmConfig = activeProfile.toLlmConfig(systemPrompt)

    fun toSearchSettings(): SearchSettings = SearchSettings(
        provider = searchProvider,
        apiKey = searchApiKey,
    )

    fun toSandboxConfig(): SandboxConfig = SandboxConfig(
        mode = sandboxMode,
        networkMode = sandboxNetworkMode,
        allowedDomains = sandboxAllowedDomains,
        protectSensitiveFiles = sandboxProtectSensitiveFiles,
        autoApproveInSandbox = sandboxAutoApproveInSandbox,
    )

    fun toToolExposureOptions(): ToolExposureOptions = ToolExposureOptions(
        editToolMode = editToolMode,
        enableCodeIntelTools = enableCodeIntelTools,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val DEFAULT_MODEL = "gpt-4o-mini"
        const val DEFAULT_SYSTEM_PROMPT = "You are a helpful coding assistant."
        const val DEFAULT_CONTEXT_WINDOW_TOKENS = 256_000
    }
}

class SettingsStore(private val context: Context) {
    private val keyBaseUrl = stringPreferencesKey("base_url")
    private val keyApiKeyEnc = stringPreferencesKey("api_key_enc")
    private val keyModel = stringPreferencesKey("model")
    private val keySystemPrompt = stringPreferencesKey("system_prompt")
    private val keyTemperature = doublePreferencesKey("temperature")
    private val keyContextWindow = intPreferencesKey("context_window_tokens")
    private val keyProfilesJson = stringPreferencesKey("model_profiles_json")
    private val keyActiveProfileId = stringPreferencesKey("active_profile_id")
    private val keyAutoCompact = booleanPreferencesKey("auto_compact_enabled")
    private val keyRootfsUrl = stringPreferencesKey("rootfs_url")
    private val keyAptMirror = stringPreferencesKey("apt_mirror")
    private val keyApprovalPolicy = stringPreferencesKey("approval_policy")
    private val keyMaxAgentSteps = intPreferencesKey("max_agent_steps")
    private val keySearchProvider = stringPreferencesKey("search_provider")
    private val keySearchApiKeyEnc = stringPreferencesKey("search_api_key_enc")
    private val keyMcpServersJson = stringPreferencesKey("mcp_servers_json")
    private val keySandboxMode = stringPreferencesKey("sandbox_mode")
    private val keySandboxNetworkMode = stringPreferencesKey("sandbox_network_mode")
    private val keySandboxAllowedDomains = stringPreferencesKey("sandbox_allowed_domains")
    private val keySandboxProtectSecrets = booleanPreferencesKey("sandbox_protect_secrets")
    private val keySandboxAutoApprove = booleanPreferencesKey("sandbox_auto_approve")
    private val keyEditToolMode = stringPreferencesKey("edit_tool_mode")
    private val keyEnableCodeIntelTools = booleanPreferencesKey("enable_code_intel_tools")

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map(::decodeSettings)

    private fun decodeProfiles(prefs: Preferences): List<ModelProfile> = ModelProfileCodec.decodeOrMigrate(
        rawJson = prefs[keyProfilesJson],
        legacyBaseUrl = prefs[keyBaseUrl] ?: AppSettings.DEFAULT_BASE_URL,
        legacyApiKey = SecretCipher.decrypt(prefs[keyApiKeyEnc].orEmpty()),
        legacyModel = prefs[keyModel] ?: AppSettings.DEFAULT_MODEL,
        legacyTemperature = prefs[keyTemperature] ?: 0.7,
        legacyContextWindow = prefs[keyContextWindow] ?: AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS,
        decrypt = SecretCipher::decrypt,
    )

    private fun decodeSettings(prefs: Preferences): AppSettings {
        val profiles = decodeProfiles(prefs)
        val storedActiveId = prefs[keyActiveProfileId] ?: profiles.first().id
        val resolvedActiveId = if (profiles.any { it.id == storedActiveId }) storedActiveId else profiles.first().id

        return AppSettings(
            profiles = profiles,
            activeProfileId = resolvedActiveId,
            systemPrompt = prefs[keySystemPrompt] ?: AppSettings.DEFAULT_SYSTEM_PROMPT,
            autoCompactEnabled = prefs[keyAutoCompact] ?: true,
            rootfsUrl = prefs[keyRootfsUrl] ?: RootfsSource.DEFAULT_URL,
            aptMirror = AptMirror.fromId(prefs[keyAptMirror]),
            approvalPolicy = ApprovalPolicy.fromId(prefs[keyApprovalPolicy]),
            maxAgentSteps = (prefs[keyMaxAgentSteps] ?: 20).coerceIn(5, 50),
            searchProvider = SearchProvider.fromId(prefs[keySearchProvider]),
            searchApiKey = SecretCipher.decrypt(prefs[keySearchApiKeyEnc].orEmpty()),
            mcpServers = McpConfigCodec.decode(prefs[keyMcpServersJson], SecretCipher::decrypt),
            sandboxMode = SandboxMode.fromId(prefs[keySandboxMode]),
            sandboxNetworkMode = SandboxNetworkMode.fromId(prefs[keySandboxNetworkMode]),
            sandboxAllowedDomains = prefs[keySandboxAllowedDomains]
                ?.let { SandboxConfig.parseDomainsText(it) }
                ?: SandboxConfig.DEFAULT_ALLOWED_DOMAINS,
            sandboxProtectSensitiveFiles = prefs[keySandboxProtectSecrets] ?: true,
            sandboxAutoApproveInSandbox = prefs[keySandboxAutoApprove] ?: true,
            editToolMode = EditToolMode.fromId(prefs[keyEditToolMode]),
            enableCodeIntelTools = prefs[keyEnableCodeIntelTools] ?: false,
        )
    }

    private fun decodeStoredProfiles(prefs: Preferences): List<StoredModelProfile> = ModelProfileCodec.decodeStoredOrMigrate(
        rawJson = prefs[keyProfilesJson],
        legacyBaseUrl = prefs[keyBaseUrl] ?: AppSettings.DEFAULT_BASE_URL,
        legacyEncryptedApiKey = prefs[keyApiKeyEnc].orEmpty(),
        legacyModel = prefs[keyModel] ?: AppSettings.DEFAULT_MODEL,
        legacyTemperature = prefs[keyTemperature] ?: 0.7,
        legacyContextWindow = prefs[keyContextWindow] ?: AppSettings.DEFAULT_CONTEXT_WINDOW_TOKENS,
    )

    private fun MutablePreferences.mirrorLegacyActiveStoredProfile(active: StoredModelProfile) {
        this[keyActiveProfileId] = active.id
        this[keyBaseUrl] = active.baseUrl
        this[keyApiKeyEnc] = active.encryptedApiKey
        this[keyModel] = active.model
        this[keyTemperature] = active.temperature
        this[keyContextWindow] = active.contextWindowTokens
    }

    suspend fun saveProfile(
        profile: ModelProfile,
        systemPrompt: String? = null,
        makeActive: Boolean = true,
    ) {
        val normalized = profile.normalized()
        context.settingsDataStore.edit { prefs ->
            val currentStored = decodeStoredProfiles(prefs)
            val currentActiveId = prefs[keyActiveProfileId] ?: currentStored.first().id
            val (updatedList, encodedProfile) = ModelProfileCodec.upsertStoredProfile(
                current = currentStored,
                profile = normalized,
                encrypt = SecretCipher::encrypt,
            )
            val nextActiveId = if (makeActive) encodedProfile.id else currentActiveId
            val active = updatedList.firstOrNull { it.id == nextActiveId } ?: updatedList.first()

            prefs[keyProfilesJson] = ModelProfileCodec.encodeStored(updatedList)
            prefs.mirrorLegacyActiveStoredProfile(active)
            if (systemPrompt != null) {
                prefs[keySystemPrompt] = systemPrompt
            }
        }
    }

    suspend fun updateActiveReasoningEffort(effort: String) {
        context.settingsDataStore.edit { prefs ->
            val currentStored = decodeStoredProfiles(prefs)
            val updated = ModelProfileCodec.updateStoredReasoningEffort(
                current = currentStored,
                activeId = prefs[keyActiveProfileId],
                effort = effort,
            ) ?: return@edit
            val (updatedList, updatedActive) = updated
            prefs[keyProfilesJson] = ModelProfileCodec.encodeStored(updatedList)
            prefs.mirrorLegacyActiveStoredProfile(updatedActive)
        }
    }

    suspend fun selectActiveProfile(profileId: String) {
        context.settingsDataStore.edit { prefs ->
            val target = decodeStoredProfiles(prefs).firstOrNull { it.id == profileId } ?: return@edit
            prefs.mirrorLegacyActiveStoredProfile(target)
        }
    }

    suspend fun deleteProfile(profileId: String): Boolean {
        var deleted = false
        context.settingsDataStore.edit { prefs ->
            val currentStored = decodeStoredProfiles(prefs)
            val updated = ModelProfileCodec.deleteStoredProfile(
                current = currentStored,
                profileId = profileId,
                currentActiveId = prefs[keyActiveProfileId],
            ) ?: return@edit
            val (remaining, nextActive) = updated
            prefs[keyProfilesJson] = ModelProfileCodec.encodeStored(remaining)
            prefs.mirrorLegacyActiveStoredProfile(nextActive)
            deleted = true
        }
        return deleted
    }

    private suspend fun <T> setPref(key: Preferences.Key<T>, value: T) {
        context.settingsDataStore.edit { it[key] = value }
    }

    private suspend fun editMcpJson(transform: (String?) -> String?) {
        context.settingsDataStore.edit { prefs ->
            transform(prefs[keyMcpServersJson])?.let { prefs[keyMcpServersJson] = it }
        }
    }

    suspend fun saveRootfsUrl(url: String) =
        setPref(keyRootfsUrl, url.trim().ifEmpty { RootfsSource.DEFAULT_URL })

    suspend fun saveAptMirror(mirror: AptMirror) = setPref(keyAptMirror, mirror.id)

    suspend fun saveApprovalPolicy(policy: ApprovalPolicy) = setPref(keyApprovalPolicy, policy.id)

    suspend fun saveMaxAgentSteps(maxSteps: Int) = setPref(keyMaxAgentSteps, maxSteps.coerceIn(5, 50))

    suspend fun saveAutoCompactEnabled(enabled: Boolean) = setPref(keyAutoCompact, enabled)

    suspend fun saveSearchSettings(provider: SearchProvider, apiKey: String) {
        context.settingsDataStore.edit { prefs ->
            prefs[keySearchProvider] = provider.id
            prefs[keySearchApiKeyEnc] = SecretCipher.encrypt(apiKey.trim())
        }
    }

    suspend fun saveMcpServer(server: McpServerConfig) {
        val normalized = server.copy(
            name = server.name.trim().ifBlank { "MCP 服务" },
            url = server.url.trim(),
            bearerToken = server.bearerToken.trim(),
            customHeaders = server.customHeaders.trim(),
            command = server.command.trim(),
            envVars = server.envVars.trim(),
        )
        editMcpJson { SettingsWireJson.upsertMcpServer(it, normalized, SecretCipher::encrypt) }
    }

    suspend fun toggleMcpServer(serverId: String, enabled: Boolean) =
        editMcpJson { SettingsWireJson.toggleMcpServer(it, serverId, enabled) }

    suspend fun deleteMcpServer(serverId: String) =
        editMcpJson { SettingsWireJson.deleteMcpServer(it, serverId) }

    suspend fun saveSandboxConfig(config: SandboxConfig) {
        context.settingsDataStore.edit { prefs ->
            prefs[keySandboxMode] = config.mode.id
            prefs[keySandboxNetworkMode] = config.networkMode.id
            prefs[keySandboxAllowedDomains] = SandboxConfig.formatDomainsText(config.allowedDomains)
            prefs[keySandboxProtectSecrets] = config.protectSensitiveFiles
            prefs[keySandboxAutoApprove] = config.autoApproveInSandbox
        }
    }

    suspend fun saveSandboxMode(mode: SandboxMode) = setPref(keySandboxMode, mode.id)

    suspend fun saveSandboxNetworkMode(networkMode: SandboxNetworkMode) =
        setPref(keySandboxNetworkMode, networkMode.id)

    suspend fun saveSandboxAllowedDomains(domains: List<String>) =
        setPref(keySandboxAllowedDomains, SandboxConfig.formatDomainsText(domains))

    suspend fun saveSandboxProtectSensitiveFiles(enabled: Boolean) = setPref(keySandboxProtectSecrets, enabled)

    suspend fun saveSandboxAutoApprove(enabled: Boolean) = setPref(keySandboxAutoApprove, enabled)

    suspend fun saveEditToolMode(mode: EditToolMode) = setPref(keyEditToolMode, mode.id)

    suspend fun saveEnableCodeIntelTools(enabled: Boolean) = setPref(keyEnableCodeIntelTools, enabled)
}

internal object SettingsWireJson {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun JsonObject.idOrNull(): String? = (this["id"] as? JsonPrimitive)?.contentOrNull

    fun upsertMcpServer(rawJson: String?, server: McpServerConfig, encrypt: (String) -> String): String {
        val existing = parseJsonObjectList(rawJson)
        val newElement = json.parseToJsonElement(McpConfigCodec.encode(listOf(server), encrypt)).jsonArray.first().jsonObject
        var replaced = false
        val updated = existing.map { obj ->
            if (obj.idOrNull() == server.id) {
                replaced = true
                newElement
            } else obj
        }
        return json.encodeToString(JsonArray(if (replaced) updated else updated + newElement))
    }

    fun toggleMcpServer(rawJson: String?, serverId: String, enabled: Boolean): String? {
        var changed = false
        val updated = parseJsonObjectList(rawJson).map { obj ->
            if (obj.idOrNull() == serverId) {
                changed = true
                JsonObject(obj + ("enabled" to JsonPrimitive(enabled)))
            } else obj
        }
        return if (changed) json.encodeToString(JsonArray(updated)) else null
    }

    fun deleteMcpServer(rawJson: String?, serverId: String): String? {
        val existing = parseJsonObjectList(rawJson)
        val updated = existing.filterNot { it.idOrNull() == serverId }
        return if (updated.size != existing.size) json.encodeToString(JsonArray(updated)) else null
    }

    private fun parseJsonObjectList(rawJson: String?): List<JsonObject> {
        if (rawJson.isNullOrBlank()) return emptyList()
        val parsed = SafeFileIo.safeRunCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonArray
            ?: return emptyList()
        return parsed.mapNotNull { it as? JsonObject }
    }
}
