package com.fish.codeagent.tasks

import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Handles paginated log reading (combining in-memory ring buffer and capped on-disk log files
 * without offset regression loops) and bounded disk log pruning for [BackgroundTaskManager].
 */
internal object BackgroundTaskLogStore {
    private const val MAX_PAGE_CHARS = 24 * 1024

    fun buildOutputPage(record: BackgroundTaskRecord, tailLines: Int, offsetChars: Int?): TaskOutputPage {
        val snap = record.toSnapshot()
        if (offsetChars != null) {
            val safeOffset = offsetChars.coerceAtLeast(0).toLong()
            record.sliceFromRing(safeOffset, MAX_PAGE_CHARS)?.let { (content, nextOffset) ->
                val totalChars = record.totalChars()
                return pageOf(snap, content, totalChars, nextOffset, nextOffset < totalChars)
            }

            // Requested offset is earlier than in-memory ring buffer: read from disk log file.
            record.flushLogStream()
            val fullText = if (record.logFile.isFile) record.logFile.readText(StandardCharsets.UTF_8) else record.snapshotRingText()
            val totalChars = maxOf(record.totalChars(), fullText.length.toLong())
            val ringStart = record.ringStartOffsetChars()

            // If offset falls inside the evicted gap between capped disk log and live ring buffer,
            // jump straight into the ring buffer so pagination is strictly monotonic (no infinite loop).
            if (safeOffset >= fullText.length.toLong()) {
                if (ringStart > safeOffset) {
                    record.sliceFromRing(ringStart, MAX_PAGE_CHARS)?.let { (ringText, ringNext) ->
                        val content = "[... skipped ${ringStart - safeOffset} evicted chars between capped log and ring buffer ...]\n$ringText"
                        return pageOf(snap, content, totalChars, ringNext, ringNext < totalChars)
                    }
                }
                return pageOf(snap, "", totalChars, totalChars, false)
            }

            val startIdx = safeOffset.toInt()
            val endIdx = minOf(fullText.length, startIdx + MAX_PAGE_CHARS)
            val nextOffset = if (endIdx >= fullText.length && record.isLogTruncated() && ringStart > endIdx.toLong()) {
                ringStart
            } else {
                endIdx.toLong()
            }
            return pageOf(snap, fullText.substring(startIdx, endIdx), totalChars, nextOffset, nextOffset < totalChars)
        }

        val (tailText, truncated) = record.tailLinesFromRing(tailLines, MAX_PAGE_CHARS)
        val totalChars = record.totalChars()
        return pageOf(snap, tailText, totalChars, totalChars, truncated || record.isLogTruncated())
    }

    private fun pageOf(
        snap: BackgroundTaskSnapshot,
        content: String,
        totalChars: Long,
        nextOffsetChars: Long,
        truncated: Boolean,
    ): TaskOutputPage = TaskOutputPage(
        taskId = snap.taskId,
        status = snap.status,
        exitCode = snap.exitCode,
        content = content,
        totalChars = totalChars,
        totalBytes = snap.outputBytes,
        nextOffsetChars = nextOffsetChars,
        truncated = truncated,
        logFilePath = snap.logFilePath,
        blockedDomains = snap.blockedDomains,
    )

    fun pruneFinishedLogs(
        logsDir: File,
        stateLock: Any,
        records: LinkedHashMap<String, BackgroundTaskRecord>,
        maxRetainedLogs: Int,
    ) {
        val safeMaxRetained = maxRetainedLogs.coerceAtLeast(0)
        // Snapshot on-disk logs BEFORE acquiring stateLock so newly registered tasks aren't treated as orphans.
        val diskLogsWithMtime = logsDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.map { it to it.lastModified() }.orEmpty()
        val filesToDelete = mutableListOf<File>()
        synchronized(stateLock) {
            val excess = records.values
                .filter { it.status.isTerminal }
                .sortedWith(compareByDescending<BackgroundTaskRecord> { it.endedAt ?: it.startedAt }.thenByDescending { it.seq })
                .drop(safeMaxRetained)
            for (old in excess) {
                records.remove(old.taskId)
                filesToDelete.add(old.logFile)
            }
            val activeNames = records.values.mapTo(HashSet(records.size * 2 + 1)) { it.logFile.name }
            val evictedNames = filesToDelete.mapTo(HashSet(filesToDelete.size * 2 + 1)) { it.name }
            val allowedOrphans = (safeMaxRetained - activeNames.size).coerceAtLeast(0)
            filesToDelete += diskLogsWithMtime
                .filter { (file, _) -> file.name !in activeNames && file.name !in evictedNames }
                .sortedByDescending { (_, mtime) -> mtime }
                .drop(allowedOrphans)
                .map { (file, _) -> file }
        }
        filesToDelete.forEach { file -> SafeFileIo.safeRunCatching { if (file.exists()) file.delete() } }
    }
}
