package com.fish.codeagent.agent.tools

/**
 * OpenCode-style layered text replacement engine for `edit_file`:
 * - Tier 1: Exact substring match (preserves 100% legacy behavior).
 * - Tier 2: Line-ending normalized (CRLF/LF) exact match, preserving file EOL style.
 * - Tier 3: Line-trimmed whitespace-tolerant match preserving original indentation alignment.
 * All tiers strictly enforce uniqueness unless `replaceAll = true`, and report closest matching
 * line numbers/snippets on failure so the model can self-correct without guessing.
 */
internal object EditFileMatcher {

    data class IndentTransform(
        val origBase: String,
        val patternBase: String,
    ) {
        fun reindent(line: String): String {
            if (line.isBlank()) return ""
            if (origBase == patternBase) return line
            if (patternBase.isEmpty()) return origBase + line
            if (line.startsWith(patternBase)) {
                return origBase + line.substring(patternBase.length)
            }
            if (origBase.startsWith(patternBase)) {
                return origBase.removePrefix(patternBase) + line
            }
            if (patternBase.startsWith(origBase)) {
                val strip = patternBase.removePrefix(origBase)
                return if (line.startsWith(strip)) line.removePrefix(strip) else line
            }
            val leadLen = leadingWhitespace(line).length
            return if (leadLen >= patternBase.length) {
                origBase + line.substring(patternBase.length)
            } else {
                origBase + line.trimStart()
            }
        }
    }

    private data class IndexedLine(
        val startOffset: Int,
        val endOffset: Int,
        val endWithEolOffset: Int,
        val text: String,
    )

    fun replace(
        source: String,
        oldText: String,
        newText: String,
        replaceAll: Boolean,
    ): Result<String> {
        if (oldText.isEmpty()) {
            return Result.failure(IllegalArgumentException("old_text cannot be empty"))
        }

        // Tier 1: Exact substring match.
        val exactCount = countOccurrences(source, oldText)
        if (exactCount > 1 && !replaceAll) {
            return Result.failure(
                IllegalArgumentException(
                    "old_text matched $exactCount times. Include more surrounding lines for uniqueness, or set replace_all=true.",
                ),
            )
        }
        if (exactCount >= 1) {
            val updated = if (replaceAll) source.replace(oldText, newText) else source.replaceFirst(oldText, newText)
            return Result.success(updated)
        }

        val sourceEol = if (source.contains("\r\n")) "\r\n" else "\n"

        // Tier 2: CRLF / LF normalized exact match.
        val tier2 = tryNormalizedEolReplace(source, oldText, newText, sourceEol, replaceAll)
        if (tier2 != null) return tier2

        // Tier 3: Line-trimmed whitespace-tolerant match preserving original indentation alignment.
        val indexedLines = indexLines(source)
        val normOld = normalizeNewlines(oldText)
        val normNew = normalizeNewlines(newText)
        val trimmedOld = if (normOld.endsWith("\n")) normOld.removeSuffix("\n") else normOld
        val trimmedNew = if (normOld.endsWith("\n") && normNew.endsWith("\n")) {
            normNew.removeSuffix("\n")
        } else {
            normNew
        }
        val oldLines = trimmedOld.split('\n')
        val newLines = trimmedNew.split('\n')

        val allLineMatches = findTrimmedLineMatches(indexedLines, oldLines)
        if (allLineMatches.size > 1 && !replaceAll) {
            val lineNums = allLineMatches.joinToString(", ") { (it + 1).toString() }
            return Result.failure(
                IllegalArgumentException(
                    "old_text matched ${allLineMatches.size} times (whitespace-tolerant match at lines $lineNums). Include more surrounding lines for uniqueness, or set replace_all=true.",
                ),
            )
        }
        if (allLineMatches.isNotEmpty()) {
            val selected = if (replaceAll) {
                selectNonOverlapping(allLineMatches, oldLines.size)
            } else {
                listOf(allLineMatches.first())
            }
            val isLineDeletion = normNew.isEmpty()
            val sb = StringBuilder(source)
            for (startLine in selected.asReversed()) {
                val endLine = startLine + oldLines.size - 1
                if (isLineDeletion) {
                    val delStart = indexedLines[startLine].startOffset
                    val delEnd = indexedLines[endLine].endWithEolOffset
                    if (delEnd > indexedLines[endLine].endOffset) {
                        sb.replace(delStart, delEnd, "")
                    } else if (startLine > 0) {
                        // Deleting the final line without trailing newline: also drop preceding line's EOL.
                        sb.replace(indexedLines[startLine - 1].endOffset, delEnd, "")
                    } else {
                        sb.replace(delStart, delEnd, "")
                    }
                    continue
                }
                val matchedOriginal = (startLine..endLine).map { indexedLines[it].text }
                val transform = computeIndentTransform(matchedOriginal, oldLines)
                val replacement = newLines.joinToString(sourceEol) { transform.reindent(it) }
                sb.replace(indexedLines[startLine].startOffset, indexedLines[endLine].endOffset, replacement)
            }
            return Result.success(sb.toString())
        }

        // Not found in any tier: provide closest matching snippet for fast self-correction.
        val hint = formatClosestMatchHint(indexedLines.map { it.text }, oldLines)
        return Result.failure(
            IllegalArgumentException(
                "old_text not found in file.$hint Read the file again and provide exact matching lines.",
            ),
        )
    }

    fun computeIndentTransform(
        matchedOriginal: List<String>,
        patternLines: List<String>,
    ): IndentTransform {
        var bestIdx = -1
        var bestPatIndentLen = Int.MAX_VALUE
        val count = minOf(matchedOriginal.size, patternLines.size)
        for (i in 0 until count) {
            if (patternLines[i].isBlank() || matchedOriginal[i].isBlank()) continue
            val patLen = leadingWhitespace(patternLines[i]).length
            if (patLen < bestPatIndentLen) {
                bestPatIndentLen = patLen
                bestIdx = i
            }
        }
        if (bestIdx < 0) return IndentTransform("", "")
        return IndentTransform(
            origBase = leadingWhitespace(matchedOriginal[bestIdx]),
            patternBase = leadingWhitespace(patternLines[bestIdx]),
        )
    }

    fun formatClosestMatchHint(sourceLines: List<String>, patternLines: List<String>): String {
        if (sourceLines.isEmpty() || patternLines.isEmpty()) return ""
        val nonBlankPattern = patternLines.filter { it.isNotBlank() }
        if (nonBlankPattern.isEmpty()) return ""

        val winLen = patternLines.size.coerceIn(1, sourceLines.size)
        val maxStart = sourceLines.size - winLen
        val candidateStarts: Sequence<Int> = if (sourceLines.size <= 1500) {
            (0..maxStart).asSequence()
        } else {
            val anchorTokens = tokenize(nonBlankPattern.first())
            val anchors = sourceLines.indices.filter { idx ->
                val lineTokens = tokenize(sourceLines[idx])
                anchorTokens.isNotEmpty() && anchorTokens.any { it in lineTokens }
            }
            anchors.asSequence()
                .map { it.coerceIn(0, maxStart) }
                .distinct()
                .take(400)
        }

        var bestStart = -1
        var bestScore = 0.0
        for (start in candidateStarts) {
            var scoreSum = 0.0
            var weightCount = 0
            for (k in 0 until winLen) {
                val p = patternLines[k]
                val s = sourceLines[start + k]
                if (p.isBlank() && s.isBlank()) continue
                scoreSum += lineSimilarity(s, p)
                weightCount++
            }
            val avg = if (weightCount == 0) 0.0 else scoreSum / weightCount
            if (avg > bestScore) {
                bestScore = avg
                bestStart = start
            }
        }

        if (bestStart < 0 || bestScore < 0.25) return ""
        val snippetEnd = minOf(sourceLines.lastIndex, bestStart + minOf(winLen, MAX_HINT_LINES) - 1)
        val snippet = buildString {
            append("\nClosest match around lines ${bestStart + 1}-${snippetEnd + 1}:\n")
            for (idx in bestStart..snippetEnd) {
                val text = sourceLines[idx].let { if (it.length > 140) it.take(140) + "..." else it }
                append("${idx + 1}: $text\n")
            }
        }
        return snippet
    }

    private fun tryNormalizedEolReplace(
        source: String,
        oldText: String,
        newText: String,
        sourceEol: String,
        replaceAll: Boolean,
    ): Result<String>? {
        val (normSource, indexMap) = normalizeWithIndexMap(source)
        val normOld = normalizeNewlines(oldText)
        val matches = findSubstringIndices(normSource, normOld)
        if (matches.isEmpty()) return null
        if (matches.size > 1 && !replaceAll) {
            return Result.failure(
                IllegalArgumentException(
                    "old_text matched ${matches.size} times (after line-ending normalization). Include more surrounding lines for uniqueness, or set replace_all=true.",
                ),
            )
        }
        val formattedNew = normalizeNewlines(newText).let {
            if (sourceEol == "\r\n") it.replace("\n", "\r\n") else it
        }
        val selected = if (replaceAll) matches else listOf(matches.first())
        val sb = StringBuilder(source)
        for (normStart in selected.asReversed()) {
            val origStart = indexMap[normStart]
            val origEnd = indexMap[normStart + normOld.length]
            sb.replace(origStart, origEnd, formattedNew)
        }
        return Result.success(sb.toString())
    }

    private fun normalizeWithIndexMap(text: String): Pair<String, IntArray> {
        val sb = StringBuilder(text.length)
        val map = IntArray(text.length + 1)
        var outIdx = 0
        var i = 0
        while (i < text.length) {
            map[outIdx] = i
            if (text[i] == '\r') {
                sb.append('\n')
                outIdx++
                if (i + 1 < text.length && text[i + 1] == '\n') {
                    i += 2
                } else {
                    i++
                }
            } else {
                sb.append(text[i])
                outIdx++
                i++
            }
        }
        map[outIdx] = text.length
        return sb.toString() to map.copyOf(outIdx + 1)
    }

    private fun indexLines(source: String): List<IndexedLine> {
        if (source.isEmpty()) return emptyList()
        val lines = mutableListOf<IndexedLine>()
        var lineStart = 0
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            if (ch == '\r' || ch == '\n') {
                val lineEnd = i
                if (ch == '\r' && i + 1 < source.length && source[i + 1] == '\n') {
                    i += 2
                } else {
                    i++
                }
                lines += IndexedLine(lineStart, lineEnd, i, source.substring(lineStart, lineEnd))
                lineStart = i
            } else {
                i++
            }
        }
        if (lineStart < source.length) {
            lines += IndexedLine(lineStart, source.length, source.length, source.substring(lineStart))
        } else if (source.endsWith("\n") || source.endsWith("\r")) {
            // Trailing newline does not create an extra content line.
        }
        return lines
    }

    private fun findTrimmedLineMatches(
        sourceLines: List<IndexedLine>,
        oldLines: List<String>,
    ): List<Int> {
        if (oldLines.isEmpty() || sourceLines.size < oldLines.size) return emptyList()
        val trimmedPattern = oldLines.map { it.trim() }
        val maxStart = sourceLines.size - oldLines.size
        val matches = mutableListOf<Int>()
        for (start in 0..maxStart) {
            var allMatch = true
            for (k in trimmedPattern.indices) {
                if (sourceLines[start + k].text.trim() != trimmedPattern[k]) {
                    allMatch = false
                    break
                }
            }
            if (allMatch) matches += start
        }
        return matches
    }

    private fun selectNonOverlapping(indices: List<Int>, span: Int): List<Int> {
        val result = mutableListOf<Int>()
        var nextAllowed = 0
        for (idx in indices) {
            if (idx >= nextAllowed) {
                result += idx
                nextAllowed = idx + span
            }
        }
        return result
    }

    private fun lineSimilarity(a: String, b: String): Double {
        val ta = a.trim()
        val tb = b.trim()
        if (ta == tb) return 1.0
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        if (ta.equals(tb, ignoreCase = true)) return 0.95
        val tokensA = tokenize(ta)
        val tokensB = tokenize(tb)
        val tokenScore = diceCoefficient(tokensA, tokensB)
        val bigramScore = diceCoefficient(bigrams(ta.lowercase()), bigrams(tb.lowercase()))
        return maxOf(tokenScore, bigramScore)
    }

    private fun tokenize(text: String): Set<String> =
        text.lowercase().split(TOKEN_SPLIT_REGEX).filter { it.isNotEmpty() }.toSet()

    private fun bigrams(text: String): Set<String> {
        if (text.length < 2) return setOf(text)
        val out = HashSet<String>(text.length)
        for (i in 0 until text.length - 1) {
            out += text.substring(i, i + 2)
        }
        return out
    }

    private fun diceCoefficient(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val overlap = a.count { it in b }
        return (2.0 * overlap) / (a.size + b.size)
    }

    private fun normalizeNewlines(text: String): String =
        text.replace("\r\n", "\n").replace("\r", "\n")

    private fun leadingWhitespace(line: String): String {
        var i = 0
        while (i < line.length && (line[i] == ' ' || line[i] == '\t')) i++
        return line.substring(0, i)
    }

    private fun countOccurrences(haystack: String, needle: String): Int =
        findSubstringIndices(haystack, needle).size

    private fun findSubstringIndices(haystack: String, needle: String): List<Int> {
        if (needle.isEmpty()) return emptyList()
        val out = mutableListOf<Int>()
        var idx = 0
        while (true) {
            val found = haystack.indexOf(needle, idx)
            if (found < 0) break
            out += found
            idx = found + needle.length
        }
        return out
    }

    private val TOKEN_SPLIT_REGEX = Regex("""[^a-z0-9_]+""")
    private const val MAX_HINT_LINES = 6
}
