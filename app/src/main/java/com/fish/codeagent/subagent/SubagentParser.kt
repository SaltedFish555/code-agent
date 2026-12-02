package com.fish.codeagent.subagent

import com.fish.codeagent.common.YamlFrontmatter

/**
 * Parses and formats Markdown custom agent specifications (`*.md`) with YAML frontmatter:
 * `name`, `description`, `read_only`, `tools`, `max_steps`, plus Markdown body as system prompt.
 */
object SubagentParser {
    private val VALID_SLUG_REGEX = Regex("^[a-z0-9]+([_-][a-z0-9]+)*$")

    private val TOOL_ALIASES: Map<String, String> = mapOf(
        "read" to "read_file",
        "readfile" to "read_file",
        "edit" to "edit_file",
        "editfile" to "edit_file",
        "write" to "write_file",
        "writefile" to "write_file",
        "ls" to "glob",
        "listdir" to "glob",
        "list_dir" to "glob",
        "glob" to "glob",
        "grep" to "grep",
        "bash" to "run_command",
        "shell" to "run_command",
        "runcommand" to "run_command",
        "webfetch" to "web_fetch",
        "websearch" to "web_search",
        "skill" to "load_skill",
        "loadskill" to "load_skill",
        "memory" to "memory",
        "memory_search" to "memory",
        "memorysearch" to "memory",
    )

    fun parse(rawContent: String, fallbackName: String? = null): ParsedSubagentDocument {
        val cleanFallback = fallbackName?.let(::normalizeAgentName)?.ifEmpty { null }
        val doc = YamlFrontmatter.parse(rawContent)
        if (!doc.hasFrontmatter) {
            return ParsedSubagentDocument(
                name = cleanFallback,
                description = null,
                readOnly = true,
                tools = emptyList(),
                maxSteps = SubagentProfile.DEFAULT_MAX_STEPS,
                body = doc.body,
                hasFrontmatter = false,
            )
        }
        val scalars = doc.scalars
        val parsedName = scalars["name"]?.let(::normalizeAgentName)?.ifEmpty { null } ?: cleanFallback
        val parsedDesc = scalars["description"]?.trim()?.takeIf { it.isNotEmpty() }
        val readOnly = YamlFrontmatter.parseBoolean(
            scalars["read_only"] ?: scalars["read-only"] ?: scalars["readonly"],
            defaultValue = true,
        )
        val maxSteps = (scalars["max_steps"] ?: scalars["max-steps"] ?: scalars["maxturns"])
            ?.trim()?.toIntOrNull()?.coerceIn(1, SubagentProfile.MAX_STEPS_CAP)
            ?: SubagentProfile.DEFAULT_MAX_STEPS
        val rawTools = buildList {
            doc.lists["tools"]?.let(::addAll)
            scalars["tools"]?.let { addAll(YamlFrontmatter.parseInlineList(it)) }
        }
        return ParsedSubagentDocument(
            name = parsedName,
            description = parsedDesc,
            readOnly = readOnly,
            tools = normalizeTools(rawTools),
            maxSteps = maxSteps,
            body = doc.body,
            hasFrontmatter = true,
            toolsExplicitlySpecified = "tools" in doc.presentKeys,
        )
    }

    fun formatMarkdown(
        name: String,
        description: String,
        readOnly: Boolean,
        tools: List<String>,
        maxSteps: Int,
        systemPrompt: String,
        explicitTools: Boolean = false,
    ): String = buildString {
        val slug = normalizeAgentName(name).ifBlank { name.trim() }
        val boundedSteps = maxSteps.coerceIn(1, SubagentProfile.MAX_STEPS_CAP)
        val cleanTools = normalizeTools(tools).filterNot { readOnly && it in SubagentProfile.ALWAYS_MUTATING_TOOLS }
        appendLine("---")
        appendLine("name: ${YamlFrontmatter.formatScalar(slug)}")
        appendLine("description: ${YamlFrontmatter.formatScalar(description.trim())}")
        appendLine("read_only: $readOnly")
        appendLine("max_steps: $boundedSteps")
        if (cleanTools.isNotEmpty() || explicitTools) {
            appendLine("tools: ${YamlFrontmatter.formatInlineList(cleanTools)}")
        }
        appendLine("---")
        appendLine()
        val body = systemPrompt.trim()
        if (body.isNotEmpty()) appendLine(body)
    }

    fun normalizeAgentName(raw: String): String {
        val sb = StringBuilder()
        var lastSep = false
        for (ch in raw.trim().lowercase()) {
            when {
                ch in 'a'..'z' || ch in '0'..'9' -> {
                    sb.append(ch)
                    lastSep = false
                }
                ch == '-' || ch == '_' || ch.isWhitespace() || ch == '.' || ch == '/' -> {
                    if (sb.isNotEmpty() && !lastSep) {
                        sb.append(if (ch == '_') '_' else '-')
                        lastSep = true
                    }
                }
            }
        }
        return sb.toString().trim('-', '_').take(48).trim('-', '_')
    }

    fun isValidAgentName(name: String): Boolean =
        name.length in 1..48 && VALID_SLUG_REGEX.matches(name)

    fun normalizeTools(rawTools: List<String>): List<String> =
        rawTools
            .map { raw ->
                val cleaned = raw.trim().trim('"', '\'').lowercase()
                TOOL_ALIASES[cleaned.replace("-", "").replace("_", "")] ?: cleaned
            }
            .filter { it.isNotEmpty() && it !in SubagentProfile.FORBIDDEN_TOOLS }
            .distinct()
}
