package com.fish.codeagent.tasks

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * Manages asynchronous stdout/stderr draining and process-exit monitoring for [BackgroundTaskManager]
 * using interruptible reads so cancellation never leaks Dispatchers.IO threads.
 */
internal object BackgroundTaskIoRunner {
    private const val STREAM_BUF_CHARS = 4096
    private const val STREAM_DRAIN_AFTER_EXIT_MS = 1_500L

    fun startIoAndMonitor(
        scope: CoroutineScope,
        record: BackgroundTaskRecord,
        maxLogBytesPerTask: Long,
        onPublish: () -> Unit,
        onFinalize: (BackgroundTaskRecord, Int?) -> Unit,
    ) {
        val handle = record.handle ?: return
        val process = handle.process

        val stdoutJob = scope.launch(Dispatchers.IO) {
            drainIntoRecord(record, process.inputStream, maxLogBytesPerTask, onPublish)
        }
        val stderrJob = scope.launch(Dispatchers.IO) {
            drainIntoRecord(record, process.errorStream, maxLogBytesPerTask, onPublish)
        }
        record.stdoutJob = stdoutJob
        record.stderrJob = stderrJob

        val monitorJob = scope.launch(Dispatchers.IO) {
            var exitCode: Int? = null
            try {
                exitCode = runInterruptible { process.waitFor() }
                withTimeoutOrNull(STREAM_DRAIN_AFTER_EXIT_MS) {
                    stdoutJob.join()
                    stderrJob.join()
                }
            } catch (e: CancellationException) {
                SafeFileIo.safeRunCatching { handle.close() }
                throw e
            } catch (_: Exception) {
                // Process interrupted or already terminated
            } finally {
                withContext(NonCancellable) {
                    stdoutJob.cancel()
                    stderrJob.cancel()
                    withTimeoutOrNull(300L) {
                        stdoutJob.join()
                        stderrJob.join()
                    }
                    onFinalize(record, exitCode)
                }
            }
        }
        record.monitorJob = monitorJob
    }

    private suspend fun drainIntoRecord(
        record: BackgroundTaskRecord,
        stream: InputStream,
        maxLogBytesPerTask: Long,
        onPublish: () -> Unit,
    ) {
        try {
            InputStreamReader(stream, StandardCharsets.UTF_8).use { reader ->
                val buf = CharArray(STREAM_BUF_CHARS)
                while (true) {
                    val readCount = runInterruptible { reader.read(buf) }
                    if (readCount <= 0) break
                    val chunk = String(buf, 0, readCount)
                    val shouldEmit = record.appendOutput(chunk, maxLogBytesPerTask)
                    if (shouldEmit) {
                        onPublish()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Stream closed on process termination or forced kill
        }
    }
}
