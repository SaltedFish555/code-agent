package com.fish.codeagent.hooks

import com.fish.codeagent.permissions.ScopedRuleStoreSupport
import com.fish.codeagent.permissions.ScopedRuleStoreSupport.stringVal
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import java.io.File
import java.util.UUID

/**
 * Thread-safe JSON store for global (`filesDir/hooks/hooks.json`) and project
 * (`<workspace>/.codeagent/hooks.json`) lifecycle hooks, plus non-destructive
 * read-only discovery of `<workspace>/.claude/settings*.json` hook definitions.
 */
class HookStore(
    filesDir: File,
) {
    private val appFilesDir = filesDir
    private val globalDir = File(filesDir, GLOBAL_DIR_NAME)
    private val globalFile = File(globalDir, HOOKS_FILE_NAME)
    private val disabledImportedFile = File(globalDir, ScopedRuleStoreSupport.DISABLED_IMPORTED_FILE_NAME)
    private val lock = Any()
    private val json = ScopedRuleStoreSupport.JSON

    fun globalHooksFile(): File = globalFile

    fun projectHooksFile(workspaceHostDir: File): File =
        File(File(workspaceHostDir, ScopedRuleStoreSupport.PROJECT_CONFIG_DIR), HOOKS_FILE_NAME)

    fun claudeSettingsFile(workspaceHostDir: File): File =
        ScopedRuleStoreSupport.claudeSettingsFile(workspaceHostDir)

    fun claudeLocalSettingsFile(workspaceHostDir: File): File =
        ScopedRuleStoreSupport.claudeLocalSettingsFile(workspaceHostDir)

    fun loadGlobalRules(): List<HookRule> = synchronized(lock) {
        readRulesFile(globalFile, appFilesDir, HookScope.GLOBAL)
    }

    fun loadProjectRules(workspaceHostDir: File?): List<HookRule> = synchronized(lock) {
        if (workspaceHostDir == null) return emptyList()
        readRulesFile(projectHooksFile(workspaceHostDir), workspaceHostDir, HookScope.PROJECT)
    }

    fun loadClaudeSettingsRules(workspaceHostDir: File?): List<HookRule> = synchronized(lock) {
        if (workspaceHostDir == null) return emptyList()
        val disabledIds = ScopedRuleStoreSupport.readDisabledImportedIds(disabledImportedFile, appFilesDir, workspaceHostDir)
        val result = mutableListOf<HookRule>()
        for ((idPrefix, sourceLabel, hooksObj) in ScopedRuleStoreSupport.readClaudeSettingsSections(workspaceHostDir, "hooks")) {
            for ((eventKey, eventValue) in hooksObj) {
                val event = HookEvent.fromClaudeKey(eventKey) ?: continue
                val entries = eventValue as? JsonArray ?: continue
                entries.forEachIndexed { entryIdx, entryEl ->
                    val entryObj = entryEl as? JsonObject ?: return@forEachIndexed
                    val matcher = entryObj.stringVal("matcher").orEmpty().trim().ifEmpty { "*" }
                    val nestedHooks = entryObj["hooks"] as? JsonArray
                    if (nestedHooks != null) {
                        nestedHooks.forEachIndexed { hookIdx, hookEl ->
                            parseClaudeHookItem(hookEl, event, matcher, idPrefix, "${entryIdx}_$hookIdx", sourceLabel, disabledIds)
                                ?.let(result::add)
                        }
                    } else {
                        parseClaudeHookItem(entryObj, event, matcher, idPrefix, "$entryIdx", sourceLabel, disabledIds)
                            ?.let(result::add)
                    }
                }
            }
        }
        result
    }

    /**
     * Merges global, project (`.codeagent/hooks.json`), and read-only `.claude/settings*.json` rules
     * using scope-prefixed keys so project rules NEVER override or disable global hooks.
     */
    fun loadEffectiveRules(workspaceHostDir: File?): List<HookRule> = synchronized(lock) {
        val byKey = LinkedHashMap<String, HookRule>()
        for (rule in readRulesFile(globalFile, appFilesDir, HookScope.GLOBAL)) {
            byKey["GLOBAL:${rule.id}"] = rule
        }
        if (workspaceHostDir != null) {
            for (rule in readRulesFile(projectHooksFile(workspaceHostDir), workspaceHostDir, HookScope.PROJECT)) {
                byKey["PROJECT:${rule.id}"] = rule
            }
            for (rule in loadClaudeSettingsRules(workspaceHostDir)) {
                byKey.putIfAbsent("CLAUDE:${rule.id}", rule)
            }
        }
        byKey.values.toList()
    }

    fun saveRule(
        rule: HookRule,
        workspaceHostDir: File? = null,
        previousScope: HookScope? = null,
    ): HookRule = synchronized(lock) {
        require(!rule.readOnly) { "只读 Hook（来自 .claude/settings.json）不可直接修改" }
        val cleanName = rule.name.trim()
        require(cleanName.isNotEmpty()) { "Hook 名称不能为空" }
        val (targetFile, targetRoot) = resolveWritableTargetOrNull(rule.scope, workspaceHostDir)
            ?: throw IllegalArgumentException("未选择工作区，无法保存项目级 Hook")
        val normalized = rule.copy(
            id = rule.id.trim().ifEmpty { "rule_${UUID.randomUUID().toString().take(8)}" },
            name = cleanName,
            toolMatcher = rule.toolMatcher.trim().ifEmpty { "*" },
            command = rule.command.trim(),
            argPattern = rule.argPattern.trim(),
            blockMessage = rule.blockMessage.trim(),
            additionalContext = rule.additionalContext.trim(),
            timeoutSeconds = rule.clampedTimeoutSeconds(),
            readOnly = false,
            sourceLabel = sourceLabelFor(rule.scope),
        )
        if (previousScope != null && previousScope != normalized.scope) {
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

    fun setRuleEnabled(
        ruleId: String,
        scope: HookScope,
        enabled: Boolean,
        workspaceHostDir: File? = null,
    ): Boolean = synchronized(lock) {
        val target = resolveWritableTargetOrNull(scope, workspaceHostDir)
        if (target != null) {
            val (targetFile, targetRoot) = target
            var changed = false
            val updated = readRulesFile(targetFile, targetRoot, scope).map { existing ->
                if (existing.id == ruleId && !existing.readOnly) {
                    changed = true
                    existing.copy(enabled = enabled)
                } else {
                    existing
                }
            }
            if (changed) {
                writeRulesFile(targetFile, targetRoot, updated)
                return true
            }
        }
        if (scope == HookScope.PROJECT && workspaceHostDir != null && ruleId.startsWith("claude_")) {
            return setImportedRuleEnabled(workspaceHostDir, ruleId, enabled)
        }
        false
    }

    fun setImportedRuleEnabled(workspaceHostDir: File, ruleId: String, enabled: Boolean): Boolean = synchronized(lock) {
        ScopedRuleStoreSupport.setImportedRuleEnabled(disabledImportedFile, appFilesDir, workspaceHostDir, ruleId, enabled)
    }

    fun deleteRule(ruleId: String, scope: HookScope, workspaceHostDir: File? = null): Boolean = synchronized(lock) {
        val (targetFile, targetRoot) = resolveWritableTargetOrNull(scope, workspaceHostDir) ?: return false
        val current = readRulesFile(targetFile, targetRoot, scope)
        val updated = current.filterNot { it.id == ruleId && !it.readOnly }
        if (updated.size == current.size) return false
        writeRulesFile(targetFile, targetRoot, updated)
        true
    }

    fun addPreset(presetId: String, scope: HookScope, workspaceHostDir: File? = null): HookRule {
        val template = HookPresets.find(presetId)
            ?: throw IllegalArgumentException("未找到内置 Hook 模板: $presetId")
        return saveRule(template.buildRule(scope), workspaceHostDir)
    }

    private fun resolveWritableTargetOrNull(scope: HookScope, workspaceHostDir: File?): Pair<File, File>? =
        when (scope) {
            HookScope.GLOBAL -> globalFile to appFilesDir
            HookScope.PROJECT -> workspaceHostDir?.let { projectHooksFile(it) to it }
        }

    private fun sourceLabelFor(scope: HookScope): String =
        if (scope == HookScope.PROJECT) ".codeagent/hooks.json" else "hooks.json"

    private fun readRulesFile(file: File, allowedRoot: File, scope: HookScope): List<HookRule> {
        val decoded = ScopedRuleStoreSupport.readRulesList(
            file = file,
            allowedRoot = allowedRoot,
            decodeList = { json.decodeFromString<List<HookRule>>(it) },
            decodeWrapper = { json.decodeFromString<HookConfigFile>(it).hooks },
        )
        val label = sourceLabelFor(scope)
        return decoded.map { rule ->
            rule.copy(
                scope = scope,
                timeoutSeconds = rule.clampedTimeoutSeconds(),
                readOnly = false,
                sourceLabel = label,
            )
        }
    }

    private fun writeRulesFile(file: File, allowedRoot: File, rules: List<HookRule>) {
        ScopedRuleStoreSupport.writeRulesJson(
            file = file,
            allowedRoot = allowedRoot,
            payload = json.encodeToString(HookConfigFile(version = 1, hooks = rules)),
            isValidExisting = { existing ->
                ScopedRuleStoreSupport.isValidRuleJson(
                    raw = existing,
                    decodeList = { json.decodeFromString<List<HookRule>>(it) },
                    decodeWrapper = { json.decodeFromString<HookConfigFile>(it) },
                )
            },
        )
    }

    private fun parseClaudeHookItem(
        hookEl: JsonElement,
        event: HookEvent,
        matcher: String,
        idPrefix: String,
        idSuffix: String,
        sourceLabel: String,
        disabledIds: Set<String>,
    ): HookRule? {
        val obj = hookEl as? JsonObject ?: return null
        val type = obj.stringVal("type")?.trim().orEmpty()
        if (type.isNotEmpty() && !type.equals("command", ignoreCase = true)) return null
        val command = obj.stringVal("command")?.trim().orEmpty()
        if (command.isEmpty()) return null
        val timeout = (obj["timeout"] as? JsonPrimitive)?.intOrNull ?: HookRule.DEFAULT_TIMEOUT_SECONDS
        val name = obj.stringVal("name")?.trim().orEmpty().ifEmpty {
            "Claude ${event.shortLabel}: ${command.replace('\n', ' ').take(28)}"
        }
        val ruleId = "${idPrefix}_${event.name.lowercase()}_$idSuffix"
        return HookRule(
            id = ruleId,
            name = name,
            event = event,
            toolMatcher = matcher,
            actionType = HookActionType.SHELL_COMMAND,
            command = command,
            enabled = ruleId !in disabledIds,
            scope = HookScope.PROJECT,
            timeoutSeconds = timeout.coerceIn(HookRule.MIN_TIMEOUT_SECONDS, HookRule.MAX_TIMEOUT_SECONDS),
            readOnly = true,
            sourceLabel = sourceLabel,
        )
    }

    companion object {
        private const val GLOBAL_DIR_NAME = "hooks"
        private const val HOOKS_FILE_NAME = "hooks.json"
    }
}
