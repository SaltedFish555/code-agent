package com.fish.codeagent.tasks

import com.fish.codeagent.runtime.SandboxExecOptions

enum class BackgroundTaskStatus(val label: String) {
    RUNNING("运行中"),
    EXITED("已退出"),
    KILLED("已终止"),
    FAILED("启动失败"),
    ;

    val isTerminal: Boolean
        get() = this != RUNNING
}

data class BackgroundTaskSnapshot(
    val taskId: String,
    val conversationId: Long,
    val workspaceId: String,
    val command: String,
    val cwd: String,
    val status: BackgroundTaskStatus,
    val exitCode: Int? = null,
    val startedAt: Long,
    val endedAt: Long? = null,
    val outputBytes: Long = 0L,
    val tailPreview: String = "",
    val logFilePath: String,
    val sandboxModeLabel: String,
    val blockedDomains: List<String> = emptyList(),
)

data class TaskOutputPage(
    val taskId: String,
    val status: BackgroundTaskStatus,
    val exitCode: Int?,
    val content: String,
    val totalChars: Long,
    val totalBytes: Long,
    val nextOffsetChars: Long,
    val truncated: Boolean,
    val logFilePath: String,
    val blockedDomains: List<String> = emptyList(),
)

data class StartTaskRequest(
    val conversationId: Long,
    val workspaceId: String,
    val command: String,
    val cwd: String,
    val sandbox: SandboxExecOptions = SandboxExecOptions(),
    val isDomainAllowed: ((String) -> Boolean)? = null,
    val sandboxModeLabel: String = sandbox.mode.shortLabel,
    val warmupMs: Long = DEFAULT_WARMUP_MS,
) {
    companion object {
        const val DEFAULT_WARMUP_MS = 1_500L
    }
}

data class StartTaskOutcome(
    val snapshot: BackgroundTaskSnapshot,
    val warmupOutput: String,
)

/**
 * Bounded in-memory UTF-16 character ring buffer keeping the latest [maxChars] characters
 * along with the cumulative character count appended since creation.
 */
internal class BoundedCharRingBuffer(
    private val maxChars: Int,
) {
    private val buffer = StringBuilder()
    private var totalAppendedChars: Long = 0L

    init {
        require(maxChars > 0) { "maxChars must be positive" }
    }

    val totalChars: Long
        get() = totalAppendedChars

    val startOffsetChars: Long
        get() = (totalAppendedChars - buffer.length.toLong()).coerceAtLeast(0L)

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        totalAppendedChars += chunk.length.toLong()
        if (chunk.length >= maxChars) {
            buffer.setLength(0)
            buffer.append(chunk, chunk.length - maxChars, chunk.length)
            return
        }
        buffer.append(chunk)
        val overflow = buffer.length - maxChars
        if (overflow > 0) {
            buffer.delete(0, overflow)
        }
    }

    fun snapshotText(): String = buffer.toString()

    fun tailLines(maxLines: Int, maxResultChars: Int = Int.MAX_VALUE): Pair<String, Boolean> {
        val text = buffer.toString()
        if (text.isEmpty()) return "" to (startOffsetChars > 0L)
        val hadTrailingNewline = text.endsWith('\n')
        val body = if (hadTrailingNewline) text.dropLast(1) else text
        val lines = body.split('\n')
        val droppedByBuffer = startOffsetChars > 0L
        val selected = if (lines.size > maxLines) {
            val joined = lines.takeLast(maxLines).joinToString("\n")
            if (hadTrailingNewline) "$joined\n" else joined
        } else {
            text
        }
        val lineTruncated = droppedByBuffer || lines.size > maxLines
        return if (selected.length > maxResultChars) {
            selected.takeLast(maxResultChars) to true
        } else {
            selected to lineTruncated
        }
    }

    fun sliceFrom(offsetChars: Long, maxResultChars: Int): Pair<String, Long>? {
        val start = startOffsetChars
        if (offsetChars < start) return null
        val localStart = (offsetChars - start).coerceIn(0L, buffer.length.toLong()).toInt()
        if (localStart >= buffer.length) return "" to totalAppendedChars
        val localEnd = minOf(buffer.length, localStart + maxResultChars)
        val slice = buffer.substring(localStart, localEnd)
        return slice to (start + localEnd.toLong())
    }
}
