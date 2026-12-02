package com.fish.codeagent.memory

/** Prompt block formatting (XML tag-breakout escaping & surrogate-safe UTF-8 truncation) and search scoring. */
internal object MemoryPromptAndSearch {
    private const val MAX_PROMPT_ENTRY_CHARS = 520
    private const val OMITTED_NOTE_RESERVE_BYTES = 84
    private val PROMPT_TAG_BREAKOUT_REGEX = Regex(
        """</?\s*(?:persistent_memories|system|instructions|tool_call|tool_result)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )
    private val TOKEN_SPLIT_REGEX = Regex("[\\s,，。;；:：/\\\\|()\\[\\]{}\"']+")

    fun promptPriorityComparator(): Comparator<MemoryEntry> =
        compareBy<MemoryEntry> { it.type.promptPriority }
            .thenBy { if ((it.type == MemoryType.PROJECT || it.type == MemoryType.REFERENCE) && it.scope != MemoryScope.PROJECT) 1 else 0 }
            .thenByDescending { it.updatedAt }
            .thenBy { it.name.lowercase() }

    fun buildPromptBlock(entries: List<MemoryEntry>, maxBytes: Int): String {
        val sorted = entries.sortedWith(promptPriorityComparator())
        if (sorted.isEmpty()) return ""
        val safeBudget = maxBytes.coerceAtLeast(256)
        val header = "<persistent_memories>\n"
        val footer = "</persistent_memories>"
        val headerFooterBytes = utf8Size(header) + utf8Size(footer)
        if (headerFooterBytes >= safeBudget) return ""

        val bodyBuilder = StringBuilder()
        var usedBytes = headerFooterBytes
        var includedCount = 0

        for ((index, entry) in sorted.withIndex()) {
            val reserve = if (sorted.size - index > 1) OMITTED_NOTE_RESERVE_BYTES else 0
            val formatted = formatPromptEntry(entry)
            val entryBytes = utf8Size(formatted)
            if (usedBytes + entryBytes + reserve <= safeBudget) {
                bodyBuilder.append(formatted)
                usedBytes += entryBytes
                includedCount++
                continue
            }
            val compact = formatCompactPromptEntry(entry)
            val compactBytes = utf8Size(compact)
            if (usedBytes + compactBytes + reserve <= safeBudget) {
                bodyBuilder.append(compact)
                usedBytes += compactBytes
                includedCount++
                continue
            }
            if (includedCount == 0) {
                val avail = (safeBudget - headerFooterBytes - OMITTED_NOTE_RESERVE_BYTES).coerceAtLeast(48)
                val clipped = truncateUtf8(compact.trimEnd(), avail) + "\n"
                bodyBuilder.append(clipped)
                usedBytes += utf8Size(clipped)
                includedCount++
            }
            break
        }

        val omitted = sorted.size - includedCount
        if (omitted > 0) {
            val note = "... (+$omitted more memories; call `memory(action=\"search\")` to retrieve details)\n"
            if (usedBytes + utf8Size(note) <= safeBudget) bodyBuilder.append(note)
        }
        return header + bodyBuilder + footer
    }

    fun computeKeywordScore(entry: MemoryEntry, fullQuery: String, tokens: List<String>): Int {
        val nameLower = entry.name.lowercase()
        val slugLower = MemoryFrontmatterCodec.stripMdExtension(entry.fileName).lowercase()
        val descLower = entry.description.lowercase()
        val contentLower = entry.content.lowercase()
        val typeMeta = "${entry.type.id} ${entry.type.displayName.lowercase()} ${entry.scope.id} ${entry.scope.displayName.lowercase()}"

        var score = when {
            nameLower == fullQuery || slugLower == fullQuery -> 140
            fullQuery in nameLower || fullQuery in slugLower -> 90
            else -> 0
        }
        if (fullQuery in descLower) score += 55
        if (fullQuery in contentLower) score += 30
        for (token in tokens) {
            score += when {
                nameLower == token || slugLower == token -> 45
                token in nameLower || token in slugLower -> 28
                else -> 0
            }
            if (token in descLower) score += 18
            if (token in contentLower) score += 10
            if (token in typeMeta) score += 12
        }
        return score
    }

    fun tokenizeQuery(normalizedQuery: String): List<String> =
        normalizedQuery.split(TOKEN_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun escapePromptXmlTags(text: String): String =
        PROMPT_TAG_BREAKOUT_REGEX.replace(text) { it.value.replace("<", "&lt;").replace(">", "&gt;") }

    fun utf8Size(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    /** Truncates [text] to at most [maxBytes] UTF-8 bytes without ever splitting UTF-16 surrogate pairs. */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        if (utf8Size(text) <= maxBytes) return text
        val suffix = "..."
        val limit = (maxBytes - utf8Size(suffix)).coerceAtLeast(0)
        val sb = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val cpBytes = when {
                cp <= 0x7F -> 1
                cp <= 0x7FF -> 2
                cp <= 0xFFFF -> 3
                else -> 4
            }
            if (bytes + cpBytes > limit) break
            sb.appendCodePoint(cp)
            bytes += cpBytes
            i += Character.charCount(cp)
        }
        return sb.toString().trimEnd() + suffix
    }

    private fun formatPromptEntry(entry: MemoryEntry): String {
        val clippedBody = escapePromptXmlTags(clipBodyForPrompt(entry.content, MAX_PROMPT_ENTRY_CHARS))
        val indentedBody = clippedBody.lines().joinToString("\n") { if (it.isBlank()) "" else "  $it" }
        return buildString {
            append(formatCompactPromptEntry(entry))
            if (indentedBody.isNotBlank()) append(indentedBody).append('\n')
        }
    }

    private fun formatCompactPromptEntry(entry: MemoryEntry): String =
        "- [${entry.type.id}|${entry.scope.id}] ${escapePromptXmlTags(entry.name)} (id: ${entry.id}) — ${escapePromptXmlTags(entry.description)}\n"

    private fun clipBodyForPrompt(body: String, maxChars: Int): String {
        val normalized = body.replace(Regex("\n{3,}"), "\n\n").trim()
        return if (normalized.length <= maxChars) normalized
        else normalized.take(maxChars).trimEnd() + "... (call memory(action=\"search\") for full content)"
    }
}
