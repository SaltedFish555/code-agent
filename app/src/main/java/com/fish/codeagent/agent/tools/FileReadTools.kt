package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Path

internal val IGNORED_DIRS = setOf(
    ".git", "node_modules", "__pycache__", ".venv", "venv",
    "build", ".gradle", ".idea", "dist", "target", ".next",
)

internal const val MAX_WALK_DEPTH = 32

internal fun resolveCanonicalContainedFile(
    candidate: File,
    canonicalRootPath: Path,
    pathGuard: WorkspacePathGuard,
): File? {
    val canonical = SafeFileIo.safeRunCatching { candidate.canonicalFile }.getOrNull() ?: return null
    if (!canonical.toPath().startsWith(canonicalRootPath)) return null
    if (pathGuard.isSensitiveProtected(candidate) || pathGuard.isSensitiveProtected(canonical)) return null
    return canonical
}

internal fun resolveCanonicalContainedPath(target: File, workspaceHostDir: File): Path? {
    val canonicalRoot = SafeFileIo.safeRunCatching { workspaceHostDir.canonicalFile.toPath() }.getOrNull() ?: return null
    val canonicalTarget = SafeFileIo.safeRunCatching { target.canonicalFile.toPath() }.getOrNull() ?: return null
    return canonicalTarget.takeIf { it.startsWith(canonicalRoot) }
}

class ReadFileTool(
    private val spillStore: ToolOutputSpillStore? = null,
) : AgentTool {
    override val name = "read_file"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "Read lines from a workspace text file (1-based line numbers), or inspect a truncated tool output via path='output://<output_id>'.",
        required = listOf("path"),
    ) {
        prop("path", "string", "Workspace-relative file path, or 'output://<output_id>' for a spilled tool output.")
        prop("start_line", "integer", "1-based inclusive start line (default 1).")
        prop("end_line", "integer", "1-based inclusive end line (max 300 lines per read).")
        prop("pattern", "string", "Optional regex filter (supported for 'output://<output_id>' logs).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val path = args.str("path").orEmpty()
        return if (path.startsWith(OUTPUT_URI_PREFIX, ignoreCase = true)) {
            ToolPreview("读取完整输出", path.removePrefix(OUTPUT_URI_PREFIX))
        } else {
            ToolPreview("读取文件", path)
        }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.str("path") ?: return@withContext ToolResult(false, "Missing required argument: path", "缺少 path")
        if (rawPath.startsWith(OUTPUT_URI_PREFIX, ignoreCase = true)) {
            return@withContext readSpilledOutput(rawPath.substring(OUTPUT_URI_PREFIX.length).trim(), args, ctx)
        }
        val file = ctx.pathGuard.resolve(rawPath)
        val rel = ctx.pathGuard.relativeDisplayPath(file)
        if (!file.exists()) return@withContext ToolResult(false, "File not found: $rel", "未找到 $rel")
        if (file.isDirectory) return@withContext ToolResult(false, "$rel is a directory; use glob instead.", "$rel 是目录")
        if (SafeFileIo.isLikelyBinary(file)) {
            return@withContext ToolResult(false, "$rel appears to be a binary file (${file.length()} bytes).", "跳过二进制文件 $rel")
        }

        val requestedStart = (args.intVal("start_line") ?: 1).coerceAtLeast(1)
        val maxEnd = (args.intVal("end_line") ?: (requestedStart + MAX_LINES - 1))
            .coerceIn(requestedStart, requestedStart + MAX_LINES - 1)

        val bodyLines = mutableListOf<String>()
        var total = 0
        var bytesUsed = 0
        var actualEnd = requestedStart - 1
        var byteTruncated = false
        var lastLineText = ""

        file.bufferedReader(Charsets.UTF_8).use { reader ->
            while (true) {
                if ((total and 0x3F) == 0) currentCoroutineContext().ensureActive()
                val bounded = SafeFileIo.readLineTruncated(reader, MAX_SINGLE_LINE_CHARS) ?: break
                total++
                val clippedLine = if (bounded.truncated) {
                    "${bounded.text}... [line truncated at $MAX_SINGLE_LINE_CHARS chars]"
                } else {
                    bounded.text
                }
                lastLineText = clippedLine
                if (total in requestedStart..maxEnd && !byteTruncated) {
                    val formatted = "$total: $clippedLine\n"
                    if (bytesUsed + formatted.length > MAX_BYTES && actualEnd >= requestedStart) {
                        byteTruncated = true
                    } else {
                        bodyLines += formatted
                        bytesUsed += formatted.length
                        actualEnd = total
                    }
                }
            }
        }

        if (total == 0) return@withContext ToolResult(true, "File $rel is empty (0 lines).", "$rel (空文件)")
        val effectiveStart = requestedStart.coerceAtMost(total)
        if (requestedStart > total) {
            bodyLines += "$total: $lastLineText\n"
            actualEnd = total
        }

        val out = buildString {
            append("File: $rel (lines $effectiveStart-$actualEnd of $total)\n")
            bodyLines.forEach(::append)
            when {
                byteTruncated -> append("... (truncated at 32KB; pass start_line=${actualEnd + 1} to continue)")
                actualEnd < total -> append("... (${total - actualEnd} more lines; pass start_line=${actualEnd + 1} to read more)")
            }
        }.trimEnd()
        ToolResult(true, out, "$rel (L$effectiveStart-L$actualEnd/$total)")
    }

    private suspend fun readSpilledOutput(outputId: String, args: JsonObject, ctx: ToolContext): ToolResult {
        if (outputId.isEmpty()) return ToolResult(false, "Missing output_id in path 'output://<output_id>'.", "缺少 output_id")
        val syntheticArgs = buildJsonObject {
            put("output_id", outputId)
            args.intVal("start_line")?.let { put("start_line", it) }
            args.intVal("end_line")?.let { put("end_line", it) }
            args.str("pattern")?.let { put("pattern", it) }
            args.boolVal("case_sensitive")?.let { put("case_sensitive", it) }
        }
        return ReadToolOutputTool(spillStore).execute(syntheticArgs, ctx)
    }

    companion object {
        const val OUTPUT_URI_PREFIX = "output://"
        private const val MAX_LINES = 300
        private const val MAX_BYTES = 32 * 1024
        internal const val MAX_SINGLE_LINE_CHARS = 4_096
    }
}

class ListDirTool : AgentTool {
    override val name = "list_dir"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(name, "List files and directories inside the workspace as a compact tree.") {
        prop("path", "string", "Directory path relative to workspace root (default '.').")
        prop("max_depth", "integer", "Max traversal depth 1..4 (default 2).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("列举目录", args.str("path").orEmpty().ifBlank { "." })

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val dir = ctx.pathGuard.resolve(args.str("path"))
        val rel = ctx.pathGuard.relativeDisplayPath(dir)
        if (!dir.exists()) return@withContext ToolResult(false, "Directory not found: $rel", "目录不存在 $rel")
        if (!dir.isDirectory) return@withContext ToolResult(false, "$rel is not a directory.", "$rel 不是目录")

        val canonicalBasePath = resolveCanonicalContainedPath(dir, ctx.workspaceHostDir)
            ?: return@withContext ToolResult(false, "Directory escapes workspace.", "路径越界")
        val maxDepth = (args.intVal("max_depth") ?: 2).coerceIn(1, 4)
        val lines = mutableListOf<String>()
        val visitedDirs = HashSet<String>()
        var truncated = false

        fun walk(cur: File, depth: Int, indent: String) {
            val canonicalCur = SafeFileIo.safeRunCatching { cur.canonicalPath }.getOrNull() ?: return
            if (!visitedDirs.add(canonicalCur)) return
            val children = cur.listFiles()
                ?.filter { it.name !in IGNORED_DIRS }
                ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                ?: return
            for (child in children) {
                if (lines.size >= MAX_ENTRIES) {
                    truncated = true
                    return
                }
                val safe = resolveCanonicalContainedFile(child, canonicalBasePath, ctx.pathGuard) ?: continue
                if (safe.isDirectory) {
                    lines += "$indent${child.name}/"
                    if (depth < maxDepth) walk(safe, depth + 1, "$indent  ")
                } else if (safe.isFile) {
                    lines += "$indent${child.name} (${safe.length()} B)"
                }
            }
        }

        walk(dir, 1, "")
        val header = "Directory: $rel (${lines.size} entries${if (truncated) ", truncated" else ""})"
        val body = if (lines.isEmpty()) "$header\n(empty)" else "$header\n${lines.joinToString("\n")}"
        ToolResult(true, body, "$rel (${lines.size} 项)")
    }

    companion object {
        private const val MAX_ENTRIES = 200
    }
}
