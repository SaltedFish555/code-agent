package com.fish.codeagent.tasks

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.ManagedProcessHandle
import com.fish.codeagent.runtime.SandboxExecOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

fun interface ProcessStarter {
    fun start(
        command: String,
        cwd: String,
        sandbox: SandboxExecOptions,
        isDomainAllowed: ((String) -> Boolean)?,
    ): ManagedProcessHandle
}

class BackgroundTaskManager private constructor(
    filesDir: File,
    private val processStarter: ProcessStarter,
    private val maxConcurrentTasks: Int,
    private val maxRetainedLogs: Int,
    private val maxLogBytesPerTask: Long,
    private val ringBufferChars: Int,
    private val stopGracePeriodMs: Long,
    private val scope: CoroutineScope,
    private val ownsScope: Boolean,
) : Closeable {
    constructor(
        filesDir: File,
        processStarter: ProcessStarter,
        maxConcurrentTasks: Int = DEFAULT_MAX_CONCURRENT_TASKS,
        maxRetainedLogs: Int = DEFAULT_MAX_RETAINED_LOGS,
        maxLogBytesPerTask: Long = DEFAULT_MAX_LOG_BYTES_PER_TASK,
        ringBufferChars: Int = DEFAULT_RING_BUFFER_CHARS,
        stopGracePeriodMs: Long = DEFAULT_STOP_GRACE_PERIOD_MS,
        scope: CoroutineScope? = null,
    ) : this(
        filesDir, processStarter, maxConcurrentTasks, maxRetainedLogs, maxLogBytesPerTask,
        ringBufferChars, stopGracePeriodMs,
        scope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO),
        ownsScope = scope == null,
    )

    constructor(filesDir: File, runtime: LinuxRuntime) : this(filesDir, fromLinuxRuntime(runtime))

    private val logsDir: File = File(filesDir, LOGS_DIR_NAME)
    private val stateLock = Any()
    private val records = LinkedHashMap<String, BackgroundTaskRecord>()
    private val reservedSlots = AtomicLong(0L)
    private val sequence = AtomicLong(0L)

    private val _tasks = MutableStateFlow<List<BackgroundTaskSnapshot>>(emptyList())
    val tasks: StateFlow<List<BackgroundTaskSnapshot>> = _tasks.asStateFlow()

    suspend fun startTask(request: StartTaskRequest): Result<StartTaskOutcome> {
        val cleanCmd = request.command.trim()
        if (cleanCmd.isEmpty()) return Result.failure(IllegalArgumentException("后台命令不能为空"))

        val seq = sequence.incrementAndGet()
        val taskId = "bg_${seq}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val startedAt = System.currentTimeMillis()
        val logFile = File(logsDir, "$taskId.log")

        val slotGranted = synchronized(stateLock) {
            val activeCount = records.values.count { it.status == BackgroundTaskStatus.RUNNING } + reservedSlots.get()
            if (activeCount >= maxConcurrentTasks) {
                false
            } else {
                reservedSlots.incrementAndGet()
                true
            }
        }
        if (!slotGranted) {
            return Result.failure(IllegalStateException("后台任务数量已达上限（最多同时运行 $maxConcurrentTasks 个），请先停止不需要的任务。"))
        }

        var slotReleased = false
        var startedHandle: ManagedProcessHandle? = null
        val record: BackgroundTaskRecord
        try {
            val handle = withContext(Dispatchers.IO) {
                logsDir.mkdirs()
                processStarter.start(cleanCmd, request.cwd, request.sandbox, request.isDomainAllowed).also { startedHandle = it }
            }
            record = BackgroundTaskRecord(
                seq, taskId, request.conversationId, request.workspaceId, cleanCmd, request.cwd,
                startedAt, logFile, request.sandboxModeLabel, handle, BoundedCharRingBuffer(ringBufferChars),
            )
            synchronized(stateLock) {
                records[taskId] = record
                reservedSlots.decrementAndGet()
                slotReleased = true
            }
            startedHandle = null
        } catch (e: CancellationException) {
            closeLeakedHandle(startedHandle)
            throw e
        } catch (e: Exception) {
            closeLeakedHandle(startedHandle)
            val errMsg = e.message?.ifBlank { e.javaClass.simpleName } ?: e.javaClass.simpleName
            withContext(Dispatchers.IO) { recordFailedStart(seq, taskId, request, cleanCmd, startedAt, logFile, errMsg) }
            return Result.failure(e)
        } finally {
            if (!slotReleased) reservedSlots.decrementAndGet()
        }

        publishSnapshots()
        BackgroundTaskIoRunner.startIoAndMonitor(scope, record, maxLogBytesPerTask, ::publishSnapshots, ::finalizeRecord)

        try {
            if (request.warmupMs > 0L) withTimeoutOrNull(request.warmupMs) { record.exitSignal.await() }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { stopTask(taskId) }
            throw e
        }
        return Result.success(StartTaskOutcome(record.toSnapshot(), record.snapshotRingText().takeLast(WARMUP_OUTPUT_MAX_CHARS)))
    }

    fun listTasks(conversationId: Long? = null): List<BackgroundTaskSnapshot> {
        val all = synchronized(stateLock) { records.values.map { it.toSnapshot() } }
        return sortSnapshots(if (conversationId == null) all else all.filter { it.conversationId == conversationId })
    }

    fun getTask(taskId: String): BackgroundTaskSnapshot? = synchronized(stateLock) { records[taskId]?.toSnapshot() }

    suspend fun readOutput(taskId: String, tailLines: Int = DEFAULT_TAIL_LINES, offsetChars: Int? = null): Result<TaskOutputPage> {
        val record = synchronized(stateLock) { records[taskId] }
            ?: return Result.failure(IllegalArgumentException("未找到后台任务：$taskId"))
        return SafeFileIo.safeRunCatching {
            withContext(Dispatchers.IO) { BackgroundTaskLogStore.buildOutputPage(record, tailLines.coerceIn(1, MAX_TAIL_LINES), offsetChars) }
        }
    }

    suspend fun sendInput(taskId: String, input: String): Result<Unit> {
        val record = synchronized(stateLock) { records[taskId] }
            ?: return Result.failure(IllegalArgumentException("未找到后台任务：$taskId"))
        val handle = record.handle
        if (handle == null || record.status != BackgroundTaskStatus.RUNNING || !handle.process.isAlive) {
            return Result.failure(IllegalStateException("后台任务 $taskId 未处于运行中（${record.status.label}），无法发送输入。"))
        }
        return SafeFileIo.safeRunCatching {
            withContext(Dispatchers.IO) {
                synchronized(record.stdinLock) {
                    if (!handle.process.isAlive) error("后台任务 $taskId 已退出")
                    handle.process.outputStream.apply {
                        write(input.toByteArray(StandardCharsets.UTF_8))
                        flush()
                    }
                }
            }
        }
    }

    suspend fun stopTask(taskId: String): Result<BackgroundTaskSnapshot> {
        val record = synchronized(stateLock) { records[taskId] }
            ?: return Result.failure(IllegalArgumentException("未找到后台任务：$taskId"))
        if (record.status.isTerminal) return Result.success(record.toSnapshot())

        record.killRequested.set(true)
        val handle = record.handle
        return SafeFileIo.safeRunCatching {
            withContext(Dispatchers.IO) {
                if (handle != null) {
                    record.captureBlockedDomains()
                    val proc = handle.process
                    SafeFileIo.safeRunCatching { proc.destroy() }
                    val exitedGracefully = runInterruptible { proc.waitFor(stopGracePeriodMs, TimeUnit.MILLISECONDS) }
                    if (!exitedGracefully && proc.isAlive) {
                        SafeFileIo.safeRunCatching { proc.destroyForcibly() }
                        runInterruptible { proc.waitFor(FORCE_KILL_WAIT_MS, TimeUnit.MILLISECONDS) }
                    }
                    SafeFileIo.safeRunCatching { proc.outputStream.close() }
                    handle.close()
                }
            }
            val finished = withTimeoutOrNull(STOP_DRAIN_WAIT_MS) {
                record.exitSignal.await()
                true
            } ?: false
            if (!finished) {
                record.stdoutJob?.cancel()
                record.stderrJob?.cancel()
                record.handle?.process?.let { proc ->
                    SafeFileIo.safeRunCatching { proc.inputStream.close() }
                    SafeFileIo.safeRunCatching { proc.errorStream.close() }
                }
                withTimeoutOrNull(300L) {
                    record.stdoutJob?.join()
                    record.stderrJob?.join()
                }
                finalizeRecord(record, exitCode = record.exitCode)
            }
            record.toSnapshot()
        }
    }

    suspend fun stopAllForConversation(conversationId: Long) = stopMatching { it.conversationId == conversationId }

    suspend fun stopAllRunning() = stopMatching { true }

    private suspend fun stopMatching(predicate: (BackgroundTaskRecord) -> Boolean) {
        val runningIds = synchronized(stateLock) {
            records.values.filter { it.status == BackgroundTaskStatus.RUNNING && predicate(it) }.map { it.taskId }
        }
        runningIds.forEach { stopTask(it) }
    }

    override fun close() {
        val active = synchronized(stateLock) { records.values.toList() }
        for (rec in active) {
            rec.killRequested.set(true)
            rec.monitorJob?.cancel()
            rec.stdoutJob?.cancel()
            rec.stderrJob?.cancel()
            SafeFileIo.safeRunCatching { rec.handle?.close() }
            rec.closeLogStream()
        }
        if (ownsScope) scope.cancel()
    }

    private suspend fun closeLeakedHandle(handle: ManagedProcessHandle?) {
        handle?.let { leaked -> withContext(NonCancellable + Dispatchers.IO) { SafeFileIo.safeRunCatching { leaked.close() } } }
    }

    private fun finalizeRecord(record: BackgroundTaskRecord, exitCode: Int?) {
        if (!record.finalized.compareAndSet(false, true)) return
        val blocked = record.captureBlockedDomains()
        record.handle?.process?.let { proc ->
            SafeFileIo.safeRunCatching { proc.inputStream.close() }
            SafeFileIo.safeRunCatching { proc.errorStream.close() }
        }
        SafeFileIo.safeRunCatching { record.handle?.close() }
        record.closeLogStream()

        val finalStatus = if (record.killRequested.get()) BackgroundTaskStatus.KILLED else BackgroundTaskStatus.EXITED
        record.markTerminal(finalStatus, exitCode, blocked, System.currentTimeMillis())
        BackgroundTaskLogStore.pruneFinishedLogs(logsDir, stateLock, records, maxRetainedLogs)
        publishSnapshots()
        record.exitSignal.complete(Unit)
    }

    private fun recordFailedStart(
        seq: Long,
        taskId: String,
        request: StartTaskRequest,
        cleanCmd: String,
        startedAt: Long,
        logFile: File,
        errorMessage: String,
    ) {
        val record = BackgroundTaskRecord(
            seq, taskId, request.conversationId, request.workspaceId, cleanCmd, request.cwd,
            startedAt, logFile, request.sandboxModeLabel, handle = null, BoundedCharRingBuffer(ringBufferChars),
        )
        record.finalized.set(true)
        record.markTerminal(BackgroundTaskStatus.FAILED, -1, emptyList(), System.currentTimeMillis())
        // Register in `records` BEFORE creating `logFile` so concurrent `pruneFinishedLogs` never treats it as an orphan.
        synchronized(stateLock) { records[taskId] = record }
        SafeFileIo.safeRunCatching { logsDir.mkdirs() }
        record.appendOutput("[start failed] $errorMessage\n", maxLogBytesPerTask)
        record.closeLogStream()
        record.exitSignal.complete(Unit)
        BackgroundTaskLogStore.pruneFinishedLogs(logsDir, stateLock, records, maxRetainedLogs)
        publishSnapshots()
    }

    private fun publishSnapshots() {
        _tasks.value = sortSnapshots(synchronized(stateLock) { records.values.map { it.toSnapshot() } })
    }

    private fun sortSnapshots(list: List<BackgroundTaskSnapshot>): List<BackgroundTaskSnapshot> = list.sortedWith(
        compareBy<BackgroundTaskSnapshot> { if (it.status == BackgroundTaskStatus.RUNNING) 0 else 1 }.thenByDescending { it.startedAt },
    )

    companion object {
        const val LOGS_DIR_NAME = "bg_tasks"
        const val DEFAULT_MAX_CONCURRENT_TASKS = 5
        const val DEFAULT_MAX_RETAINED_LOGS = 20
        const val DEFAULT_MAX_LOG_BYTES_PER_TASK = 2L * 1024L * 1024L
        const val DEFAULT_RING_BUFFER_CHARS = 64 * 1024
        const val DEFAULT_STOP_GRACE_PERIOD_MS = 1_500L
        const val DEFAULT_TAIL_LINES = 80
        private const val MAX_TAIL_LINES = 500
        private const val WARMUP_OUTPUT_MAX_CHARS = 8 * 1024
        private const val FORCE_KILL_WAIT_MS = 1_000L
        private const val STOP_DRAIN_WAIT_MS = 1_500L

        fun fromLinuxRuntime(runtime: LinuxRuntime): ProcessStarter = ProcessStarter { command, cwd, sandbox, isDomainAllowed ->
            runtime.startProcess(command = command, cwd = cwd, sandbox = sandbox, isDomainAllowed = isDomainAllowed, redirectErrorStream = true)
        }
    }
}
