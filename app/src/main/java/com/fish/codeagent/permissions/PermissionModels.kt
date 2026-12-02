package com.fish.codeagent.permissions

import kotlinx.serialization.Serializable

@Serializable
enum class PermissionEffect(
    val id: String,
    val displayName: String,
    val shortLabel: String,
) {
    ALLOW("allow", "允许 (Allow)", "ALLOW"),
    ASK("ask", "询问 (Ask)", "ASK"),
    DENY("deny", "禁止 (Deny)", "DENY");

    companion object {
        fun fromId(raw: String?): PermissionEffect? =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
    }
}

@Serializable
enum class PermissionScope(
    val id: String,
    val displayName: String,
) {
    GLOBAL("global", "全局"),
    PROJECT("project", "项目"),
    CLAUDE_IMPORT("claude_import", ".claude 只读");

    companion object {
        fun fromId(raw: String?): PermissionScope? =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
    }
}

@Serializable
data class PermissionRule(
    val id: String,
    val effect: PermissionEffect,
    val toolName: String,
    val pattern: String = "*",
    val note: String = "",
    val enabled: Boolean = true,
    val scope: PermissionScope = PermissionScope.GLOBAL,
    val sourceLabel: String = "",
    val presetId: String? = null,
) {
    val readOnly: Boolean get() = scope == PermissionScope.CLAUDE_IMPORT
    fun toClaudeSpec(): String = PermissionSpecCodec.format(toolName, pattern)
}

@Serializable
data class PermissionConfigFile(
    val version: Int = 1,
    val rules: List<PermissionRule> = emptyList(),
)

data class PermissionEvaluation(
    val matchedRule: PermissionRule? = null,
    val effect: PermissionEffect? = null,
    val reason: String = "",
)

data class ParsedPermissionSpec(
    val toolName: String,
    val pattern: String,
)

// Bidirectional codec between Claude Code permission shorthand specs
// (e.g. Bash(pytest*), Edit(src/**), Write(*), WebFetch(domain:*), mcp__server__*)
// and internal (toolName, pattern) pairs.
object PermissionSpecCodec {
    private val CLAUDE_TO_NATIVE = mapOf(
        "bash" to "run_command", "shell" to "run_command", "run_command" to "run_command",
        "edit" to "edit_file", "edit_file" to "edit_file",
        "write" to "write_file", "write_file" to "write_file",
        "multiedit" to "apply_patch", "applypatch" to "apply_patch", "apply_patch" to "apply_patch", "patch" to "apply_patch",
        "delete" to "delete_file", "delete_file" to "delete_file",
        "move" to "move_file", "move_file" to "move_file",
        "read" to "read_file", "read_file" to "read_file",
        "listdir" to "list_dir", "ls" to "list_dir", "list_dir" to "list_dir",
        "glob" to "glob", "grep" to "grep",
        "repomap" to "repo_map", "repo_map" to "repo_map",
        "diagnostics" to "diagnostics",
        "webfetch" to "web_fetch", "web_fetch" to "web_fetch",
        "websearch" to "web_search", "web_search" to "web_search",
        "task" to "spawn_subagent", "agent" to "spawn_subagent", "subagent" to "spawn_subagent", "spawn_subagent" to "spawn_subagent",
        "taskmanage" to "task_manage", "task_manage" to "task_manage",
        "skill" to "load_skill", "load_skill" to "load_skill",
        "memory" to "memory",
    )

    private val NATIVE_TO_CLAUDE = mapOf(
        "run_command" to "Bash", "edit_file" to "Edit", "write_file" to "Write",
        "apply_patch" to "ApplyPatch", "delete_file" to "Delete", "move_file" to "Move",
        "read_file" to "Read", "list_dir" to "ListDir", "glob" to "Glob", "grep" to "Grep",
        "repo_map" to "RepoMap", "diagnostics" to "Diagnostics", "web_fetch" to "WebFetch",
        "web_search" to "WebSearch", "spawn_subagent" to "Subagent", "task_manage" to "TaskManage",
        "load_skill" to "Skill", "memory" to "Memory",
    )

    fun canonicalizeToolName(rawTool: String): String {
        val trimmed = rawTool.trim()
        if (trimmed.isEmpty()) return "*"
        if (!trimmed.contains('|')) return canonicalizeSingleTool(trimmed)
        return trimmed.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("|", transform = ::canonicalizeSingleTool).ifEmpty { "*" }
    }

    private fun canonicalizeSingleTool(token: String): String = when {
        token == "*" -> "*"
        token.startsWith("mcp__", ignoreCase = true) -> "mcp__" + token.substring(5)
        else -> CLAUDE_TO_NATIVE[token.lowercase()] ?: token
    }

    fun claudeToolLabel(nativeTool: String): String {
        val trimmed = nativeTool.trim()
        if (trimmed.isEmpty() || trimmed == "*") return "*"
        if (trimmed.startsWith("mcp__", ignoreCase = true)) return trimmed
        if (!trimmed.contains('|')) return NATIVE_TO_CLAUDE[trimmed.lowercase()] ?: trimmed
        return trimmed.split('|').map { it.trim() }.filter { it.isNotEmpty() }
            .joinToString("|") { NATIVE_TO_CLAUDE[it.lowercase()] ?: it }
    }

    /** Parses a Claude Code shorthand string into canonical `(toolName, pattern)`, or `null` if malformed. */
    fun parse(spec: String): ParsedPermissionSpec? {
        val trimmed = spec.trim()
        if (trimmed.isEmpty()) return null
        val openIdx = trimmed.indexOf('(')
        if (openIdx < 0) {
            if (trimmed.contains(')')) return null
            return ParsedPermissionSpec(canonicalizeToolName(trimmed), "*")
        }
        if (!trimmed.endsWith(')')) return null
        val rawTool = trimmed.substring(0, openIdx).trim()
        if (rawTool.isEmpty()) return null
        val tool = canonicalizeToolName(rawTool)
        val rawPattern = trimmed.substring(openIdx + 1, trimmed.length - 1).trim()
        return ParsedPermissionSpec(tool, normalizePattern(tool, rawPattern))
    }

    fun format(toolName: String, pattern: String): String {
        val cleanTool = canonicalizeToolName(toolName)
        val cleanPattern = normalizePattern(cleanTool, pattern)
        if (cleanTool == "*" && cleanPattern == "*") return "*"
        if (cleanTool.startsWith("mcp__", ignoreCase = true) && cleanPattern == "*") return cleanTool
        return "${claudeToolLabel(cleanTool)}($cleanPattern)"
    }

    fun normalizePattern(toolName: String, rawPattern: String): String {
        val trimmed = rawPattern.trim()
        if (trimmed.isEmpty()) return "*"
        // Claude Code legacy colon prefix syntax for Bash: e.g. `Bash(pytest:*)` -> `pytest*`
        if (toolName.equals("run_command", ignoreCase = true) &&
            trimmed.endsWith(":*") &&
            !trimmed.startsWith("domain:", ignoreCase = true)
        ) {
            val prefix = trimmed.removeSuffix(":*").trimEnd()
            return if (prefix.isEmpty()) "*" else "$prefix*"
        }
        if (toolName.equals("web_fetch", ignoreCase = true) && trimmed.startsWith("domain:", ignoreCase = true)) {
            return "domain:${trimmed.substringAfter(':').trim().ifEmpty { "*" }}"
        }
        return trimmed
    }
}
