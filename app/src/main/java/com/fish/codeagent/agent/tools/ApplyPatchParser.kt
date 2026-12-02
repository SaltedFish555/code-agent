package com.fish.codeagent.agent.tools

enum class HunkLineKind {
    CONTEXT,
    REMOVE,
    ADD,
}

data class HunkLine(
    val kind: HunkLineKind,
    val text: String,
)

data class PatchHunk(
    val headerContext: String = "",
    val lines: List<HunkLine>,
    val isEndOfFile: Boolean = false,
    val oldStartLineHint: Int? = null,
)

sealed interface PatchOperation {
    val path: String

    data class AddFile(
        override val path: String,
        val content: String,
    ) : PatchOperation

    data class DeleteFile(
        override val path: String,
    ) : PatchOperation

    data class UpdateFile(
        override val path: String,
        val moveTo: String? = null,
        val hunks: List<PatchHunk>,
    ) : PatchOperation
}

class PatchParseException(message: String) : IllegalArgumentException(message)

/**
 * Parses official Codex `apply_patch` envelopes (`*** Begin Patch` ... `*** End Patch`)
 * and gracefully falls back to standard unified diffs via [UnifiedDiffPatchParser].
 */
object ApplyPatchParser {
    private const val BEGIN_PATCH = "*** Begin Patch"
    private const val END_PATCH = "*** End Patch"
    private const val ADD_FILE_PREFIX = "*** Add File:"
    private const val DELETE_FILE_PREFIX = "*** Delete File:"
    private const val UPDATE_FILE_PREFIX = "*** Update File:"
    private const val MOVE_TO_PREFIX = "*** Move to:"
    private const val END_OF_FILE_MARKER = "*** End of File"
    private const val NO_NEWLINE_MARKER = "\\ No newline at end of file"

    internal val UNIFIED_HUNK_HEADER = Regex("""^@@ -(\d+)(?:,(\d+))? \+(\d+)(?:,(\d+))? @@(?:\s*(.*))?$""")

    fun parse(rawInput: String): List<PatchOperation> {
        val normalized = rawInput.replace("\r\n", "\n").replace("\r", "\n")
        val cleaned = stripOuterCodeFence(normalized).trim('\n')
        if (cleaned.isBlank()) {
            throw PatchParseException("Patch input is empty.")
        }
        val lines = cleaned.split('\n')
        return if (lines.any { isEnvelopeHeader(it, BEGIN_PATCH) }) {
            parseCodexPatch(lines)
        } else if (UnifiedDiffPatchParser.looksLikeUnifiedDiff(lines)) {
            UnifiedDiffPatchParser.parse(lines)
        } else {
            throw PatchParseException(
                "Invalid patch format: expected '$BEGIN_PATCH' ... '$END_PATCH' envelope or standard unified diff ('--- '/'+++ ').",
            )
        }
    }

    private fun parseCodexPatch(allLines: List<String>): List<PatchOperation> {
        val startIdx = allLines.indexOfFirst { isEnvelopeHeader(it, BEGIN_PATCH) }
        val endIdx = allLines.indexOfLast { isEnvelopeHeader(it, END_PATCH) }
        if (startIdx < 0) {
            throw PatchParseException("Missing '$BEGIN_PATCH' header.")
        }
        if (endIdx <= startIdx) {
            throw PatchParseException("Missing '$END_PATCH' footer after '$BEGIN_PATCH'.")
        }

        val ops = mutableListOf<PatchOperation>()
        var i = startIdx + 1
        while (i < endIdx) {
            val line = allLines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                i++
                continue
            }
            when {
                !isHunkBodyPrefix(line) && line.trimEnd().startsWith(ADD_FILE_PREFIX) -> {
                    val path = line.trimEnd().removePrefix(ADD_FILE_PREFIX).trim()
                    requireNonBlankPath(path, i + 1)
                    i++
                    val addedLines = mutableListOf<String>()
                    var omitTrailingNewline = false
                    while (i < endIdx && !isCodexSectionHeader(allLines[i])) {
                        val bodyLine = allLines[i]
                        when {
                            bodyLine.startsWith("+") -> {
                                addedLines += bodyLine.substring(1)
                                omitTrailingNewline = false
                            }
                            bodyLine.trim() == NO_NEWLINE_MARKER -> {
                                omitTrailingNewline = true
                            }
                            bodyLine.isEmpty() && i + 1 <= endIdx && (i + 1 == endIdx || isCodexSectionHeader(allLines[i + 1])) -> {
                                // Ignore trailing blank separator line before next section/end.
                            }
                            else -> throw PatchParseException(
                                "Line ${i + 1}: Add File '$path' expects '+' prefixed lines, got: '${bodyLine.take(60)}'",
                            )
                        }
                        i++
                    }
                    val content = when {
                        addedLines.isEmpty() -> ""
                        omitTrailingNewline -> addedLines.joinToString("\n")
                        else -> addedLines.joinToString("\n") + "\n"
                    }
                    ops += PatchOperation.AddFile(path = path, content = content)
                }

                !isHunkBodyPrefix(line) && line.trimEnd().startsWith(DELETE_FILE_PREFIX) -> {
                    val path = line.trimEnd().removePrefix(DELETE_FILE_PREFIX).trim()
                    requireNonBlankPath(path, i + 1)
                    i++
                    while (i < endIdx && allLines[i].isBlank()) i++
                    if (i < endIdx && !isCodexSectionHeader(allLines[i])) {
                        throw PatchParseException(
                            "Line ${i + 1}: Unexpected content inside Delete File '$path': '${allLines[i].take(60)}'",
                        )
                    }
                    ops += PatchOperation.DeleteFile(path = path)
                }

                !isHunkBodyPrefix(line) && line.trimEnd().startsWith(UPDATE_FILE_PREFIX) -> {
                    val path = line.trimEnd().removePrefix(UPDATE_FILE_PREFIX).trim()
                    requireNonBlankPath(path, i + 1)
                    i++
                    var moveTo: String? = null
                    if (i < endIdx && !isHunkBodyPrefix(allLines[i]) && allLines[i].trimEnd().startsWith(MOVE_TO_PREFIX)) {
                        moveTo = allLines[i].trimEnd().removePrefix(MOVE_TO_PREFIX).trim()
                        requireNonBlankPath(moveTo, i + 1)
                        i++
                    }
                    val (hunks, nextIndex) = parseCodexHunks(allLines, i, endIdx, path)
                    i = nextIndex
                    if (hunks.isEmpty() && moveTo == null) {
                        throw PatchParseException("Update File '$path' must contain at least one hunk or a '$MOVE_TO_PREFIX' directive.")
                    }
                    ops += PatchOperation.UpdateFile(path = path, moveTo = moveTo, hunks = hunks)
                }

                else -> throw PatchParseException(
                    "Line ${i + 1}: Unexpected directive '${trimmed.take(60)}' inside patch envelope.",
                )
            }
        }

        if (ops.isEmpty()) {
            throw PatchParseException("Patch contains no file operations.")
        }
        return ops
    }

    private fun parseCodexHunks(
        lines: List<String>,
        startIndex: Int,
        endIdx: Int,
        path: String,
    ): Pair<List<PatchHunk>, Int> {
        val hunks = mutableListOf<PatchHunk>()
        var i = startIndex

        while (i < endIdx && !isCodexSectionHeader(lines[i])) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.isEmpty() && hunks.isEmpty()) {
                i++
                continue
            }

            var headerContext = ""
            var oldStartHint: Int? = null
            if (line.startsWith("@@")) {
                val unifiedMatch = UNIFIED_HUNK_HEADER.matchEntire(trimmed)
                if (unifiedMatch != null) {
                    oldStartHint = unifiedMatch.groupValues[1].toIntOrNull()
                    headerContext = unifiedMatch.groupValues[5].trim()
                } else {
                    headerContext = line.removePrefix("@@").trim()
                }
                i++
            } else if (hunks.isNotEmpty() || !isHunkBodyPrefix(line)) {
                throw PatchParseException(
                    "Line ${i + 1}: Expected '@@' hunk header for '$path', got: '${line.take(60)}'",
                )
            }

            val hunkLines = mutableListOf<HunkLine>()
            val isImplicitBlank = mutableListOf<Boolean>()
            var isEof = false
            while (i < endIdx && !isCodexSectionHeader(lines[i]) && !lines[i].startsWith("@@")) {
                val cur = lines[i]
                when {
                    !isHunkBodyPrefix(cur) && cur.trimEnd() == END_OF_FILE_MARKER -> {
                        isEof = true
                        i++
                        break
                    }
                    cur.trim() == NO_NEWLINE_MARKER -> {
                        i++
                    }
                    cur.startsWith(" ") -> {
                        hunkLines += HunkLine(HunkLineKind.CONTEXT, cur.substring(1))
                        isImplicitBlank += false
                        i++
                    }
                    cur.startsWith("-") -> {
                        hunkLines += HunkLine(HunkLineKind.REMOVE, cur.substring(1))
                        isImplicitBlank += false
                        i++
                    }
                    cur.startsWith("+") -> {
                        hunkLines += HunkLine(HunkLineKind.ADD, cur.substring(1))
                        isImplicitBlank += false
                        i++
                    }
                    cur.isEmpty() -> {
                        // Models frequently emit empty lines instead of single-space context lines.
                        hunkLines += HunkLine(HunkLineKind.CONTEXT, "")
                        isImplicitBlank += true
                        i++
                    }
                    else -> throw PatchParseException(
                        "Line ${i + 1}: Invalid hunk line in '$path' (expected ' ', '-', or '+'): '${cur.take(60)}'",
                    )
                }
            }

            // Trim accidental trailing blank separator lines right before a section header, @@, or End Patch.
            val atBoundary = i >= endIdx || isCodexSectionHeader(lines[i]) || lines[i].startsWith("@@")
            if (atBoundary && !isEof) {
                while (hunkLines.isNotEmpty() && isImplicitBlank.last()) {
                    hunkLines.removeAt(hunkLines.lastIndex)
                    isImplicitBlank.removeAt(isImplicitBlank.lastIndex)
                }
            }

            if (hunkLines.isNotEmpty()) {
                hunks += PatchHunk(
                    headerContext = headerContext,
                    lines = hunkLines,
                    isEndOfFile = isEof,
                    oldStartLineHint = oldStartHint,
                )
            } else if (headerContext.isNotEmpty() || oldStartHint != null) {
                throw PatchParseException("Empty hunk encountered in Update File '$path'.")
            }
        }

        return hunks to i
    }

    private fun isEnvelopeHeader(line: String, expected: String): Boolean {
        if (isHunkBodyPrefix(line)) return false
        return line.trimEnd() == expected
    }

    private fun isCodexSectionHeader(line: String): Boolean {
        if (isHunkBodyPrefix(line)) return false
        val t = line.trimEnd()
        return t == END_PATCH ||
            t.startsWith(ADD_FILE_PREFIX) ||
            t.startsWith(DELETE_FILE_PREFIX) ||
            t.startsWith(UPDATE_FILE_PREFIX)
    }

    private fun isHunkBodyPrefix(line: String): Boolean =
        line.startsWith(" ") || line.startsWith("-") || line.startsWith("+")

    private fun requireNonBlankPath(path: String, lineNumber: Int) {
        if (path.isBlank()) {
            throw PatchParseException("Line $lineNumber: File path cannot be empty.")
        }
    }

    private fun stripOuterCodeFence(input: String): String {
        val trimmedNewlines = input.trim('\n')
        val lines = trimmedNewlines.split('\n')
        if (lines.size >= 2 && lines.first().trim().startsWith("```") && lines.last().trim() == "```") {
            return lines.subList(1, lines.size - 1).joinToString("\n")
        }
        return input
    }
}
