package com.fish.codeagent.common

/**
 * Unified BOM-safe, single-pass YAML frontmatter parser & formatter shared by
 * Memory, Skills, Custom Commands, and SubagentParser.
 * Supports 0-indent and indented sequence lists, inline `[a, b]` lists with explicit `[]`
 * preservation distinct from omitted keys, block scalars, and single-pass escape/unescape.
 */
object YamlFrontmatter {
    private val KEY_VALUE_REGEX = Regex("^([A-Za-z0-9_-]+)\\s*:\\s*(.*)$")
    private val YAML_SPECIAL_PREFIX = setOf(
        '-', '?', ':', '[', ']', '{', '}', ',', '&', '*', '#', '!', '|', '>', '\'', '"', '%', '@', '`',
    )
    private val BLOCK_SCALAR_HEADERS = setOf("|", "|-", "|+", ">", ">-", ">+")

    private data class SplitResult(val frontmatterLines: List<String>, val body: String)

    data class ParseOptions(
        val acceptDotDelimiter: Boolean = true,
        val parseBlockScalars: Boolean = true,
        val parseContinuations: Boolean = false,
        val parseLists: Boolean = true,
        val stripInlineComments: Boolean = true,
        val collapseWhitespaceEscapes: Boolean = false,
    )

    data class ParsedDocument(
        val scalars: Map<String, String>,
        val lists: Map<String, List<String>>,
        val presentKeys: Set<String>,
        val body: String,
        val hasFrontmatter: Boolean,
    )

    private fun normalizeNewlines(raw: String): String {
        val withoutBom = if (raw.startsWith("\uFEFF")) raw.substring(1) else raw
        return withoutBom.replace("\r\n", "\n").replace('\r', '\n')
    }

    private fun split(normalized: String, acceptDotDelimiter: Boolean = true): SplitResult? {
        val lines = normalized.split('\n')
        if (lines.isEmpty() || lines[0].trim() != "---") return null
        val closingIdx = findClosingDelimiter(lines, acceptDotDelimiter)
        if (closingIdx < 0) return null
        val bodyLines = if (closingIdx + 1 < lines.size) lines.subList(closingIdx + 1, lines.size) else emptyList()
        return SplitResult(lines.subList(1, closingIdx), bodyLines.joinToString("\n").trim())
    }

    fun parse(rawContent: String, options: ParseOptions = ParseOptions()): ParsedDocument {
        val normalized = normalizeNewlines(rawContent)
        val splitResult = split(normalized, options.acceptDotDelimiter)
            ?: return ParsedDocument(emptyMap(), emptyMap(), emptySet(), normalized.trim(), hasFrontmatter = false)
        return parseLines(splitResult.frontmatterLines, options).copy(body = splitResult.body, hasFrontmatter = true)
    }

    private fun parseLines(lines: List<String>, options: ParseOptions = ParseOptions()): ParsedDocument {
        val scalars = linkedMapOf<String, String>()
        val lists = linkedMapOf<String, List<String>>()
        val presentKeys = linkedSetOf<String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || line.first().isWhitespace()) {
                i++
                continue
            }
            val match = KEY_VALUE_REGEX.matchEntire(line)
            if (match == null) {
                i++
                continue
            }
            val key = match.groupValues[1].lowercase()
            val rawValue = match.groupValues[2].trim()
            presentKeys += key
            val strippedInline = if (options.stripInlineComments) stripInlineComment(rawValue) else rawValue
            when {
                options.parseBlockScalars && stripInlineComment(rawValue).trim() in BLOCK_SCALAR_HEADERS -> {
                    val (blockValue, nextIdx) = readBlockScalar(lines, i + 1, rawValue)
                    scalars[key] = blockValue
                    i = nextIdx
                }
                options.parseLists && strippedInline.startsWith("[") && strippedInline.endsWith("]") -> {
                    lists[key] = parseInlineList(strippedInline)
                    i++
                }
                rawValue.isEmpty() -> {
                    val (blockList, continuation, nextIdx) = readFollowingBlock(lines, i + 1, options)
                    if (blockList != null) lists[key] = blockList
                    else if (continuation != null) scalars[key] = continuation
                    i = nextIdx
                }
                else -> {
                    val parsed = parseScalarValue(rawValue, options.stripInlineComments, options.collapseWhitespaceEscapes)
                    if (options.parseContinuations) {
                        val (continued, nextIdx) = readScalarContinuation(lines, i + 1, rawValue)
                        scalars[key] = if (continued.isNotEmpty()) "$parsed $continued" else parsed
                        i = nextIdx
                    } else {
                        scalars[key] = parsed
                        i++
                    }
                }
            }
        }
        return ParsedDocument(scalars, lists, presentKeys, body = "", hasFrontmatter = true)
    }

    fun parseScalarValue(
        raw: String,
        stripInlineComments: Boolean = true,
        collapseWhitespaceEscapes: Boolean = false,
    ): String {
        val cleaned = if (stripInlineComments) stripInlineComment(raw.trim()) else raw.trim()
        if (cleaned.length >= 2 && cleaned.startsWith('"') && cleaned.endsWith('"')) {
            return unescapeDoubleQuoted(cleaned.substring(1, cleaned.length - 1), collapseWhitespaceEscapes)
        }
        if (cleaned.length >= 2 && cleaned.startsWith('\'') && cleaned.endsWith('\'')) {
            return cleaned.substring(1, cleaned.length - 1).replace("''", "'")
        }
        return cleaned
    }

    /** Parses bracketed YAML flow lists (`[a, "b, c"]`, `[]`) or bare comma-separated lists. */
    fun parseInlineList(raw: String): List<String> {
        val trimmed = stripInlineComment(raw.trim())
        val unwrapped = if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
        if (unwrapped.isBlank()) return emptyList()
        val items = mutableListOf<String>()
        val token = StringBuilder()
        var inDouble = false
        var inSingle = false
        var i = 0
        while (i < unwrapped.length) {
            val ch = unwrapped[i]
            when {
                inDouble -> {
                    token.append(ch)
                    if (ch == '\\' && i + 1 < unwrapped.length) token.append(unwrapped[++i])
                    else if (ch == '"') inDouble = false
                }
                inSingle -> {
                    token.append(ch)
                    if (ch == '\'') {
                        if (i + 1 < unwrapped.length && unwrapped[i + 1] == '\'') token.append(unwrapped[++i])
                        else inSingle = false
                    }
                }
                ch == '"' -> { inDouble = true; token.append(ch) }
                ch == '\'' -> { inSingle = true; token.append(ch) }
                ch == ',' -> {
                    parseScalarValue(token.toString(), stripInlineComments = false).takeIf { it.isNotEmpty() }?.let { items += it }
                    token.setLength(0)
                }
                else -> token.append(ch)
            }
            i++
        }
        parseScalarValue(token.toString(), stripInlineComments = false).takeIf { it.isNotEmpty() }?.let { items += it }
        return items
    }

    fun parseBoolean(raw: String?, defaultValue: Boolean): Boolean = when (raw?.trim()?.lowercase()) {
        "true", "yes", "on", "1" -> true
        "false", "no", "off", "0" -> false
        else -> defaultValue
    }

    fun formatScalar(value: String): String {
        val needsQuotes = value.isEmpty() ||
            value.first() in YAML_SPECIAL_PREFIX ||
            value.startsWith(' ') || value.endsWith(' ') ||
            value.any { it == ':' || it == '#' || it == '\\' || it == '\n' || it == '\r' || it == '\t' || it == '"' || it == '\'' }
        return if (!needsQuotes) value else "\"${escapeDoubleQuoted(value)}\""
    }

    fun formatInlineList(items: List<String>): String =
        items.joinToString(prefix = "[", postfix = "]", separator = ", ") { item ->
            if (item.any { it == ',' || it == '[' || it == ']' || it == '{' || it == '}' }) {
                "\"${escapeDoubleQuoted(item)}\""
            } else {
                formatScalar(item)
            }
        }

    private fun escapeDoubleQuoted(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
    }

    private fun findClosingDelimiter(lines: List<String>, acceptDotDelimiter: Boolean): Int {
        for (i in 1 until lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed == "---" || (acceptDotDelimiter && trimmed == "...")) return i
        }
        return -1
    }

    private fun readBlockScalar(lines: List<String>, startIndex: Int, header: String): Pair<String, Int> {
        val folded = header.startsWith(">")
        val collected = mutableListOf<String>()
        var idx = startIndex
        while (idx < lines.size) {
            val cur = lines[idx]
            if (cur.trim().isEmpty()) { collected += ""; idx++ }
            else if (cur.first().isWhitespace()) { collected += cur; idx++ }
            else break
        }
        val minIndent = collected.filter { it.isNotBlank() }
            .minOfOrNull { line -> line.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0) } ?: 0
        val trimmedEnd = collected.map { if (it.length >= minIndent) it.substring(minIndent) else "" }
            .dropLastWhile { it.isEmpty() }
        val joined = if (folded) foldYamlLines(trimmedEnd) else trimmedEnd.joinToString("\n")
        return joined.trim() to idx
    }

    private fun foldYamlLines(lines: List<String>): String = buildString {
        for (line in lines) {
            if (line.isEmpty()) append('\n')
            else {
                if (isNotEmpty() && last() != '\n') append(' ')
                append(line.trim())
            }
        }
    }

    private fun readFollowingBlock(
        lines: List<String>,
        startIndex: Int,
        options: ParseOptions,
    ): Triple<List<String>?, String?, Int> {
        val collected = mutableListOf<String>()
        var idx = startIndex
        while (idx < lines.size) {
            val cur = lines[idx]
            val curTrim = cur.trim()
            if (curTrim.isEmpty() || curTrim.startsWith("#")) { idx++; continue }
            val isZeroIndentSeq = curTrim.startsWith("- ") || curTrim == "-"
            if (!cur.first().isWhitespace() && !(options.parseLists && isZeroIndentSeq)) break
            collected += curTrim
            idx++
        }
        if (collected.isEmpty()) return Triple(null, null, idx)
        if (collected.any { it.startsWith("- ") || it == "-" }) {
            if (!options.parseLists) return Triple(null, null, idx)
            val items = collected.filter { it.startsWith("- ") }
                .map { parseScalarValue(it.removePrefix("- ").trim(), options.stripInlineComments, options.collapseWhitespaceEscapes) }
                .filter { it.isNotEmpty() }
            return Triple(items.takeIf { it.isNotEmpty() }, null, idx)
        }
        val looksLikeMap = collected.any { KEY_VALUE_REGEX.matches(it) }
        return if (looksLikeMap || !options.parseContinuations) Triple(null, null, idx)
        else Triple(null, collected.joinToString(" "), idx)
    }

    private fun readScalarContinuation(lines: List<String>, startIndex: Int, firstRawValue: String): Pair<String, Int> {
        if (firstRawValue.startsWith('"') || firstRawValue.startsWith('\'')) return "" to startIndex
        val parts = mutableListOf<String>()
        var idx = startIndex
        while (idx < lines.size) {
            val cur = lines[idx]
            if (cur.isEmpty() || !cur.first().isWhitespace()) break
            val trimmed = cur.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) { idx++; continue }
            if (KEY_VALUE_REGEX.matches(trimmed) || trimmed.startsWith("- ")) break
            parts += stripInlineComment(trimmed)
            idx++
        }
        return parts.joinToString(" ") to idx
    }

    private fun stripInlineComment(value: String): String {
        var inDouble = false
        var inSingle = false
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            when {
                inDouble -> {
                    if (ch == '\\' && i + 1 < value.length) { i += 2; continue }
                    if (ch == '"') inDouble = false
                }
                inSingle -> {
                    if (ch == '\'') {
                        if (i + 1 < value.length && value[i + 1] == '\'') { i += 2; continue }
                        inSingle = false
                    }
                }
                ch == '"' -> inDouble = true
                ch == '\'' -> inSingle = true
                ch == '#' && i > 0 && value[i - 1].isWhitespace() -> return value.substring(0, i).trimEnd()
            }
            i++
        }
        return value.trim()
    }

    private fun unescapeDoubleQuoted(inner: String, collapseWhitespaceEscapes: Boolean): String =
        buildString(inner.length) {
            var i = 0
            while (i < inner.length) {
                val ch = inner[i]
                if (ch == '\\' && i + 1 < inner.length) {
                    when (val next = inner[i + 1]) {
                        'n' -> append(if (collapseWhitespaceEscapes) ' ' else '\n')
                        'r' -> append(if (collapseWhitespaceEscapes) ' ' else '\r')
                        't' -> append(if (collapseWhitespaceEscapes) ' ' else '\t')
                        '"' -> append('"')
                        '\\' -> append('\\')
                        else -> { if (!collapseWhitespaceEscapes) append('\\'); append(next) }
                    }
                    i += 2
                } else {
                    append(ch)
                    i++
                }
            }
        }
}
