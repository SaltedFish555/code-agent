package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.RuntimeCleaner
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class SpillResult(
    val text: String,
    val spilled: Boolean,
    val outputId: String? = null,
    val totalLines: Int = 0,
    val totalBytes: Int = 0,
)

data class SavedSpillOutput(val outputId: String, val file: File, val totalLines: Int, val totalBytes: Int)

data class SpilledLineEntry(val lineNumber: Int, val content: String)

data class SpilledRangeResult(
    val outputId: String,
    val totalLines: Int,
    val startLine: Int,
    val endLine: Int,
    val entries: List<SpilledLineEntry>,
    val byteTruncated: Boolean,
)

data class SpilledSearchResult(
    val outputId: String,
    val totalLines: Int,
    val totalMatches: Int,
    val entries: List<SpilledLineEntry>,
    val truncated: Boolean,
)

/**
 * Persists oversized tool outputs under `filesDir/tool_outputs/<convId>/<outputId>.log`
 * with bounded retention (max 40 files and 20MB total) so truncated outputs can be inspected
 * selectively via `read_tool_output` without bloating LLM context.
 */
class ToolOutputSpillStore(
    filesDir: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
    private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
) {
    private val rootDir = File(filesDir, ROOT_DIR_NAME)
    private val lock = Any()
    private val sequence = AtomicLong(0L)

    fun spillIfNeeded(
        conversationId: Long,
        toolName: String,
        rawOutput: String,
        inlineLimitChars: Int = DEFAULT_INLINE_LIMIT_CHARS,
    ): SpillResult {
        val safeLimit = inlineLimitChars.coerceAtLeast(MIN_INLINE_LIMIT_CHARS)
        val totalLines = countLines(rawOutput)
        if (rawOutput.length <= safeLimit) {
            return SpillResult(
                text = rawOutput,
                spilled = false,
                outputId = null,
                totalLines = totalLines,
                totalBytes = rawOutput.toByteArray(Charsets.UTF_8).size,
            )
        }

        val saved = saveOutput(conversationId, toolName, rawOutput)
        val sizeKb = maxOf(1, (saved.totalBytes + 512) / 1024)
        val footer = "[Output truncated: full ${saved.totalLines} lines ($sizeKb KB) saved as output://${saved.outputId}. " +
            "Call read_file(path=\"output://${saved.outputId}\", start_line=..., end_line=..., pattern=...) to inspect omitted sections.]"

        val previewBudget = (safeLimit - footer.length - 64).coerceAtLeast(256)
        val headSize = previewBudget * 2 / 5
        val tailSize = previewBudget - headSize
        val omitted = (rawOutput.length - headSize - tailSize).coerceAtLeast(0)

        val previewText = "${rawOutput.substring(0, headSize)}\n\n... ($omitted chars omitted) ...\n\n" +
            "${rawOutput.substring(rawOutput.length - tailSize)}\n\n$footer"
        return SpillResult(previewText, spilled = true, outputId = saved.outputId, totalLines = saved.totalLines, totalBytes = saved.totalBytes)
    }

    fun saveOutput(conversationId: Long, toolName: String, rawOutput: String): SavedSpillOutput = synchronized(lock) {
        val convDir = conversationDir(conversationId).apply { mkdirs() }
        val toolTag = toolName.lowercase(Locale.US).replace(NON_ALNUM_REGEX, "_").trim('_').take(12).ifEmpty { "tool" }
        val seq = sequence.incrementAndGet() % 10_000L
        val rand = UUID.randomUUID().toString().replace("-", "").take(4)
        // Timestamp + sequence first guarantees deterministic chronological sort order during pruning.
        val outputId = String.format(Locale.US, "out_%013d_%04d_%s_%s", System.currentTimeMillis(), seq, toolTag, rand)
        val target = File(convDir, "$outputId.log")
        SafeFileIo.writeTextAtomically(target, rawOutput)
        pruneLocked(keepFile = target)
        SavedSpillOutput(outputId, target, countLines(rawOutput), target.length().toInt())
    }

    fun resolveOutputFile(conversationId: Long, outputId: String): Result<File> {
        val trimmed = outputId.trim()
        if (!OUTPUT_ID_REGEX.matches(trimmed)) {
            return Result.failure(SecurityException("Invalid output_id '$trimmed': only alphanumeric, '_' and '-' characters are allowed."))
        }
        val convDir = conversationDir(conversationId).canonicalFile
        val target = File(convDir, "$trimmed.log").canonicalFile
        if (!target.toPath().startsWith(convDir.toPath())) {
            return Result.failure(SecurityException("Path traversal blocked for output_id '$trimmed'."))
        }
        if (!target.isFile) {
            return Result.failure(
                IllegalArgumentException("Spilled output '$trimmed' not found for this conversation (it may have expired or been pruned)."),
            )
        }
        return Result.success(target)
    }

    fun readRange(
        conversationId: Long,
        outputId: String,
        startLine: Int = 1,
        endLine: Int? = null,
        maxLines: Int = MAX_LINES_PER_READ,
        maxBytes: Int = MAX_BYTES_PER_READ,
    ): Result<SpilledRangeResult> {
        val file = resolveOutputFile(conversationId, outputId).getOrElse { return Result.failure(it) }
        val clampedMaxLines = maxLines.coerceIn(1, MAX_LINES_PER_READ)
        val effectiveStart = startLine.coerceAtLeast(1)
        val effectiveEnd = (endLine ?: (effectiveStart + clampedMaxLines - 1))
            .coerceIn(effectiveStart, effectiveStart + clampedMaxLines - 1)

        val entries = mutableListOf<SpilledLineEntry>()
        var totalLines = 0
        var bytesUsed = 0
        var byteTruncated = false

        file.bufferedReader(Charsets.UTF_8).useLines { seq ->
            seq.forEach { rawLine ->
                totalLines++
                if (totalLines in effectiveStart..effectiveEnd && !byteTruncated) {
                    val clipped = clipSingleLine(rawLine)
                    val lineBytes = clipped.length + 12
                    if (bytesUsed + lineBytes > maxBytes && entries.isNotEmpty()) {
                        byteTruncated = true
                    } else {
                        entries += SpilledLineEntry(totalLines, clipped)
                        bytesUsed += lineBytes
                    }
                }
            }
        }
        val lastLine = entries.lastOrNull()?.lineNumber ?: (effectiveStart - 1)
        return Result.success(SpilledRangeResult(outputId.trim(), totalLines, effectiveStart, lastLine, entries, byteTruncated))
    }

    fun searchPattern(
        conversationId: Long,
        outputId: String,
        regex: Regex,
        startLine: Int = 1,
        endLine: Int? = null,
        maxMatches: Int = MAX_LINES_PER_READ,
        maxBytes: Int = MAX_BYTES_PER_READ,
    ): Result<SpilledSearchResult> {
        val file = resolveOutputFile(conversationId, outputId).getOrElse { return Result.failure(it) }
        val clampedMaxMatches = maxMatches.coerceIn(1, MAX_LINES_PER_READ)
        val effectiveStart = startLine.coerceAtLeast(1)
        val effectiveEnd = endLine?.coerceAtLeast(effectiveStart)

        val entries = mutableListOf<SpilledLineEntry>()
        var totalLines = 0
        var totalMatches = 0
        var bytesUsed = 0
        var truncated = false

        file.bufferedReader(Charsets.UTF_8).useLines { seq ->
            seq.forEach { rawLine ->
                totalLines++
                if (totalLines < effectiveStart || (effectiveEnd != null && totalLines > effectiveEnd)) return@forEach
                if (regex.containsMatchIn(rawLine)) {
                    totalMatches++
                    if (entries.size < clampedMaxMatches && !truncated) {
                        val clipped = clipSingleLine(rawLine)
                        val lineBytes = clipped.length + 12
                        if (bytesUsed + lineBytes > maxBytes && entries.isNotEmpty()) {
                            truncated = true
                        } else {
                            entries += SpilledLineEntry(totalLines, clipped)
                            bytesUsed += lineBytes
                        }
                    } else {
                        truncated = true
                    }
                }
            }
        }
        return Result.success(SpilledSearchResult(outputId.trim(), totalLines, totalMatches, entries, truncated))
    }

    fun listSpilledFiles(): List<File> = synchronized(lock) { collectAllLogFilesLocked() }

    fun clearConversation(conversationId: Long) = synchronized(lock) {
        RuntimeCleaner.deleteTreeNoFollow(conversationDir(conversationId))
    }

    private fun pruneLocked(keepFile: File) {
        val keepCanonical = keepFile.canonicalPath
        val files = collectAllLogFilesLocked().sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        var remainingCount = files.size
        var totalBytes = files.sumOf { it.length() }

        for (file in files) {
            if (remainingCount <= maxFiles && totalBytes <= maxTotalBytes) break
            if (file.canonicalPath == keepCanonical) continue
            val size = file.length()
            if (file.delete()) {
                remainingCount--
                totalBytes -= size
                val parent = file.parentFile
                if (parent != null && parent != rootDir && parent.listFiles()?.isEmpty() == true) parent.delete()
            }
        }
    }

    private fun collectAllLogFilesLocked(): List<File> {
        if (!rootDir.isDirectory) return emptyList()
        return rootDir.listFiles()?.filter { it.isDirectory }
            ?.flatMap { convDir -> convDir.listFiles()?.filter { it.isFile && it.name.endsWith(".log") }.orEmpty() }
            .orEmpty()
    }

    private fun conversationDir(conversationId: Long): File = File(rootDir, conversationId.toString())

    private fun clipSingleLine(line: String): String =
        if (line.length > MAX_SINGLE_LINE_CHARS) line.take(MAX_SINGLE_LINE_CHARS) + "... (line clipped)" else line

    private fun countLines(text: String): Int {
        if (text.isEmpty()) return 0
        var lines = 1 + text.count { it == '\n' }
        if (text.endsWith("\n")) lines--
        return lines.coerceAtLeast(1)
    }

    companion object {
        const val ROOT_DIR_NAME = "tool_outputs"
        const val DEFAULT_INLINE_LIMIT_CHARS = 16 * 1024
        const val DEFAULT_MAX_FILES = 40
        const val DEFAULT_MAX_TOTAL_BYTES = 20L * 1024L * 1024L
        const val MAX_LINES_PER_READ = 250
        const val MAX_BYTES_PER_READ = 32 * 1024
        private const val MIN_INLINE_LIMIT_CHARS = 512
        private const val MAX_SINGLE_LINE_CHARS = 2000
        private const val SPILL_FOOTER_PREFIX = "[Output truncated:"
        private const val SPILL_FOOTER_MARKER = "Call read_file(path=\"output://"
        private const val LEGACY_SPILL_FOOTER_MARKER = "Call read_tool_output(output_id="
        private val OUTPUT_ID_REGEX = Regex("^[A-Za-z0-9_-]{4,64}$")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

        fun alreadySpilled(text: String): Boolean {
            val tail = if (text.length > 512) text.substring(text.length - 512) else text
            return tail.contains(SPILL_FOOTER_PREFIX) &&
                (tail.contains(SPILL_FOOTER_MARKER) || tail.contains(LEGACY_SPILL_FOOTER_MARKER))
        }
    }
}
