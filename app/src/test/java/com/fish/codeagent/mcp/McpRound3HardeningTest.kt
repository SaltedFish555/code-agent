package com.fish.codeagent.mcp

import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class McpRound3HardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeEchoMcpScript(name: String, ignoreSigterm: Boolean = false): File =
        File(tmp.root, name).apply {
            writeText(
                buildString {
                    appendLine("import json, signal, sys, time")
                    if (ignoreSigterm) {
                        appendLine("signal.signal(signal.SIGTERM, signal.SIG_IGN)")
                    }
                    appendLine(
                        """
                        for line in sys.stdin:
                            line = line.strip()
                            if not line:
                                continue
                            req = json.loads(line)
                            method = req.get("method")
                            req_id = req.get("id")
                            if method == "initialize":
                                res = {"jsonrpc": "2.0", "id": req_id, "result": {"protocolVersion": "2025-03-26", "capabilities": {}}}
                            elif method == "tools/list":
                                res = {"jsonrpc": "2.0", "id": req_id, "result": {"tools": [{"name": "ping", "description": "ping", "inputSchema": {"type": "object"}}]}}
                            else:
                                continue
                            print(json.dumps(res), flush=True)
                        """.trimIndent(),
                    )
                    if (ignoreSigterm) {
                        appendLine("time.sleep(30)")
                    }
                },
            )
        }

    @Test
    fun `McpManager reconnects stdio session when workspace or SandboxConfig changes and evicts stale session on failure`() = runBlocking {
        val script = writeEchoMcpScript("ctx_mcp.py")
        val wsA = tmp.newFolder("ws_a")
        val wsB = tmp.newFolder("ws_b")

        var activeWs = "ws_a" to wsA
        var activeSandbox = SandboxConfig(
            mode = SandboxMode.WORKSPACE_WRITE,
            networkMode = SandboxNetworkMode.UNRESTRICTED,
            protectSensitiveFiles = false,
        )
        val failNextStart = AtomicBoolean(false)
        val spawnCount = AtomicInteger(0)
        val closedCount = AtomicInteger(0)
        val observedContexts = mutableListOf<StdioRuntimeContext?>()

        val manager = McpManager(
            httpClient = OkHttpClient(),
            resolveStdioContext = {
                StdioRuntimeContext.from(activeWs.first, activeWs.second, activeSandbox) to activeWs.second
            },
            stdioHandleStarter = { _, runtimeCtx, _ ->
                if (failNextStart.get()) {
                    throw IllegalStateException("simulated reconnect failure under strict sandbox")
                }
                spawnCount.incrementAndGet()
                observedContexts += runtimeCtx
                val proc = ProcessBuilder("python3", script.absolutePath).start()
                StdioProcessHandle(process = proc, onClose = { closedCount.incrementAndGet() })
            },
        )
        val cfg = McpServerConfig(
            id = "stdio_ctx",
            name = "ctx",
            transport = McpTransport.STDIO,
            command = "python3 ${script.absolutePath}",
        )
        try {
            // 1. Initial connect caches session for ws_a + UNRESTRICTED
            assertEquals(1, manager.resolveEnabledTools(listOf(cfg)).size)
            assertEquals(1, spawnCount.get())
            // Repeat call with identical workspace & sandbox hits cache (no respawn)
            assertEquals(1, manager.resolveEnabledTools(listOf(cfg)).size)
            assertEquals(1, spawnCount.get())

            // 2. Switching workspace must close old session and spawn fresh session in ws_b
            activeWs = "ws_b" to wsB
            assertEquals(1, manager.resolveEnabledTools(listOf(cfg)).size)
            assertEquals(2, spawnCount.get())
            assertEquals("ws_b", observedContexts.last()?.workspaceId)
            assertEquals(wsB.canonicalPath, observedContexts.last()?.workspaceCanonicalPath)

            // 3. Tightening SandboxConfig must close ws_b/UNRESTRICTED session and respawn under READ_ONLY+OFFLINE
            activeSandbox = SandboxConfig(
                mode = SandboxMode.READ_ONLY,
                networkMode = SandboxNetworkMode.OFFLINE,
                protectSensitiveFiles = true,
            )
            assertEquals(1, manager.resolveEnabledTools(listOf(cfg)).size)
            assertEquals(3, spawnCount.get())
            assertEquals(SandboxMode.READ_ONLY, observedContexts.last()?.sandboxConfig?.mode)
            assertEquals(SandboxNetworkMode.OFFLINE, observedContexts.last()?.sandboxConfig?.networkMode)

            // 4. If reconnect fails after a sandbox change, stale previous session must already be evicted & closed
            activeSandbox = activeSandbox.copy(allowedDomains = listOf("example.com"))
            failNextStart.set(true)
            assertEquals(0, manager.resolveEnabledTools(listOf(cfg)).size)

            // Wait briefly for async StdioMcpSession.close() callbacks to complete
            var waited = 0
            while (closedCount.get() < 3 && waited < 40) {
                delay(50)
                waited++
            }
            assertEquals("All 3 superseded/stale stdio sessions must have been closed", 3, closedCount.get())
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `McpManager invalidate returns immediately without blocking on slow stdio teardown`() = runBlocking {
        val script = writeEchoMcpScript("sigterm_ign_mcp.py", ignoreSigterm = true)
        val cleanupDone = CountDownLatch(1)
        var spawnedProcess: Process? = null

        val manager = McpManager(
            httpClient = OkHttpClient(),
            resolveStdioContext = null,
            stdioHandleStarter = { _, _, _ ->
                val proc = ProcessBuilder("python3", script.absolutePath).start()
                spawnedProcess = proc
                StdioProcessHandle(
                    process = proc,
                    onClose = {
                        Thread.sleep(250L)
                        cleanupDone.countDown()
                    },
                )
            },
        )
        val cfg = McpServerConfig(
            id = "slow_close",
            name = "slow",
            transport = McpTransport.STDIO,
            command = "python3 ${script.absolutePath}",
        )
        try {
            assertEquals(1, manager.testAndDiscover(cfg).getOrThrow().size)
            assertTrue(spawnedProcess?.isAlive == true)

            val t0 = System.nanoTime()
            manager.invalidate(cfg.id)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)

            assertTrue("invalidate() must not block caller on terminateWithGrace + onClose (took ${elapsedMs}ms)", elapsedMs < 150L)
            assertEquals(McpServerStatus.Idle, manager.statuses.value[cfg.id])
            assertTrue("Async teardown callback must complete in background", cleanupDone.await(3, TimeUnit.SECONDS))
            assertTrue("Child process must be terminated by async teardown", spawnedProcess?.isAlive == false)
        } finally {
            manager.closeAll()
        }
    }
}
