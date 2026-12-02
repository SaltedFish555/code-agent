package com.fish.codeagent.resilience

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.AgentRuntimeState
import com.fish.codeagent.agent.AgentToolExecutor
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.SessionUsageTracker
import com.fish.codeagent.agent.SteeringQueue
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.AskUserTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.llm.ChatDelta
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmException
import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.SseParser
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.chat.llm.ToolFunctionCall
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.settings.ModelProfile
import com.fish.codeagent.settings.ModelProfileCodec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class EngineResilienceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: InMemoryChatDao
    private lateinit var wsDir: File
    private lateinit var checkpoints: CheckpointManager

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = InMemoryChatDao()
        val filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        checkpoints = CheckpointManager(filesDir)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun baseConfig(
        apiKey: String = "sk-test",
        reasoningEffort: String = "",
        maxOutputTokens: Int? = null,
        customHeaders: Map<String, String> = emptyMap(),
    ) = LlmConfig(
        baseUrl = server.url("/v1").toString(),
        apiKey = apiKey,
        model = "gpt-resilient",
        reasoningEffort = reasoningEffort,
        maxOutputTokens = maxOutputTokens,
        customHeaders = customHeaders,
    )

    @Test
    fun `streamChat retries 429 with Retry-After and 503 without duplicating output`() = runBlocking {
        val recordedDelays = mutableListOf<Long>()
        val policy = LlmRetryPolicy(
            maxRetries = 3,
            initialDelayMs = 1_000L,
            maxDelayMs = 30_000L,
            jitterRatio = 0.0,
            delayFn = { ms -> recordedDelays += ms },
        )
        val client = OpenAiCompatClient(OkHttpClient(), retryPolicy = policy)

        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "3")
                .setBody("""{"error":{"message":"rate limit hit"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setBody("""{"error":{"message":"backend busy"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    listOf(
                        """data: {"choices":[{"delta":{"content":"Hello "}}]}""",
                        """data: {"choices":[{"delta":{"content":"Resilient"}}]}""",
                        "data: [DONE]",
                    ).joinToString("\n\n") + "\n\n",
                ),
        )

        val deltas = client.streamChat(baseConfig(), listOf(LlmMessage("user", "hi"))).toList()

        assertEquals(3, server.requestCount)
        assertEquals(listOf(3_000L, 2_000L), recordedDelays)

        val notices = deltas.filterIsInstance<ChatDelta.RetryNotice>()
        assertEquals(2, notices.size)
        assertEquals(1, notices[0].attempt)
        assertEquals(3, notices[0].maxAttempts)
        assertEquals(3_000L, notices[0].delayMs)
        assertTrue(notices[0].reason.contains("429"))
        assertEquals(2, notices[1].attempt)
        assertEquals(2_000L, notices[1].delayMs)
        assertTrue(notices[1].reason.contains("503"))

        val content = deltas.filterIsInstance<ChatDelta.Content>().joinToString("") { it.text }
        assertEquals("Hello Resilient", content)
    }

    @Test
    fun `streamChat does not retry 401 and never retries mid-stream after tokens emitted`() = runBlocking {
        val recordedDelays = mutableListOf<Long>()
        val policy = LlmRetryPolicy(
            maxRetries = 3,
            jitterRatio = 0.0,
            delayFn = { ms -> recordedDelays += ms },
        )
        val client = OpenAiCompatClient(OkHttpClient(), retryPolicy = policy)

        // Case 1: 401 is non-retryable
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"bad key"}}"""),
        )
        var authErr: LlmException? = null
        try {
            client.streamChat(baseConfig(), listOf(LlmMessage("user", "hi"))).toList()
        } catch (e: LlmException) {
            authErr = e
        }
        assertEquals(401, authErr?.statusCode)
        assertEquals(1, server.requestCount)
        assertTrue(recordedDelays.isEmpty())

        // Case 2: mid-stream drop after a token has already been emitted must NOT retry
        val truncatedChunk = """data: {"choices":[{"delta":{"content":"part-1"}}]}""" + "\n\n" +
            """data: {"choices":[{"delta":{"content":"part-2"}}]}""" + "\n\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Length", (truncatedChunk.length + 200).toString())
                .setBody(truncatedChunk)
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )

        val emitted = mutableListOf<String>()
        var streamErr: Throwable? = null
        try {
            client.streamChat(baseConfig(), listOf(LlmMessage("user", "stream"))).collect { delta ->
                if (delta is ChatDelta.Content) emitted += delta.text
            }
        } catch (e: LlmException) {
            streamErr = e
        }
        assertNotNull(streamErr)
        assertEquals(2, server.requestCount) // 1 for 401 + 1 for mid-stream (zero retries!)
        assertTrue(recordedDelays.isEmpty())
        assertTrue(emitted.size <= 2)
    }

    @Test
    fun `completeOnce retries 503 with capped Retry-After and drops reasoning_effort on 400`() = runBlocking {
        val recordedDelays = mutableListOf<Long>()
        val policy = LlmRetryPolicy(
            maxRetries = 3,
            maxDelayMs = 30_000L,
            jitterRatio = 0.0,
            delayFn = { ms -> recordedDelays += ms },
        )
        val client = OpenAiCompatClient(OkHttpClient(), retryPolicy = policy)

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"Unrecognized request argument supplied: reasoning_effort"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(503)
                .setHeader("Retry-After", "120")
                .setBody("""{"error":{"message":"overloaded"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"compact ok"}}]}"""),
        )

        val cfg = baseConfig(reasoningEffort = "high", maxOutputTokens = 2048)
        val answer = client.completeOnce(cfg, listOf(LlmMessage("user", "summarize")))
        assertEquals("compact ok", answer)
        assertEquals(listOf(30_000L), recordedDelays)

        val req1Body = server.takeRequest().body.readUtf8()
        val req2Body = server.takeRequest().body.readUtf8()
        val req3Body = server.takeRequest().body.readUtf8()
        assertTrue(req1Body.contains("\"reasoning_effort\":\"high\""))
        assertTrue(req1Body.contains("\"max_tokens\":2048"))
        assertFalse(req2Body.contains("reasoning_effort"))
        assertTrue(req2Body.contains("\"max_tokens\":2048"))
        assertFalse(req3Body.contains("reasoning_effort"))
    }

    @Test
    fun `streamChat drops reasoning_effort on 400 and attaches custom headers without overriding Authorization`() = runBlocking {
        val client = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)

        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"Unknown field: reasoning_effort"}}"""),
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""data: {"choices":[{"delta":{"content":"ok"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )

        val cfg = baseConfig(
            apiKey = "sk-primary",
            reasoningEffort = "medium",
            maxOutputTokens = 4096,
            customHeaders = mapOf(
                "X-Title" to "CodeAgent",
                "HTTP-Referer" to "https://codeagent.local",
                "Authorization" to "Bearer attacker-override",
            ),
        )
        val deltas = client.streamChat(cfg, listOf(LlmMessage("user", "hello"))).toList()
        assertEquals("ok", deltas.filterIsInstance<ChatDelta.Content>().joinToString("") { it.text })

        val req1 = server.takeRequest()
        val req2 = server.takeRequest()
        assertEquals("Bearer sk-primary", req1.getHeader("Authorization"))
        assertEquals("CodeAgent", req1.getHeader("X-Title"))
        assertEquals("https://codeagent.local", req1.getHeader("HTTP-Referer"))
        assertTrue(req1.body.readUtf8().contains("\"reasoning_effort\":\"medium\""))

        val req2Body = req2.body.readUtf8()
        assertEquals("Bearer sk-primary", req2.getHeader("Authorization"))
        assertEquals("CodeAgent", req2.getHeader("X-Title"))
        assertFalse(req2Body.contains("reasoning_effort"))
        assertTrue(req2Body.contains("\"max_tokens\":4096"))

        // When apiKey is absent, custom Authorization header is allowed
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""data: {"choices":[{"delta":{"content":"custom-auth"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )
        val customAuthCfg = baseConfig(
            apiKey = "",
            customHeaders = mapOf("Authorization" to "Custom gateway-token"),
        )
        val authDeltas = client.streamChat(customAuthCfg, listOf(LlmMessage("user", "hi"))).toList()
        assertEquals("custom-auth", authDeltas.filterIsInstance<ChatDelta.Content>().joinToString("") { it.text })
        assertEquals("Custom gateway-token", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `streamChat cancels retry sleep immediately when coroutine is cancelled`() = runBlocking {
        val policy = LlmRetryPolicy(
            maxRetries = 3,
            initialDelayMs = 30_000L,
            maxDelayMs = 30_000L,
        )
        val client = OpenAiCompatClient(OkHttpClient(), retryPolicy = policy)
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "30")
                .setBody("""{"error":{"message":"slow down"}}"""),
        )

        val retryNoticed = CompletableDeferred<ChatDelta.RetryNotice>()
        val startMs = System.currentTimeMillis()
        val job = launch {
            client.streamChat(baseConfig(), listOf(LlmMessage("user", "ping"))).collect { delta ->
                if (delta is ChatDelta.RetryNotice) {
                    retryNoticed.complete(delta)
                }
            }
        }

        val notice = retryNoticed.await()
        assertEquals(30_000L, notice.delayMs)
        job.cancelAndJoin()
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue("Expected immediate cancellation (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test
    fun `SseParser parses cached_tokens and SessionUsageTracker computes cache hit ratio`() {
        val parser = SseParser()
        val openaiUsageLine =
            """data: {"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":120,"total_tokens":1120,"prompt_tokens_details":{"cached_tokens":750}}}"""
        val deepseekUsageLine =
            """data: {"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":80,"total_tokens":1080,"prompt_cache_hit_tokens":500}}"""

        val u1 = parser.parseLine(openaiUsageLine).single() as ChatDelta.Usage
        assertEquals(1000, u1.promptTokens)
        assertEquals(120, u1.completionTokens)
        assertEquals(750, u1.cachedTokens)

        val u2 = parser.parseLine(deepseekUsageLine).single() as ChatDelta.Usage
        assertEquals(500, u2.cachedTokens)

        val tracker = SessionUsageTracker()
        tracker.record(1L, u1.promptTokens, u1.completionTokens, u1.cachedTokens)
        val combined = tracker.record(1L, u2.promptTokens, u2.completionTokens, u2.cachedTokens)

        assertEquals(2000L, combined.promptTokens)
        assertEquals(200L, combined.completionTokens)
        assertEquals(1250L, combined.cachedTokens)
        assertEquals(2, combined.requestCount)
        assertEquals(0.625f, combined.cacheHitRatio, 0.0001f)
        assertEquals(63, combined.cacheHitPercent)
        assertEquals(500, combined.lastCachedTokens)

        tracker.clearConversation(1L)
        assertEquals(0, tracker.get(1L).requestCount)
    }

    @Test
    fun `ModelProfileCodec preserves backward compatibility with legacy JSON and round-trips new fields`() {
        val legacyJson = """
            [{"id":"default","name":"Legacy","baseUrl":"https://api.openai.com/v1","encryptedApiKey":"ENC(sk-old)","model":"gpt-4o","temperature":0.5,"contextWindowTokens":128000}]
        """.trimIndent()

        val legacyDecoded = ModelProfileCodec.decodeOrMigrate(
            rawJson = legacyJson,
            legacyBaseUrl = "",
            legacyApiKey = "",
            legacyModel = "",
            legacyTemperature = 0.7,
            legacyContextWindow = 256_000,
            decrypt = { it.removePrefix("ENC(").removeSuffix(")") },
        )
        assertEquals(1, legacyDecoded.size)
        assertEquals("sk-old", legacyDecoded[0].apiKey)
        assertEquals("", legacyDecoded[0].reasoningEffort)
        assertNull(legacyDecoded[0].maxOutputTokens)
        assertTrue(legacyDecoded[0].customHeaders.isEmpty())

        val richProfile = ModelProfile(
            id = "p_rich",
            name = "Reasoning Pro",
            baseUrl = "https://openrouter.ai/api/v1",
            apiKey = "sk-rich",
            model = "o3-mini",
            temperature = 0.4,
            contextWindowTokens = 200_000,
            reasoningEffort = "HIGH",
            maxOutputTokens = 8192,
            customHeaders = mapOf(
                "HTTP-Referer" to "https://codeagent.local",
                "X-Proxy-Secret" to "super-secret-value",
            ),
        )
        val encoded = ModelProfileCodec.encode(listOf(richProfile)) { plain ->
            "CIPHER:${plain.reversed()}"
        }
        assertFalse("Encrypted custom headers must not leak plaintext secret", encoded.contains("super-secret-value"))

        val roundTripped = ModelProfileCodec.decodeOrMigrate(
            rawJson = encoded,
            legacyBaseUrl = "",
            legacyApiKey = "",
            legacyModel = "",
            legacyTemperature = 0.7,
            legacyContextWindow = 256_000,
            decrypt = { cipher -> cipher.removePrefix("CIPHER:").reversed() },
        ).single()

        assertEquals("high", roundTripped.reasoningEffort)
        assertEquals(8192, roundTripped.maxOutputTokens)
        assertEquals("https://codeagent.local", roundTripped.customHeaders["HTTP-Referer"])
        assertEquals("super-secret-value", roundTripped.customHeaders["X-Proxy-Secret"])

        val llmCfg = roundTripped.toLlmConfig("sys")
        assertEquals("high", llmCfg.normalizedReasoningEffort())
        assertEquals(8192, llmCfg.normalizedMaxOutputTokens())
        assertEquals("super-secret-value", llmCfg.customHeaders["X-Proxy-Secret"])
    }

    @Test
    fun `AgentLoop runs 3 parallel READ_ONLY tools concurrently and preserves exact DB order`() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val slowRead = InstrumentedTool(
            name = "slow_read",
            risk = ToolRisk.READ_ONLY,
            onExecute = { args ->
                val active = inFlight.incrementAndGet()
                maxConcurrent.accumulateAndGet(active, ::maxOf)
                try {
                    val delayMs = (args.intVal("delay_ms") ?: 50).toLong()
                    val label = args.str("label").orEmpty()
                    delay(delayMs)
                    ToolResult(true, "read:$label", "read $label")
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )
        val tracker = SessionUsageTracker()
        val loop = createLoop(
            tools = listOf(slowRead),
            usageTracker = tracker,
        )

        val convId = dao.insertConversation(ConversationEntity(title = "par", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "read 3 files", createdAt = 2))

        // Reverse completion times: call_0 (180ms) finishes LAST, call_2 (30ms) finishes FIRST!
        enqueueMultiToolCalls(
            listOf(
                Triple("call_0", "slow_read", """{"label":"A","delay_ms":180}"""),
                Triple("call_1", "slow_read", """{"label":"B","delay_ms":100}"""),
                Triple("call_2", "slow_read", """{"label":"C","delay_ms":30}"""),
            ),
            usageJson = """{"prompt_tokens":500,"completion_tokens":40,"total_tokens":540,"prompt_tokens_details":{"cached_tokens":300}}""",
        )
        enqueueText(
            text = "3 个只读工具全部完成。",
            usageJson = """{"prompt_tokens":500,"completion_tokens":20,"total_tokens":520,"prompt_tokens_details":{"cached_tokens":300}}""",
        )

        loop.runTurn(convId, "demo", baseConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 5)

        assertTrue("Expected >= 2 concurrent READ_ONLY tools, got ${maxConcurrent.get()}", maxConcurrent.get() >= 2)
        val toolRows = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertEquals(listOf("call_0", "call_1", "call_2"), toolRows.map { it.toolCallId })
        assertEquals(listOf("read:A", "read:B", "read:C"), toolRows.map { it.content })
        assertEquals(600L, tracker.get(convId).cachedTokens)
        assertEquals(1000L, tracker.get(convId).promptTokens)
        assertEquals(2, tracker.get(convId).requestCount)
        assertEquals(60, tracker.get(convId).cacheHitPercent)
    }

    @Test
    fun `AgentLoop bounds parallel READ_ONLY batch to Semaphore 4 and serializes writes and ask_user`() = runBlocking {
        val readInFlight = AtomicInteger(0)
        val maxReadConcurrent = AtomicInteger(0)
        val writeInFlight = AtomicInteger(0)
        val maxWriteConcurrent = AtomicInteger(0)
        val timeline = Collections.synchronizedList(mutableListOf<String>())

        val slowRead = InstrumentedTool("slow_read", ToolRisk.READ_ONLY) { args ->
            val cur = readInFlight.incrementAndGet()
            maxReadConcurrent.accumulateAndGet(cur, ::maxOf)
            val id = args.str("id").orEmpty()
            timeline += "start:$id"
            try {
                delay(70L)
                ToolResult(true, "ok:$id", id)
            } finally {
                timeline += "end:$id"
                readInFlight.decrementAndGet()
            }
        }
        val slowWrite = InstrumentedTool("slow_write", ToolRisk.FILE_WRITE) { args ->
            val cur = writeInFlight.incrementAndGet()
            maxWriteConcurrent.accumulateAndGet(cur, ::maxOf)
            val id = args.str("id").orEmpty()
            timeline += "start:$id"
            try {
                delay(40L)
                ToolResult(true, "wrote:$id", id)
            } finally {
                timeline += "end:$id"
                writeInFlight.decrementAndGet()
            }
        }

        // Verify partitionBatches never batches ask_user
        val executor = AgentToolExecutor(
            dao = dao,
            checkpointManager = checkpoints,
            guardianReviewer = GuardianReviewer(OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)),
            sessionAutoApproved = emptySet(),
            json = Json { ignoreUnknownKeys = true },
            state = MutableStateFlow(AgentRuntimeState()),
            onForegroundStatus = { _, _ -> },
            onAgentEvent = {},
        )
        val askUser = AskUserTool()
        val toolMap = mapOf(
            slowRead.name to slowRead,
            slowWrite.name to slowWrite,
            askUser.name to askUser,
        )
        val mixedBatches = executor.partitionBatches(
            listOf(
                ToolCallPayload("a1", function = ToolFunctionCall("slow_read", "{}")),
                ToolCallPayload("a2", function = ToolFunctionCall(AskUserTool.NAME, "{}")),
                ToolCallPayload("a3", function = ToolFunctionCall("slow_read", "{}")),
            ),
            toolMap,
        )
        assertEquals(3, mixedBatches.size)
        assertTrue(mixedBatches.none { it.parallelReadOnly })

        // Verify 6 parallel READ_ONLY calls capped at Semaphore(4) + writes serialized
        val loop = createLoop(tools = listOf(slowRead, slowWrite, askUser))
        val convId = dao.insertConversation(ConversationEntity(title = "cap", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "mixed batch", createdAt = 2))

        enqueueMultiToolCalls(
            listOf(
                Triple("r1", "slow_read", """{"id":"r1"}"""),
                Triple("r2", "slow_read", """{"id":"r2"}"""),
                Triple("r3", "slow_read", """{"id":"r3"}"""),
                Triple("r4", "slow_read", """{"id":"r4"}"""),
                Triple("r5", "slow_read", """{"id":"r5"}"""),
                Triple("r6", "slow_read", """{"id":"r6"}"""),
                Triple("w1", "slow_write", """{"id":"w1"}"""),
                Triple("w2", "slow_write", """{"id":"w2"}"""),
            ),
        )
        enqueueText("混合批次执行完毕。")

        loop.runTurn(convId, "demo", baseConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 5)

        assertTrue("Expected concurrency <= 4, got ${maxReadConcurrent.get()}", maxReadConcurrent.get() in 2..4)
        assertEquals("Write tools must run strictly sequentially", 1, maxWriteConcurrent.get())
        assertTrue(timeline.indexOf("end:w1") < timeline.indexOf("start:w2"))
        val toolIds = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }.map { it.toolCallId }
        assertEquals(listOf("r1", "r2", "r3", "r4", "r5", "r6", "w1", "w2"), toolIds)
    }

    @Test
    fun `SteeringQueue message queued mid-run is persisted and delivered to next AgentLoop step`() = runBlocking {
        val steeringQueue = SteeringQueue()
        lateinit var convIdBox: LongArray
        val triggerTool = InstrumentedTool("inspect_code", ToolRisk.READ_ONLY) {
            steeringQueue.enqueue(convIdBox[0], "请改用 Kotlin 实现并补充单测")
            ToolResult(true, "inspected ok", "ok")
        }
        val loop = createLoop(tools = listOf(triggerTool), steeringQueue = steeringQueue)

        val convId = dao.insertConversation(ConversationEntity(title = "steer", createdAt = 1, updatedAt = 1))
        convIdBox = longArrayOf(convId)
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "帮我写个脚本", createdAt = 2))

        enqueueMultiToolCalls(listOf(Triple("t1", "inspect_code", "{}")))
        enqueueText("收到插队指令，已改用 Kotlin 实现。")

        loop.runTurn(convId, "demo", baseConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 5)

        server.takeRequest() // Step 1 request
        val step2ReqBody = server.takeRequest().body.readUtf8()
        assertTrue("Expected steering text in Step 2 LLM payload", step2ReqBody.contains("请改用 Kotlin 实现并补充单测"))

        val rows = dao.getMessages(convId)
        val toolIdx = rows.indexOfFirst { it.role == MessageRole.TOOL && it.toolCallId == "t1" }
        val steerIdx = rows.indexOfFirst { it.role == MessageRole.USER && it.content == "请改用 Kotlin 实现并补充单测" }
        val finalIdx = rows.indexOfLast { it.role == MessageRole.ASSISTANT }
        assertTrue(toolIdx in 0 until steerIdx)
        assertTrue(steerIdx < finalIdx)
        assertTrue(steeringQueue.peek(convId).isEmpty())
    }

    @Test
    fun `SteeringQueue message arriving right before final exit runs one extra step instead of dropping`() = runBlocking {
        val steeringQueue = SteeringQueue()
        val loop = createLoop(tools = emptyList(), steeringQueue = steeringQueue)
        val convId = dao.insertConversation(ConversationEntity(title = "steer-exit", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "先总结现状", createdAt = 2))

        // Delay first final answer slightly so steering arrives while Step 1 is completing
        val firstFinal = """data: {"choices":[{"delta":{"content":"初步结论已完成。"}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(150, TimeUnit.MILLISECONDS)
                .setBody(firstFinal),
        )
        enqueueText("好的，补充了你刚才排队要求的风险清单。")

        val runJob = async {
            loop.runTurn(convId, "demo", baseConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 1)
        }

        // Wait briefly so Step 1 has started streaming, then enqueue steering right before exit!
        delay(50L)
        steeringQueue.enqueue(convId, "顺便补充一份风险清单")
        runJob.await()

        assertEquals(2, server.requestCount)
        server.takeRequest()
        val step2Body = server.takeRequest().body.readUtf8()
        assertTrue(step2Body.contains("顺便补充一份风险清单"))
        val rows = dao.getMessages(convId)
        assertTrue(rows.any { it.role == MessageRole.USER && it.content == "顺便补充一份风险清单" })
        assertEquals("好的，补充了你刚才排队要求的风险清单。", rows.last().content)
        assertTrue(steeringQueue.peek(convId).isEmpty())
    }

    @Test
    fun `AgentLoop surfaces live retry status banner on 429 and clears it after recovery`() = runBlocking {
        val statuses = Collections.synchronizedList(mutableListOf<String>())
        val policy = LlmRetryPolicy(
            maxRetries = 2,
            jitterRatio = 0.0,
            delayFn = {},
        )
        val loop = createLoop(
            tools = emptyList(),
            retryPolicy = policy,
            onForegroundStatus = { _, msg -> if (msg != null) statuses += msg },
        )
        val convId = dao.insertConversation(ConversationEntity(title = "retry-ui", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "你好", createdAt = 2))

        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setHeader("Retry-After", "2")
                .setBody("""{"error":{"message":"too many requests"}}"""),
        )
        enqueueText("限流恢复后成功回复！")

        loop.runTurn(convId, "demo", baseConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 3)

        assertTrue(
            "Expected retry status banner in foreground updates, got: $statuses",
            statuses.any { it.contains("遇到限流 429") && it.contains("2s") && it.contains("(1/2)") },
        )
        assertNull(loop.state.value.statusBanner)
        assertEquals("限流恢复后成功回复！", dao.getMessages(convId).last().content)
    }

    private fun createLoop(
        tools: List<AgentTool>,
        retryPolicy: LlmRetryPolicy = LlmRetryPolicy.NONE,
        usageTracker: SessionUsageTracker = SessionUsageTracker(),
        steeringQueue: SteeringQueue = SteeringQueue(),
        onForegroundStatus: (Long?, String?) -> Unit = { _, _ -> },
    ): AgentLoop {
        val llmClient = OpenAiCompatClient(OkHttpClient(), retryPolicy = retryPolicy)
        return AgentLoop(
            dao = dao,
            llmClient = llmClient,
            toolRegistry = ToolRegistry(tools),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
            onForegroundStatus = onForegroundStatus,
            sessionUsageTracker = usageTracker,
            steeringQueue = steeringQueue,
        )
    }

    private fun enqueueMultiToolCalls(
        calls: List<Triple<String, String, String>>,
        usageJson: String? = null,
    ) {
        val chunks = mutableListOf<String>()
        calls.forEachIndexed { idx, (id, name, rawArgs) ->
            val escapedArgs = rawArgs.replace("\\", "\\\\").replace("\"", "\\\"")
            chunks += """data: {"choices":[{"delta":{"tool_calls":[{"index":$idx,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}"""
        }
        chunks += """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"""
        if (usageJson != null) {
            chunks += """data: {"choices":[],"usage":$usageJson}"""
        }
        chunks += "data: [DONE]"
        server.enqueue(MockResponse().setResponseCode(200).setBody(chunks.joinToString("\n\n") + "\n\n"))
    }

    private fun enqueueText(text: String, usageJson: String? = null) {
        val parts = mutableListOf(
            """data: {"choices":[{"delta":{"content":"$text"}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""",
        )
        if (usageJson != null) {
            parts += """data: {"choices":[],"usage":$usageJson}"""
        }
        parts += "data: [DONE]"
        server.enqueue(MockResponse().setResponseCode(200).setBody(parts.joinToString("\n\n") + "\n\n"))
    }
}
