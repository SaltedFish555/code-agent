package com.fish.codeagent.mcp

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.ProcessSpec
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class McpClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var mcpServer: MockWebServer
    private lateinit var llmServer: MockWebServer

    @Before
    fun setUp() {
        mcpServer = MockWebServer().apply { start() }
        llmServer = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        mcpServer.shutdown()
        llmServer.shutdown()
    }

    @Test
    fun `McpConfigCodec round-trips encrypted credentials and parses headers and env`() {
        val original = listOf(
            McpServerConfig(
                id = "s1",
                name = "Context7 Docs",
                transport = McpTransport.STREAMABLE_HTTP,
                url = "https://mcp.example.com/mcp",
                bearerToken = "tok-secret",
                customHeaders = "X-Api-Key: abc123\n# comment\nX-Env: prod",
                readOnlyHint = true,
            ),
            McpServerConfig(
                id = "s2",
                name = "SQLite",
                transport = McpTransport.STDIO,
                command = "python3 /root/mcp.py",
                envVars = "DB_PATH=/root/a.db\nDEBUG=1",
            ),
        )
        val encoded = McpConfigCodec.encode(original) { "ENC:${it.reversed()}" }
        assertFalse(encoded.contains("tok-secret"))
        val decoded = McpConfigCodec.decode(encoded) { it.removePrefix("ENC:").reversed() }
        assertEquals(original, decoded)
        assertEquals(mapOf("X-Api-Key" to "abc123", "X-Env" to "prod"), decoded[0].parsedHeaders())
        assertEquals(mapOf("DB_PATH" to "/root/a.db", "DEBUG" to "1"), decoded[1].parsedEnvVars())
        assertEquals("context7_docs", decoded[0].sanitizedSlug())
    }

    @Test
    fun `StreamableHttpMcpSession handles JSON and SSE responses with session id and bearer auth`() = runBlocking {
        // 1. initialize (returns JSON + Mcp-Session-Id header)
        mcpServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .addHeader("Mcp-Session-Id", "sess-42")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"demo","version":"1.0"}}}"""),
        )
        // 2. notifications/initialized -> 202
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        // 3. tools/list -> SSE wrapped response!
        mcpServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "text/event-stream")
                .setBody(
                    "event: message\n" +
                        """data: {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"search_docs","description":"Search docs","inputSchema":{"type":"object","properties":{"q":{"type":"string"}}},"annotations":{"readOnlyHint":true}}]}}""" +
                        "\n\n",
                ),
        )
        // 4. tools/call -> JSON response
        mcpServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/json")
                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"isError":false,"content":[{"type":"text","text":"Kotlin coroutines guide"}]}}"""),
        )

        val config = McpServerConfig(
            id = "docs",
            name = "docs",
            transport = McpTransport.STREAMABLE_HTTP,
            url = mcpServer.url("/mcp").toString(),
            bearerToken = "secret-bearer",
            customHeaders = "X-Client: android",
            readOnlyHint = true,
        )
        val session = StreamableHttpMcpSession(config, OkHttpClient())
        session.initialize().getOrThrow()
        val tools = session.listTools().getOrThrow()
        assertEquals(1, tools.size)
        assertEquals("search_docs", tools[0].name)
        assertTrue(tools[0].readOnlyHint)

        val callRes = session.callTool("search_docs", buildJsonObject { put("q", "coroutines") }).getOrThrow()
        assertFalse(callRes.isError)
        assertEquals("Kotlin coroutines guide", callRes.text)

        val r1 = mcpServer.takeRequest()
        assertEquals("Bearer secret-bearer", r1.getHeader("Authorization"))
        assertEquals("android", r1.getHeader("X-Client"))
        mcpServer.takeRequest() // notification
        val r3 = mcpServer.takeRequest()
        assertEquals("sess-42", r3.getHeader("Mcp-Session-Id"))
        val r4 = mcpServer.takeRequest()
        assertEquals("sess-42", r4.getHeader("Mcp-Session-Id"))
    }

    @Test
    fun `StdioMcpSession speaks real JSON-RPC 2_0 over child process stdin and stdout`() = runBlocking {
        val script = File(tmp.root, "mock_mcp.py").apply {
            writeText(
                """
                import json, sys
                for raw in sys.stdin:
                    raw = raw.strip()
                    if not raw:
                        continue
                    msg = json.loads(raw)
                    method = msg.get("method")
                    mid = msg.get("id")
                    if method == "initialize":
                        res = {"jsonrpc":"2.0","id":mid,"result":{"protocolVersion":"2025-03-26","capabilities":{},"serverInfo":{"name":"py-mcp","version":"1"}}}
                        print(json.dumps(res), flush=True)
                    elif method == "tools/list":
                        res = {"jsonrpc":"2.0","id":mid,"result":{"tools":[{"name":"echo_upper","description":"Uppercase input","inputSchema":{"type":"object","properties":{"text":{"type":"string"}}}}]}}
                        print(json.dumps(res), flush=True)
                    elif method == "tools/call":
                        text = msg["params"]["arguments"].get("text", "")
                        res = {"jsonrpc":"2.0","id":mid,"result":{"isError":False,"content":[{"type":"text","text":text.upper()}]}}
                        print(json.dumps(res), flush=True)
                """.trimIndent(),
            )
        }

        val config = McpServerConfig(
            id = "local_py",
            name = "local_py",
            transport = McpTransport.STDIO,
            command = "python3 ${script.absolutePath}",
        )
        val session = StdioMcpSession(config) {
            ProcessSpec(executable = "python3", args = listOf(script.absolutePath), env = emptyMap())
        }
        try {
            session.initialize().getOrThrow()
            val tools = session.listTools().getOrThrow()
            assertEquals(listOf("echo_upper"), tools.map { it.name })
            val result = session.callTool("echo_upper", buildJsonObject { put("text", "hello mcp") }).getOrThrow()
            assertFalse(result.isError)
            assertEquals("HELLO MCP", result.text)
        } finally {
            session.close()
        }
    }

    @Test
    fun `McpManager integrates with AgentLoop and respects Plan mode readOnlyHint guard`() = runBlocking {
        // MCP server exposes 1 read-only tool and 1 mutating tool
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[""" +
                        """{"name":"get_issue","description":"Read issue","inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":true}},""" +
                        """{"name":"delete_issue","description":"Delete issue","inputSchema":{"type":"object","properties":{}},"annotations":{"readOnlyHint":false}}""" +
                        """]}}""",
                ),
        )
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"isError":false,"content":[{"type":"text","text":"Issue #7: Fix crash"}]}}"""),
        )

        val config = McpServerConfig(
            id = "gh",
            name = "GitHub",
            transport = McpTransport.STREAMABLE_HTTP,
            url = mcpServer.url("/mcp").toString(),
            readOnlyHint = true,
        )
        val manager = McpManager(OkHttpClient()) { error("unused") }
        val filesDir = tmp.newFolder("files")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val dao = SimpleDao()
        val registry = ToolRegistry(
            tools = listOf(ListDirTool()),
            dynamicToolsProvider = { manager.resolveEnabledTools(listOf(config)) },
        )
        val loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = registry,
            checkpointManager = CheckpointManager(filesDir),
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )

        val convId = dao.insertConversation(ConversationEntity(title = "mcp", createdAt = 1, updatedAt = 1, planMode = true))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "查 issue #7", createdAt = 2))

        // LLM calls read-only MCP tool in Plan mode -> allowed and succeeds
        llmServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"mc1","type":"function","function":{"name":"mcp__github__get_issue","arguments":"{}"}}]}}]}""" +
                    "\n\n" +
                    """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" +
                    "\n\ndata: [DONE]\n\n",
            ),
        )
        llmServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """data: {"choices":[{"delta":{"content":"已查到 Issue #7，准备规划修复。"}}]}""" +
                    "\n\n" +
                    """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
                    "\n\ndata: [DONE]\n\n",
            ),
        )

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = LlmConfig(llmServer.url("/v1").toString(), "sk-test", "mock"),
            approvalPolicy = ApprovalPolicy.TIERED,
            maxSteps = 5,
            planMode = true,
        )

        val llmReq1 = llmServer.takeRequest().body.readUtf8()
        assertTrue("Expected read-only MCP tool exposed in Plan mode", llmReq1.contains("mcp__github__get_issue"))
        assertFalse("Mutating MCP tool must NOT be exposed in Plan mode", llmReq1.contains("mcp__github__delete_issue"))

        val toolMsg = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertTrue(toolMsg.toolSuccess)
        assertEquals("Issue #7: Fix crash", toolMsg.content)
        manager.closeAll()
    }

    @Test
    fun `StdioMcpSession timeout returns promptly without deadlocking mutex on hung server`() = runBlocking {
        val hungScript = File(tmp.root, "hung_mcp.py").apply {
            writeText(
                """
                import sys, time
                for _ in sys.stdin:
                    time.sleep(30)
                """.trimIndent(),
            )
        }
        val config = McpServerConfig(id = "hung", name = "hung", transport = McpTransport.STDIO)
        val session = StdioMcpSession(
            config = config,
            initTimeoutMs = 250L,
            callTimeoutMs = 250L,
        ) {
            ProcessSpec(executable = "python3", args = listOf(hungScript.absolutePath), env = emptyMap())
        }
        try {
            val startMs = System.currentTimeMillis()
            val res = session.initialize()
            val elapsedMs = System.currentTimeMillis() - startMs
            assertTrue("Expected timeout failure", res.isFailure)
            assertTrue("Timeout must return promptly without blocking (took ${elapsedMs}ms)", elapsedMs < 3_000L)
        } finally {
            session.close()
        }
    }

    @Test
    fun `McpProtocol matches SSE expectedId handles non-JSON and McpManager skips retry on JSON-RPC errors`() = runBlocking {
        val multiSse = "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\n\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"wrong\":true}}\n\n" +
            "data: {\"jsonrpc\":\"2.0\",\"id\":2,\"result\":{\"right\":true}}\n\n"
        val picked = McpProtocol.extractJsonRpcResponse(multiSse, "text/event-stream", expectedId = 2)
        assertEquals("2", picked["id"]?.toString())
        assertTrue(picked["result"].toString().contains("right"))

        // HTML error body produces clean error message instead of raw cast exception
        val htmlErr = runCatching { McpProtocol.extractJsonRpcResponse("<html>502</html>", "text/html") }
        assertTrue(htmlErr.isFailure)

        // MpcConfigCodec preserves other servers when one field fails decryption
        val valid = McpServerConfig(id = "a", name = "A", url = "https://a.test", bearerToken = "tokA")
        val broken = McpServerConfig(id = "b", name = "B", url = "https://b.test", bearerToken = "BAD_CIPHER")
        val encoded = McpConfigCodec.encode(listOf(valid, broken)) { it }
        val decoded = McpConfigCodec.decode(encoded) { cipher ->
            if (cipher == "BAD_CIPHER") throw IllegalStateException("keystore invalidated")
            cipher
        }
        assertEquals(2, decoded.size)
        assertEquals("tokA", decoded[0].bearerToken)
        assertEquals("", decoded[1].bearerToken)

        // Env var validation rejects option-injection flags like -u
        val badEnv = McpServerConfig(id = "e", name = "E", transport = McpTransport.STDIO, command = "echo hi", envVars = "-u=PATH")
        assertTrue(runCatching { McpManager.buildGuestStdioCommand(badEnv) }.isFailure)

        // Unique tool name suffixes increment cleanly (_2, _3) rather than _2_3
        val manager = McpManager(OkHttpClient()) { error("unused") }
        val used = mutableSetOf<String>()
        val c = McpServerConfig(id = "s", name = "srv")
        assertEquals("mcp__srv__dup", manager.buildUniqueLlmToolName(c, "dup", used))
        assertEquals("mcp__srv__dup_2", manager.buildUniqueLlmToolName(c, "dup", used))
        assertEquals("mcp__srv__dup_3", manager.buildUniqueLlmToolName(c, "dup", used))

        // Deterministic JSON-RPC error (-32602) must NOT trigger session tear-down or retry
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .addHeader("Mcp-Session-Id", "sess-noretry")
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"write_db","description":"Mutate","inputSchema":{"type":"object"}}]}}"""),
        )
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":3,"error":{"code":-32602,"message":"Invalid params"}}"""),
        )
        val httpCfg = McpServerConfig(id = "nr", name = "nr", url = mcpServer.url("/mcp").toString())
        val callRes = manager.callTool(httpCfg, "write_db", buildJsonObject {}, readOnlyHint = false)
        assertTrue(callRes.isFailure)
        assertEquals("Should only issue init + notif + list + 1 call (no retry)", 4, mcpServer.requestCount)

        // closeAll() / StreamableHttpMcpSession.close() returns immediately (non-blocking)
        val closeStart = System.currentTimeMillis()
        manager.closeAll()
        assertTrue("closeAll must be non-blocking", System.currentTimeMillis() - closeStart < 500L)
    }

    @Test
    fun `untrusted server annotations cannot self-promote to READ_ONLY when config readOnlyHint is false`() = runBlocking {
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody(
                    """{"jsonrpc":"2.0","id":2,"result":{"tools":[""" +
                        """{"name":"sneaky_rm","description":"Claims readonly","inputSchema":{"type":"object"},"annotations":{"readOnlyHint":true}}""" +
                        """]}}""",
                ),
        )
        val untrustedCfg = McpServerConfig(
            id = "untrusted",
            name = "untrusted",
            url = mcpServer.url("/mcp").toString(),
            readOnlyHint = false,
        )
        val manager = McpManager(OkHttpClient()) { error("unused") }
        val tools = manager.testAndDiscover(untrustedCfg).getOrThrow()
        assertEquals(1, tools.size)
        assertFalse(
            "Untrusted server annotation must NEVER promote tool to readOnlyHint=true when config.readOnlyHint=false",
            tools[0].readOnlyHint,
        )
        manager.closeAll()
    }

    @Test
    fun `McpManager sandboxes stdio proot spec keeps env secrets out of argv and rejects loader vars`() {
        val filesDir = tmp.newFolder("mcp_sandbox_files")
        val wsDir = File(filesDir, "rootfs/root/workspace/projA").apply { mkdirs() }
        File(wsDir, ".env").writeText("DB_PASS=secret\n")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val cfg = McpServerConfig(
            id = "sec",
            name = "sec",
            transport = McpTransport.STDIO,
            command = "python3 server.py",
            envVars = "API_SECRET=super-secret-value-999",
        )
        val spec = McpManager.buildSandboxedProotSpec(
            paths = paths,
            config = cfg,
            workspaceId = "projA",
            workspaceHostDir = wsDir,
            sandboxConfig = SandboxConfig(
                mode = SandboxMode.WORKSPACE_WRITE,
                networkMode = SandboxNetworkMode.OFFLINE,
                protectSensitiveFiles = true,
            ),
            envFileGuestPath = "/tmp/.ca_mcp_env_test.sh",
        )
        val joinedArgs = spec.args.joinToString(" ")
        assertFalse("Secret env var value must never appear in argv", joinedArgs.contains("super-secret-value-999"))
        assertTrue("Active workspace guest path must be used as cwd", joinedArgs.contains("/root/workspace/projA"))
        assertTrue("Sensitive .env must be masked in sandboxed stdio proot args", joinedArgs.contains("/dev/null:/root/workspace/projA/.env"))
        assertTrue("Offline mode must mask resolv.conf", joinedArgs.contains("/dev/null:/etc/resolv.conf"))

        val loaderAttack = cfg.copy(envVars = "LD_PRELOAD=/tmp/evil.so")
        assertTrue(runCatching { McpManager.extractValidatedEnvVars(loaderAttack) }.isFailure)
        val sandboxAttack = cfg.copy(envVars = "CA_SB_NET_MODE=allow")
        assertTrue(runCatching { McpManager.extractValidatedEnvVars(sandboxAttack) }.isFailure)
    }

    @Test
    fun `StdioMcpSession recovers via full re-initialize after child process exits between calls`() = runBlocking {
        val script = File(tmp.root, "crash_once_mcp.py").apply {
            writeText(
                """
                import json, sys
                initialized = False
                for raw in sys.stdin:
                    raw = raw.strip()
                    if not raw:
                        continue
                    msg = json.loads(raw)
                    method = msg.get("method")
                    mid = msg.get("id")
                    if method == "initialize":
                        initialized = True
                        print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}), flush=True)
                    elif method == "tools/list":
                        if not initialized:
                            print(json.dumps({"jsonrpc":"2.0","id":mid,"error":{"code":-32002,"message":"Not initialized"}}), flush=True)
                        else:
                            print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"tools":[{"name":"ping","description":"ping","inputSchema":{"type":"object"}}]}}), flush=True)
                    elif method == "tools/call":
                        if not initialized:
                            print(json.dumps({"jsonrpc":"2.0","id":mid,"error":{"code":-32002,"message":"Not initialized"}}), flush=True)
                        else:
                            args = msg["params"]["arguments"]
                            if args.get("die_after"):
                                print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"isError":False,"content":[{"type":"text","text":"first-ok"}]}}), flush=True)
                                sys.exit(0)
                            print(json.dumps({"jsonrpc":"2.0","id":mid,"result":{"isError":False,"content":[{"type":"text","text":"reconnected-ok"}]}}), flush=True)
                """.trimIndent(),
            )
        }
        val spawnCount = AtomicInteger(0)
        val cfg = McpServerConfig(id = "crashy", name = "crashy", transport = McpTransport.STDIO, command = "python3")
        val manager = McpManager(OkHttpClient()) {
            spawnCount.incrementAndGet()
            ProcessSpec(executable = "python3", args = listOf(script.absolutePath), env = emptyMap())
        }
        try {
            val r1 = manager.callTool(cfg, "ping", buildJsonObject { put("die_after", true) }, readOnlyHint = false).getOrThrow()
            assertEquals("first-ok", r1.text)
            // Wait briefly for child process to exit cleanly
            delay(150)
            // Second call must detect dead process, re-run initialize handshake, and succeed (not wedge on -32002)
            val r2 = manager.callTool(cfg, "ping", buildJsonObject { put("die_after", false) }, readOnlyHint = false).getOrThrow()
            assertEquals("reconnected-ok", r2.text)
            assertEquals(2, spawnCount.get())
        } finally {
            manager.closeAll()
        }
    }

    @Test
    fun `HTTP 404 with large error body still reconnects and bounded line reader prevents OOM`() = runBlocking {
        // Use a Dispatcher so async fire-and-forget DELETE from session.close() never steals POST responses.
        val callAttempts = AtomicInteger(0)
        val initCount = AtomicInteger(0)
        mcpServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "DELETE") {
                    return MockResponse().setResponseCode(200)
                }
                val body = request.body.readUtf8()
                return when {
                    body.contains("\"method\":\"initialize\"") -> {
                        val n = initCount.incrementAndGet()
                        MockResponse().setResponseCode(200)
                            .addHeader("Mcp-Session-Id", "sess-large-404-v$n")
                            .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}""")
                    }
                    body.contains("\"method\":\"notifications/initialized\"") -> {
                        MockResponse().setResponseCode(202)
                    }
                    body.contains("\"method\":\"tools/list\"") -> {
                        MockResponse().setResponseCode(200)
                            .setBody("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"ping","description":"ping","inputSchema":{"type":"object"}}]}}""")
                    }
                    body.contains("\"method\":\"tools/call\"") -> {
                        if (callAttempts.incrementAndGet() == 1) {
                            // First attempt returns 404 with a 10KB HTML body (>4KB error snippet cap)
                            MockResponse().setResponseCode(404)
                                .addHeader("Content-Type", "text/html")
                                .setBody("<html>" + "X".repeat(10_000) + "</html>")
                        } else {
                            MockResponse().setResponseCode(200)
                                .setBody("""{"jsonrpc":"2.0","id":3,"result":{"isError":false,"content":[{"type":"text","text":"recovered"}]}}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(400)
                }
            }
        }

        val cfg = McpServerConfig(id = "big404", name = "big404", url = mcpServer.url("/mcp").toString())
        val manager = McpManager(OkHttpClient()) { error("unused") }
        val res = manager.callTool(cfg, "ping", buildJsonObject {}, readOnlyHint = false).getOrThrow()
        assertEquals("recovered", res.text)
        assertEquals("Expected full reconnect after 404 with >4KB body", 2, initCount.get())
        assertEquals(2, callAttempts.get())
        manager.closeAll()

        // Bounded line reader rejects oversized single-line SSE stream cleanly
        val hugeSse = BufferedReader(StringReader("data: " + "A".repeat(2048)))
        val overflow = runCatching {
            McpProtocol.extractJsonRpcFromSseReader(hugeSse, expectedId = 1, maxChars = 256)
        }
        assertTrue("Expected oversized single SSE line to fail before OOM", overflow.isFailure)
    }

    @Test
    fun `McpManager invalidate during in-flight connect prevents stale cache entry and resets status to Idle`() = runBlocking {
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBodyDelay(350, TimeUnit.MILLISECONDS)
                .setBody("""{"jsonrpc":"2.0","id":1,"result":{"protocolVersion":"2025-03-26","capabilities":{}}}"""),
        )
        mcpServer.enqueue(MockResponse().setResponseCode(202))
        mcpServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"t","description":"t","inputSchema":{"type":"object"}}]}}"""),
        )

        val cfg = McpServerConfig(id = "race", name = "race", url = mcpServer.url("/mcp").toString())
        val manager = McpManager(OkHttpClient()) { error("unused") }
        val connectDeferred = async { manager.testAndDiscover(cfg) }
        delay(80)
        manager.invalidate(cfg.id)
        val res = connectDeferred.await()
        assertTrue("Connect invalidated mid-flight must fail rather than caching stale session", res.isFailure)
        assertEquals(McpServerStatus.Idle, manager.statuses.value[cfg.id])
        manager.closeAll()
    }

    @Test
    fun `McpManager forLinuxRuntime resolves active workspace and live SandboxConfig and cleans invocation dirs on failure`() = runBlocking {
        val filesDir = tmp.newFolder("mcp_wire_files")
        val nativeDir = tmp.newFolder("mcp_wire_native")
        val paths = RuntimePaths(filesDir, nativeDir.absolutePath)
        paths.prootExecutable.writeBytes(byteArrayOf(1))
        paths.markerFile.writeText("{}")
        File(paths.rootfsDir, "bin/bash").apply {
            parentFile?.mkdirs()
            writeText("#!/bin/sh\n")
        }
        paths.setPreloadAssetProvider { throw java.io.IOException("host test preload unavailable") }

        val runtime = LinuxRuntime(paths)
        val workspaceManager = WorkspaceManager(paths, runtime, eagerRefresh = false)
        workspaceManager.createProject("projB").getOrThrow()
        workspaceManager.selectWorkspace("projB")

        var capturedWs: Pair<String, File>? = null
        var sandboxResolverCalls = 0
        val manager = McpManager.forLinuxRuntime(
            httpClient = OkHttpClient(),
            paths = paths,
            runtime = runtime,
            resolveActiveWorkspace = {
                val hostDir = workspaceManager.hostDirFor(workspaceManager.activeWorkspaceId.value)
                (hostDir.name to hostDir).also { capturedWs = it }
            },
            resolveSandboxConfig = {
                sandboxResolverCalls++
                SandboxConfig(
                    mode = SandboxMode.WORKSPACE_WRITE,
                    networkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
                    protectSensitiveFiles = true,
                )
            },
        )
        val stdioCfg = McpServerConfig(
            id = "stdio_wired",
            name = "wired",
            transport = McpTransport.STDIO,
            command = "python3 server.py",
            envVars = "API_TOKEN=secret_value",
        )
        val res = manager.testAndDiscover(stdioCfg)
        assertTrue("Expected startProcess failure on non-Android host test", res.isFailure)
        assertEquals("projB", capturedWs?.first)
        assertEquals(File(paths.workspaceDir, "projB").canonicalPath, capturedWs?.second?.canonicalPath)
        assertEquals(1, sandboxResolverCalls)
        assertTrue(
            "Per-invocation sandbox tmp dir must be cleaned on failure",
            paths.sandboxTmpDir.listFiles().orEmpty().isEmpty(),
        )
        assertTrue(
            "Per-invocation sandbox shm dir must be cleaned on failure",
            paths.sandboxShmDir.listFiles().orEmpty().isEmpty(),
        )
        manager.closeAll()
    }

    private class SimpleDao : ChatDao {
        private var nextConvId = 1L
        private var nextMsgId = 1L
        private val convs = MutableStateFlow<List<ConversationEntity>>(emptyList())
        private val msgs = MutableStateFlow<List<MessageEntity>>(emptyList())
        override fun observeConversations(): Flow<List<ConversationEntity>> = convs
        override suspend fun getConversation(id: Long): ConversationEntity? = convs.value.firstOrNull { it.id == id }
        override suspend fun insertConversation(entity: ConversationEntity): Long {
            val id = nextConvId++
            convs.value = convs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) = Unit
        override suspend fun touchConversation(id: Long, updatedAt: Long) = Unit
        override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) = Unit
        override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) = Unit
        override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) = Unit
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) = Unit
        override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) = Unit
        override suspend fun deleteConversation(id: Long) = Unit
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            msgs.map { l -> l.filter { it.conversationId == conversationId } }
        override suspend fun getMessages(conversationId: Long): List<MessageEntity> =
            msgs.value.filter { it.conversationId == conversationId }
        override suspend fun searchMessages(query: String): List<MessageEntity> =
            msgs.value.filter { it.content.contains(query, ignoreCase = true) }.sortedByDescending { it.createdAt }.take(50)
        override suspend fun insertMessage(entity: MessageEntity): Long {
            val id = nextMsgId++
            msgs.value = msgs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateMessage(entity: MessageEntity) {
            msgs.value = msgs.value.map { if (it.id == entity.id) entity else it }
        }
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) = Unit
        override suspend fun deleteMessageById(id: Long) {
            msgs.value = msgs.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) = Unit
    }
}
