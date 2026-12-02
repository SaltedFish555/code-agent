package com.fish.codeagent.permissions

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.util.UUID

/**
 * Thread-safe atomic JSON store for global (`filesDir/permissions/rules.json`) and project
 * (`<workspace>/.codeagent/permissions.json`) declarative permission rules, plus read-only
 * discovery of `<workspace>/.claude/settings*.json` (`permissions.allow` / `ask` / `deny`).
 */
class PermissionStore(
    filesDir: File,
) {
    private val appFilesDir = filesDir
    private val globalDir = File(filesDir, GLOBAL_DIR_NAME)
    private val globalFile = File(globalDir, GLOBAL_FILE_NAME)
    private val disabledImportedFile = File(globalDir, ScopedRuleStoreSupport.DISABLED_IMPORTED_FILE_NAME)
    private val lock = Any()
    private val json = ScopedRuleStoreSupport.JSON

    fun globalRulesFile(): File = globalFile

    fun projectRulesFile(workspaceHostDir: File): File =
        File(File(workspaceHostDir, ScopedRuleStoreSupport.PROJECT_CONFIG_DIR), PROJECT_FILE_NAME)

    fun claudeSettingsFile(workspaceHostDir: File): File =
        ScopedRuleStoreSupport.claudeSettingsFile(workspaceHostDir)

    fun claudeLocalSettingsFile(workspaceHostDir: File): File =
        ScopedRuleStoreSupport.claudeLocalSettingsFile(workspaceHostDir)

    fun loadGlobalRules(): List<PermissionRule> = synchronized(lock) {
        readRulesFile(globalFile, appFilesDir, PermissionScope.GLOBAL)
    }

    fun loadProjectRules(workspaceHostDir: File?): List<PermissionRule> = synchronized(lock) {
        if (workspaceHostDir == null) return emptyList()
        readRulesFile(projectRulesFile(workspaceHostDir), workspaceHostDir, PermissionScope.PROJECT)
    }

    fun loadClaudeImportRules(workspaceHostDir: File?): List<PermissionRule> = synchronized(lock) {
        if (workspaceHostDir == null) return emptyList()
        val disabledIds = ScopedRuleStoreSupport.readDisabledImportedIds(disabledImportedFile, appFilesDir, workspaceHostDir)
        val result = mutableListOf<PermissionRule>()
        for ((idPrefix, sourceLabel, permsObj) in ScopedRuleStoreSupport.readClaudeSettingsSections(workspaceHostDir, "permissions")) {
            for ((key, effect) in CLAUDE_BUCKETS) {
                val arr = permsObj[key] as? JsonArray ?: continue
                arr.forEachIndexed { idx, el ->
                    val spec = (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                    val parsed = if (spec.isNotEmpty()) PermissionSpecCodec.parse(spec) else null
                    if (parsed != null) {
                        val ruleId = "${idPrefix}_${key}_$idx"
                        result += PermissionRule(
                            id = ruleId,
                            effect = effect,
                            toolName = parsed.toolName,
                            pattern = parsed.pattern,
                            note = "来自 $sourceLabel",
                            enabled = ruleId !in disabledIds,
                            scope = PermissionScope.CLAUDE_IMPORT,
                            sourceLabel = sourceLabel,
                        )
                    }
                }
            }
        }
        result
    }

    /**
     * Merges global, project (`.codeagent/permissions.json`), and read-only `.claude/settings*.json`
     * rules using scope-prefixed keys so project rules can NEVER collide with or disable global rules.
     */
    fun loadEffectiveRules(workspaceHostDir: File?): List<PermissionRule> = synchronized(lock) {
        val byKey = LinkedHashMap<String, PermissionRule>()
        for (rule in readRulesFile(globalFile, appFilesDir, PermissionScope.GLOBAL)) {
            byKey["${PermissionScope.GLOBAL.name}:${rule.id}"] = rule
        }
        if (workspaceHostDir != null) {
            for (rule in readRulesFile(projectRulesFile(workspaceHostDir), workspaceHostDir, PermissionScope.PROJECT)) {
                byKey["${PermissionScope.PROJECT.name}:${rule.id}"] = rule
            }
            for (rule in loadClaudeImportRules(workspaceHostDir)) {
                byKey.putIfAbsent("${PermissionScope.CLAUDE_IMPORT.name}:${rule.id}", rule)
            }
        }
        byKey.values.toList()
    }

    fun saveRule(
        rule: PermissionRule,
        workspaceHostDir: File? = null,
        previousScope: PermissionScope? = null,
    ): PermissionRule = synchronized(lock) {
        require(rule.scope != PermissionScope.CLAUDE_IMPORT) {
            "只读权限规则（来自 .claude/settings.json）不可直接修改"
        }
        val cleanTool = PermissionSpecCodec.canonicalizeToolName(rule.toolName)
        require(cleanTool.isNotEmpty()) { "工具名称不能为空" }
        val (targetFile, targetRoot) = resolveWritableTargetOrNull(rule.scope, workspaceHostDir)
            ?: throw IllegalArgumentException("未选择工作区，无法保存项目级权限规则")
        val normalized = rule.copy(
            id = rule.id.trim().ifEmpty { "perm_${UUID.randomUUID().toString().take(8)}" },
            toolName = cleanTool,
            pattern = PermissionSpecCodec.normalizePattern(cleanTool, rule.pattern),
            note = rule.note.trim(),
            sourceLabel = sourceLabelFor(rule.scope),
        )
        if (previousScope != null && previousScope != normalized.scope && previousScope != PermissionScope.CLAUDE_IMPORT) {
            val oldTarget = resolveWritableTargetOrNull(previousScope, workspaceHostDir)
            if (oldTarget != null && oldTarget.first.isFile) {
                val oldList = readRulesFile(oldTarget.first, oldTarget.second, previousScope)
                    .filterNot { it.id == normalized.id }
                writeRulesFile(oldTarget.first, oldTarget.second, oldList)
            }
        }
        val updated = ScopedRuleStoreSupport.upsertById(
            readRulesFile(targetFile, targetRoot, normalized.scope),
            normalized,
        ) { it.id }
        writeRulesFile(targetFile, targetRoot, updated)
        normalized
    }

    /** Adds a rule or re-enables an existing equivalent `(effect, toolName, pattern)` rule in the same scope. */
    fun saveOrEnableRule(rule: PermissionRule, workspaceHostDir: File? = null): PermissionRule = synchronized(lock) {
        val scope = if (rule.scope == PermissionScope.PROJECT && workspaceHostDir == null) PermissionScope.GLOBAL else rule.scope
        val cleanTool = PermissionSpecCodec.canonicalizeToolName(rule.toolName)
        val cleanPattern = PermissionSpecCodec.normalizePattern(cleanTool, rule.pattern)
        val existing = when (scope) {
            PermissionScope.PROJECT -> loadProjectRules(workspaceHostDir)
            PermissionScope.GLOBAL -> loadGlobalRules()
            PermissionScope.CLAUDE_IMPORT -> emptyList()
        }.firstOrNull {
            it.effect == rule.effect && it.toolName.equals(cleanTool, ignoreCase = true) && it.pattern == cleanPattern
        }
        val target = existing?.copy(enabled = true, note = existing.note.ifBlank { rule.note.trim() })
            ?: rule.copy(scope = scope, toolName = cleanTool, pattern = cleanPattern, enabled = true)
        saveRule(target, workspaceHostDir)
    }

    fun setRuleEnabled(
        ruleId: String,
        scope: PermissionScope,
        enabled: Boolean,
        workspaceHostDir: File? = null,
    ): Boolean = synchronized(lock) {
        if (scope == PermissionScope.CLAUDE_IMPORT) {
            return workspaceHostDir != null && setImportedRuleEnabled(workspaceHostDir, ruleId, enabled)
        }
        val (targetFile, targetRoot) = resolveWritableTargetOrNull(scope, workspaceHostDir) ?: return false
        var changed = false
        val updated = readRulesFile(targetFile, targetRoot, scope).map { existing ->
            if (existing.id == ruleId && !existing.readOnly) {
                changed = true
                existing.copy(enabled = enabled)
            } else {
                existing
            }
        }
        if (changed) writeRulesFile(targetFile, targetRoot, updated)
        changed
    }

    fun setImportedRuleEnabled(workspaceHostDir: File, ruleId: String, enabled: Boolean): Boolean = synchronized(lock) {
        ScopedRuleStoreSupport.setImportedRuleEnabled(disabledImportedFile, appFilesDir, workspaceHostDir, ruleId, enabled)
    }

    fun deleteRule(ruleId: String, scope: PermissionScope, workspaceHostDir: File? = null): Boolean = synchronized(lock) {
        val (targetFile, targetRoot) = resolveWritableTargetOrNull(scope, workspaceHostDir) ?: return false
        val current = readRulesFile(targetFile, targetRoot, scope)
        val updated = current.filterNot { it.id == ruleId && !it.readOnly }
        if (updated.size == current.size) return false
        writeRulesFile(targetFile, targetRoot, updated)
        true
    }

    fun addPreset(presetId: String, scope: PermissionScope, workspaceHostDir: File? = null): PermissionRule {
        val preset = PermissionPresets.find(presetId)
            ?: throw IllegalArgumentException("未找到内置权限预设: $presetId")
        val targetScope = if (scope == PermissionScope.CLAUDE_IMPORT) PermissionScope.GLOBAL else scope
        return saveRule(preset.buildRule(targetScope), workspaceHostDir)
    }

    private fun resolveWritableTargetOrNull(scope: PermissionScope, workspaceHostDir: File?): Pair<File, File>? =
        when (scope) {
            PermissionScope.GLOBAL -> globalFile to appFilesDir
            PermissionScope.PROJECT -> workspaceHostDir?.let { projectRulesFile(it) to it }
            PermissionScope.CLAUDE_IMPORT -> null
        }

    private fun sourceLabelFor(scope: PermissionScope): String = when (scope) {
        PermissionScope.GLOBAL -> "permissions/rules.json"
        PermissionScope.PROJECT -> ".codeagent/permissions.json"
        PermissionScope.CLAUDE_IMPORT -> ".claude/settings.json"
    }

    private fun readRulesFile(file: File, allowedRoot: File, scope: PermissionScope): List<PermissionRule> {
        val decoded = ScopedRuleStoreSupport.readRulesList(
            file = file,
            allowedRoot = allowedRoot,
            decodeList = { json.decodeFromString<List<PermissionRule>>(it) },
            decodeWrapper = { json.decodeFromString<PermissionConfigFile>(it).rules },
        )
        val label = sourceLabelFor(scope)
        return decoded.map { rule ->
            val tool = PermissionSpecCodec.canonicalizeToolName(rule.toolName)
            rule.copy(
                toolName = tool,
                pattern = PermissionSpecCodec.normalizePattern(tool, rule.pattern),
                scope = scope,
                sourceLabel = label,
            )
        }
    }

    private fun writeRulesFile(file: File, allowedRoot: File, rules: List<PermissionRule>) {
        ScopedRuleStoreSupport.writeRulesJson(
            file = file,
            allowedRoot = allowedRoot,
            payload = json.encodeToString(PermissionConfigFile(version = 1, rules = rules)),
            isValidExisting = { existing ->
                ScopedRuleStoreSupport.isValidRuleJson(
                    raw = existing,
                    decodeList = { json.decodeFromString<List<PermissionRule>>(it) },
                    decodeWrapper = { json.decodeFromString<PermissionConfigFile>(it) },
                )
            },
        )
    }

    companion object {
        private const val GLOBAL_DIR_NAME = "permissions"
        private const val GLOBAL_FILE_NAME = "rules.json"
        private const val PROJECT_FILE_NAME = "permissions.json"
        private val CLAUDE_BUCKETS = listOf(
            "deny" to PermissionEffect.DENY,
            "ask" to PermissionEffect.ASK,
            "allow" to PermissionEffect.ALLOW,
        )
    }
}
