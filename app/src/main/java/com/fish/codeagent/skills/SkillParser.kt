package com.fish.codeagent.skills

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.common.YamlFrontmatter
import java.io.File

/** Parses SKILL.md files adhering to the Agent Skills standard (YAML frontmatter + Markdown body). */
object SkillParser {
    private val VALID_SLUG_REGEX = Regex("^[a-z0-9]+(-[a-z0-9]+)*$")
    private const val FRONTMATTER_PREFIX_BYTES = 8 * 1024
    private val RESERVED_KEYS = setOf(
        "name", "description", "user-invocable", "user_invocable", "disable-model-invocation", "disable_model_invocation",
    )
    private val PARSE_OPTIONS = YamlFrontmatter.ParseOptions(
        acceptDotDelimiter = true,
        parseBlockScalars = true,
        parseContinuations = true,
        parseLists = false,
        stripInlineComments = true,
        collapseWhitespaceEscapes = false,
    )

    fun parse(rawContent: String, fallbackName: String? = null): ParsedSkillDocument {
        val doc = YamlFrontmatter.parse(rawContent, PARSE_OPTIONS)
        val cleanFallback = fallbackName?.trim()?.takeIf { it.isNotEmpty() }
        if (!doc.hasFrontmatter) {
            return ParsedSkillDocument(name = cleanFallback, body = doc.body, hasFrontmatter = false)
        }
        val fields = doc.scalars
        return ParsedSkillDocument(
            name = fields["name"]?.trim()?.takeIf { it.isNotEmpty() } ?: cleanFallback,
            description = fields["description"]?.trim()?.takeIf { it.isNotEmpty() },
            userInvocable = YamlFrontmatter.parseBoolean(fields["user-invocable"] ?: fields["user_invocable"], true),
            disableModelInvocation = YamlFrontmatter.parseBoolean(
                raw = fields["disable-model-invocation"] ?: fields["disable_model_invocation"],
                defaultValue = false,
            ),
            extraMetadata = fields.filterKeys { it !in RESERVED_KEYS },
            body = doc.body,
            hasFrontmatter = true,
        )
    }

    /** Reads only the leading header chunk of a SKILL.md file so discovery stays lightweight. */
    fun parseHeaderOnly(file: File, fallbackName: String? = null): ParsedSkillDocument =
        parse(SafeFileIo.readTextBounded(file, FRONTMATTER_PREFIX_BYTES), fallbackName).copy(body = "")

    fun isValidSkillName(name: String): Boolean = name.length in 1..64 && VALID_SLUG_REGEX.matches(name)

    fun normalizeSkillName(raw: String): String {
        val sb = StringBuilder()
        var lastHyphen = false
        for (ch in raw.trim().lowercase()) {
            when {
                ch in 'a'..'z' || ch in '0'..'9' -> {
                    sb.append(ch)
                    lastHyphen = false
                }
                ch == '-' || ch == '_' || ch.isWhitespace() || ch == '/' || ch == '.' -> {
                    if (sb.isNotEmpty() && !lastHyphen) {
                        sb.append('-')
                        lastHyphen = true
                    }
                }
            }
        }
        return sb.toString().trim('-').take(64).trim('-')
    }

    fun formatSkillMarkdown(
        name: String,
        description: String,
        body: String,
        userInvocable: Boolean = true,
        disableModelInvocation: Boolean = false,
    ): String = buildString {
        appendLine("---")
        appendLine("name: ${YamlFrontmatter.formatScalar(normalizeSkillName(name).ifBlank { name.trim() })}")
        appendLine("description: ${YamlFrontmatter.formatScalar(description.trim())}")
        appendLine("user-invocable: $userInvocable")
        appendLine("disable-model-invocation: $disableModelInvocation")
        appendLine("---")
        appendLine()
        body.trim().takeIf { it.isNotEmpty() }?.let { appendLine(it) }
    }
}
