package com.fish.codeagent.memory

import com.fish.codeagent.common.YamlFrontmatter
import java.security.MessageDigest
import java.util.Locale

internal object MemoryFrontmatterCodec {
    private val PARSE_OPTIONS = YamlFrontmatter.ParseOptions(
        acceptDotDelimiter = false,
        parseBlockScalars = false,
        parseContinuations = false,
        parseLists = false,
        stripInlineComments = false,
        collapseWhitespaceEscapes = true,
    )

    fun stripMdExtension(fileName: String): String =
        if (fileName.endsWith(".md", ignoreCase = true)) fileName.dropLast(3) else fileName

    fun buildId(scope: MemoryScope, fileName: String): String = "${scope.id}:${stripMdExtension(fileName)}"

    fun toSafeSlug(rawName: String, fallbackType: MemoryType = MemoryType.PROJECT): String {
        val normalized = collapseSingleLine(rawName)
        val asciiCore = normalized.lowercase(Locale.US)
            .replace(Regex("[^a-z0-9_-]+"), "-")
            .replace(Regex("-{2,}"), "-")
            .trim('-', '_')
        val candidate = if (normalized.none { it.code > 127 } && asciiCore.isNotEmpty()) {
            asciiCore.take(56).trimEnd('-', '_')
        } else {
            val hash = shortHash(normalized.lowercase(Locale.US))
            val prefix = asciiCore.take(24).trimEnd('-', '_')
            if (prefix.isNotEmpty()) "$prefix-$hash" else "${fallbackType.id}-$hash"
        }
        val safe = candidate.ifBlank { "${fallbackType.id}-${shortHash(rawName)}" }
        return if (safe.equals("memory", ignoreCase = true)) "${fallbackType.id}-memory" else safe
    }

    fun formatMarkdown(entry: MemoryEntry): String = buildString {
        appendLine("---")
        appendLine("name: ${YamlFrontmatter.formatScalar(collapseSingleLine(entry.name))}")
        appendLine("description: ${YamlFrontmatter.formatScalar(collapseSingleLine(entry.description))}")
        appendLine("type: ${entry.type.id}")
        appendLine("updated_at: ${entry.updatedAt}")
        appendLine("---")
        appendLine()
        append(entry.content.trimEnd()).append('\n')
    }

    fun parseMarkdown(rawText: String, fileName: String, scope: MemoryScope, fallbackUpdatedAt: Long): MemoryEntry? {
        val parsed = YamlFrontmatter.parse(rawText, PARSE_OPTIONS)
        val fm = parsed.scalars
        if (parsed.body.isEmpty() && fm.isEmpty()) return null
        val name = fm["name"]?.takeIf { it.isNotBlank() } ?: stripMdExtension(fileName)
        val description = fm["description"]?.takeIf { it.isNotBlank() } ?: deriveDescription(parsed.body)
        val type = MemoryType.fromId(fm["type"]) ?: if (scope == MemoryScope.GLOBAL) MemoryType.USER else MemoryType.PROJECT
        val updatedAt = fm["updated_at"]?.toLongOrNull() ?: fallbackUpdatedAt
        return MemoryEntry(
            id = buildId(scope, fileName),
            name = collapseSingleLine(name),
            description = collapseSingleLine(description),
            type = type,
            scope = scope,
            content = parsed.body,
            updatedAt = updatedAt,
            fileName = fileName,
        )
    }

    fun collapseSingleLine(text: String): String =
        text.replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex(" {2,}"), " ").trim()

    fun deriveDescription(content: String): String =
        content.lineSequence().map { it.trim().removePrefix("#").trim() }.firstOrNull { it.isNotEmpty() }?.take(120)
            ?: "Persistent memory"

    fun shortHash(input: String): String =
        MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            .take(4).joinToString("") { "%02x".format(Locale.US, it) }
}
