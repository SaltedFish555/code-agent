package com.fish.codeagent.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class LinuxRuntimeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test(timeout = 10_000)
    fun `executeHandle enforces timeout on blocking process preserves partial output and runs cleanup`() = runBlocking {
        val runtime = LinuxRuntime(RuntimePaths(tmp.newFolder("files"), tmp.newFolder("native").absolutePath))
        val closeCalls = AtomicInteger(0)
        val proc = ProcessBuilder("/bin/sh", "-c", "echo before-hang; echo err-line >&2; sleep 30").start()
        val handle = ManagedProcessHandle(proc, closeAction = { closeCalls.incrementAndGet() })

        val startMs = System.currentTimeMillis()
        val res = runtime.executeHandle(handle, timeout = 350.milliseconds)
        val elapsedMs = System.currentTimeMillis() - startMs

        assertTrue("Expected timedOut=true", res.timedOut)
        assertEquals(-1, res.exitCode)
        assertTrue("Expected timeout within <4s, took ${elapsedMs}ms", elapsedMs < 4_000)
        assertFalse("Timed-out child process must be killed", proc.isAlive)
        assertTrue("Partial stdout should be preserved, got: ${res.stdout}", res.stdout.contains("before-hang"))
        assertTrue("Partial stderr + timeout notice should be preserved, got: ${res.stderr}", res.stderr.contains("超时"))
        assertEquals(1, closeCalls.get())
    }

    @Test(timeout = 10_000)
    fun `executeHandle terminates process immediately on coroutine cancellation and rethrows`() = runBlocking {
        val runtime = LinuxRuntime(RuntimePaths(tmp.newFolder("files2"), tmp.newFolder("native2").absolutePath))
        val closeCalls = AtomicInteger(0)
        val proc = ProcessBuilder("/bin/sh", "-c", "sleep 30").start()
        val handle = ManagedProcessHandle(proc, closeAction = { closeCalls.incrementAndGet() })

        var caughtCancel = false
        val job = async {
            try {
                runtime.executeHandle(handle, timeout = 30.seconds)
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        delay(150)
        job.cancel()
        job.join()

        assertTrue("CancellationException must propagate", caughtCancel)
        assertFalse("Cancelled process must be terminated", proc.isAlive)
        assertEquals(1, closeCalls.get())
    }

    @Test(timeout = 10_000)
    fun `executeHandle closes stdin so stdin-reading commands exit cleanly instead of hanging`() = runBlocking {
        val runtime = LinuxRuntime(RuntimePaths(tmp.newFolder("files3"), tmp.newFolder("native3").absolutePath))
        val proc = ProcessBuilder("/bin/sh", "-c", "cat").start()
        val handle = ManagedProcessHandle(proc)

        val res = runtime.executeHandle(handle, timeout = 3.seconds)
        assertFalse("cat should see EOF immediately instead of timing out", res.timedOut)
        assertEquals(0, res.exitCode)
    }

    @Test(timeout = 10_000)
    fun `executeHandle caps captured output without OOM while draining pipe`() = runBlocking {
        val runtime = LinuxRuntime(RuntimePaths(tmp.newFolder("files4"), tmp.newFolder("native4").absolutePath))
        // Generate ~64KB output while capping capture to 256 chars
        val proc = ProcessBuilder("/bin/sh", "-c", "head -c 65536 /dev/zero | tr '\\0' 'A'").start()
        val handle = ManagedProcessHandle(proc)

        val res = runtime.executeHandle(handle, timeout = 5.seconds, maxCaptureChars = 256)
        assertFalse(res.timedOut)
        assertEquals(0, res.exitCode)
        assertTrue("Expected truncation suffix in output", res.stdout.contains("已截断"))
        assertTrue("Captured output should stay tightly bounded, len=${res.stdout.length}", res.stdout.length < 320)
    }

    @Test
    fun `ManagedProcessHandle close is idempotent`() {
        val calls = AtomicInteger(0)
        val proc = ProcessBuilder("/bin/sh", "-c", "true").start()
        proc.waitFor()
        val handle = ManagedProcessHandle(proc, closeAction = { calls.incrementAndGet() })
        handle.close()
        handle.close()
        assertEquals(1, calls.get())
    }
}
