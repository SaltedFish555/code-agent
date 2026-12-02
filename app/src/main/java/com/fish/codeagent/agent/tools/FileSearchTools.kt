package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

class GlobTool : AgentTool {
    override val name = "glob"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "List directory entries or find files matching a glob pattern (supports *, **, ?) inside the workspace.",
    ) {
        prop("pattern", "string", "Optional glob pattern such as '**/*.py' or 'src/*.kt'. Omit (or use '*') to list immediate files and subdirectories.")
        prop("path", "string", "Optional subdirectory to search or list within (default '.').")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val pat = args.str("pattern")?.trim().orEmpty()
        val path = args.str("path")?.trim().orEmpty().ifBlank { "." }
        return if (pat.isEmpty() || pat == "*") ToolPreview("列举目录", path) else ToolPreview("查找文件", pat)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPattern = args.str("pattern")?.trim().orEmpty()
        val baseDir = ctx.pathGuard.resolve(args.str("path"))
        if (!baseDir.exists()) {
            return@withContext ToolResult(false, "Directory not found: ${ctx.pathGuard.relativeDisplayPath(baseDir)}", "目录不存在")
        }
        if (!baseDir.isDirectory) return@withContext ToolResult(false, "Search path is not a directory.", "路径不是目录")
        val canonicalBasePath = resolveCanonicalContainedPath(baseDir, ctx.workspaceHostDir)
            ?: return@withContext ToolResult(false, "Search path escapes workspace.", "路径越界")

        if (rawPattern.isEmpty() || rawPattern == "*") {
            val entries = mutableListOf<String>()
            var truncated = false
            val children = baseDir.listFiles()
                ?.filter { it.name !in IGNORED_DIRS }
                ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                .orEmpty()
            for (child in children) {
                currentCoroutineContext().ensureActive()
                val safe = resolveCanonicalContainedFile(child, canonicalBasePath, ctx.pathGuard) ?: continue
                if (entries.size >= MAX_MATCHES) {
                    truncated = true
                    break
                }
                val rel = ctx.pathGuard.relativeDisplayPath(child)
                entries += if (safe.isDirectory) "$rel/" else rel
            }
            val baseRel = ctx.pathGuard.relativeDisplayPath(baseDir)
            val out = if (entries.isEmpty()) "Directory $baseRel is empty."
            else formatBoundedList(entries, truncated, "$MAX_MATCHES entries")
            return@withContext ToolResult(true, out, "$baseRel (${entries.size} 项)")
        }

        val regex = globToRegex(rawPattern)
        val matches = mutableListOf<String>()
        val visitedDirs = HashSet<String>()
        var truncated = false

        suspend fun walk(dir: File, depth: Int) {
            if (depth > MAX_WALK_DEPTH || truncated) return
            currentCoroutineContext().ensureActive()
            val canonicalDir = SafeFileIo.safeRunCatching { dir.canonicalPath }.getOrNull() ?: return
            if (!visitedDirs.add(canonicalDir)) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                currentCoroutineContext().ensureActive()
                val safe = resolveCanonicalContainedFile(child, canonicalBasePath, ctx.pathGuard) ?: continue
                if (safe.isDirectory) {
                    if (child.name !in IGNORED_DIRS) walk(safe, depth + 1)
                } else if (safe.isFile) {
                    val rel = ctx.pathGuard.relativeDisplayPath(safe)
                    val baseRelative = canonicalBasePath.relativize(safe.toPath()).toString().replace('\\', '/')
                    if (regex.matches(baseRelative) || regex.matches(rel) || (!rawPattern.contains('/') && regex.matches(child.name))) {
                        if (matches.size >= MAX_MATCHES) {
                            truncated = true
                            return
                        }
                        matches += rel
                    }
                }
                if (truncated) return
            }
        }

        walk(baseDir, 0)
        val out = if (matches.isEmpty()) "No files matched pattern: $rawPattern"
        else formatBoundedList(matches, truncated, "$MAX_MATCHES matches")
        ToolResult(true, out, "$rawPattern (${matches.size} 个匹配)")
    }

    companion object {
        private const val MAX_MATCHES = 150

        internal fun globToRegex(glob: String): Regex {
            val sb = StringBuilder("^")
            var i = 0
            while (i < glob.length) {
                when {
                    glob.startsWith("**/", i) -> {
                        sb.append("(?:.*/)?")
                        i += 3
                    }
                    glob.startsWith("**", i) -> {
                        sb.append(".*")
                        i += 2
                    }
                    glob[i] == '*' -> {
                        sb.append("[^/]*")
                        i++
                    }
                    glob[i] == '?' -> {
                        sb.append("[^/]")
                        i++
                    }
                    glob[i] in ".+^$()[]{}|\\" -> {
                        sb.append('\\').append(glob[i])
                        i++
                    }
                    else -> {
                        sb.append(glob[i])
                        i++
                    }
                }
            }
            return Regex(sb.append('$').toString())
        }
    }
}

class GrepTool : AgentTool {
    override val name = "grep"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "Search text files in the workspace using a regular expression and return file:line matches.",
        required = listOf("pattern"),
    ) {
        prop("pattern", "string", "Regex pattern to search for.")
        prop("path", "string", "Optional file or subdirectory relative to workspace (default '.').")
        prop("include", "string", "Optional filename glob filter, e.g. '*.py' or '*.kt'.")
        prop("case_sensitive", "boolean", "Case-sensitive search (default true).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("搜索代码", args.str("pattern").orEmpty())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPattern = args.str("pattern")?.takeIf { it.isNotEmpty() }
            ?: return@withContext ToolResult(false, "Missing required argument: pattern", "缺少 pattern")
        val caseSensitive = args.boolVal("case_sensitive") ?: true
        val regex = SafeFileIo.safeRunCatching {
            if (caseSensitive) Regex(rawPattern) else Regex(rawPattern, RegexOption.IGNORE_CASE)
        }.getOrElse { return@withContext ToolResult(false, "Invalid regex '$rawPattern': ${it.message}", "无效正则") }

        val includeRegex = args.str("include")?.takeIf { it.isNotBlank() }?.let { GlobTool.globToRegex(it) }
        val target = ctx.pathGuard.resolve(args.str("path"))
        if (!target.exists()) return@withContext ToolResult(false, "Path not found: ${args.str("path")}", "路径不存在")

        val canonicalTargetPath = resolveCanonicalContainedPath(target, ctx.workspaceHostDir)
            ?: return@withContext ToolResult(false, "Search path escapes workspace.", "路径越界")
        val containmentPath = if (target.isDirectory) canonicalTargetPath else ctx.workspaceHostDir.canonicalFile.toPath()
        val spillStore = ctx.toolOutputSpillStore
        val maxHits = if (spillStore != null) MAX_SPILL_HITS else MAX_HITS
        val hits = mutableListOf<String>()
        val visitedDirs = HashSet<String>()
        var truncated = false

        suspend fun searchFile(file: File, canonicalFile: File) {
            currentCoroutineContext().ensureActive()
            if (!canonicalFile.isFile || canonicalFile.length() > MAX_FILE_SIZE_BYTES) return
            if (includeRegex != null && !includeRegex.matches(file.name)) return
            if (SafeFileIo.isLikelyBinary(canonicalFile)) return
            val rel = ctx.pathGuard.relativeDisplayPath(file)
            SafeFileIo.safeRunCatching {
                canonicalFile.bufferedReader(Charsets.UTF_8).useLines { seq ->
                    var idx = 0
                    for (line in seq) {
                        if (idx and 0x3F == 0) currentCoroutineContext().ensureActive()
                        if (truncated) break
                        if (regex.containsMatchIn(line)) {
                            if (hits.size >= maxHits) {
                                truncated = true
                                break
                            }
                            val clipped = if (line.length > MAX_LINE_LEN) line.take(MAX_LINE_LEN) + "..." else line
                            hits += "$rel:${idx + 1}: $clipped"
                        }
                        idx++
                    }
                }
            }
        }

        suspend fun walk(node: File, depth: Int) {
            if (depth > MAX_WALK_DEPTH || truncated) return
            currentCoroutineContext().ensureActive()
            val safe = resolveCanonicalContainedFile(node, containmentPath, ctx.pathGuard) ?: return
            if (safe.isFile) {
                searchFile(node, safe)
            } else if (safe.isDirectory && visitedDirs.add(safe.path)) {
                node.listFiles()?.sortedBy { it.name }?.forEach { child ->
                    if (!truncated && !(child.isDirectory && child.name in IGNORED_DIRS)) walk(child, depth + 1)
                }
            }
        }

        walk(target, 0)
        val rawOut = if (hits.isEmpty()) "No matches found for: $rawPattern"
        else formatBoundedList(hits, truncated, "$maxHits matches")
        val out = if (spillStore != null && rawOut.length > ToolOutputSpillStore.DEFAULT_INLINE_LIMIT_CHARS) {
            spillStore.spillIfNeeded(ctx.conversationId, name, rawOut).text
        } else {
            rawOut
        }
        ToolResult(true, out, "$rawPattern (${hits.size} 处命中)")
    }

    companion object {
        private const val MAX_HITS = 100
        private const val MAX_SPILL_HITS = 2000
        private const val MAX_LINE_LEN = 200
        private const val MAX_FILE_SIZE_BYTES = 1024 * 1024L
    }
}

private fun formatBoundedList(items: List<String>, truncated: Boolean, limitLabel: String): String =
    if (truncated) "${items.joinToString("\n")}\n... (truncated at $limitLabel)" else items.joinToString("\n")
