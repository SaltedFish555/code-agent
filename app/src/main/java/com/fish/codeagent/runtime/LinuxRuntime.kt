package com.fish.codeagent.runtime

import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.sandbox.SandboxNetworkProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

data class ExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean,
    val blockedDomains: List<String> = emptyList(),
) {
    val isSuccess: Boolean get() = exitCode == 0 && !timedOut
}

class ManagedProcessHandle(
    val process: Process,
    private val closeAction: () -> Unit = {},
    private val blockedDomainsProvider: () -> List<String> = { emptyList() },
) : Closeable {
    private val closed = AtomicBoolean(false)

    fun blockedDomainsSnapshot(): List<String> = blockedDomainsProvider()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        terminateProcessGracefully(process)
        runCatching { closeAction() }
    }
}

private fun terminateProcessGracefully(process: Process, graceMs: Long = 150L) {
    runCatching { process.outputStream.close() }
    // Best-effort descendant cleanup on runtimes supporting Java 9+ / API 34+ Process.descendants()
    runCatching {
        val stream = Process::class.java.getMethod("descendants").invoke(process) as? java.util.stream.Stream<*>
        stream?.use { s ->
            val destroyForcibly = Class.forName("java.lang.ProcessHandle").getMethod("destroyForcibly")
            s.forEach { ph -> runCatching { destroyForcibly.invoke(ph) } }
        }
    }
    runCatching {
        if (process.isAlive) {
            process.destroy()
            if (!process.waitFor(graceMs, TimeUnit.MILLISECONDS) && process.isAlive) {
                process.destroyForcibly()
                process.waitFor(200L, TimeUnit.MILLISECONDS)
            }
        }
    }
}

class LinuxRuntime(
    private val paths: RuntimePaths,
) {
    fun isReady(): Boolean =
        paths.markerFile.exists() &&
            (paths.rootfsDir.resolve("bin/bash").exists() || paths.rootfsDir.resolve("usr/bin/bash").exists())

    fun startProcess(
        command: String,
        cwd: String = "/root",
        disableSeccomp: Boolean = false,
        sandbox: SandboxExecOptions = SandboxExecOptions(),
        isDomainAllowed: ((String) -> Boolean)? = null,
        redirectErrorStream: Boolean = true,
    ): ManagedProcessHandle {
        check(paths.prootExecutable.exists()) { "未找到 libproot.so: ${paths.prootExecutable.path}" }
        check(isReady()) { "Linux 环境尚未安装" }
        paths.ensureSupportDirs()

        val isSandboxed = sandbox.mode != SandboxMode.FULL_ACCESS
        if (isSandboxed && !paths.ensureSandboxPreloadExtracted() && paths.hasPreloadProvider() && !paths.sandboxPreloadLib.isFile) {
            throw IllegalStateException("沙箱守护库 libca_sandbox.so 释放失败，拒绝在无保护状态下启动沙箱进程")
        }
        val proxy = if (isSandboxed && sandbox.networkMode == SandboxNetworkMode.ALLOWLIST_PROXY) {
            SandboxNetworkProxy(isDomainAllowed ?: { false })
        } else {
            null
        }
        val invocationDirs = if (isSandboxed && sandbox.invocationTmpDir == null && sandbox.invocationShmDir == null) {
            paths.createInvocationSandboxDirs()
        } else {
            null
        }

        val effectiveSandbox = sandbox.copy(
            proxyPort = proxy?.port ?: sandbox.proxyPort,
            invocationTmpDir = invocationDirs?.first ?: sandbox.invocationTmpDir,
            invocationShmDir = invocationDirs?.second ?: sandbox.invocationShmDir,
        )
        // NOTE: Do not set `ulimit -u` (RLIMIT_NPROC) here — on Android all app threads share the same UID.
        val wrappedCommand = if (isSandboxed) {
            "ulimit -c 0 2>/dev/null || true; ulimit -f 262144 2>/dev/null || true\n$command"
        } else {
            command
        }

        val process = try {
            val spec = ProotCommand.build(
                paths = paths,
                cmd = listOf("/bin/bash", "-lc", wrappedCommand),
                cwd = cwd,
                disableSeccomp = disableSeccomp,
                sandbox = effectiveSandbox,
            )
            ProcessBuilder(listOf(spec.executable) + spec.args).apply {
                directory(paths.filesDir)
                environment().putAll(spec.env)
                redirectErrorStream(redirectErrorStream)
            }.start()
        } catch (t: Throwable) {
            cleanupResources(proxy, invocationDirs)
            throw t
        }
        return ManagedProcessHandle(
            process = process,
            closeAction = { cleanupResources(proxy, invocationDirs) },
            blockedDomainsProvider = { proxy?.blockedDomainsSnapshot().orEmpty() },
        )
    }

    suspend fun exec(
        command: String,
        cwd: String = "/root",
        timeout: Duration = 60.seconds,
        disableSeccomp: Boolean = false,
        sandbox: SandboxExecOptions = SandboxExecOptions(),
        isDomainAllowed: ((String) -> Boolean)? = null,
        onOutput: (String) -> Unit = {},
    ): ExecResult = withContext(Dispatchers.IO) {
        if (!paths.prootExecutable.exists()) {
            return@withContext ExecResult(-1, "", "未找到 libproot.so: ${paths.prootExecutable.path}", false)
        }
        if (!isReady()) return@withContext ExecResult(-1, "", "Linux 环境尚未安装", false)

        val handle = startProcess(
            command = command,
            cwd = cwd,
            disableSeccomp = disableSeccomp,
            sandbox = sandbox,
            isDomainAllowed = isDomainAllowed,
            redirectErrorStream = false,
        )
        executeHandle(handle = handle, timeout = timeout, onOutput = onOutput)
    }

    internal suspend fun executeHandle(
        handle: ManagedProcessHandle,
        timeout: Duration,
        onOutput: (String) -> Unit = {},
        maxCaptureChars: Int = MAX_CAPTURE_CHARS,
    ): ExecResult = withContext(Dispatchers.IO) {
        val process = handle.process
        // Close stdin immediately so non-interactive commands reading stdin receive EOF instead of hanging.
        runCatching { process.outputStream.close() }

        val stdoutBuf = CappedOutputBuffer(maxCaptureChars)
        val stderrBuf = CappedOutputBuffer(maxCaptureChars)
        val outputCallbackLock = Any()
        val safeOnOutput: (String) -> Unit = { chunk -> synchronized(outputCallbackLock) { onOutput(chunk) } }

        // Run blocking pipe readers on detached daemon threads so orphan grandchildren never block cancellation/timeout.
        val drainLatch = CountDownLatch(2)
        val stdoutThread = startDrainThread("linux-runtime-stdout", process.inputStream, stdoutBuf, drainLatch, safeOnOutput)
        val stderrThread = startDrainThread("linux-runtime-stderr", process.errorStream, stderrBuf, drainLatch, safeOnOutput)
        val abortNow = {
            terminateProcessGracefully(process, graceMs = 50L)
            stdoutThread.interrupt()
            stderrThread.interrupt()
        }

        try {
            NetworkSafety.withImmediateCancellation(onCancel = abortNow) {
                val exited = waitForProcessWithTimeout(process, timeout)
                val blockedDomains = handle.blockedDomainsSnapshot()
                if (exited) {
                    val code = process.exitValue()
                    drainLatch.await(STREAM_DRAIN_AFTER_EXIT_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    currentCoroutineContext().ensureActive()
                    ExecResult(code, stdoutBuf.snapshot(), stderrBuf.snapshot(), timedOut = false, blockedDomains = blockedDomains)
                } else {
                    terminateProcessGracefully(process)
                    drainLatch.await(STREAM_DRAIN_AFTER_KILL_TIMEOUT.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    currentCoroutineContext().ensureActive()
                    val partialStderr = stderrBuf.snapshot()
                    val timeoutNotice = "命令执行超时（>${timeout.inWholeSeconds}s）"
                    val combinedStderr = if (partialStderr.isBlank()) timeoutNotice else "$partialStderr\n$timeoutNotice"
                    ExecResult(-1, stdoutBuf.snapshot(), combinedStderr, timedOut = true, blockedDomains = blockedDomains)
                }
            }
        } catch (e: CancellationException) {
            abortNow()
            throw e
        } finally {
            handle.close()
        }
    }

    suspend fun selfCheck(): ExecResult =
        exec("uname -a && grep -E '^(PRETTY_NAME|VERSION_ID)=' /etc/os-release && echo \"USER=$(id -un) PWD=$(pwd)\"")

    private fun startDrainThread(
        name: String,
        stream: InputStream,
        target: CappedOutputBuffer,
        latch: CountDownLatch,
        onOutput: (String) -> Unit,
    ): Thread = Thread({
        try {
            drainStream(stream, target, onOutput)
        } finally {
            latch.countDown()
        }
    }, name).apply {
        isDaemon = true
        start()
    }

    private suspend fun waitForProcessWithTimeout(process: Process, timeout: Duration): Boolean {
        val ctx = currentCoroutineContext()
        val deadlineNanos = System.nanoTime() + timeout.inWholeNanoseconds.coerceAtLeast(0L)
        while (true) {
            ctx.ensureActive()
            val remainingNanos = deadlineNanos - System.nanoTime()
            if (remainingNanos <= 0L) return !process.isAlive
            val sliceMs = minOf(remainingNanos / 1_000_000L + 1L, WAIT_POLL_SLICE_MS)
            if (process.waitFor(sliceMs, TimeUnit.MILLISECONDS)) return true
        }
    }

    private fun cleanupResources(proxy: SandboxNetworkProxy?, dirs: Pair<File, File>?) {
        runCatching { proxy?.close() }
        if (dirs != null) {
            runCatching { RuntimeCleaner.deleteTreeNoFollow(dirs.first) }
            runCatching { RuntimeCleaner.deleteTreeNoFollow(dirs.second) }
        }
    }

    private fun drainStream(stream: InputStream, target: CappedOutputBuffer, onOutput: (String) -> Unit) {
        try {
            BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                val buf = CharArray(4096)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    val appended = target.append(String(buf, 0, n))
                    if (appended.isNotEmpty()) onOutput(appended)
                }
            }
        } catch (_: Exception) {
            // Stream closed on process termination/timeout
        }
    }

    private class CappedOutputBuffer(private val maxChars: Int) {
        private val sb = StringBuilder()
        private var truncated = false

        @Synchronized
        fun append(chunk: String): String {
            if (truncated) return ""
            val remaining = maxChars - sb.length
            if (remaining <= 0) {
                markTruncated()
                return ""
            }
            return if (chunk.length <= remaining) {
                sb.append(chunk)
                chunk
            } else {
                val head = chunk.substring(0, remaining)
                sb.append(head)
                markTruncated()
                head
            }
        }

        private fun markTruncated() {
            if (!truncated) {
                truncated = true
                sb.append(TRUNCATION_SUFFIX)
            }
        }

        @Synchronized
        fun snapshot(): String = sb.toString()
    }

    companion object {
        internal const val MAX_CAPTURE_CHARS = 2 * 1024 * 1024 // 2M chars per stream
        private const val WAIT_POLL_SLICE_MS = 50L
        private val STREAM_DRAIN_AFTER_EXIT_TIMEOUT = 2.seconds
        private val STREAM_DRAIN_AFTER_KILL_TIMEOUT = 1.seconds
        private const val TRUNCATION_SUFFIX = "\n...[输出超出上限，已截断]"
    }
}
