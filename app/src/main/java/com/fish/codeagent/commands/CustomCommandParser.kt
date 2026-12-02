package com.fish.codeagent.commands

import com.fish.codeagent.common.YamlFrontmatter

/** Parses and formats Markdown custom slash command templates (`*.md`) with optional YAML frontmatter. */
object CustomCommandParser {
    private val VALID_SEGMENT_REGEX = Regex("^[a-z0-9][a-z0-9_-]*$")
    private val PARSE_OPTIONS = YamlFrontmatter.ParseOptions(
        acceptDotDelimiter = true,
        parseBlockScalars = true,
        parseContinuations = false,
        parseLists = false,
        stripInlineComments = true,
        collapseWhitespaceEscapes = false,
    )
    const val MAX_COMMAND_NAME_LENGTH = 64

    fun parse(rawContent: String): ParsedCommandDocument {
        val doc = YamlFrontmatter.parse(rawContent, PARSE_OPTIONS)
        if (!doc.hasFrontmatter) return ParsedCommandDocument(null, null, null, doc.body, hasFrontmatter = false)
        val f = doc.scalars
        val description = (f["description"] ?: f["desc"])?.trim()?.takeIf { it.isNotEmpty() }
        val argumentHint = (f["argument_hint"] ?: f["argument-hint"] ?: f["argumenthint"] ?: f["args_hint"] ?: f["args-hint"])
            ?.trim()?.takeIf { it.isNotEmpty() }
        return ParsedCommandDocument(description, argumentHint, CommandMode.parse(f["mode"]), doc.body, hasFrontmatter = true)
    }

    fun formatMarkdown(
        description: String,
        template: String,
        argumentHint: String = "",
        mode: CommandMode? = null,
    ): String = buildString {
        val cleanDesc = description.trim()
        val cleanHint = argumentHint.trim()
        val cleanBody = template.trim()
        if (cleanDesc.isNotEmpty() || cleanHint.isNotEmpty() || mode != null) {
            appendLine("---")
            if (cleanDesc.isNotEmpty()) appendLine("description: ${YamlFrontmatter.formatScalar(cleanDesc)}")
            if (cleanHint.isNotEmpty()) appendLine("argument_hint: ${YamlFrontmatter.formatScalar(cleanHint)}")
            if (mode != null) appendLine("mode: ${mode.rawValue}")
            appendLine("---")
            appendLine()
        }
        if (cleanBody.isNotEmpty()) appendLine(cleanBody)
    }

    fun deriveCommandNameFromRelativePath(relativePath: String): String? {
        val normalized = relativePath.replace('\\', '/').trim()
        if (normalized.isEmpty() || normalized.startsWith("/") || ".." in normalized) return null
        val rawSegments = stripMarkdownExtension(normalized).split('/')
        if (rawSegments.isEmpty() || rawSegments.size > 2) return null
        val sanitized = rawSegments.map { seg ->
            val trimmed = seg.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(".") || trimmed == "..") return null
            sanitizeSegment(trimmed).takeIf { it.isNotEmpty() && VALID_SEGMENT_REGEX.matches(it) } ?: return null
        }
        return sanitized.joinToString(":").takeIf { it.length in 1..MAX_COMMAND_NAME_LENGTH }
    }

    fun validateCommandNameForStorage(rawName: String): Result<String> {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty()) return Result.failure(IllegalArgumentException("命令名称不能为空"))
        if ('\u0000' in trimmed || '\\' in trimmed || ".." in trimmed) {
            return Result.failure(IllegalArgumentException("命令名称包含非法路径字符：$rawName"))
        }
        if (trimmed.startsWith("/") || trimmed.startsWith(":") || trimmed.endsWith("/") || trimmed.endsWith(":")) {
            return Result.failure(IllegalArgumentException("命令名称不能以斜杠或冒号开头/结尾：$rawName"))
        }
        val withoutExt = stripMarkdownExtension(trimmed)
        if (withoutExt.count { it == ':' || it == '/' } > 1) {
            return Result.failure(IllegalArgumentException("仅支持最多一级命名空间（如 git:pr）：$rawName"))
        }
        val rawSegments = withoutExt.split(':', '/')
        if (rawSegments.isEmpty() || rawSegments.size > 2) {
            return Result.failure(IllegalArgumentException("命令名称格式无效：$rawName"))
        }
        val normalized = rawSegments.map { rawSegment ->
            val seg = rawSegment.trim().lowercase()
            if (seg.isEmpty() || seg.startsWith(".") || seg == "..") {
                return Result.failure(IllegalArgumentException("命令名称包含非法分段：$rawName"))
            }
            if (!VALID_SEGMENT_REGEX.matches(seg)) {
                return Result.failure(IllegalArgumentException("命令名称仅支持小写字母、数字、连字符、下划线和一级冒号命名空间：$rawName"))
            }
            seg
        }
        val canonical = normalized.joinToString(":")
        if (canonical.length > MAX_COMMAND_NAME_LENGTH) {
            return Result.failure(IllegalArgumentException("命令名称过长（最多 $MAX_COMMAND_NAME_LENGTH 个字符）"))
        }
        return Result.success(canonical)
    }

    fun toRelativeFilePath(validatedCommandName: String): String {
        val segments = validatedCommandName.split(':')
        return when (segments.size) {
            1 -> "${segments[0]}.md"
            2 -> "${segments[0]}/${segments[1]}.md"
            else -> throw IllegalArgumentException("无效命令名称：$validatedCommandName")
        }
    }

    fun fallbackDescription(name: String, body: String): String =
        body.lineSequence().map { it.trim().trimStart('#', '-', '*', '>', ' ').trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("\$") }?.take(80) ?: "自定义命令 /$name"

    private fun stripMarkdownExtension(raw: String): String =
        if (raw.endsWith(".md", ignoreCase = true)) raw.dropLast(3) else raw

    private fun sanitizeSegment(raw: String): String {
        val sb = StringBuilder()
        var lastSep = false
        for (ch in raw.trim().lowercase()) {
            when {
                ch in 'a'..'z' || ch in '0'..'9' -> {
                    sb.append(ch)
                    lastSep = false
                }
                ch == '-' || ch == '_' -> {
                    if (sb.isNotEmpty() && !lastSep) {
                        sb.append(ch)
                        lastSep = true
                    }
                }
                ch.isWhitespace() || ch == '.' -> {
                    if (sb.isNotEmpty() && !lastSep) {
                        sb.append('-')
                        lastSep = true
                    }
                }
            }
        }
        return sb.toString().trim('-', '_')
    }
}
