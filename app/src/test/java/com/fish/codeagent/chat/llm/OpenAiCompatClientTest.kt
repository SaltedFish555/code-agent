package com.fish.codeagent.chat.llm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class OpenAiCompatClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiCompatClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OpenAiCompatClient(OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `streams SSE deltas and stops on DONE`() = runBlocking {
        val sseBody = listOf(
            """data: {"choices":[{"delta":{"reasoning_content":"思考"}}]}""",
            """data: {"choices":[{"delta":{"content":"Hello "}}]}""",
            """data: {"choices":[{"delta":{"content":"Code Agent"}}]}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody(sseBody),
        )

        val config = LlmConfig(
            baseUrl = server.url("/v1").toString(),
            apiKey = "sk-test",
            model = "gpt-test",
            systemPrompt = "be brief",
        )
        val deltas = client.streamChat(config, listOf(LlmMessage("user", "hi"))).toList()
        assertEquals(
            listOf(
                ChatDelta.Reasoning("思考"),
                ChatDelta.Content("Hello "),
                ChatDelta.Content("Code Agent"),
                ChatDelta.Done,
            ),
            deltas,
        )
        val req = server.takeRequest()
        assertEquals("/v1/chat/completions", req.path)
        assertEquals("Bearer sk-test", req.getHeader("Authorization"))
    }

    @Test
    fun `maps 401 and 404 to friendly LlmException`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"message":"invalid api key"}}"""),
        )
        val config = LlmConfig(server.url("/v1").toString(), "bad-key", "gpt-test")
        var err: LlmException? = null
        try {
            client.streamChat(config, listOf(LlmMessage("user", "hi"))).toList()
        } catch (e: LlmException) {
            err = e
        }
        assertEquals(401, err?.statusCode)
        assertTrue(err?.message?.contains("401") == true)
        assertTrue(err?.message?.contains("invalid api key") == true)
    }

    @Test
    fun `supports early cancellation during streaming`() = runBlocking {
        val sseBody = (1..20).joinToString("\n") { i ->
            """data: {"choices":[{"delta":{"content":"chunk$i"}}]}"""
        } + "\ndata: [DONE]\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody))

        val config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        val firstTwo = client.streamChat(config, listOf(LlmMessage("user", "hi"))).take(2).toList()
        assertEquals(listOf(ChatDelta.Content("chunk1"), ChatDelta.Content("chunk2")), firstTwo)
    }

    @Test
    fun `testConnection parses models list`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"gpt-4o"},{"id":"deepseek-chat"}]}"""),
        )
        val config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-4o")
        val res = client.testConnection(config)
        assertTrue(res.isSuccess)
        assertEquals(listOf("deepseek-chat", "gpt-4o"), res.getOrNull())
    }

    @Test
    fun `parses usage chunk and falls back when proxy rejects stream_options`() = runBlocking {
        // First response rejects stream_options with 400
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"Unknown field: stream_options"}}"""),
        )
        // Second response succeeds with content + final empty-choices usage chunk
        val sseBody = listOf(
            """data: {"choices":[{"delta":{"content":"OK"}}]}""",
            """data: {"choices":[],"usage":{"prompt_tokens":120,"completion_tokens":8,"total_tokens":128}}""",
            "data: [DONE]",
        ).joinToString("\n\n") + "\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(sseBody))

        val config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        val deltas = client.streamChat(config, listOf(LlmMessage("user", "ping"))).toList()

        assertEquals(
            listOf(
                ChatDelta.Content("OK"),
                ChatDelta.Usage(120, 8, 128),
                ChatDelta.Done,
            ),
            deltas,
        )
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `rejects invalid baseUrl and invalid header chars as LlmException instead of IllegalArgumentException`() = runBlocking {
        val badUrlCfg = LlmConfig(baseUrl = "example.com/v1", apiKey = "sk-test", model = "gpt")
        var urlErr: LlmException? = null
        try {
            client.streamChat(badUrlCfg, listOf(LlmMessage("user", "hi"))).toList()
        } catch (e: LlmException) {
            urlErr = e
        }
        assertTrue(urlErr != null && urlErr.message.contains("Base URL"))

        val badKeyCfg = LlmConfig(baseUrl = server.url("/v1").toString(), apiKey = "sk-中文非法", model = "gpt")
        var keyErr: LlmException? = null
        try {
            client.completeOnce(badKeyCfg, listOf(LlmMessage("user", "hi")))
        } catch (e: LlmException) {
            keyErr = e
        }
        assertTrue(keyErr != null && keyErr.message.contains("API Key"))
    }

    @Test
    fun `handles numeric error code and non-SSE HTTP 200 JSON responses in streamChat`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"code":429,"message":"rate limited"}}"""),
        )
        val noRetryClient = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)
        val cfg = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        var err429: LlmException? = null
        try {
            noRetryClient.streamChat(cfg, listOf(LlmMessage("user", "hi"))).toList()
        } catch (e: LlmException) {
            err429 = e
        }
        assertEquals(429, err429?.statusCode)
        assertTrue(err429?.message?.contains("rate limited") == true)

        // Proxy returning HTTP 200 application/json error envelope
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"error":{"code":500,"message":"upstream balance depleted"}}"""),
        )
        var err200: LlmException? = null
        try {
            noRetryClient.streamChat(cfg, listOf(LlmMessage("user", "hi"))).toList()
        } catch (e: LlmException) {
            err200 = e
        }
        assertTrue(err200 != null && err200.message.contains("upstream balance depleted"))

        // Proxy returning HTTP 200 application/json non-streaming completion
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"json reply"},"finish_reason":"stop"}]}"""),
        )
        val deltas = noRetryClient.streamChat(cfg, listOf(LlmMessage("user", "hi"))).toList()
        assertEquals(
            listOf(ChatDelta.Content("json reply"), ChatDelta.Finish("stop"), ChatDelta.Done),
            deltas,
        )
    }

    @Test
    fun `completeOnce supports reasoning_effort fallback and retries on 503`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"unsupported reasoning_effort"}}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":{"message":"busy"}}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"  final text  "}}]}"""),
        )
        val retryClient = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy(maxRetries = 2, delayFn = { _ -> }))
        val cfg = LlmConfig(
            baseUrl = server.url("/v1").toString(),
            apiKey = "sk-test",
            model = "gpt-test",
            reasoningEffort = "high",
            customHeaders = mapOf("X-Valid" to "ok", "Bad Header" to "drop", "X-BadVal" to "中文"),
        )
        val text = retryClient.completeOnce(cfg, listOf(LlmMessage("user", "go")))
        assertEquals("final text", text)
        assertEquals(3, server.requestCount)
        val firstReq = server.takeRequest()
        assertEquals("ok", firstReq.getHeader("X-Valid"))
        assertEquals(null, firstReq.getHeader("Bad Header"))
        assertEquals(null, firstReq.getHeader("X-BadVal"))
    }

    @Test
    fun `streamChat parses non-SSE HTTP 200 JSON completion larger than 64KB without application json header`() = runBlocking {
        val largeText = buildString {
            repeat(1200) { idx ->
                append("line-").append(idx).append("-").append("a".repeat(64)).append("\\n")
            }
        }
        assertTrue(largeText.length > 80 * 1024)
        val prettyJson = "{\n  \"choices\": [\n    {\n      \"message\": {\n        \"role\": \"assistant\",\n        \"content\": \"$largeText\"\n      },\n      \"finish_reason\": \"stop\"\n    }\n  ]\n}"
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain; charset=utf-8")
                .setBody(prettyJson),
        )
        val cfg = LlmConfig(
            baseUrl = server.url("/v1").toString(),
            apiKey = "sk-test",
            model = "gpt-test",
        )
        val deltas = client.streamChat(cfg, listOf(LlmMessage("user", "big"))).toList()
        val combined = deltas.filterIsInstance<ChatDelta.Content>().joinToString("") { it.text }
        assertTrue(combined.length > 80 * 1024)
        assertTrue(combined.startsWith("line-0-"))
        assertTrue(combined.contains("line-1199-"))
        assertTrue(deltas.any { it is ChatDelta.Done })
    }

    @Test
    fun `readBoundedUtf8Line enforces max byte cap and preserves normal lines without trailing newline`() {
        val normal = okio.Buffer().writeUtf8("line1\r\nline2\nlastLine")
        assertEquals("line1", OpenAiHttpHelpers.readBoundedUtf8Line(normal, maxBytes = 64))
        assertEquals("line2", OpenAiHttpHelpers.readBoundedUtf8Line(normal, maxBytes = 64))
        assertEquals("lastLine", OpenAiHttpHelpers.readBoundedUtf8Line(normal, maxBytes = 64))
        assertEquals(null, OpenAiHttpHelpers.readBoundedUtf8Line(normal, maxBytes = 64))

        val hugeNoNewline = okio.Buffer().writeUtf8("x".repeat(200))
        var threw = false
        try {
            OpenAiHttpHelpers.readBoundedUtf8Line(hugeNoNewline, maxBytes = 64)
        } catch (e: LlmException) {
            threw = e.message.contains("上限")
        }
        assertTrue("Oversized SSE line must throw LlmException", threw)
    }

    @Test
    fun `streamChat preserves reasoning_content on non-stream application json 200 response`() = runBlocking {
        val body = """{"choices":[{"message":{"role":"assistant","reasoning_content":"step by step","content":"42"},"finish_reason":"stop"}]}"""
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
        val cfg = LlmConfig(server.url("/v1").toString(), "sk-test", "deepseek-r1")
        val deltas = client.streamChat(cfg, listOf(LlmMessage("user", "calc"))).toList()
        assertEquals("step by step", deltas.filterIsInstance<ChatDelta.Reasoning>().joinToString("") { it.text })
        assertEquals("42", deltas.filterIsInstance<ChatDelta.Content>().joinToString("") { it.text })
        assertTrue(deltas.any { it is ChatDelta.Done })
    }

    @Test
    fun `streamChat aborts promptly when cancelled during stalled response headers`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setHeadersDelay(30, TimeUnit.SECONDS)
                .setResponseCode(200)
                .setHeader("Content-Type", "text/event-stream")
                .setBody("data: [DONE]\n\n"),
        )
        val slowTimeoutClient = OpenAiCompatClient(
            OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build(),
            retryPolicy = LlmRetryPolicy.NONE,
        )
        val cfg = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        val job = launch(Dispatchers.Default) {
            slowTimeoutClient.streamChat(cfg, listOf(LlmMessage("user", "hi"))).collect { }
        }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        withTimeout(2_000) {
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }

    @Test
    fun `streamChat aborts promptly when cancelled during stalled SSE body read`() = runBlocking {
        val firstChunk = """data: {"choices":[{"delta":{"content":"hi"}}]}""" + "\n\n"
        val chunkBytes = firstChunk.toByteArray(Charsets.UTF_8)
        val rawServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val serverThread = thread(isDaemon = true) {
            runCatching {
                rawServer.accept().use { sock ->
                    val input = sock.getInputStream().bufferedReader(Charsets.UTF_8)
                    var contentLength = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    repeat(contentLength) { input.read() }
                    val out = sock.getOutputStream()
                    val header = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: text/event-stream\r\n")
                        append("Transfer-Encoding: chunked\r\n")
                        append("\r\n")
                        append(chunkBytes.size.toString(16)).append("\r\n")
                    }
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    out.write(chunkBytes)
                    out.write("\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    // Hold socket open without sending the terminating chunk until client disconnects.
                    sock.getInputStream().read()
                }
            }
        }
        try {
            val slowTimeoutClient = OpenAiCompatClient(
                OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build(),
                retryPolicy = LlmRetryPolicy.NONE,
            )
            val cfg = LlmConfig("http://127.0.0.1:${rawServer.localPort}/v1", "sk-test", "gpt-test")
            val gotFirstChunk = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                slowTimeoutClient.streamChat(cfg, listOf(LlmMessage("user", "hi"))).collect { delta ->
                    if (delta is ChatDelta.Content) {
                        gotFirstChunk.complete(Unit)
                    }
                }
            }
            withTimeout(2_000) {
                gotFirstChunk.await()
                delay(50)
                job.cancelAndJoin()
            }
            assertTrue(job.isCancelled)
        } finally {
            runCatching { rawServer.close() }
            serverThread.join(1_000)
        }
    }

    @Test
    fun `completeOnce aborts promptly when cancelled during stalled response headers`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setHeadersDelay(30, TimeUnit.SECONDS)
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"late"}}]}"""),
        )
        val slowTimeoutClient = OpenAiCompatClient(
            OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build(),
            retryPolicy = LlmRetryPolicy.NONE,
        )
        val cfg = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        val job = launch(Dispatchers.Default) {
            slowTimeoutClient.completeOnce(cfg, listOf(LlmMessage("user", "hi")))
        }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        withTimeout(2_000) {
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }

    @Test
    fun `testConnection aborts promptly when cancelled during stalled response headers`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setHeadersDelay(30, TimeUnit.SECONDS)
                .setResponseCode(200)
                .setBody("""{"data":[{"id":"gpt-4o"}]}"""),
        )
        val slowTimeoutClient = OpenAiCompatClient(
            OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build(),
            retryPolicy = LlmRetryPolicy.NONE,
        )
        val cfg = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test")
        val job = launch(Dispatchers.Default) {
            slowTimeoutClient.testConnection(cfg)
        }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        withTimeout(2_000) {
            job.cancelAndJoin()
        }
        assertTrue(job.isCancelled)
    }
}
