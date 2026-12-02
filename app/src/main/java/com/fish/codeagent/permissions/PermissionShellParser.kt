package com.fish.codeagent.permissions

// Unified quote-aware (single, double, ANSI-C $'...') shell command segmentation,
// substitution/redirection detection, and DENY/ASK candidate expansion for
// PermissionPatternMatcher, PermissionRuleEngine, and SandboxCommandClassifier.
internal object PermissionShellParser {
    private val COLLAPSE_SPACES = Regex("""\s+""")
    private val LEADING_ENV_ASSIGN = Regex("""^[A-Za-z_][A-Za-z0-9_]*=(?:\$'(?:\\.|[^'\\])*'|'[^']*'|"[^"]*"|\S*)\s+""")
    private val LEADING_WRAPPER = Regex(
        """^(?:env(?:\s+(?:--ignore-environment|--null|--debug|-[i0v]+|-|(?:--unset|--chdir|--split-string)=\S+|(?:-u|-C|-S|--unset|--chdir|--split-string)\s+\S+|-u\S+))*|command(?:\s+(?:-[pvV]+|--))*|exec(?:\s+(?:-[cl]+|-a\s+\S+|--))*|(?:nohup|time)(?:\s+-p)?)\s+""",
    )
    private val SAFE_REDIR_TARGET = Regex("""^&\d+(?:\s|$)|^/dev/null(?:\s|$)""")

    private class QuoteScannerState {
        var inSingle = false
        var inAnsiC = false
        var inDouble = false
        var escaped = false

        val isUnquoted: Boolean get() = !inSingle && !inAnsiC && !inDouble && !escaped
        val allowsCommandSubstitution: Boolean get() = !inSingle && !inAnsiC && !escaped
        val hasUnclosed: Boolean get() = inSingle || inAnsiC || inDouble || escaped

        fun consumeQuoteOrEscape(s: String, i: Int): Int {
            val ch = s[i]
            if (escaped) {
                escaped = false
                return 1
            }
            return when {
                inSingle -> if (ch == '\'') {
                    inSingle = false
                    1
                } else {
                    0
                }
                inAnsiC -> when (ch) {
                    '\\' -> {
                        escaped = true
                        1
                    }
                    '\'' -> {
                        inAnsiC = false
                        1
                    }
                    else -> 0
                }
                inDouble -> when (ch) {
                    '\\' -> {
                        escaped = true
                        1
                    }
                    '"' -> {
                        inDouble = false
                        1
                    }
                    else -> 0
                }
                ch == '\\' -> {
                    escaped = true
                    1
                }
                ch == '$' && i + 1 < s.length && s[i + 1] == '\'' -> {
                    inAnsiC = true
                    2
                }
                ch == '\'' -> {
                    inSingle = true
                    1
                }
                ch == '"' -> {
                    inDouble = true
                    1
                }
                else -> 0
            }
        }
    }

    /** Removes POSIX/bash `\\\n` line continuations outside single/ANSI-C quotes (preserves `\\\r\n`). */
    fun stripLineContinuations(command: String): String {
        if (!command.contains("\\\n")) return command
        val out = StringBuilder(command.length)
        val state = QuoteScannerState()
        var i = 0
        while (i < command.length) {
            if (!state.inSingle && !state.inAnsiC && !state.escaped &&
                command[i] == '\\' && i + 1 < command.length && command[i + 1] == '\n'
            ) {
                i += 2
                continue
            }
            val step = state.consumeQuoteOrEscape(command, i)
            if (step > 0) {
                out.append(command, i, i + step)
                i += step
            } else {
                out.append(command[i])
                i++
            }
        }
        return out.toString()
    }

    fun hasUnclosedQuoteOrEscape(command: String): Boolean {
        val cleaned = stripLineContinuations(command)
        val state = QuoteScannerState()
        var i = 0
        while (i < cleaned.length) {
            val step = state.consumeQuoteOrEscape(cleaned, i)
            i += if (step > 0) step else 1
        }
        return state.hasUnclosed
    }

    fun splitShellSegments(command: String): List<String> {
        val cleaned = stripLineContinuations(command)
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        val state = QuoteScannerState()
        var i = 0
        while (i < cleaned.length) {
            val step = state.consumeQuoteOrEscape(cleaned, i)
            if (step > 0) {
                current.append(cleaned, i, i + step)
                i += step
                continue
            }
            val ch = cleaned[i]
            if (state.isUnquoted) {
                val twoChar = if (i + 1 < cleaned.length) cleaned.substring(i, i + 2) else ""
                if (twoChar == "&&" || twoChar == "||") {
                    flushSegment(current, segments)
                    i += 2
                    continue
                }
                if (ch == ';' || ch == '|' || ch == '\n' || ch == '\r') {
                    flushSegment(current, segments)
                    i++
                    continue
                }
                if (ch == '&') {
                    val prev = if (i > 0) cleaned[i - 1] else ' '
                    val next = if (i + 1 < cleaned.length) cleaned[i + 1] else ' '
                    if (prev != '>' && prev != '<' && next != '>' && next != '&') {
                        flushSegment(current, segments)
                        i++
                        continue
                    }
                }
            }
            current.append(ch)
            i++
        }
        flushSegment(current, segments)
        return segments
    }

    fun containsUnquotedCommandSubstitution(command: String): Boolean {
        val cleaned = stripLineContinuations(command)
        val state = QuoteScannerState()
        var i = 0
        while (i < cleaned.length) {
            val step = state.consumeQuoteOrEscape(cleaned, i)
            if (step > 0) {
                i += step
                continue
            }
            val ch = cleaned[i]
            if (state.allowsCommandSubstitution) {
                if (ch == '`') return true
                if (ch == '$' && i + 1 < cleaned.length && cleaned[i + 1] == '(') return true
                if (state.isUnquoted && (ch == '<' || ch == '>') && i + 1 < cleaned.length && cleaned[i + 1] == '(') {
                    return true
                }
            }
            i++
        }
        return false
    }

    fun containsUnquotedOutputRedirection(command: String): Boolean {
        val cleaned = stripLineContinuations(command)
        val state = QuoteScannerState()
        var i = 0
        while (i < cleaned.length) {
            val step = state.consumeQuoteOrEscape(cleaned, i)
            if (step > 0) {
                i += step
                continue
            }
            if (state.isUnquoted && cleaned[i] == '>') {
                val nextIdx = if (i + 1 < cleaned.length && (cleaned[i + 1] == '>' || cleaned[i + 1] == '|')) i + 2 else i + 1
                if (!SAFE_REDIR_TARGET.containsMatchIn(cleaned.substring(nextIdx).trimStart())) return true
            }
            i++
        }
        return false
    }

    fun extractCommandCandidatesForDenyAsk(command: String, maxDepth: Int = 4): List<String> {
        val out = linkedSetOf<String>()
        fun collect(raw: String, depth: Int) {
            val trimmed = stripLineContinuations(raw).trim()
            if (trimmed.isEmpty()) return
            addNormalizedVariants(trimmed, out)
            for (seg in splitShellSegments(trimmed)) {
                addNormalizedVariants(seg, out)
                if (depth < maxDepth) extractNestedExpressions(seg).forEach { collect(it, depth + 1) }
            }
        }
        collect(command, 0)
        return out.toList()
    }

    fun tokenizeCommand(command: String): List<String> {
        val cleaned = stripLineContinuations(command)
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        val state = QuoteScannerState()
        var i = 0
        while (i < cleaned.length) {
            val wasEscaped = state.escaped
            val step = state.consumeQuoteOrEscape(cleaned, i)
            if (step > 0) {
                if (wasEscaped) current.append(cleaned[i])
                i += step
                continue
            }
            val ch = cleaned[i]
            if (ch.isWhitespace() && state.isUnquoted) {
                if (current.isNotEmpty()) {
                    tokens += current.toString()
                    current.clear()
                }
            } else {
                current.append(ch)
            }
            i++
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    private fun addNormalizedVariants(segment: String, out: MutableSet<String>) {
        val collapsed = segment.trim().replace(COLLAPSE_SPACES, " ")
        if (collapsed.isEmpty()) return
        out += segment.trim()
        out += collapsed
        val stripped = addUnwrappedAndBasenameVariants(collapsed, out)
        val dequoted = tokenizeCommand(stripped).joinToString(" ")
        if (dequoted.isNotEmpty() && dequoted != stripped) {
            out += dequoted
            addUnwrappedAndBasenameVariants(dequoted, out)
        }
    }

    private fun addUnwrappedAndBasenameVariants(initial: String, out: MutableSet<String>): String {
        var cur = initial
        while (cur.startsWith("(") && cur.endsWith(")") && cur.length > 2) {
            cur = cur.substring(1, cur.length - 1).trim()
            if (cur.isNotEmpty()) out += cur
        }
        while (true) {
            val m = LEADING_ENV_ASSIGN.find(cur) ?: LEADING_WRAPPER.find(cur) ?: break
            cur = cur.substring(m.range.last + 1).trimStart()
            if (cur.isNotEmpty()) out += cur
        }
        val firstSpace = cur.indexOf(' ')
        val head = if (firstSpace >= 0) cur.substring(0, firstSpace) else cur
        val tail = if (firstSpace >= 0) cur.substring(firstSpace) else ""
        val cleanHead = head.removePrefix("\\").substringAfterLast('/')
        if (cleanHead.isNotEmpty() && cleanHead != head) out += "$cleanHead$tail"
        return cur
    }

    private fun extractNestedExpressions(text: String): List<String> {
        val found = mutableListOf<String>()
        val state = QuoteScannerState()
        var i = 0
        while (i < text.length) {
            val step = state.consumeQuoteOrEscape(text, i)
            if (step > 0) {
                i += step
                continue
            }
            val ch = text[i]
            if (state.allowsCommandSubstitution) {
                if ((ch == '$' || (state.isUnquoted && (ch == '<' || ch == '>'))) &&
                    i + 1 < text.length && text[i + 1] == '('
                ) {
                    val end = findMatchingParen(text, i + 1)
                    if (end > i + 2) {
                        found += text.substring(i + 2, end)
                        i = end + 1
                        continue
                    }
                } else if (state.isUnquoted && ch == '(') {
                    val end = findMatchingParen(text, i)
                    if (end > i + 1) {
                        found += text.substring(i + 1, end)
                        i = end + 1
                        continue
                    }
                } else if (ch == '`') {
                    val end = findClosingBacktick(text, i + 1)
                    if (end > i + 1) {
                        found += text.substring(i + 1, end)
                        i = end + 1
                        continue
                    }
                }
            }
            i++
        }
        return found
    }

    private fun findMatchingParen(s: String, openIdx: Int): Int {
        var depth = 0
        val state = QuoteScannerState()
        var idx = openIdx
        while (idx < s.length) {
            val step = state.consumeQuoteOrEscape(s, idx)
            if (step > 0) {
                idx += step
                continue
            }
            if (state.isUnquoted) {
                when (s[idx]) {
                    '(' -> depth++
                    ')' -> if (--depth == 0) return idx
                }
            }
            idx++
        }
        return -1
    }

    private fun findClosingBacktick(s: String, startIdx: Int): Int {
        var idx = startIdx
        var escaped = false
        while (idx < s.length) {
            val c = s[idx]
            when {
                escaped -> escaped = false
                c == '\\' -> escaped = true
                c == '`' -> return idx
            }
            idx++
        }
        return -1
    }

    private fun flushSegment(current: StringBuilder, segments: MutableList<String>) {
        current.toString().trim().takeIf { it.isNotEmpty() }?.let(segments::add)
        current.clear()
    }
}
