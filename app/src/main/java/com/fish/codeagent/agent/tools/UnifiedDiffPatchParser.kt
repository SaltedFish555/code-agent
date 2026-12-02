package com.fish.codeagent.agent.tools

/**
 * Fallback parser for standard unified diffs (`--- a/path` / `+++ b/path` / `diff --git ...`)
 * invoked by [ApplyPatchParser] when input does not use the Codex `*** Begin Patch` envelope.
 */
internal object UnifiedDiffPatchParser {
    private const val NO_NEWLINE_MARKER = "\\ No newline at end of file"

    fun looksLikeUnifiedDiff(lines: List<String>): Boolean {
        for (i in lines.indices) {
            if (lines[i].startsWith("diff --git ")) return true
            if (lines[i].startsWith("--- ") && i + 1 < lines.size && lines[i + 1].startsWith("+++ ")) {
                return true
            }
        }
        return false
    }

    fun parse(lines: List<String>): List<PatchOperation> {
        val ops = mutableListOf<PatchOperation>()
        var i = 0
        var pendingGitOld: String? = null
        var pendingGitNew: String? = null
        var pendingRenameFrom: String? = null
        var pendingRenameTo: String? = null
        var pendingNewFile = false
        var pendingDeletedFile = false

        fun flushMetadataOnlyOp() {
            val from = pendingRenameFrom
            val to = pendingRenameTo
            val newPath = pendingGitNew
            val oldPath = pendingGitOld
            if (from != null && to != null) {
                ops += PatchOperation.UpdateFile(path = from, moveTo = to, hunks = emptyList())
            } else if (pendingNewFile && newPath != null) {
                ops += PatchOperation.AddFile(path = newPath, content = "")
            } else if (pendingDeletedFile && oldPath != null) {
                ops += PatchOperation.DeleteFile(path = oldPath)
            }
            pendingGitOld = null
            pendingGitNew = null
            pendingRenameFrom = null
            pendingRenameTo = null
            pendingNewFile = false
            pendingDeletedFile = false
        }

        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("diff --git ") -> {
                    flushMetadataOnlyOp()
                    val pair = parseDiffGitPaths(line)
                    pendingGitOld = pair?.first
                    pendingGitNew = pair?.second
                    i++
                }
                line.startsWith("rename from ") -> {
                    pendingRenameFrom = cleanDiffPath(line.removePrefix("rename from "))
                    i++
                }
                line.startsWith("rename to ") -> {
                    pendingRenameTo = cleanDiffPath(line.removePrefix("rename to "))
                    i++
                }
                line.startsWith("new file mode ") -> {
                    pendingNewFile = true
                    i++
                }
                line.startsWith("deleted file mode ") -> {
                    pendingDeletedFile = true
                    i++
                }
                line.startsWith("--- ") && i + 1 < lines.size && lines[i + 1].startsWith("+++ ") -> {
                    val rawOld = cleanDiffPath(line.removePrefix("--- "))
                    val rawNew = cleanDiffPath(lines[i + 1].removePrefix("+++ "))
                    val (oldPath, newPath) = normalizeUnifiedPathPair(rawOld, rawNew)
                    pendingGitOld = null
                    pendingGitNew = null
                    pendingRenameFrom = null
                    pendingRenameTo = null
                    pendingNewFile = false
                    pendingDeletedFile = false
                    i += 2

                    val (hunks, nextIdx) = parseUnifiedHunks(lines, i, newPath ?: oldPath ?: "unknown")
                    i = nextIdx

                    when {
                        oldPath == null && newPath != null -> {
                            val hasNonAdd = hunks.any { h -> h.lines.any { it.kind != HunkLineKind.ADD } }
                            if (hasNonAdd) {
                                throw PatchParseException("Unified diff Add File '$newPath' contains non-addition lines.")
                            }
                            val addedLines = hunks.flatMap { h -> h.lines.map { it.text } }
                            val content = if (addedLines.isEmpty()) "" else addedLines.joinToString("\n") + "\n"
                            ops += PatchOperation.AddFile(path = newPath, content = content)
                        }
                        oldPath != null && newPath == null -> {
                            ops += PatchOperation.DeleteFile(path = oldPath)
                        }
                        oldPath != null && newPath != null -> {
                            val moveTo = if (newPath != oldPath) newPath else null
                            if (hunks.isEmpty() && moveTo == null) {
                                throw PatchParseException("Unified diff for '$oldPath' has no hunks.")
                            }
                            ops += PatchOperation.UpdateFile(path = oldPath, moveTo = moveTo, hunks = hunks)
                        }
                        else -> throw PatchParseException("Unified diff header has /dev/null for both source and target.")
                    }
                }
                else -> i++
            }
        }
        flushMetadataOnlyOp()

        if (ops.isEmpty()) {
            throw PatchParseException("No valid file diffs found in unified diff input.")
        }
        return ops
    }

    private fun parseUnifiedHunks(
        lines: List<String>,
        startIndex: Int,
        displayPath: String,
    ): Pair<List<PatchHunk>, Int> {
        val hunks = mutableListOf<PatchHunk>()
        var i = startIndex
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("diff --git ")) break
            if (line.startsWith("--- ") && i + 1 < lines.size && lines[i + 1].startsWith("+++ ")) break
            if (line.isBlank()) {
                i++
                continue
            }
            val headerMatch = ApplyPatchParser.UNIFIED_HUNK_HEADER.matchEntire(line.trim())
                ?: throw PatchParseException("Line ${i + 1}: Expected unified diff '@@ -a,b +c,d @@' header for '$displayPath', got: '${line.take(60)}'")
            val oldStart = headerMatch.groupValues[1].toIntOrNull()
            var oldRemaining = headerMatch.groupValues[2].toIntOrNull() ?: 1
            var newRemaining = headerMatch.groupValues[4].toIntOrNull() ?: 1
            val headerContext = headerMatch.groupValues[5].trim()
            i++

            val hunkLines = mutableListOf<HunkLine>()
            while (i < lines.size) {
                val cur = lines[i]
                if (cur.startsWith("diff --git ")) break
                if (cur.startsWith("@@ ")) break
                if (isNextUnifiedFileHeader(lines, i, oldRemaining, newRemaining)) break
                when {
                    cur.trim() == NO_NEWLINE_MARKER -> i++
                    cur.startsWith(" ") -> {
                        hunkLines += HunkLine(HunkLineKind.CONTEXT, cur.substring(1))
                        oldRemaining--
                        newRemaining--
                        i++
                    }
                    cur.startsWith("-") -> {
                        hunkLines += HunkLine(HunkLineKind.REMOVE, cur.substring(1))
                        oldRemaining--
                        i++
                    }
                    cur.startsWith("+") -> {
                        hunkLines += HunkLine(HunkLineKind.ADD, cur.substring(1))
                        newRemaining--
                        i++
                    }
                    cur.isEmpty() -> {
                        if (oldRemaining <= 0 && newRemaining <= 0) {
                            i++
                            break
                        }
                        hunkLines += HunkLine(HunkLineKind.CONTEXT, "")
                        oldRemaining--
                        newRemaining--
                        i++
                    }
                    else -> {
                        if (oldRemaining <= 0 && newRemaining <= 0) break
                        throw PatchParseException(
                            "Line ${i + 1}: Invalid unified diff hunk line in '$displayPath': '${cur.take(60)}'",
                        )
                    }
                }
            }
            if (hunkLines.isNotEmpty()) {
                hunks += PatchHunk(
                    headerContext = headerContext,
                    lines = hunkLines,
                    oldStartLineHint = oldStart,
                )
            }
        }
        return hunks to i
    }

    private fun isNextUnifiedFileHeader(
        lines: List<String>,
        idx: Int,
        oldRemaining: Int,
        newRemaining: Int,
    ): Boolean {
        if (idx + 1 >= lines.size) return false
        val cur = lines[idx]
        val next = lines[idx + 1]
        if (!cur.startsWith("--- ") || !next.startsWith("+++ ")) return false
        if (oldRemaining <= 0 && newRemaining <= 0) return true
        val oldRaw = cleanDiffPath(cur.removePrefix("--- "))
        val newRaw = cleanDiffPath(next.removePrefix("+++ "))
        return oldRaw == "/dev/null" ||
            newRaw == "/dev/null" ||
            (oldRaw.startsWith("a/") && newRaw.startsWith("b/"))
    }

    private fun cleanDiffPath(raw: String): String {
        val withoutTimestamp = raw.substringBefore('\t').trim()
        return if (withoutTimestamp.length >= 2 && withoutTimestamp.startsWith("\"") && withoutTimestamp.endsWith("\"")) {
            unescapeQuotedPath(withoutTimestamp.substring(1, withoutTimestamp.length - 1))
        } else {
            withoutTimestamp
        }
    }

    private fun unescapeQuotedPath(inner: String): String {
        val sb = StringBuilder(inner.length)
        var i = 0
        while (i < inner.length) {
            val ch = inner[i]
            if (ch == '\\' && i + 1 < inner.length) {
                val next = inner[i + 1]
                when (next) {
                    '"', '\\' -> {
                        sb.append(next)
                        i += 2
                    }
                    't' -> {
                        sb.append('\t')
                        i += 2
                    }
                    'n' -> {
                        sb.append('\n')
                        i += 2
                    }
                    else -> {
                        sb.append(ch)
                        i++
                    }
                }
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun normalizeUnifiedPathPair(rawOld: String, rawNew: String): Pair<String?, String?> {
        val oldIsNull = rawOld == "/dev/null"
        val newIsNull = rawNew == "/dev/null"
        if (oldIsNull && newIsNull) return null to null
        if (oldIsNull) {
            val cleanedNew = rawNew.removePrefix("b/").removePrefix("./")
            return null to cleanedNew.takeIf { it.isNotBlank() }
        }
        if (newIsNull) {
            val cleanedOld = rawOld.removePrefix("a/").removePrefix("./")
            return cleanedOld.takeIf { it.isNotBlank() } to null
        }
        val stripGitPrefixes = rawOld.startsWith("a/") && rawNew.startsWith("b/")
        val oldPath = (if (stripGitPrefixes) rawOld.removePrefix("a/") else rawOld).removePrefix("./")
        val newPath = (if (stripGitPrefixes) rawNew.removePrefix("b/") else rawNew).removePrefix("./")
        return oldPath.takeIf { it.isNotBlank() } to newPath.takeIf { it.isNotBlank() }
    }

    private fun parseDiffGitPaths(line: String): Pair<String, String>? {
        val body = line.removePrefix("diff --git ").trim()
        val tokens = splitGitDiffTokens(body)
        if (tokens.size != 2) return null
        val oldP = cleanDiffPath(tokens[0]).removePrefix("a/").removePrefix("./")
        val newP = cleanDiffPath(tokens[1]).removePrefix("b/").removePrefix("./")
        if (oldP.isBlank() || newP.isBlank()) return null
        return oldP to newP
    }

    private fun splitGitDiffTokens(body: String): List<String> {
        val tokens = mutableListOf<String>()
        val cur = StringBuilder()
        var inQuotes = false
        var escaped = false
        for (ch in body) {
            when {
                escaped -> {
                    cur.append(ch)
                    escaped = false
                }
                ch == '\\' && inQuotes -> {
                    cur.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    cur.append(ch)
                    inQuotes = !inQuotes
                }
                ch == ' ' && !inQuotes -> {
                    if (cur.isNotEmpty()) {
                        tokens += cur.toString()
                        cur.setLength(0)
                    }
                }
                else -> cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) tokens += cur.toString()
        return tokens
    }
}
