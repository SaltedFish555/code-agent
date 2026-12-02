package com.fish.codeagent.chat.ui

/**
 * Pure Kotlin helper for `@file` workspace path autocomplete in the composer.
 */
object MentionHelper {
    private val TRAILING_MENTION_REGEX = Regex("""(?:^|\s)@([^\s@]*)$""")

    fun extractActiveQuery(input: String): String? {
        val match = TRAILING_MENTION_REGEX.find(input) ?: return null
        return match.groupValues[1]
    }

    fun filterFiles(
        allRelativeFiles: List<String>,
        query: String,
        limit: Int = 6,
    ): List<String> {
        val q = query.trim()
        if (q.isEmpty()) return allRelativeFiles.take(limit)
        val lower = q.lowercase()
        val startsWith = allRelativeFiles.filter {
            it.substringAfterLast('/').lowercase().startsWith(lower) || it.lowercase().startsWith(lower)
        }
        val startsWithSet = startsWith.toHashSet()
        val contains = allRelativeFiles.filter { path ->
            path !in startsWithSet && path.lowercase().contains(lower)
        }
        return (startsWith + contains).take(limit)
    }

    fun applySelection(input: String, relativePath: String): String {
        val match = TRAILING_MENTION_REGEX.find(input) ?: return "$input@$relativePath "
        val atPos = input.lastIndexOf('@', startIndex = match.range.last)
        if (atPos < 0) return "$input@$relativePath "
        return input.substring(0, atPos) + "@$relativePath "
    }
}
