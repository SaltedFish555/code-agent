package com.fish.codeagent.intel

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SensitiveFileGuard
import com.fish.codeagent.workspace.WorkspacePathGuard
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

data class RepoMapRequest(
    val path: String? = null,
    val query: String? = null,
    val maxFiles: Int = RepoMapGenerator.DEFAULT_MAX_FILES,
    val maxChars: Int = RepoMapGenerator.DEFAULT_MAX_CHARS,
)

data class RepoMapResult(
    val rendered: String,
    val includedFiles: Int,
    val totalScannedFiles: Int,
    val totalSymbolCount: Int,
    val truncated: Boolean,
    val matchedQueryFiles: Int,
)

/**
 * Walks a workspace (or subdirectory/file) via [WorkspacePathGuard], extracts multi-language symbol
 * outlines, ranks files by optional query keywords, and formats a compact bounded Aider-style repo map.
 */
class RepoMapGenerator {

    fun generate(pathGuard: WorkspacePathGuard, request: RepoMapRequest = RepoMapRequest()): RepoMapResult {
        val target = pathGuard.resolve(request.path)
        val targetRel = pathGuard.relativeDisplayPath(target)
        if (!target.exists()) throw IllegalArgumentException("Path not found: $targetRel")

        val maxFiles = request.maxFiles.coerceIn(1, MAX_ALLOWED_FILES)
        val maxChars = request.maxChars.coerceIn(MIN_MAX_CHARS, MAX_ALLOWED_CHARS)
        val query = request.query?.trim().orEmpty()
        val queryTokens = query.lowercase(Locale.US).split(QUERY_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }.distinct()

        val candidates = mutableListOf<File>()
        if (target.isFile) {
            if (!pathGuard.isSensitiveProtected(target) && target.length() <= MAX_FILE_BYTES && !SafeFileIo.isLikelyBinary(target)) {
                candidates += target
            }
        } else {
            val visitedDirs = HashSet<Path>()
            SafeFileIo.safeRunCatching { visitedDirs.add(target.toPath().toRealPath()) }
            collectCandidateFiles(pathGuard.rootDir().canonicalFile.toPath(), target, pathGuard, visitedDirs, candidates)
        }

        val outlined = candidates.mapNotNull { file ->
            val relPath = pathGuard.relativeDisplayPath(file)
            val outline = SymbolOutlineExtractor.extractFromFile(file, MAX_SYMBOLS_PER_FILE) ?: return@mapNotNull null
            val score = scoreFile(relPath, outline.symbols, query, queryTokens)
            if (outline.symbols.isEmpty() && score == 0 && candidates.size > 1) null
            else ScoredFileOutline(relPath, outline.symbols, score)
        }

        val sorted = if (queryTokens.isNotEmpty()) {
            outlined.sortedWith(
                compareByDescending<ScoredFileOutline> { it.score }
                    .thenByDescending { it.symbols.isNotEmpty() }
                    .thenBy { it.relativePath },
            )
        } else outlined.sortedBy { it.relativePath }

        val matchedCount = if (queryTokens.isEmpty()) 0 else sorted.count { it.score > 0 }
        if (sorted.isEmpty()) {
            val detail = if (candidates.isEmpty()) "No supported source files found." else "No extractable symbols found in scanned files."
            return RepoMapResult("Repo Map: $targetRel (0 files)\n$detail".take(maxChars), 0, candidates.size, 0, false, 0)
        }
        return renderBoundedMap(targetRel, sorted, candidates.size, query, queryTokens, matchedCount, maxFiles, maxChars)
    }

    private fun renderBoundedMap(
        targetRel: String,
        sorted: List<ScoredFileOutline>,
        totalScanned: Int,
        query: String,
        queryTokens: List<String>,
        matchedCount: Int,
        maxFiles: Int,
        maxChars: Int,
    ): RepoMapResult {
        val headerPlaceholder = buildHeader(targetRel, sorted.size, sorted.size, sorted.sumOf { it.symbols.size }, query, matchedCount, true)
        val bodyBudget = (maxChars - headerPlaceholder.length - TRUNCATION_FOOTER_RESERVE - 4).coerceAtLeast(64)

        val blocks = mutableListOf<String>()
        var usedBodyChars = 0
        var includedFiles = 0
        var includedSymbols = 0
        var truncated = false

        for (entry in sorted) {
            if (includedFiles >= maxFiles) {
                truncated = true
                break
            }
            val block = formatFileBlock(entry, queryTokens)
            val sep = if (blocks.isEmpty()) 0 else 1
            if (usedBodyChars + sep + block.length > bodyBudget) {
                val remaining = bodyBudget - usedBodyChars - sep
                if (blocks.isEmpty() && remaining > 40) {
                    val (clippedText, clippedCount) = clipFileBlock(entry, queryTokens, remaining)
                    if (clippedText.isNotEmpty()) {
                        blocks += clippedText
                        includedFiles++
                        includedSymbols += clippedCount
                    }
                }
                truncated = true
                break
            }
            blocks += block
            usedBodyChars += sep + block.length
            includedFiles++
            includedSymbols += entry.symbols.size
        }

        val omittedFiles = (sorted.size - includedFiles).coerceAtLeast(0)
        if (omittedFiles > 0) truncated = true

        val combined = buildString {
            append(buildHeader(targetRel, includedFiles, sorted.size, includedSymbols, query, matchedCount, truncated))
            if (blocks.isNotEmpty()) append('\n').append(blocks.joinToString("\n"))
            if (truncated) append("\n... (truncated: $omittedFiles more files omitted; narrow with path or query)")
        }
        val safeRendered = if (combined.length <= maxChars) combined else {
            val suffix = "\n... (truncated)"
            val keep = (maxChars - suffix.length).coerceAtLeast(0)
            combined.take(keep) + suffix.take(maxChars - keep)
        }
        return RepoMapResult(safeRendered, includedFiles, totalScanned, includedSymbols, truncated, matchedCount)
    }

    private fun buildHeader(
        targetRel: String,
        shownFiles: Int,
        totalFiles: Int,
        symbolCount: Int,
        query: String,
        matchedCount: Int,
        truncated: Boolean,
    ): String = buildString {
        append("Repo Map: ").append(targetRel)
        append(" (showing ").append(shownFiles).append('/').append(totalFiles).append(" files, ")
        append(symbolCount).append(" symbols")
        if (query.isNotEmpty()) append("; query='").append(query.take(40)).append("', matched=").append(matchedCount)
        if (truncated) append("; truncated")
        append(')')
    }

    private fun formatSymbolLine(sym: ExtractedSymbol): String =
        "\n${if (sym.indentLevel > 0) "    " else "  "}L${sym.line}: ${sym.signature}"

    private fun formatFileBlock(entry: ScoredFileOutline, queryTokens: List<String>): String = buildString {
        append(entry.relativePath).append(':')
        if (entry.symbols.isEmpty()) {
            append("\n  (no symbols)")
            return@buildString
        }
        val ordered = selectSymbolsForDisplay(entry.symbols, queryTokens)
        ordered.forEach { append(formatSymbolLine(it)) }
        if (entry.symbols.size > ordered.size) append("\n  ... (+${entry.symbols.size - ordered.size} more symbols)")
    }

    private fun clipFileBlock(entry: ScoredFileOutline, queryTokens: List<String>, budget: Int): Pair<String, Int> {
        val sb = StringBuilder().append(entry.relativePath).append(':')
        if (sb.length >= budget) return "" to 0
        var count = 0
        for (sym in selectSymbolsForDisplay(entry.symbols, queryTokens)) {
            val line = formatSymbolLine(sym)
            if (sb.length + line.length > budget) break
            sb.append(line)
            count++
        }
        return sb.toString() to count
    }

    private fun selectSymbolsForDisplay(symbols: List<ExtractedSymbol>, queryTokens: List<String>): List<ExtractedSymbol> {
        if (symbols.size <= MAX_DISPLAY_SYMBOLS_PER_FILE || queryTokens.isEmpty()) return symbols.take(MAX_DISPLAY_SYMBOLS_PER_FILE)
        val matched = symbols.filter { sym ->
            val lowerName = sym.name.lowercase(Locale.US)
            val lowerSig = sym.signature.lowercase(Locale.US)
            queryTokens.any { it in lowerName || it in lowerSig }
        }
        if (matched.isEmpty()) return symbols.take(MAX_DISPLAY_SYMBOLS_PER_FILE)
        val chosen = linkedSetOf<ExtractedSymbol>()
        matched.take(MAX_DISPLAY_SYMBOLS_PER_FILE).forEach { chosen += it }
        for (sym in symbols) {
            if (chosen.size >= MAX_DISPLAY_SYMBOLS_PER_FILE) break
            chosen += sym
        }
        return chosen.sortedBy { it.line }
    }

    private fun collectCandidateFiles(
        rootPath: Path,
        dir: File,
        pathGuard: WorkspacePathGuard,
        visitedDirs: MutableSet<Path>,
        out: MutableList<File>,
    ) {
        if (out.size >= MAX_SCAN_FILES) return
        for (child in dir.listFiles()?.sortedBy { it.name } ?: return) {
            if (out.size >= MAX_SCAN_FILES) return
            val childPath = child.toPath()
            var resolvedPath: Path? = null
            if (Files.isSymbolicLink(childPath)) {
                val resolved = SafeFileIo.safeRunCatching { childPath.toRealPath() }.getOrNull() ?: continue
                if (!resolved.startsWith(rootPath) || pathGuard.isSensitiveProtected(resolved.toFile())) continue
                resolvedPath = resolved
            }
            if (pathGuard.isSensitiveProtected(child)) continue
            if (child.isDirectory) {
                if (child.name in IGNORED_DIRS) continue
                val realDir = resolvedPath ?: SafeFileIo.safeRunCatching { childPath.toRealPath() }.getOrNull() ?: continue
                if (realDir.fileName?.toString().orEmpty() in IGNORED_DIRS) continue
                if (!realDir.startsWith(rootPath) || !visitedDirs.add(realDir)) continue
                if (pathGuard.protectSensitiveFiles) {
                    val relDir = pathGuard.relativeDisplayPath(child)
                    val realRelDir = pathGuard.relativeDisplayPath(realDir.toFile())
                    if (SensitiveFileGuard.isSensitiveRelativePath("$relDir/probe") ||
                        SensitiveFileGuard.isSensitiveRelativePath("$realRelDir/probe")
                    ) continue
                }
                collectCandidateFiles(rootPath, child, pathGuard, visitedDirs, out)
            } else if (child.isFile && SymbolOutlineExtractor.isSupportedFile(child.name) &&
                child.length() <= MAX_FILE_BYTES && !SafeFileIo.isLikelyBinary(child)
            ) {
                out += child
            }
        }
    }

    private fun scoreFile(relativePath: String, symbols: List<ExtractedSymbol>, rawQuery: String, tokens: List<String>): Int {
        if (tokens.isEmpty()) return 0
        val lowerPath = relativePath.lowercase(Locale.US)
        val lowerFileName = lowerPath.substringAfterLast('/')
        val lowerQuery = rawQuery.lowercase(Locale.US)
        var score = if (lowerQuery.length >= 2 && lowerQuery in lowerPath) 45 else 0
        val matchedTokens = hashSetOf<String>()

        for (token in tokens) {
            when {
                token in lowerFileName -> {
                    score += 35
                    matchedTokens += token
                }
                token in lowerPath -> {
                    score += 18
                    matchedTokens += token
                }
            }
        }
        for (sym in symbols) {
            val lowerName = sym.name.lowercase(Locale.US)
            val lowerSig = sym.signature.lowercase(Locale.US)
            if (lowerQuery.length >= 2 && lowerName == lowerQuery) score += 60
            for (token in tokens) {
                when {
                    lowerName == token -> {
                        score += 32
                        matchedTokens += token
                    }
                    token in lowerName -> {
                        score += 16
                        matchedTokens += token
                    }
                    token in lowerSig -> {
                        score += 8
                        matchedTokens += token
                    }
                }
            }
        }
        return score + matchedTokens.size * 25
    }

    private data class ScoredFileOutline(val relativePath: String, val symbols: List<ExtractedSymbol>, val score: Int)

    companion object {
        const val DEFAULT_MAX_FILES = 60
        const val MAX_ALLOWED_FILES = 200
        const val DEFAULT_MAX_CHARS = 8_000
        const val MIN_MAX_CHARS = 200
        const val MAX_ALLOWED_CHARS = 24_000

        private const val MAX_SCAN_FILES = 600
        private const val MAX_FILE_BYTES = 512 * 1024L
        private const val MAX_SYMBOLS_PER_FILE = 120
        private const val MAX_DISPLAY_SYMBOLS_PER_FILE = 40
        private const val TRUNCATION_FOOTER_RESERVE = 80
        private val QUERY_SPLIT_REGEX = Regex("""[\s/,.:;\\-]+""")

        internal val IGNORED_DIRS = setOf(
            ".git", "node_modules", "build", "dist", ".gradle", "__pycache__", ".venv", "venv",
            "target", ".idea", ".next", ".nuxt", ".cache", "out", ".tox", ".mypy_cache", ".pytest_cache", "coverage",
        )
    }
}
