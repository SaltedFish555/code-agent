package com.fish.codeagent.agent.tools

import kotlin.math.abs

/**
 * In-memory hunk application engine for [ApplyPatchTool] supporting exact, trailing-whitespace,
 * and trimmed-whitespace fallback matching with indentation realignment and line-hint disambiguation.
 */
internal object PatchHunkApplier {

    private data class HunkMatch(
        val startIndex: Int,
        val trimmedFallback: Boolean,
    )

    fun applyHunks(relPath: String, original: String, hunks: List<PatchHunk>): String {
        val eol = if (original.contains("\r\n")) "\r\n" else "\n"
        val (initialLines, hadTrailingNewline) = splitFileLines(original)
        val working = initialLines.toMutableList()
        var cursor = 0
        var lineDelta = 0

        for ((hunkIndex, hunk) in hunks.withIndex()) {
            val oldPattern = hunk.lines
                .filter { it.kind != HunkLineKind.ADD }
                .map { it.text }
            val newLinesRaw = hunk.lines
                .filter { it.kind != HunkLineKind.REMOVE }
                .map { it.text }
            val adjustedStartLineHint = hunk.oldStartLineHint?.let { it + lineDelta }

            if (oldPattern.isEmpty()) {
                val insertAt = resolvePureAddInsertIndex(
                    lines = working,
                    hunk = hunk,
                    adjustedStartLineHint = adjustedStartLineHint,
                    cursor = cursor,
                    relPath = relPath,
                    hunkIndex = hunkIndex,
                )
                working.addAll(insertAt, newLinesRaw)
                cursor = insertAt + newLinesRaw.size
                lineDelta += newLinesRaw.size
                continue
            }

            val searchStart = resolveSearchStart(working, hunk, cursor)
            val match = findUniqueHunkMatch(
                lines = working,
                oldPattern = oldPattern,
                searchStart = searchStart,
                oldStartLineHint = adjustedStartLineHint,
                preferEndOfFile = hunk.isEndOfFile,
                relPath = relPath,
                hunkIndex = hunkIndex,
            )

            val replacement = if (match.trimmedFallback) {
                buildTrimmedAlignedReplacement(
                    matchedOriginal = working.subList(match.startIndex, match.startIndex + oldPattern.size),
                    hunkLines = hunk.lines,
                )
            } else {
                newLinesRaw
            }

            repeat(oldPattern.size) { working.removeAt(match.startIndex) }
            working.addAll(match.startIndex, replacement)
            cursor = match.startIndex + replacement.size
            lineDelta += replacement.size - oldPattern.size
        }

        if (working.isEmpty()) return ""
        val joined = working.joinToString(eol)
        val shouldEndWithNewline = hadTrailingNewline || original.isEmpty()
        return if (shouldEndWithNewline) joined + eol else joined
    }

    private fun resolvePureAddInsertIndex(
        lines: List<String>,
        hunk: PatchHunk,
        adjustedStartLineHint: Int?,
        cursor: Int,
        relPath: String,
        hunkIndex: Int,
    ): Int {
        if (lines.isEmpty()) return 0
        if (hunk.isEndOfFile) return lines.size
        if (hunk.headerContext.isNotBlank()) {
            val anchor = findUniqueContextAnchor(lines, hunk.headerContext, cursor)
            if (anchor != null) return anchor + 1
        }
        if (adjustedStartLineHint != null) {
            // In unified diff, `@@ -N,0 +M,K @@` inserts AFTER 1-based original line N,
            // which sits at 0-based index `N + lineDelta` in the mutated working buffer.
            return adjustedStartLineHint.coerceIn(0, lines.size)
        }
        throw IllegalArgumentException(
            "Hunk #${hunkIndex + 1} in '$relPath' has only added lines without context or end-of-file marker.",
        )
    }

    private fun resolveSearchStart(lines: List<String>, hunk: PatchHunk, cursor: Int): Int {
        if (hunk.headerContext.isNotBlank()) {
            val anchor = findUniqueContextAnchor(lines, hunk.headerContext, cursor)
            if (anchor != null) return (anchor + 1).coerceIn(0, lines.size)
        }
        return cursor.coerceIn(0, lines.size)
    }

    private fun findUniqueContextAnchor(lines: List<String>, context: String, fromIndex: Int): Int? {
        val safeFrom = fromIndex.coerceIn(0, lines.size)
        val exact = (safeFrom until lines.size).filter { lines[it] == context }
        if (exact.size == 1) return exact.first()
        val trimmedTarget = context.trim()
        val trimmed = (safeFrom until lines.size).filter { lines[it].trim() == trimmedTarget }
        if (trimmed.size == 1) return trimmed.first()
        return null
    }

    private fun findUniqueHunkMatch(
        lines: List<String>,
        oldPattern: List<String>,
        searchStart: Int,
        oldStartLineHint: Int?,
        preferEndOfFile: Boolean,
        relPath: String,
        hunkIndex: Int,
    ): HunkMatch {
        if (preferEndOfFile && lines.size >= oldPattern.size) {
            val eofStart = lines.size - oldPattern.size
            if (matchesAt(lines, oldPattern, eofStart) { a, b -> a == b }) {
                return HunkMatch(eofStart, trimmedFallback = false)
            }
            if (matchesAt(lines, oldPattern, eofStart) { a, b -> a.trimEnd() == b.trimEnd() }) {
                return HunkMatch(eofStart, trimmedFallback = false)
            }
            if (matchesAt(lines, oldPattern, eofStart) { a, b -> a.trim() == b.trim() }) {
                return HunkMatch(eofStart, trimmedFallback = true)
            }
        }

        val ranges = if (searchStart > 0) listOf(searchStart, 0) else listOf(0)
        for (start in ranges) {
            val exact = findMatchIndices(lines, oldPattern, start) { a, b -> a == b }
            pickUniqueOrHinted(exact, oldStartLineHint)?.let { return HunkMatch(it, trimmedFallback = false) }
            if (exact.size > 1) {
                throw IllegalArgumentException(
                    "Hunk #${hunkIndex + 1} in '$relPath' matched ${exact.size} locations (lines ${exact.joinToString(", ") { (it + 1).toString() }}). Add more surrounding context.",
                )
            }

            val rstrip = findMatchIndices(lines, oldPattern, start) { a, b -> a.trimEnd() == b.trimEnd() }
            pickUniqueOrHinted(rstrip, oldStartLineHint)?.let { return HunkMatch(it, trimmedFallback = false) }
            if (rstrip.size > 1) {
                throw IllegalArgumentException(
                    "Hunk #${hunkIndex + 1} in '$relPath' matched ${rstrip.size} locations (lines ${rstrip.joinToString(", ") { (it + 1).toString() }}). Add more surrounding context.",
                )
            }

            val trimmed = findMatchIndices(lines, oldPattern, start) { a, b -> a.trim() == b.trim() }
            pickUniqueOrHinted(trimmed, oldStartLineHint)?.let { return HunkMatch(it, trimmedFallback = true) }
            if (trimmed.size > 1) {
                throw IllegalArgumentException(
                    "Hunk #${hunkIndex + 1} in '$relPath' matched ${trimmed.size} locations via trimmed whitespace (lines ${trimmed.joinToString(", ") { (it + 1).toString() }}). Add more surrounding context.",
                )
            }
        }

        val expectedPreview = oldPattern.take(3).joinToString(" | ") { it.trim().take(50) }
        val closestHint = EditFileMatcher.formatClosestMatchHint(lines, oldPattern)
        throw IllegalArgumentException(
            "Hunk #${hunkIndex + 1} failed to match in '$relPath' (expected: '$expectedPreview').$closestHint",
        )
    }

    private fun pickUniqueOrHinted(matches: List<Int>, oldStartLineHint: Int?): Int? {
        if (matches.isEmpty()) return null
        if (matches.size == 1) return matches[0]
        if (oldStartLineHint == null || oldStartLineHint <= 0) return null
        val targetIdx = oldStartLineHint - 1
        val exactHint = matches.filter { it == targetIdx }
        if (exactHint.size == 1) return exactHint[0]
        val nearby = matches.filter { abs(it - targetIdx) <= HINT_PROXIMITY_LINES }
        if (nearby.size == 1) return nearby[0]
        return null
    }

    private fun findMatchIndices(
        lines: List<String>,
        pattern: List<String>,
        fromIndex: Int,
        eq: (String, String) -> Boolean,
    ): List<Int> {
        if (pattern.isEmpty() || lines.size < pattern.size) return emptyList()
        val maxStart = lines.size - pattern.size
        val result = mutableListOf<Int>()
        for (start in fromIndex.coerceAtLeast(0)..maxStart) {
            if (matchesAt(lines, pattern, start, eq)) {
                result += start
            }
        }
        return result
    }

    private fun matchesAt(
        lines: List<String>,
        pattern: List<String>,
        start: Int,
        eq: (String, String) -> Boolean,
    ): Boolean {
        for (i in pattern.indices) {
            if (!eq(lines[start + i], pattern[i])) return false
        }
        return true
    }

    private fun buildTrimmedAlignedReplacement(
        matchedOriginal: List<String>,
        hunkLines: List<HunkLine>,
    ): List<String> {
        val oldLines = hunkLines.filter { it.kind != HunkLineKind.ADD }
        val removeOrig = mutableListOf<String>()
        val removePat = mutableListOf<String>()
        oldLines.forEachIndexed { idx, hl ->
            if (hl.kind == HunkLineKind.REMOVE && hl.text.isNotBlank() && matchedOriginal[idx].isNotBlank()) {
                removeOrig += matchedOriginal[idx]
                removePat += hl.text
            }
        }
        val indentTransform = if (removeOrig.isNotEmpty()) {
            EditFileMatcher.computeIndentTransform(removeOrig, removePat)
        } else {
            EditFileMatcher.computeIndentTransform(matchedOriginal, oldLines.map { it.text })
        }
        val out = ArrayList<String>(hunkLines.size)
        var oldIdx = 0
        for (hl in hunkLines) {
            when (hl.kind) {
                HunkLineKind.CONTEXT -> {
                    out += matchedOriginal[oldIdx]
                    oldIdx++
                }
                HunkLineKind.REMOVE -> {
                    oldIdx++
                }
                HunkLineKind.ADD -> {
                    out += indentTransform.reindent(hl.text)
                }
            }
        }
        return out
    }

    private fun splitFileLines(content: String): Pair<List<String>, Boolean> {
        if (content.isEmpty()) return emptyList<String>() to false
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
        val hasTrailing = normalized.endsWith("\n")
        val body = if (hasTrailing) normalized.removeSuffix("\n") else normalized
        return body.split('\n') to hasTrailing
    }

    private const val HINT_PROXIMITY_LINES = 5
}
