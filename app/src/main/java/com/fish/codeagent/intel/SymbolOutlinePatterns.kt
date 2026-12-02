package com.fish.codeagent.intel

/** Regex definitions and comment/signature helpers shared by [SymbolOutlineExtractor]. */
internal object SymbolOutlinePatterns {
    internal const val MAX_SCAN_LINE_CHARS = 4096
    private const val MAX_SIGNATURE_CHARS = 120
    private const val MAX_RAW_HEADER_CHARS = 512
    private const val LOOKAHEAD_LINES = 6

    internal data class CommentStripResult(val code: String, val endsInBlockComment: Boolean)

    internal val CONTROL_KEYWORDS = setOf(
        "if", "else", "for", "while", "do", "switch", "case", "catch", "try",
        "return", "throw", "new", "delete", "sizeof", "typeof", "assert",
        "synchronized", "when", "yield", "super", "this", "with", "await",
        "function", "class", "struct", "enum", "union", "namespace",
    )

    internal val KT_PACKAGE_REGEX = Regex("""^package\s+([A-Za-z_][\w.]*)""")
    internal val KT_TYPEALIAS_REGEX = Regex("""^(?:(?:public|private|protected|internal|actual|expect)\s+)*typealias\s+([A-Za-z_]\w*)""")
    internal val KT_COMPANION_REGEX = Regex("""^(?:(?:public|private|protected|internal)\s+)*companion\s+object(?:\s+([A-Za-z_]\w*))?\b""")
    internal val KT_TYPE_REGEX = Regex("""^((?:(?:public|private|protected|internal|open|final|abstract|sealed|data|enum|inner|value|inline|annotation|expect|actual|external|fun)\s+)*)(class|interface|object)\s+([A-Za-z_]\w*)""")
    internal val KT_FUN_REGEX = Regex("""^(?:(?:public|private|protected|internal|override|open|final|abstract|suspend|inline|noinline|crossinline|tailrec|operator|infix|external|expect|actual)\s+)*fun\s+(?:<[^>]+>\s+)?(?:[A-Za-z_][\w.<>,?\s*]*\.)?(`[^`]+`|[A-Za-z_]\w*)\s*\(""")

    internal val JAVA_PACKAGE_REGEX = Regex("""^package\s+([A-Za-z_][\w.]*)\s*;""")
    internal val JAVA_TYPE_REGEX = Regex("""^(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed|strictfp)\s+)*(class|interface|@interface|enum|record)\s+([A-Za-z_]\w*)""")
    internal val JAVA_METHOD_REGEX = Regex("""^(?:(?:public|protected|private|static|final|abstract|synchronized|native|default|strictfp)\s+)*(?:<[^>]+>\s+)?(?:[A-Za-z_][\w.<>,?\s\[\]]*\s+)?([A-Za-z_]\w*)\s*\(""")

    internal val PY_CLASS_REGEX = Regex("""^class\s+([A-Za-z_]\w*)\b""")
    internal val PY_DEF_REGEX = Regex("""^(async\s+)?def\s+([A-Za-z_]\w*)\s*\(""")

    internal val TS_TYPE_DECL_REGEX = Regex("""^(?:export\s+)?(?:default\s+)?(?:declare\s+)?(?:abstract\s+|const\s+)?(class|interface|type|enum)\s+([A-Za-z_$][\w$]*)""")
    internal val TS_FUNCTION_REGEX = Regex("""^(?:export\s+)?(?:default\s+)?(?:declare\s+)?(?:async\s+)?function\s*\*?\s*([A-Za-z_$][\w$]*)\s*(?:<[^>]+>)?\s*\(""")
    internal val TS_ARROW_OR_FN_CONST_REGEX = Regex("""^(?:export\s+)?(?:const|let|var)\s+([A-Za-z_$][\w$]*)\s*(?::[^=]+)?=\s*(?:async\s+)?(?:(?:<[^>]+>\s*)?\([^)]*\)\s*(?::[^=]+)?=>|[A-Za-z_$][\w$]*\s*=>|function\b)""")
    internal val TS_CLASS_METHOD_REGEX = Regex("""^(?:(?:public|private|protected|static|readonly|override|abstract|async|get|set)\s+)*([A-Za-z_$][\w$]*)\s*(?:<[^>]+>)?\s*\([^;]*\)\s*(?::[^{;]+)?\{""")

    internal val GO_PACKAGE_REGEX = Regex("""^package\s+([A-Za-z_]\w*)""")
    internal val GO_TYPE_REGEX = Regex("""^type\s+([A-Za-z_]\w*)(?:\[[^\]]+\])?\s+(.+)""")
    internal val GO_METHOD_REGEX = Regex("""^func\s*\([^)]+\)\s*([A-Za-z_]\w*)\s*\(""")
    internal val GO_FUNC_REGEX = Regex("""^func\s+([A-Za-z_]\w*)(?:\[[^\]]+\])?\s*\(""")

    internal val RUST_MOD_REGEX = Regex("""^(?:pub(?:\([^)]*\))?\s+)?mod\s+([A-Za-z_]\w*)\b""")
    internal val RUST_TYPE_REGEX = Regex("""^(?:pub(?:\([^)]*\))?\s+)?(struct|enum|trait|type)\s+([A-Za-z_]\w*)\b""")
    internal val RUST_IMPL_REGEX = Regex("""^(?:unsafe\s+)?impl(?:<[^>]+>)?\s+([^{]+?)(?:\s+where\b|\s*\{|$)""")
    internal val RUST_FN_REGEX = Regex("""^(?:pub(?:\([^)]*\))?\s+)?(?:(?:default|const|async|unsafe)\s+)*(?:extern\s+"[^"]+"\s+)?fn\s+([A-Za-z_]\w*)\s*(?:<[^>]+>)?\s*\(""")

    internal val C_TYPE_REGEX = Regex("""^(?:typedef\s+)?(?:template\s*<[^>]+>\s*)?(struct|class|enum)(?:\s+(?:class|struct))?\s+([A-Za-z_]\w*)\b(?=\s*(?:\{|:|final\b|$))""")
    internal val C_FUNC_REGEX = Regex("""^(?:(?:static|inline|extern|virtual|constexpr|consteval|explicit|friend|unsigned|signed|struct|const)\s+)*[A-Za-z_~][\w:<>,\s*&]+\s+([A-Za-z_~][\w:~]*)\s*\(""")
    private val MULTI_SPACE_REGEX = Regex("\\s+")

    internal fun collectHeaderSignature(lines: List<String>, startIdx: Int, stopChars: Set<Char>, commentPrefix: String): String {
        val sb = StringBuilder()
        var parenBalance = 0
        var seenOpenParen = false
        for (i in startIdx..minOf(lines.lastIndex, startIdx + LOOKAHEAD_LINES)) {
            val part = stripTrailingLineComment(lines[i].trim().take(MAX_RAW_HEADER_CHARS), commentPrefix)
            if (part.isEmpty()) continue
            if (sb.isNotEmpty()) sb.append(' ')
            var stopped = false
            for (ch in part) {
                if (ch == '(') {
                    parenBalance++
                    seenOpenParen = true
                } else if (ch == ')') {
                    parenBalance = (parenBalance - 1).coerceAtLeast(0)
                }
                if (ch in stopChars && (!seenOpenParen || parenBalance == 0)) {
                    stopped = true
                    break
                }
                if (sb.length < MAX_RAW_HEADER_CHARS) sb.append(ch)
            }
            if (stopped || (seenOpenParen && parenBalance == 0) || sb.length >= MAX_RAW_HEADER_CHARS) break
        }
        return sb.toString()
    }

    internal fun formatTsConstFunctionSignature(code: String): String =
        code.indexOf("=>").let { if (it >= 0) code.substring(0, it + 2) else trimBeforeBody(code) }

    internal fun trimTypeHeader(code: String): String {
        val beforeBrace = trimBeforeBody(code)
        val openParen = beforeBrace.indexOf('(')
        return if (openParen >= 0 && beforeBrace.indexOf(')', openParen) < 0) beforeBrace.substring(0, openParen).trim() else beforeBrace
    }

    internal fun trimBeforeBody(code: String): String =
        code.indexOf('{').let { if (it >= 0) code.substring(0, it).trim() else code }

    internal fun cleanSignature(raw: String, stripTrailingColon: Boolean = false, stripTrailingSemicolon: Boolean = false): String {
        var s = raw.replace(MULTI_SPACE_REGEX, " ").replace("( ", "(").replace(", )", ")").replace(" )", ")").trim()
        if (stripTrailingColon) s = s.removeSuffix(":").trim()
        if (stripTrailingSemicolon) s = s.removeSuffix(";").trim()
        s = s.removeSuffix("{").trim()
        return if (s.length > MAX_SIGNATURE_CHARS) s.take(MAX_SIGNATURE_CHARS - 3).trimEnd() + "..." else s
    }

    internal fun looksLikeDeclarationEnding(code: String): Boolean {
        val t = code.trimEnd()
        return t.endsWith("{") || t.endsWith(")") || t.endsWith(";") || t.endsWith(",") || t.endsWith("const") || t.contains(" throws ")
    }

    internal fun stripCStyleComments(line: String, startInBlockComment: Boolean, isRust: Boolean = false): CommentStripResult {
        val sb = StringBuilder(line.length)
        var inBlock = startInBlockComment
        var inString: Char? = null
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            val next = if (i + 1 < line.length) line[i + 1] else '\u0000'
            when {
                inBlock -> {
                    if (ch == '*' && next == '/') {
                        inBlock = false
                        i += 2
                    } else {
                        i++
                    }
                }
                inString != null -> {
                    sb.append(ch)
                    if (ch == '\\' && i + 1 < line.length) {
                        sb.append(next)
                        i += 2
                    } else {
                        if (ch == inString) inString = null
                        i++
                    }
                }
                ch == '/' && next == '/' -> break
                ch == '/' && next == '*' -> {
                    inBlock = true
                    i += 2
                }
                ch == '"' -> {
                    inString = ch
                    sb.append(ch)
                    i++
                }
                ch == '\'' -> {
                    if (!isRust || isRustCharLiteral(line, i)) inString = ch
                    sb.append(ch)
                    i++
                }
                else -> {
                    sb.append(ch)
                    i++
                }
            }
        }
        return CommentStripResult(sb.toString(), inBlock)
    }

    internal fun stripTrailingLineComment(line: String, commentPrefix: String): String {
        var inString: Char? = null
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inString != null) {
                if (ch == '\\' && i + 1 < line.length) {
                    i += 2
                    continue
                }
                if (ch == inString) inString = null
            } else {
                if (ch == '"' || ch == '\'') inString = ch
                else if (line.startsWith(commentPrefix, i)) return line.substring(0, i).trimEnd()
            }
            i++
        }
        return line
    }

    internal fun netBraceDelta(code: String, isRust: Boolean = false): Int {
        var delta = 0
        var inString: Char? = null
        var i = 0
        while (i < code.length) {
            val ch = code[i]
            if (inString != null) {
                if (ch == '\\' && i + 1 < code.length) {
                    i += 2
                    continue
                }
                if (ch == inString) inString = null
            } else when (ch) {
                '"' -> inString = ch
                '\'' -> if (!isRust || isRustCharLiteral(code, i)) inString = ch
                '{' -> delta++
                '}' -> delta--
            }
            i++
        }
        return delta
    }

    /** Distinguishes Rust char literals (`'a'`, `'\n'`, `'\u{7B}'`) from Rust lifetimes (`'a`, `'static`). */
    private fun isRustCharLiteral(text: String, quoteIdx: Int): Boolean {
        val next = text.getOrNull(quoteIdx + 1) ?: return false
        if (next != '\\') return next != '\'' && text.getOrNull(quoteIdx + 2) == '\''
        val limit = minOf(text.length, quoteIdx + 14)
        var j = quoteIdx + 2
        if (j < limit) j++
        while (j < limit) {
            if (text[j] == '\'') return true
            if (text[j].isWhitespace()) return false
            j++
        }
        return false
    }

    /** Scans a Python line for triple-quoted strings; pass [collectVisible]=false for zero-alloc state advance. */
    internal fun scanPythonTripleQuotes(
        line: String,
        activeQuote: String?,
        collectVisible: Boolean = true,
    ): Pair<String?, String> {
        val visible = if (collectVisible) StringBuilder(line.length) else null
        var quote = activeQuote
        var singleString: Char? = null
        var i = 0
        val len = line.length
        while (i < len) {
            if (quote != null) {
                val qChar = quote[0]
                if (line[i] == '\\' && i + 1 < len) {
                    i += 2
                    continue
                }
                if (i + 2 < len && line[i] == qChar && line[i + 1] == qChar && line[i + 2] == qChar) {
                    quote = null
                    i += 3
                } else {
                    i++
                }
                continue
            }
            val ch = line[i]
            if (singleString != null) {
                visible?.append(ch)
                if (ch == '\\' && i + 1 < len) {
                    visible?.append(line[i + 1])
                    i += 2
                    continue
                }
                if (ch == singleString) singleString = null
                i++
                continue
            }
            if (ch == '#') {
                visible?.append(line, i, len)
                break
            }
            if ((ch == '"' || ch == '\'') && i + 2 < len && line[i + 1] == ch && line[i + 2] == ch) {
                quote = if (ch == '"') "\"\"\"" else "'''"
                i += 3
                continue
            }
            if (ch == '"' || ch == '\'') singleString = ch
            visible?.append(ch)
            i++
        }
        return quote to (visible?.toString().orEmpty())
    }

    internal fun advancePythonTripleQuoteState(line: String, activeQuote: String?): String? =
        scanPythonTripleQuotes(line, activeQuote, collectVisible = false).first

    internal fun countLeadingIndent(rawLine: String): Int {
        var count = 0
        for (ch in rawLine) {
            when (ch) {
                ' ' -> count++
                '\t' -> count += 4
                else -> break
            }
        }
        return count
    }
}
