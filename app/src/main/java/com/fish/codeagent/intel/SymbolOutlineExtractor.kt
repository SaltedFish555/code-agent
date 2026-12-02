package com.fish.codeagent.intel

import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.util.Locale

enum class SourceLanguage(val displayName: String, val extensions: Set<String>) {
    KOTLIN("Kotlin", setOf("kt", "kts")),
    JAVA("Java", setOf("java")),
    PYTHON("Python", setOf("py", "pyi")),
    TYPESCRIPT("TypeScript", setOf("ts", "tsx", "mts", "cts")),
    JAVASCRIPT("JavaScript", setOf("js", "jsx", "mjs", "cjs")),
    GO("Go", setOf("go")),
    RUST("Rust", setOf("rs")),
    C_CPP("C/C++", setOf("c", "h", "cc", "cpp", "cxx", "hh", "hpp", "hxx")),
}

enum class SymbolKind {
    PACKAGE, MODULE, CLASS, INTERFACE, OBJECT, ENUM, RECORD, STRUCT, TRAIT, IMPL, TYPE_ALIAS, FUNCTION, METHOD,
}

data class ExtractedSymbol(
    val line: Int,
    val kind: SymbolKind,
    val name: String,
    val signature: String,
    val indentLevel: Int = 0,
)

data class FileOutline(val language: SourceLanguage, val symbols: List<ExtractedSymbol>)

/** Pure-Kotlin, fast multi-language outline extractor for generating Aider-style repo maps. */
object SymbolOutlineExtractor {
    const val DEFAULT_MAX_SYMBOLS = 120
    const val DEFAULT_MAX_FILE_BYTES = 512 * 1024

    private val P = SymbolOutlinePatterns
    private val EXT_TO_LANG: Map<String, SourceLanguage> = buildMap {
        SourceLanguage.entries.forEach { lang -> lang.extensions.forEach { put(it, lang) } }
    }

    fun detectLanguage(fileNameOrPath: String): SourceLanguage? {
        val name = fileNameOrPath.substringAfterLast('/').substringAfterLast('\\')
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return if (ext.isEmpty() || ext == name.lowercase(Locale.US)) null else EXT_TO_LANG[ext]
    }

    fun isSupportedFile(fileNameOrPath: String): Boolean = detectLanguage(fileNameOrPath) != null

    fun extractFromFile(
        file: File,
        maxSymbols: Int = DEFAULT_MAX_SYMBOLS,
        maxFileBytes: Int = DEFAULT_MAX_FILE_BYTES,
    ): FileOutline? {
        val language = detectLanguage(file.name) ?: return null
        val content = SafeFileIo.safeRunCatching { SafeFileIo.readTextBounded(file, maxFileBytes) }.getOrNull() ?: return null
        return FileOutline(language, extract(content, language, maxSymbols))
    }

    fun extract(content: String, language: SourceLanguage, maxSymbols: Int = DEFAULT_MAX_SYMBOLS): List<ExtractedSymbol> {
        if (content.isBlank() || maxSymbols <= 0) return emptyList()
        val rawLines = content.lines()
        val symbols = mutableListOf<ExtractedSymbol>()
        when (language) {
            SourceLanguage.PYTHON -> extractPython(rawLines, maxSymbols, symbols)
            SourceLanguage.KOTLIN -> extractCStyle(rawLines, maxSymbols, symbols, false, ::matchKotlin)
            SourceLanguage.JAVA -> extractCStyle(rawLines, maxSymbols, symbols, false, ::matchJava)
            SourceLanguage.TYPESCRIPT, SourceLanguage.JAVASCRIPT -> extractCStyle(rawLines, maxSymbols, symbols, false, ::matchTypeScript)
            SourceLanguage.GO -> extractCStyle(rawLines, maxSymbols, symbols, false, ::matchGo)
            SourceLanguage.RUST -> extractCStyle(rawLines, maxSymbols, symbols, true, ::matchRust)
            SourceLanguage.C_CPP -> extractCStyle(rawLines, maxSymbols, symbols, false, ::matchCCpp)
        }
        return symbols
    }

    private fun extractPython(lines: List<String>, maxSymbols: Int, out: MutableList<ExtractedSymbol>) {
        var activeQuote: String? = null
        for (idx in lines.indices) {
            if (out.size >= maxSymbols) break
            val rawLine = lines[idx]
            if (rawLine.length > P.MAX_SCAN_LINE_CHARS) {
                activeQuote = P.advancePythonTripleQuoteState(rawLine, activeQuote)
                continue
            }
            val (nextQuote, visibleCode) = P.scanPythonTripleQuotes(rawLine, activeQuote)
            activeQuote = nextQuote
            val trimmed = visibleCode.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue

            val indentLevel = if (P.countLeadingIndent(rawLine) >= 2) 1 else 0
            val codeLine = P.stripTrailingLineComment(trimmed, "#")
            P.PY_CLASS_REGEX.find(codeLine)?.let { m ->
                val sig = P.collectHeaderSignature(lines, idx, setOf(':'), "#")
                out += ExtractedSymbol(
                    line = idx + 1,
                    kind = SymbolKind.CLASS,
                    name = m.groupValues[1],
                    signature = P.cleanSignature(sig, stripTrailingColon = true),
                    indentLevel = indentLevel,
                )
                continue
            }
            P.PY_DEF_REGEX.find(codeLine)?.let { m ->
                val sig = P.collectHeaderSignature(lines, idx, setOf(':'), "#")
                val kind = if (indentLevel > 0) SymbolKind.METHOD else SymbolKind.FUNCTION
                out += ExtractedSymbol(
                    line = idx + 1,
                    kind = kind,
                    name = m.groupValues[2],
                    signature = P.cleanSignature(sig, stripTrailingColon = true),
                    indentLevel = indentLevel,
                )
            }
        }
    }

    private fun extractCStyle(
        lines: List<String>,
        maxSymbols: Int,
        out: MutableList<ExtractedSymbol>,
        isRust: Boolean,
        matcher: (String, List<String>, Int, Int) -> ExtractedSymbol?,
    ) {
        var inBlockComment = false
        var braceDepth = 0
        for (idx in lines.indices) {
            if (out.size >= maxSymbols) break
            val rawLine = lines[idx]
            val stripped = P.stripCStyleComments(rawLine, inBlockComment, isRust)
            inBlockComment = stripped.endsInBlockComment
            val code = stripped.code.trim()
            if (code.isNotEmpty()) {
                if (rawLine.length <= P.MAX_SCAN_LINE_CHARS) matcher(code, lines, idx, braceDepth)?.let { out += it }
                braceDepth = (braceDepth + P.netBraceDelta(code, isRust)).coerceAtLeast(0)
            }
        }
    }

    private fun isCandidateDeclPrefix(code: String): Boolean {
        val openParen = code.indexOf('(')
        if (openParen <= 0) return false
        val before = code.substring(0, openParen)
        return !before.contains('=') && !before.contains('.')
    }

    private fun matchKotlin(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        val indent = if (braceDepth > 0) 1 else 0
        P.KT_PACKAGE_REGEX.find(code)?.let { m ->
            val pkg = m.groupValues[1]
            return ExtractedSymbol(idx + 1, SymbolKind.PACKAGE, pkg, "package $pkg", 0)
        }
        P.KT_TYPEALIAS_REGEX.find(code)?.let { m ->
            return ExtractedSymbol(idx + 1, SymbolKind.TYPE_ALIAS, m.groupValues[1], P.cleanSignature(code), indent)
        }
        P.KT_COMPANION_REGEX.find(code)?.let { m ->
            val name = m.groupValues[1].ifBlank { "Companion" }
            return ExtractedSymbol(idx + 1, SymbolKind.OBJECT, name, P.cleanSignature(P.trimBeforeBody(code)), indent)
        }
        P.KT_TYPE_REGEX.find(code)?.let { m ->
            val kind = when {
                "enum" in m.groupValues[1] -> SymbolKind.ENUM
                m.groupValues[2] == "interface" -> SymbolKind.INTERFACE
                m.groupValues[2] == "object" -> SymbolKind.OBJECT
                else -> SymbolKind.CLASS
            }
            return ExtractedSymbol(idx + 1, kind, m.groupValues[3], P.cleanSignature(P.trimTypeHeader(code)), indent)
        }
        P.KT_FUN_REGEX.find(code)?.let { m ->
            val sig = P.collectHeaderSignature(lines, idx, setOf('{', '='), "//")
            val kind = if (indent > 0) SymbolKind.METHOD else SymbolKind.FUNCTION
            return ExtractedSymbol(idx + 1, kind, m.groupValues[1].trim('`'), P.cleanSignature(sig), indent)
        }
        return null
    }

    private fun matchJava(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        val indent = if (braceDepth > 0) 1 else 0
        P.JAVA_PACKAGE_REGEX.find(code)?.let { m ->
            val pkg = m.groupValues[1]
            return ExtractedSymbol(idx + 1, SymbolKind.PACKAGE, pkg, "package $pkg", 0)
        }
        P.JAVA_TYPE_REGEX.find(code)?.let { m ->
            val kind = when (m.groupValues[1]) {
                "interface", "@interface" -> SymbolKind.INTERFACE
                "enum" -> SymbolKind.ENUM
                "record" -> SymbolKind.RECORD
                else -> SymbolKind.CLASS
            }
            return ExtractedSymbol(idx + 1, kind, m.groupValues[2], P.cleanSignature(P.trimTypeHeader(code)), indent)
        }
        if (braceDepth > 0 && !code.startsWith("@") && !code.contains("->") && isCandidateDeclPrefix(code)) {
            P.JAVA_METHOD_REGEX.find(code)?.let { m ->
                val methodName = m.groupValues[1]
                if (methodName !in P.CONTROL_KEYWORDS && P.looksLikeDeclarationEnding(code)) {
                    val sig = P.collectHeaderSignature(lines, idx, setOf('{', ';'), "//")
                    val clean = P.cleanSignature(sig, stripTrailingSemicolon = true)
                    return ExtractedSymbol(idx + 1, SymbolKind.METHOD, methodName, clean, 1)
                }
            }
        }
        return null
    }

    private fun matchTypeScript(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        val indent = if (braceDepth > 0) 1 else 0
        P.TS_TYPE_DECL_REGEX.find(code)?.let { m ->
            val kind = when (m.groupValues[1]) {
                "interface" -> SymbolKind.INTERFACE
                "type" -> SymbolKind.TYPE_ALIAS
                "enum" -> SymbolKind.ENUM
                else -> SymbolKind.CLASS
            }
            val header = if (kind == SymbolKind.TYPE_ALIAS) code else P.trimTypeHeader(code)
            val clean = P.cleanSignature(header, stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, kind, m.groupValues[2], clean, indent)
        }
        P.TS_FUNCTION_REGEX.find(code)?.let { m ->
            val sig = P.collectHeaderSignature(lines, idx, setOf('{'), "//")
            val kind = if (indent > 0) SymbolKind.METHOD else SymbolKind.FUNCTION
            val clean = P.cleanSignature(sig, stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, kind, m.groupValues[1], clean, indent)
        }
        P.TS_ARROW_OR_FN_CONST_REGEX.find(code)?.let { m ->
            val kind = if (indent > 0) SymbolKind.METHOD else SymbolKind.FUNCTION
            val clean = P.cleanSignature(P.formatTsConstFunctionSignature(code))
            return ExtractedSymbol(idx + 1, kind, m.groupValues[1], clean, indent)
        }
        if (braceDepth == 1 && !code.startsWith("return ") && !code.contains('=')) {
            P.TS_CLASS_METHOD_REGEX.find(code)?.let { m ->
                val name = m.groupValues[1]
                if (name !in P.CONTROL_KEYWORDS) {
                    val sig = P.collectHeaderSignature(lines, idx, setOf('{'), "//")
                    return ExtractedSymbol(idx + 1, SymbolKind.METHOD, name, P.cleanSignature(sig), 1)
                }
            }
        }
        return null
    }

    private fun matchGo(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        if (braceDepth > 0) return null
        P.GO_PACKAGE_REGEX.find(code)?.let { m ->
            val pkg = m.groupValues[1]
            return ExtractedSymbol(idx + 1, SymbolKind.PACKAGE, pkg, "package $pkg", 0)
        }
        P.GO_TYPE_REGEX.find(code)?.let { m ->
            val kind = when {
                m.groupValues[2].startsWith("struct") -> SymbolKind.STRUCT
                m.groupValues[2].startsWith("interface") -> SymbolKind.INTERFACE
                else -> SymbolKind.TYPE_ALIAS
            }
            return ExtractedSymbol(idx + 1, kind, m.groupValues[1], P.cleanSignature(P.trimBeforeBody(code)), 0)
        }
        P.GO_METHOD_REGEX.find(code)?.let { m ->
            val sig = P.collectHeaderSignature(lines, idx, setOf('{'), "//")
            return ExtractedSymbol(idx + 1, SymbolKind.METHOD, m.groupValues[1], P.cleanSignature(sig), 0)
        }
        P.GO_FUNC_REGEX.find(code)?.let { m ->
            val sig = P.collectHeaderSignature(lines, idx, setOf('{'), "//")
            return ExtractedSymbol(idx + 1, SymbolKind.FUNCTION, m.groupValues[1], P.cleanSignature(sig), 0)
        }
        return null
    }

    private fun matchRust(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        val indent = if (braceDepth > 0) 1 else 0
        P.RUST_MOD_REGEX.find(code)?.let { m ->
            val clean = P.cleanSignature(P.trimBeforeBody(code), stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, SymbolKind.MODULE, m.groupValues[1], clean, indent)
        }
        P.RUST_TYPE_REGEX.find(code)?.let { m ->
            val kind = when (m.groupValues[1]) {
                "struct" -> SymbolKind.STRUCT
                "enum" -> SymbolKind.ENUM
                "trait" -> SymbolKind.TRAIT
                else -> SymbolKind.TYPE_ALIAS
            }
            val header = if (kind == SymbolKind.TYPE_ALIAS) code else P.trimBeforeBody(code)
            val clean = P.cleanSignature(header, stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, kind, m.groupValues[2], clean, indent)
        }
        P.RUST_IMPL_REGEX.find(code)?.let { m ->
            val clean = P.cleanSignature(P.trimBeforeBody(code))
            return ExtractedSymbol(idx + 1, SymbolKind.IMPL, m.groupValues[1].trim(), clean, indent)
        }
        P.RUST_FN_REGEX.find(code)?.let { m ->
            val sig = P.collectHeaderSignature(lines, idx, setOf('{', ';'), "//")
            val kind = if (indent > 0) SymbolKind.METHOD else SymbolKind.FUNCTION
            val clean = P.cleanSignature(sig, stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, kind, m.groupValues[1], clean, indent)
        }
        return null
    }

    private fun matchCCpp(code: String, lines: List<String>, idx: Int, braceDepth: Int): ExtractedSymbol? {
        if (code.startsWith("#")) return null
        val indent = if (braceDepth > 0) 1 else 0
        P.C_TYPE_REGEX.find(code)?.let { m ->
            val kind = when (m.groupValues[1]) {
                "class" -> SymbolKind.CLASS
                "enum" -> SymbolKind.ENUM
                else -> SymbolKind.STRUCT
            }
            val clean = P.cleanSignature(P.trimBeforeBody(code), stripTrailingSemicolon = true)
            return ExtractedSymbol(idx + 1, kind, m.groupValues[2], clean, indent)
        }
        if (braceDepth == 0 && isCandidateDeclPrefix(code)) {
            P.C_FUNC_REGEX.find(code)?.let { m ->
                val fnName = m.groupValues[1]
                if (fnName.substringAfterLast("::") !in P.CONTROL_KEYWORDS && P.looksLikeDeclarationEnding(code)) {
                    val sig = P.collectHeaderSignature(lines, idx, setOf('{', ';'), "//")
                    val kind = if ("::" in fnName) SymbolKind.METHOD else SymbolKind.FUNCTION
                    val clean = P.cleanSignature(sig, stripTrailingSemicolon = true)
                    return ExtractedSymbol(idx + 1, kind, fnName, clean, 0)
                }
            }
        }
        return null
    }
}
