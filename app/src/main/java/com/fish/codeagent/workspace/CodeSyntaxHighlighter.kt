package com.fish.codeagent.workspace

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight

enum class CodeLanguage(val badge: String) {
    KOTLIN("KT"), PYTHON("PY"), JAVASCRIPT("JS"), TYPESCRIPT("TS"),
    JSON("JSON"), BASH("SH"), YAML("YAML"), C_FAMILY("C"), PLAIN("TXT"),
}

enum class TokenKind { KEYWORD, STRING, COMMENT, NUMBER, KEY, ANNOTATION }

data class HighlightSpan(val start: Int, val end: Int, val kind: TokenKind)

/** Lightweight, single-pass syntax highlighter for in-app code viewing. */
object CodeSyntaxHighlighter {
    private const val MAX_HIGHLIGHT_CHARS = 64_000

    private val STYLES = mapOf(
        TokenKind.KEYWORD to SpanStyle(color = Color(0xFFC084FC), fontWeight = FontWeight.SemiBold),
        TokenKind.STRING to SpanStyle(color = Color(0xFF86EFAC)),
        TokenKind.COMMENT to SpanStyle(color = Color(0xFF6B7280), fontStyle = FontStyle.Italic),
        TokenKind.NUMBER to SpanStyle(color = Color(0xFFFBBF24)),
        TokenKind.KEY to SpanStyle(color = Color(0xFF7DD3FC)),
        TokenKind.ANNOTATION to SpanStyle(color = Color(0xFF38BDF8)),
    )
    private val SLASH_COMMENT_LANGS = setOf(CodeLanguage.KOTLIN, CodeLanguage.JAVASCRIPT, CodeLanguage.TYPESCRIPT, CodeLanguage.C_FAMILY)
    private val HASH_COMMENT_LANGS = setOf(CodeLanguage.PYTHON, CodeLanguage.BASH, CodeLanguage.YAML)
    private val BACKTICK_LANGS = setOf(CodeLanguage.JAVASCRIPT, CodeLanguage.TYPESCRIPT, CodeLanguage.BASH)
    private val ANNOTATION_LANGS = setOf(CodeLanguage.KOTLIN, CodeLanguage.PYTHON, CodeLanguage.TYPESCRIPT)
    private val EXT_TO_LANG = mapOf(
        "kt" to CodeLanguage.KOTLIN, "kts" to CodeLanguage.KOTLIN,
        "py" to CodeLanguage.PYTHON, "pyw" to CodeLanguage.PYTHON,
        "js" to CodeLanguage.JAVASCRIPT, "mjs" to CodeLanguage.JAVASCRIPT, "cjs" to CodeLanguage.JAVASCRIPT, "jsx" to CodeLanguage.JAVASCRIPT,
        "ts" to CodeLanguage.TYPESCRIPT, "tsx" to CodeLanguage.TYPESCRIPT,
        "json" to CodeLanguage.JSON,
        "sh" to CodeLanguage.BASH, "bash" to CodeLanguage.BASH, "zsh" to CodeLanguage.BASH,
        "yaml" to CodeLanguage.YAML, "yml" to CodeLanguage.YAML,
        "c" to CodeLanguage.C_FAMILY,
        "h" to CodeLanguage.C_FAMILY,
        "cpp" to CodeLanguage.C_FAMILY,
        "cc" to CodeLanguage.C_FAMILY,
        "hpp" to CodeLanguage.C_FAMILY,
    )

    fun detectLanguage(path: String): CodeLanguage {
        val fileName = path.replace('\\', '/').substringAfterLast('/').lowercase()
        if (fileName == "makefile" || fileName == "dockerfile" || fileName == ".env" || fileName.startsWith(".env.")) {
            return CodeLanguage.BASH
        }
        return EXT_TO_LANG[fileName.substringAfterLast('.', "")] ?: CodeLanguage.PLAIN
    }

    fun highlight(code: String, language: CodeLanguage): AnnotatedString {
        if (code.isEmpty() || language == CodeLanguage.PLAIN) return AnnotatedString(code)
        val spans = tokenize(code, language)
        return buildAnnotatedString {
            append(code)
            for (span in spans) STYLES[span.kind]?.let { addStyle(it, span.start, span.end) }
        }
    }

    fun tokenize(code: String, language: CodeLanguage): List<HighlightSpan> {
        if (code.isEmpty() || language == CodeLanguage.PLAIN) return emptyList()
        val limit = minOf(code.length, MAX_HIGHLIGHT_CHARS)
        val spans = mutableListOf<HighlightSpan>()
        val keywords = KEYWORDS_BY_LANG[language].orEmpty()
        var i = 0
        var atLineStart = true
        while (i < limit) {
            val ch = code[i]
            if (ch == '\n') {
                atLineStart = true
                i++
                continue
            }
            if (language == CodeLanguage.YAML && atLineStart) {
                atLineStart = false
                tryScanYamlKey(code, i, limit)?.let { keySpan ->
                    spans += keySpan
                    i = keySpan.end
                    continue
                }
            }
            if (ch != ' ' && ch != '\t') atLineStart = false

            if (language in SLASH_COMMENT_LANGS && ch == '/' && i + 1 < limit) {
                val next = code[i + 1]
                if (next == '/' || next == '*') {
                    val end = if (next == '/') scanToLineEnd(code, i + 2, limit) else scanBlockComment(code, i + 2, limit)
                    spans += HighlightSpan(i, end, TokenKind.COMMENT)
                    i = end
                    continue
                }
            }
            if (language in HASH_COMMENT_LANGS && ch == '#') {
                val end = scanToLineEnd(code, i + 1, limit)
                spans += HighlightSpan(i, end, TokenKind.COMMENT)
                i = end
                continue
            }
            if ((ch == '#' && language == CodeLanguage.C_FAMILY) || (ch == '@' && language in ANNOTATION_LANGS)) {
                val end = scanIdentEnd(code, i + 1, limit)
                if (end > i + 1) {
                    spans += HighlightSpan(i, end, TokenKind.ANNOTATION)
                    i = end
                    continue
                }
            }
            if ((((language == CodeLanguage.KOTLIN || language == CodeLanguage.PYTHON) && ch == '"') ||
                    (language == CodeLanguage.PYTHON && ch == '\'')) &&
                i + 2 < limit && code[i + 1] == ch && code[i + 2] == ch
            ) {
                val end = scanTripleString(code, i + 3, ch, allowEscapes = language == CodeLanguage.PYTHON, limit)
                spans += HighlightSpan(i, end, TokenKind.STRING)
                i = end
                continue
            }
            if (ch == '"' || ch == '\'' || (language in BACKTICK_LANGS && ch == '`')) {
                val end = scanQuotedString(code, i + 1, ch, allowMultiline = ch == '`', limit)
                val kind = if (language == CodeLanguage.JSON && ch == '"' && isFollowedByColon(code, end, limit)) {
                    TokenKind.KEY
                } else {
                    TokenKind.STRING
                }
                spans += HighlightSpan(i, end, kind)
                i = end
                continue
            }
            if (ch.isDigit() && (i == 0 || !isIdentPart(code[i - 1]))) {
                val end = scanNumber(code, i, limit)
                spans += HighlightSpan(i, end, TokenKind.NUMBER)
                i = end
                continue
            }
            if (ch.isLetter() || ch == '_') {
                val end = scanIdentEnd(code, i + 1, limit)
                if (code.substring(i, end) in keywords) spans += HighlightSpan(i, end, TokenKind.KEYWORD)
                i = end
                continue
            }
            i++
        }
        return spans
    }

    private fun tryScanYamlKey(code: String, start: Int, limit: Int): HighlightSpan? {
        var idx = start
        while (idx < limit && (code[idx] == ' ' || code[idx] == '\t')) idx++
        if (idx + 1 < limit && code[idx] == '-' && code[idx + 1] == ' ') {
            idx += 2
            while (idx < limit && (code[idx] == ' ' || code[idx] == '\t')) idx++
        }
        if (idx >= limit || code[idx] in "#\n\"'") return null
        val keyStart = idx
        while (idx < limit && code[idx] !in ":\n#") idx++
        if (idx > keyStart && idx < limit && code[idx] == ':') {
            val next = if (idx + 1 < limit) code[idx + 1] else '\n'
            if (next == ' ' || next == '\t' || next == '\n' || next == '\r') return HighlightSpan(keyStart, idx, TokenKind.KEY)
        }
        return null
    }

    private fun isFollowedByColon(code: String, afterQuote: Int, limit: Int): Boolean {
        var idx = afterQuote
        while (idx < limit && (code[idx] == ' ' || code[idx] == '\t')) idx++
        return idx < limit && code[idx] == ':'
    }

    private fun scanToLineEnd(code: String, start: Int, limit: Int): Int {
        var idx = start
        while (idx < limit && code[idx] != '\n') idx++
        return idx
    }

    private fun scanBlockComment(code: String, start: Int, limit: Int): Int {
        var idx = start
        while (idx + 1 < limit) {
            if (code[idx] == '*' && code[idx + 1] == '/') return idx + 2
            idx++
        }
        return limit
    }

    private fun scanTripleString(code: String, start: Int, quote: Char, allowEscapes: Boolean, limit: Int): Int {
        var idx = start
        while (idx + 2 < limit) {
            if (allowEscapes && code[idx] == '\\') {
                idx = minOf(idx + 2, limit)
                continue
            }
            if (code[idx] == quote && code[idx + 1] == quote && code[idx + 2] == quote) return idx + 3
            idx++
        }
        return limit
    }

    private fun scanQuotedString(code: String, start: Int, quote: Char, allowMultiline: Boolean, limit: Int): Int {
        var idx = start
        while (idx < limit) {
            val c = code[idx]
            if (c == '\\') {
                idx = minOf(idx + 2, limit)
                continue
            }
            if (c == quote) return idx + 1
            if (c == '\n' && !allowMultiline) return idx
            idx++
        }
        return limit
    }

    private fun scanNumber(code: String, start: Int, limit: Int): Int {
        var idx = start
        if (code[idx] == '0' && idx + 1 < limit && code[idx + 1] in "xXbB") {
            idx += 2
            while (idx < limit && (code[idx].isLetterOrDigit() || code[idx] == '_')) idx++
            return idx
        }
        while (idx < limit && (code[idx].isDigit() || code[idx] == '_')) idx++
        if (idx + 1 < limit && code[idx] == '.' && code[idx + 1].isDigit()) {
            idx++
            while (idx < limit && (code[idx].isDigit() || code[idx] == '_')) idx++
        }
        if (idx < limit && (code[idx] == 'e' || code[idx] == 'E')) {
            idx++
            if (idx < limit && (code[idx] == '+' || code[idx] == '-')) idx++
            while (idx < limit && code[idx].isDigit()) idx++
        }
        while (idx < limit && code[idx] in "lLfFdDuU") idx++
        return idx
    }

    private fun scanIdentEnd(code: String, start: Int, limit: Int): Int {
        var idx = start
        while (idx < limit && isIdentPart(code[idx])) idx++
        return idx
    }

    private fun isIdentPart(ch: Char): Boolean = ch.isLetterOrDigit() || ch == '_'

    private val JS_KEYWORDS = setOf(
        "const", "let", "var", "function", "return", "if", "else", "for", "while", "do",
        "switch", "case", "default", "break", "continue", "class", "extends", "new", "this",
        "super", "import", "export", "from", "try", "catch", "finally", "throw", "async",
        "await", "typeof", "instanceof", "in", "of", "true", "false", "null", "undefined",
    )

    private val KEYWORDS_BY_LANG = mapOf(
        CodeLanguage.KOTLIN to setOf(
            "package", "import", "class", "interface", "object", "fun", "val", "var", "data",
            "sealed", "enum", "override", "private", "public", "internal", "protected", "open",
            "abstract", "companion", "suspend", "inline", "return", "if", "else", "when", "for",
            "while", "do", "try", "catch", "finally", "throw", "in", "is", "as", "by", "this",
            "super", "true", "false", "null", "init", "constructor", "const", "lateinit",
        ),
        CodeLanguage.PYTHON to setOf(
            "def", "class", "return", "if", "elif", "else", "for", "while", "break", "continue",
            "pass", "import", "from", "as", "try", "except", "finally", "raise", "with", "yield",
            "lambda", "async", "await", "and", "or", "not", "in", "is", "True", "False", "None",
            "global", "nonlocal", "del", "assert", "match", "case",
        ),
        CodeLanguage.JAVASCRIPT to JS_KEYWORDS,
        CodeLanguage.TYPESCRIPT to JS_KEYWORDS + setOf(
            "interface", "type", "enum", "implements", "private", "public", "protected",
            "readonly", "as", "keyof", "namespace", "abstract", "declare", "unknown", "never",
        ),
        CodeLanguage.JSON to setOf("true", "false", "null"),
        CodeLanguage.BASH to setOf(
            "if", "then", "else", "elif", "fi", "for", "in", "do", "done", "while", "until",
            "case", "esac", "function", "return", "exit", "export", "local", "readonly", "set",
            "unset", "shift", "source", "echo", "printf", "true", "false",
        ),
        CodeLanguage.YAML to setOf("true", "false", "null", "yes", "no", "on", "off"),
        CodeLanguage.C_FAMILY to setOf(
            "int", "long", "short", "char", "float", "double", "void", "bool", "unsigned", "signed",
            "const", "static", "extern", "volatile", "struct", "union", "enum", "typedef", "sizeof",
            "return", "if", "else", "for", "while", "do", "switch", "case", "default", "break",
            "continue", "goto", "class", "namespace", "template", "typename", "public", "private",
            "protected", "virtual", "override", "auto", "nullptr", "true", "false", "NULL",
        ),
    )
}
