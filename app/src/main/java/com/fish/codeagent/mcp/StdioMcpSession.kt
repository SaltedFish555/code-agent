package com.fish.codeagent.mcp

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.ProcessSpec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

internal data class StdioProcessHandle(val process: Process, val onClose: () -> Unit = {})

/**
 * MCP stdio client speaking newline-delimited JSON-RPC 2.0 over a child process.
 * Uses a dedicated bounded stdout reader thread + per-request [CompletableDeferred] so request
 * timeouts, process crashes, and cancellations never deadlock the session mutex or OOM.
 */
class StdioMcpSession private constructor(
    private val config: McpServerConfig,
    private val initTimeoutMs: Long,
    private val callTimeoutMs: Long,
    private val handleStarter: suspend () -> StdioProcessHandle,
) : McpClientSession {
    constructor(
        config: McpServerConfig,
        initTimeoutMs: Long = INIT_TIMEOUT_MS,
        callTimeoutMs: Long = CALL_TIMEOUT_MS,
        processSpecBuilder: () -> ProcessSpec,
    ) : this(
        config = config,
        initTimeoutMs = initTimeoutMs,
        callTimeoutMs = callTimeoutMs,
        handleStarter = { startProcessFromSpec(config, processSpecBuilder()) },
    )

    private val nextId = AtomicInteger(1)
    private val lifecycleMutex = Mutex()
    private val writeLock = Any()
    private val closeLock = Any()
    private val stderrTail = StringBuilder()
    private val pendingRequests = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val sessionFailure = AtomicReference<Throwable?>(null)

    @Volatile private var process: Process? = null
    @Volatile private var closeCallback: (() -> Unit)? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile private var reader: BufferedReader? = null
    @Volatile private var initialized: Boolean = false

    override suspend fun initialize(): Result<Unit> = SafeFileIo.safeRunCatching {
        lifecycleMutex.withLock { startFreshProcessLocked() }
        val id = nextId.getAndIncrement()
        McpProtocol.unwrapResult(sendAndReceive(id, McpProtocol.buildInitializeRequest(id), initTimeoutMs))
        withContext(Dispatchers.IO) { writeLine(McpProtocol.buildInitializedNotification().toString()) }
        initialized = true
    }

    override suspend fun listTools(): Result<List<McpToolInfo>> = SafeFileIo.safeRunCatching {
        requireAliveInitializedSession()
        McpProtocol.collectPaginatedTools(config) { cursor ->
            val id = nextId.getAndIncrement()
            McpProtocol.unwrapResult(sendAndReceive(id, McpProtocol.buildToolsListRequest(id, cursor), initTimeoutMs))
        }
    }

    override suspend fun callTool(name: String, arguments: JsonObject): Result<McpCallResult> =
        SafeFileIo.safeRunCatching {
            requireAliveInitializedSession()
            val id = nextId.getAndIncrement()
            val resp = sendAndReceive(id, McpProtocol.buildToolsCallRequest(id, name, arguments), callTimeoutMs)
            McpProtocol.parseToolCallResult(McpProtocol.unwrapResult(resp))
        }

    override fun close() {
        val closeError = McpSessionExpiredException("MCP stdio 会话已关闭")
        initialized = false
        sessionFailure.compareAndSet(null, closeError)
        failAllPending(closeError)
        val detachedWriter: BufferedWriter?
        val detachedReader: BufferedReader?
        val detachedProcess: Process?
        val detachedCleanup: (() -> Unit)?
        synchronized(closeLock) {
            detachedWriter = synchronized(writeLock) { writer.also { writer = null } }
            detachedReader = reader.also { reader = null }
            detachedProcess = process.also { process = null }
            detachedCleanup = closeCallback.also { closeCallback = null }
        }
        if (detachedWriter == null && detachedReader == null && detachedProcess == null && detachedCleanup == null) return
        // Terminate child BEFORE closing detachedReader so blocked BufferedReader.read() releases Reader.lock.
        CLEANUP_EXECUTOR.execute {
            SafeFileIo.safeRunCatching { detachedWriter?.close() }
            detachedProcess?.let(::terminateWithGrace)
            SafeFileIo.safeRunCatching { detachedReader?.close() }
            SafeFileIo.safeRunCatching { detachedCleanup?.invoke() }
        }
    }

    private fun requireAliveInitializedSession() {
        val current = process
        if (!initialized || current == null || !current.isAlive) {
            throw sessionFailure.get() ?: McpSessionExpiredException("MCP stdio 进程未就绪或已退出，需要重新初始化")
        }
    }

    private suspend fun startFreshProcessLocked() {
        close()
        synchronized(stderrTail) { stderrTail.setLength(0) }
        sessionFailure.set(null)
        initialized = false
        val handle = withContext(Dispatchers.IO) { handleStarter() }
        val started = handle.process
        val outWriter = BufferedWriter(OutputStreamWriter(started.outputStream, StandardCharsets.UTF_8))
        val inReader = BufferedReader(InputStreamReader(started.inputStream, StandardCharsets.UTF_8))
        process = started
        closeCallback = handle.onClose
        synchronized(writeLock) { writer = outWriter }
        reader = inReader
        startStderrDrainThread(started)
        startStdoutReaderThread(started, inReader)
    }

    private fun startStderrDrainThread(started: Process) {
        Thread({
            SafeFileIo.safeRunCatching {
                BufferedReader(InputStreamReader(started.errorStream, StandardCharsets.UTF_8)).use { errReader ->
                    val buf = CharArray(512)
                    while (true) {
                        val n = errReader.read(buf)
                        if (n <= 0) break
                        if (process === started) {
                            synchronized(stderrTail) {
                                stderrTail.append(buf, 0, n)
                                if (stderrTail.length > MAX_STDERR_TAIL_CHARS) {
                                    stderrTail.delete(0, stderrTail.length - MAX_STDERR_TAIL_CHARS)
                                }
                            }
                        }
                    }
                }
            }
        }, "mcp-stderr-${config.sanitizedSlug()}").apply {
            isDaemon = true
            start()
        }
    }

    private fun startStdoutReaderThread(started: Process, inReader: BufferedReader) {
        val overflowMsg = "MCP stdio 单行输出超过最大限制（${MAX_STDOUT_LINE_CHARS / 1024}KB）"
        Thread({
            try {
                while (true) {
                    val line = SafeFileIo.readLineBounded(inReader, MAX_STDOUT_LINE_CHARS, overflowMsg) ?: break
                    val trimmed = line.trim()
                    if (!trimmed.startsWith("{")) continue
                    val obj = SafeFileIo.safeRunCatching { McpProtocol.json.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: continue
                    val respId = obj["id"]?.jsonPrimitive?.intOrNull ?: continue
                    pendingRequests.remove(respId)?.complete(obj)
                }
                if (process === started) {
                    val err = synchronized(stderrTail) { stderrTail.toString().trim() }
                    failSession(McpSessionExpiredException("MCP stdio 进程已退出${if (err.isNotBlank()) "：${err.takeLast(300)}" else ""}"))
                }
            } catch (e: Exception) {
                if (process === started) failSession(McpSessionExpiredException("MCP stdio 读取通道中断：${e.message}"))
            }
        }, "mcp-stdout-${config.sanitizedSlug()}").apply {
            isDaemon = true
            start()
        }
    }

    private fun failSession(error: Throwable) {
        initialized = false
        sessionFailure.compareAndSet(null, error)
        failAllPending(error)
    }

    private fun failAllPending(error: Throwable) {
        for (k in pendingRequests.keys.toList()) pendingRequests.remove(k)?.completeExceptionally(error)
    }

    private fun writeLine(line: String) {
        synchronized(writeLock) {
            val w = writer ?: throw McpSessionExpiredException("MCP stdio 进程未启动")
            try {
                w.write(line)
                w.write("\n")
                w.flush()
            } catch (e: IOException) {
                throw McpSessionExpiredException("MCP stdio 写入失败：${e.message}")
            }
        }
    }

    private suspend fun sendAndReceive(id: Int, payload: JsonObject, timeoutMs: Long): JsonObject {
        val deferred = CompletableDeferred<JsonObject>()
        pendingRequests[id] = deferred
        sessionFailure.get()?.let { existingErr ->
            pendingRequests.remove(id)
            throw existingErr
        }
        return try {
            withContext(Dispatchers.IO) { writeLine(payload.toString()) }
            withTimeoutOrNull(timeoutMs) { deferred.await() } ?: throw McpTimeoutException("MCP stdio 请求超时 (${timeoutMs}ms)")
        } finally {
            pendingRequests.remove(id)
        }
    }

    private fun terminateWithGrace(p: Process) {
        SafeFileIo.safeRunCatching {
            if (p.isAlive) {
                p.destroy()
                if (!p.waitFor(DESTROY_GRACE_MS, TimeUnit.MILLISECONDS) && p.isAlive) {
                    p.destroyForcibly()
                    p.waitFor(200L, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    companion object {
        internal const val INIT_TIMEOUT_MS = 30_000L
        internal const val CALL_TIMEOUT_MS = 60_000L
        internal const val MAX_STDOUT_LINE_CHARS = 2 * 1024 * 1024
        private const val MAX_STDERR_TAIL_CHARS = 2000
        private const val DESTROY_GRACE_MS = 150L
        private val CLEANUP_EXECUTOR = Dispatchers.IO.asExecutor()

        internal fun startProcessFromSpec(config: McpServerConfig, spec: ProcessSpec): StdioProcessHandle {
            val extraEnv = McpManager.extractValidatedEnvVars(config)
            val pb = ProcessBuilder(listOf(spec.executable) + spec.args)
            pb.environment().putAll(spec.env)
            extraEnv.forEach { (k, v) -> if (k !in spec.env) pb.environment()[k] = v }
            return StdioProcessHandle(process = pb.start())
        }

        internal fun fromHandleStarter(
            config: McpServerConfig,
            initTimeoutMs: Long = INIT_TIMEOUT_MS,
            callTimeoutMs: Long = CALL_TIMEOUT_MS,
            handleStarter: suspend () -> StdioProcessHandle,
        ): StdioMcpSession = StdioMcpSession(config, initTimeoutMs, callTimeoutMs, handleStarter)
    }
}
