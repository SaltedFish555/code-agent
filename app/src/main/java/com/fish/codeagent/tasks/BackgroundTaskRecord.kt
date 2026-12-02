package com.fish.codeagent.tasks

import com.fish.codeagent.runtime.ManagedProcessHandle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe per-task runtime record owning the bounded in-memory ring buffer,
 * append-only capped log file stream (with independent lock so disk flushes never stall
 * UI snapshot reads), and immutable snapshot projection.
 */
internal class BackgroundTaskRecord(
    val seq: Long,
    val taskId: String,
    val conversationId: Long,
    val workspaceId: String,
    val command: String,
    val cwd: String,
    val startedAt: Long,
    val logFile: File,
    val sandboxModeLabel: String,
    val handle: ManagedProcessHandle?,
    private val ringBuffer: BoundedCharRingBuffer,
) {
    val stdinLock = Any()
    val killRequested = AtomicBoolean(false)
    val finalized = AtomicBoolean(false)
    val exitSignal = CompletableDeferred<Unit>()
    @Volatile var stdoutJob: Job? = null
    @Volatile var stderrJob: Job? = null
    @Volatile var monitorJob: Job? = null

    private val dataLock = Any()
    private val logLock = Any()

    @Volatile var status: BackgroundTaskStatus = BackgroundTaskStatus.RUNNING
        private set
    @Volatile var exitCode: Int? = null
        private set
    @Volatile var endedAt: Long? = null
        private set
    private var blockedDomains: List<String> = emptyList()
    private var outputBytes: Long = 0L
    private var lastSnapshotEmitMs: Long = 0L

    @Volatile private var logTruncated: Boolean = false
    private var logClosed: Boolean = false
    private var logBytesWritten: Long = 0L
    private var logStream: BufferedOutputStream? = null

    fun appendOutput(chunk: String, maxLogBytes: Long): Boolean {
        val bytes = chunk.toByteArray(StandardCharsets.UTF_8)
        val shouldEmit = synchronized(dataLock) {
            outputBytes += bytes.size.toLong()
            ringBuffer.append(chunk)
            val now = System.currentTimeMillis()
            if (now - lastSnapshotEmitMs >= STREAM_EMIT_INTERVAL_MS) {
                lastSnapshotEmitMs = now
                true
            } else {
                false
            }
        }
        synchronized(logLock) {
            writeLogBytesLocked(bytes, maxLogBytes)
        }
        return shouldEmit
    }

    private fun writeLogBytesLocked(bytes: ByteArray, maxLogBytes: Long) {
        if (logTruncated || logClosed) return
        val stream = logStream ?: runCatching {
            logFile.parentFile?.mkdirs()
            BufferedOutputStream(FileOutputStream(logFile, true))
        }.getOrNull()?.also { logStream = it } ?: return

        val remaining = maxLogBytes - logBytesWritten
        if (remaining <= 0L) {
            markLogTruncatedLocked(stream)
            return
        }
        val rawLimit = minOf(bytes.size.toLong(), remaining).toInt()
        val toWrite = if (rawLimit < bytes.size) safeUtf8PrefixLength(bytes, rawLimit) else rawLimit
        runCatching {
            if (toWrite > 0) {
                stream.write(bytes, 0, toWrite)
                logBytesWritten += toWrite.toLong()
            }
            if (rawLimit < bytes.size || logBytesWritten >= maxLogBytes) {
                markLogTruncatedLocked(stream)
            }
            stream.flush()
        }
    }

    private fun markLogTruncatedLocked(stream: BufferedOutputStream) {
        if (logTruncated) return
        logTruncated = true
        runCatching {
            stream.write(LOG_TRUNCATION_MARKER)
            stream.flush()
        }
    }

    fun flushLogStream() = synchronized(logLock) {
        runCatching { logStream?.flush() }
    }

    fun closeLogStream() = synchronized(logLock) {
        logClosed = true
        runCatching { logStream?.flush() }
        runCatching { logStream?.close() }
        logStream = null
    }

    fun captureBlockedDomains(): List<String> {
        val snap = handle?.blockedDomainsSnapshot().orEmpty()
        synchronized(dataLock) {
            if (snap.isNotEmpty()) {
                blockedDomains = snap
            }
            return blockedDomains
        }
    }

    fun markTerminal(
        status: BackgroundTaskStatus,
        exitCode: Int?,
        blockedDomains: List<String>,
        endedAt: Long,
    ) = synchronized(dataLock) {
        this.status = status
        this.exitCode = exitCode
        if (blockedDomains.isNotEmpty()) {
            this.blockedDomains = blockedDomains
        }
        this.endedAt = endedAt
    }

    fun totalChars(): Long = synchronized(dataLock) { ringBuffer.totalChars }

    fun ringStartOffsetChars(): Long = synchronized(dataLock) { ringBuffer.startOffsetChars }

    fun isLogTruncated(): Boolean = logTruncated

    fun snapshotRingText(): String = synchronized(dataLock) { ringBuffer.snapshotText() }

    fun tailLinesFromRing(maxLines: Int, maxChars: Int): Pair<String, Boolean> = synchronized(dataLock) {
        ringBuffer.tailLines(maxLines, maxChars)
    }

    fun sliceFromRing(offsetChars: Long, maxChars: Int): Pair<String, Long>? = synchronized(dataLock) {
        ringBuffer.sliceFrom(offsetChars, maxChars)
    }

    fun toSnapshot(): BackgroundTaskSnapshot = synchronized(dataLock) {
        val preview = ringBuffer.tailLines(TAIL_PREVIEW_LINES, TAIL_PREVIEW_CHARS).first.trim()
        val liveBlocked = if (status == BackgroundTaskStatus.RUNNING) {
            handle?.blockedDomainsSnapshot()?.takeIf { it.isNotEmpty() } ?: blockedDomains
        } else {
            blockedDomains
        }
        BackgroundTaskSnapshot(
            taskId = taskId,
            conversationId = conversationId,
            workspaceId = workspaceId,
            command = command,
            cwd = cwd,
            status = status,
            exitCode = exitCode,
            startedAt = startedAt,
            endedAt = endedAt,
            outputBytes = outputBytes,
            tailPreview = preview,
            logFilePath = logFile.absolutePath,
            sandboxModeLabel = sandboxModeLabel,
            blockedDomains = liveBlocked,
        )
    }

    companion object {
        private const val STREAM_EMIT_INTERVAL_MS = 150L
        private const val TAIL_PREVIEW_LINES = 6
        private const val TAIL_PREVIEW_CHARS = 480
        private val LOG_TRUNCATION_MARKER = "\n[log file capped at 2MB; newest output remains in ring buffer]\n"
            .toByteArray(StandardCharsets.UTF_8)

        /**
         * Adjusts [maxLen] downward if it falls in the middle of a multi-byte UTF-8 sequence.
         */
        internal fun safeUtf8PrefixLength(bytes: ByteArray, maxLen: Int): Int {
            var end = maxLen.coerceIn(0, bytes.size)
            if (end == 0 || end == bytes.size) return end
            // If the next byte is NOT a continuation byte (10xxxxxx), `end` is already a clean boundary.
            if ((bytes[end].toInt() and 0xC0) != 0x80) return end
            // Back up past the incomplete sequence's lead byte.
            var idx = end - 1
            while (idx > 0 && (bytes[idx].toInt() and 0xC0) == 0x80) {
                idx--
            }
            return idx
        }
    }
}
