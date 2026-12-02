package com.fish.codeagent.permissions

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

internal data class ClaudeSettingsSection(
    val idPrefix: String,
    val sourceLabel: String,
    val section: JsonObject,
)

/**
 * Shared confined JSON rule-store helpers for [PermissionStore] and [com.fish.codeagent.hooks.HookStore],
 * backed directly by [SafeFileIo] and [PathConfinement].
 */
internal object ScopedRuleStoreSupport {
    const val MAX_CONFIG_FILE_BYTES = 1024 * 1024 // 1 MiB
    const val PROJECT_CONFIG_DIR = ".codeagent"
    const val DISABLED_IMPORTED_FILE_NAME = "disabled_imported.json"
    private const val CLAUDE_CONFIG_DIR = ".claude"
    private const val CLAUDE_SETTINGS_FILE = "settings.json"
    private const val CLAUDE_LOCAL_SETTINGS_FILE = "settings.local.json"

    val JSON = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    fun claudeSettingsFile(workspaceHostDir: File): File =
        File(File(workspaceHostDir, CLAUDE_CONFIG_DIR), CLAUDE_SETTINGS_FILE)

    fun claudeLocalSettingsFile(workspaceHostDir: File): File =
        File(File(workspaceHostDir, CLAUDE_CONFIG_DIR), CLAUDE_LOCAL_SETTINGS_FILE)

    fun <T> readRulesList(
        file: File,
        allowedRoot: File,
        decodeList: (String) -> List<T>,
        decodeWrapper: (String) -> List<T>,
    ): List<T> {
        val raw = SafeFileIo.readTextBoundedStrict(file, MAX_CONFIG_FILE_BYTES, allowedRoot)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return SafeFileIo.safeRunCatching {
            if (raw.startsWith("[")) decodeList(raw) else decodeWrapper(raw)
        }.getOrDefault(emptyList())
    }

    fun writeRulesJson(
        file: File,
        allowedRoot: File,
        payload: String,
        isValidExisting: (String) -> Boolean,
    ) {
        require(!Files.isSymbolicLink(allowedRoot.toPath())) { "拒绝写入符号链接根目录" }
        allowedRoot.mkdirs()
        require(PathConfinement.isConfinedWithin(file, allowedRoot, allowSymlinks = false)) {
            "拒绝写入越界或符号链接配置文件：${file.name}"
        }
        file.parentFile?.let { parent ->
            if (!Files.exists(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) parent.mkdirs()
        }
        require(PathConfinement.isConfinedWithin(file, allowedRoot, allowSymlinks = false)) {
            "配置文件父目录包含非法符号链接：${file.name}"
        }
        if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            val raw = SafeFileIo.readTextBoundedStrict(file, MAX_CONFIG_FILE_BYTES, allowedRoot)?.trim().orEmpty()
            if (raw.isNotEmpty() && !isValidExisting(raw)) {
                SafeFileIo.backupCorruptFile(file, allowedRoot, MAX_CONFIG_FILE_BYTES)
            }
        }
        SafeFileIo.writeTextAtomically(file, payload, ownerOnly = false, preservePermissions = false)
    }

    fun isValidRuleJson(raw: String, decodeList: (String) -> Unit, decodeWrapper: (String) -> Unit): Boolean =
        SafeFileIo.safeRunCatching {
            if (raw.startsWith("[")) decodeList(raw) else decodeWrapper(raw)
            true
        }.getOrDefault(false)

    fun readDisabledImportedIds(disabledFile: File, appFilesDir: File, workspaceHostDir: File): Set<String> =
        SafeFileIo.readWorkspaceDisabledIdMap(disabledFile, appFilesDir, JSON)[
            SafeFileIo.canonicalWorkspaceKey(workspaceHostDir)
        ].orEmpty()

    fun setImportedRuleEnabled(
        disabledFile: File,
        appFilesDir: File,
        workspaceHostDir: File,
        ruleId: String,
        enabled: Boolean,
    ): Boolean {
        val wsKey = SafeFileIo.canonicalWorkspaceKey(workspaceHostDir)
        val map = SafeFileIo.readWorkspaceDisabledIdMap(disabledFile, appFilesDir, JSON).toMutableMap()
        val ids = map[wsKey].orEmpty().toMutableSet()
        val changed = if (enabled) ids.remove(ruleId) else ids.add(ruleId)
        if (!changed) return false
        if (ids.isEmpty()) map.remove(wsKey) else map[wsKey] = ids
        SafeFileIo.writeWorkspaceDisabledIdMap(disabledFile, map, appFilesDir, JSON)
        return true
    }

    fun readClaudeSettingsSections(workspaceHostDir: File, sectionKey: String): List<ClaudeSettingsSection> =
        listOf(
            Triple(claudeSettingsFile(workspaceHostDir), "claude", ".claude/settings.json"),
            Triple(claudeLocalSettingsFile(workspaceHostDir), "claude_local", ".claude/settings.local.json"),
        ).mapNotNull { (file, prefix, label) ->
            val raw = SafeFileIo.readTextBoundedStrict(file, MAX_CONFIG_FILE_BYTES, workspaceHostDir)?.trim().orEmpty()
            if (raw.isEmpty()) return@mapNotNull null
            val root = SafeFileIo.safeRunCatching { JSON.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                ?: return@mapNotNull null
            val section = root[sectionKey] as? JsonObject ?: return@mapNotNull null
            ClaudeSettingsSection(prefix, label, section)
        }

    fun <T> upsertById(items: List<T>, item: T, idOf: (T) -> String): List<T> {
        val out = items.toMutableList()
        val idx = out.indexOfFirst { idOf(it) == idOf(item) }
        if (idx >= 0) out[idx] = item else out.add(item)
        return out
    }

    fun JsonObject.stringVal(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
