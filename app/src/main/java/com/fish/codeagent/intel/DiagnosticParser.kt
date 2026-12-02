package com.fish.codeagent.intel

import java.util.Locale

enum class DiagnosticSeverity(val rank: Int, val label: String, val badge: String) {
    ERROR(0, "error", "ERROR"),
    WARNING(1, "warning", "WARNING"),
    INFO(2, "info", "INFO"),
}

data class DiagnosticEntry(
    val file: String,
    val line: Int,
    val column: Int? = null,
    val severity: DiagnosticSeverity = DiagnosticSeverity.ERROR,
    val code: String? = null,
    val message: String,
)

/**
 * Parses raw compiler and linter output across TypeScript, ESLint, Python (Ruff & py_compile),
 * Rust/Cargo, Go, Kotlin, and GCC/Clang into normalized [DiagnosticEntry] records.
 */
object DiagnosticParser {
    private const val PYTHON_TRACEBACK_LOOKAHEAD = 12
    private const val MAX_PARSE_LINE_CHARS = 4096
    private val ANSI_OSC_REGEX = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val ANSI_CSI_REGEX = Regex("""\u001B\[[0-9;?]*[A-Za-z]""")
    private val TS_REGEXES = listOf(
        Regex("""^(.+?)\((\d+),(\d+)\):\s*(error|warning|info|message)\s+(TS\d+):\s*(.+)$""", RegexOption.IGNORE_CASE),
        Regex("""^(.+?):(\d+):(\d+)\s*-\s*(error|warning|info|message)\s+(TS\d+):\s*(.+)$""", RegexOption.IGNORE_CASE),
    )
    private val PY_COMPILE_SORRY_REGEX = Regex("""^(?:\*\*\*\s+)?Sorry:\s*([A-Za-z_]\w*):\s*(.+?)\s*\((.+?),\s*line\s+(\d+)\)\s*$""")
    private val PY_TRACEBACK_FILE_REGEX = Regex("""File\s+"([^"]+)",\s+line\s+(\d+)""")
    private val PY_ERROR_LINE_REGEX = Regex("""^([A-Za-z_]\w*(?:Error|Exception)):\s*(.+)$""")
    private val ESLINT_UNIX_REGEX = Regex("""^(.+?):(\d+):(\d+):\s*(.+?)\s*\[(Error|Warning)(?:/([^\]]+))?\]\s*$""", RegexOption.IGNORE_CASE)
    private val ESLINT_COMPACT_REGEX = Regex("""^(.+?):\s*line\s+(\d+),\s*col\s+(\d+),\s*(Error|Warning)\s*-\s*(.+?)(?:\s*\(([^)]+)\))?\s*$""", RegexOption.IGNORE_CASE)
    private val KOTLIN_GRADLE_REGEX = Regex("""^([ewi]):\s*(?:file://)?(.+?):(\d+):(\d+)\s+(.+)$""", RegexOption.IGNORE_CASE)
    private val CARGO_GCC_REGEX = Regex("""^(.+?):(\d+)(?::(\d+))?:\s*(?:fatal\s+)?(error|warning|note|help)(?:\[([A-Za-z0-9_-]+)\])?:\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val RUFF_CONCISE_REGEX = Regex("""^(.+?):(\d+):(\d+):\s*([A-Z]{1,6}\d{2,4})\s+(.+)$""")
    private val RUFF_SYNTAX_REGEX = Regex("""^(.+?):(\d+):(\d+):\s*(invalid-syntax|syntax-error):\s*(.+)$""", RegexOption.IGNORE_CASE)
    private val GO_GENERIC_REGEX = Regex("""^(.+?\.(?:go|py|pyi|kt|kts|java|rs|ts|tsx|js|jsx|mjs|cjs|c|h|cc|cpp|hpp)):(\d+)(?::(\d+))?:\s*(.+)$""")
    private val TRAILING_BRACKET_FLAG_REGEX = Regex("""\s*\[(-W[^\]]+)\]\s*$""")

    fun parse(rawOutput: String, workspaceGuestPath: String? = null): List<DiagnosticEntry> {
        if (rawOutput.isBlank()) return emptyList()
        val lines = rawOutput.lines()
        val entries = linkedSetOf<DiagnosticEntry>()
        val guestPrefix = workspaceGuestPath?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        var i = 0
        while (i < lines.size) {
            val rawLine = lines[i]
            val line = stripAnsi(if (rawLine.length > MAX_PARSE_LINE_CHARS) rawLine.take(MAX_PARSE_LINE_CHARS) else rawLine).trim()
            if (line.isEmpty()) {
                i++
                continue
            }
            val pyMatch = PY_TRACEBACK_FILE_REGEX.find(line)
            val pyLine = pyMatch?.groupValues?.get(2)?.toIntOrNull()
            val pyDetails = if (pyLine != null) parsePythonTracebackDetails(lines, i + 1) else null
            if (pyMatch != null && pyLine != null && pyDetails != null) {
                entries += DiagnosticEntry(
                    normalizePath(pyMatch.groupValues[1], guestPrefix),
                    pyLine, pyDetails.column, DiagnosticSeverity.ERROR, pyDetails.errorType, pyDetails.message,
                )
                i = pyDetails.nextIndex
                continue
            }
            parseSingleLine(line, guestPrefix)?.let { entries += it }
            i++
        }
        return entries.sortedWith(
            compareBy<DiagnosticEntry> { it.severity.rank }.thenBy { it.file }.thenBy { it.line }
                .thenBy { it.column ?: 0 }.thenBy { it.message },
        )
    }

    fun formatSummary(entries: List<DiagnosticEntry>): String {
        val errors = entries.count { it.severity == DiagnosticSeverity.ERROR }
        val warnings = entries.count { it.severity == DiagnosticSeverity.WARNING }
        val infos = entries.count { it.severity == DiagnosticSeverity.INFO }
        if (errors == 0 && warnings == 0 && infos == 0) return "No issues found (0 errors, 0 warnings)"
        val parts = buildList {
            if (errors > 0) add(if (errors == 1) "1 error" else "$errors errors")
            if (warnings > 0) add(if (warnings == 1) "1 warning" else "$warnings warnings")
            if (infos > 0) add("$infos info")
        }
        return "Found ${parts.joinToString(", ")}"
    }

    fun formatEntry(entry: DiagnosticEntry): String = buildString {
        append('[').append(entry.severity.badge).append("] ").append(entry.file).append(':').append(entry.line)
        entry.column?.let { append(':').append(it) }
        entry.code?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(')') }
        append(": ").append(entry.message)
    }

    private fun parseSingleLine(line: String, guestPrefix: String?): DiagnosticEntry? {
        if (line.startsWith("# ") || line.startsWith("aborting due to ") ||
            line.startsWith("For more information about this error")
        ) return null

        fun build(
            fileRaw: String,
            lineRaw: String,
            colRaw: String? = null,
            requireCol: Boolean = false,
            severity: DiagnosticSeverity,
            code: String? = null,
            message: String,
        ): DiagnosticEntry? {
            val lineNum = lineRaw.toIntOrNull() ?: return null
            val colNum = colRaw?.toIntOrNull()
            if (requireCol && colNum == null) return null
            return DiagnosticEntry(normalizePath(fileRaw, guestPrefix), lineNum, colNum, severity, code?.ifBlank { null }, message.trim())
        }

        for (regex in TS_REGEXES) {
            regex.find(line)?.let { m ->
                return build(
                    fileRaw = m.groupValues[1],
                    lineRaw = m.groupValues[2],
                    colRaw = m.groupValues[3],
                    requireCol = true,
                    severity = parseSeverity(m.groupValues[4]),
                    code = m.groupValues[5],
                    message = m.groupValues[6],
                )
            }
        }
        PY_COMPILE_SORRY_REGEX.find(line)?.let { m ->
            return build(
                fileRaw = m.groupValues[3],
                lineRaw = m.groupValues[4],
                severity = DiagnosticSeverity.ERROR,
                code = m.groupValues[1].trim(),
                message = m.groupValues[2],
            )
        }
        ESLINT_UNIX_REGEX.find(line)?.let { m ->
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = true,
                severity = parseSeverity(m.groupValues[5]),
                code = m.groupValues[6],
                message = m.groupValues[4],
            )
        }
        ESLINT_COMPACT_REGEX.find(line)?.let { m ->
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = true,
                severity = parseSeverity(m.groupValues[4]),
                code = m.groupValues[6],
                message = m.groupValues[5],
            )
        }
        KOTLIN_GRADLE_REGEX.find(line)?.let { m ->
            val sev = when (m.groupValues[1].lowercase(Locale.US)) {
                "e" -> DiagnosticSeverity.ERROR
                "w" -> DiagnosticSeverity.WARNING
                else -> DiagnosticSeverity.INFO
            }
            return build(
                fileRaw = m.groupValues[2],
                lineRaw = m.groupValues[3],
                colRaw = m.groupValues[4],
                requireCol = true,
                severity = sev,
                message = m.groupValues[5],
            )
        }
        CARGO_GCC_REGEX.find(line)?.let { m ->
            val rawMsg = m.groupValues[6].trim()
            val explicitCode = m.groupValues[5].ifBlank { null }
            val (code, msg) = if (explicitCode != null) explicitCode to rawMsg else extractTrailingClangFlag(rawMsg)
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = false,
                severity = parseSeverity(m.groupValues[4]),
                code = code,
                message = msg,
            )
        }
        RUFF_CONCISE_REGEX.find(line)?.let { m ->
            val code = m.groupValues[4]
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = true,
                severity = classifyRuffSeverity(code),
                code = code,
                message = m.groupValues[5],
            )
        }
        RUFF_SYNTAX_REGEX.find(line)?.let { m ->
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = true,
                severity = DiagnosticSeverity.ERROR,
                code = m.groupValues[4],
                message = m.groupValues[5],
            )
        }
        GO_GENERIC_REGEX.find(line)?.let { m ->
            val msg = m.groupValues[4].trim()
            val sev = if (msg.startsWith("warning:", ignoreCase = true)) {
                DiagnosticSeverity.WARNING
            } else {
                DiagnosticSeverity.ERROR
            }
            return build(
                fileRaw = m.groupValues[1],
                lineRaw = m.groupValues[2],
                colRaw = m.groupValues[3],
                requireCol = false,
                severity = sev,
                message = msg,
            )
        }
        return null
    }

    private data class PythonTracebackDetails(val errorType: String, val message: String, val column: Int?, val nextIndex: Int)

    private fun parsePythonTracebackDetails(lines: List<String>, startIdx: Int): PythonTracebackDetails? {
        var caretCol: Int? = null
        val limit = minOf(lines.size, startIdx + PYTHON_TRACEBACK_LOOKAHEAD)
        for (j in startIdx until limit) {
            val raw = stripAnsi(lines[j])
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.all { it == '^' || it == '~' }) {
                val firstCaret = raw.indexOf('^')
                if (firstCaret >= 0 && caretCol == null) caretCol = (firstCaret - 3).coerceAtLeast(1)
                continue
            }
            PY_ERROR_LINE_REGEX.find(trimmed)?.let { m ->
                return PythonTracebackDetails(m.groupValues[1], m.groupValues[2].trim(), caretCol, j + 1)
            }
            if (PY_TRACEBACK_FILE_REGEX.containsMatchIn(trimmed)) return null
        }
        return null
    }

    private fun extractTrailingClangFlag(message: String): Pair<String?, String> {
        val m = TRAILING_BRACKET_FLAG_REGEX.find(message) ?: return null to message
        return m.groupValues[1] to message.removeRange(m.range).trimEnd()
    }

    private fun classifyRuffSeverity(code: String): DiagnosticSeverity {
        val upper = code.uppercase(Locale.US)
        return if (RUFF_WARN_PREFIXES.any { upper.startsWith(it) }) DiagnosticSeverity.WARNING else DiagnosticSeverity.ERROR
    }

    private val RUFF_WARN_PREFIXES = listOf("W", "I", "D", "N", "UP", "SIM", "C")

    private fun parseSeverity(raw: String): DiagnosticSeverity = when (raw.lowercase(Locale.US)) {
        "warning", "warn" -> DiagnosticSeverity.WARNING
        "info", "note", "help", "message" -> DiagnosticSeverity.INFO
        else -> DiagnosticSeverity.ERROR
    }

    private fun normalizePath(rawPath: String, guestPrefix: String?): String {
        var path = rawPath.trim().removePrefix("file://").replace('\\', '/')
        while (path.contains("/./")) path = path.replace("/./", "/")
        if (guestPrefix != null && path.startsWith("$guestPrefix/")) path = path.removePrefix("$guestPrefix/")
        while (path.startsWith("./")) path = path.removePrefix("./")
        return path
    }

    private fun stripAnsi(text: String): String =
        ANSI_CSI_REGEX.replace(ANSI_OSC_REGEX.replace(text, ""), "")
}
