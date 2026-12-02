package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.EditFileTool
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AgentLoopTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: FakeChatDao
    private lateinit var wsDir: File
    private lateinit var checkpoints: CheckpointManager
    private lateinit var loop: AgentLoop

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = FakeChatDao()
        val filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        checkpoints = CheckpointManager(filesDir)
        val registry = ToolRegistry(listOf(ListDirTool(), ReadFileTool(), WriteFileTool(), EditFileTool()))
        loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = registry,
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(
        baseUrl = server.url("/v1").toString(),
        apiKey = "sk-test",
        model = "mock-agent",
    )

    @Test
    fun `runs multi-turn loop with read auto-approve and tiered write approval`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "t", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "create hello.py", createdAt = 2))

        // Turn 1: call list_dir (READ_ONLY -> auto)
        enqueueToolCall("call_1", "list_dir", """{}""")
        // Turn 2: call write_file (FILE_WRITE -> requires approval)
        enqueueToolCall("call_2", "write_file", """{"path":"hello.py","content":"print(42)\n"}""")
        // Turn 3: final assistant text
        enqueueText("已创建 hello.py。")

        val job = async {
            loop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.TIERED, maxSteps = 10)
        }

        // Wait for write_file approval request and approve once
        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals("write_file", pending.toolName)
        assertTrue(pending.preview.diff.contains("+print(42)"))
        loop.respondApproval(ApprovalDecision.APPROVE_ONCE)

        job.await()

        val created = File(wsDir, "hello.py")
        assertTrue(created.exists())
        assertEquals("print(42)\n", created.readText())
        val messages = dao.getMessages(convId)
        assertEquals("已创建 hello.py。", messages.last().content)
        assertTrue(checkpoints.latestCheckpoints.value[convId]?.entries?.size == 1)
    }

    @Test
    fun `handles approval rejection gracefully without modifying disk`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "t2", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "write bad.py", createdAt = 2))

        enqueueToolCall("call_rej", "write_file", """{"path":"bad.py","content":"oops"}""")
        enqueueText("好的，我已取消写入 bad.py。")

        val job = async {
            loop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.TIERED, maxSteps = 10)
        }

        loop.state.first { it.pendingApproval != null }
        loop.respondApproval(ApprovalDecision.REJECT)
        job.await()

        assertFalse(File(wsDir, "bad.py").exists())
        val toolMsg = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertEquals(MessageStatus.REJECTED, toolMsg.status)
        assertFalse(toolMsg.toolSuccess)
    }

    @Test
    fun `session auto-approval skips subsequent write prompts`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "t3", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "write two files", createdAt = 2))

        enqueueToolCall("c1", "write_file", """{"path":"a.txt","content":"A"}""")
        enqueueToolCall("c2", "write_file", """{"path":"b.txt","content":"B"}""")
        enqueueText("完成两个文件")

        val job = async {
            loop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.TIERED, maxSteps = 10)
        }
        loop.state.first { it.pendingApproval != null }
        loop.respondApproval(ApprovalDecision.APPROVE_SESSION)
        job.await()

        assertEquals("A", File(wsDir, "a.txt").readText())
        assertEquals("B", File(wsDir, "b.txt").readText())
    }

    @Test
    fun `recovers from malformed json tool arguments`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "t4", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "check", createdAt = 2))

        enqueueToolCall("bad_json", "list_dir", "{not-valid-json")
        enqueueText("抱歉参数格式有误，我已修正。")

        loop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 5)
        val toolMsg = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertFalse(toolMsg.toolSuccess)
        assertTrue(toolMsg.content.contains("Invalid JSON"))
        assertEquals("抱歉参数格式有误，我已修正。", dao.getMessages(convId).last().content)
    }

    @Test
    fun `sanitizes unpaired tool_calls left by an interrupted run`() {
        val rows = listOf(
            MessageEntity(id = 1, conversationId = 1, role = MessageRole.USER, content = "hi", createdAt = 1),
            MessageEntity(
                id = 2,
                conversationId = 1,
                role = MessageRole.ASSISTANT,
                content = "",
                toolCallsJson = """[{"id":"orphan_1","type":"function","function":{"name":"list_dir","arguments":"{}"}}]""",
                createdAt = 2,
            ),
            MessageEntity(id = 3, conversationId = 1, role = MessageRole.USER, content = "retry", createdAt = 3),
        )
        val sanitized = loop.buildSanitizedHistory(rows)
        assertEquals(2, sanitized.size)
        assertEquals("hi", sanitized[0].content)
        assertEquals("retry", sanitized[1].content)
    }

    @Test
    fun `injects AGENTS md rules and auto-compacts at 80 percent threshold`() = runBlocking {
        File(wsDir, "AGENTS.md").writeText("ALWAYS_FOLLOW_RULE_XYZ")
        val convId = dao.insertConversation(ConversationEntity(title = "big", createdAt = 1, updatedAt = 1))
        for (i in 1..6) {
            dao.insertMessage(
                MessageEntity(
                    conversationId = convId,
                    role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                    content = "long history $i " + "z".repeat(400),
                    createdAt = i.toLong(),
                ),
            )
        }
        // Simulate lastPromptTokens hitting 85% of an 8,000-token window -> triggers auto-compact!
        dao.recordConversationUsage(convId, lastPromptTokens = 7_000, addPromptTokens = 7_000, addCompletionTokens = 100)

        // 1st HTTP call: ContextCompactor completeOnce
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Compacted baseline summary"}}]}"""),
        )
        // 2nd HTTP call: Actual Agent turn after compaction
        enqueueText("继续完成任务")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 5,
            contextWindowTokens = 8_000,
            autoCompactEnabled = true,
        )

        val compactReq = server.takeRequest()
        val agentReq = server.takeRequest()
        val compactBody = compactReq.body.readUtf8()
        assertTrue("Expected Codex checkpoint compaction prompt", compactBody.contains("CONTEXT CHECKPOINT COMPACTION"))
        assertTrue("Expected cache-preserving tool_choice none", compactBody.contains("\"tool_choice\":\"none\""))
        assertTrue("Expected cache-preserving AGENTS.md in compact system prompt", compactBody.contains("ALWAYS_FOLLOW_RULE_XYZ"))
        val agentBody = agentReq.body.readUtf8()
        assertTrue("Expected AGENTS.md injected", agentBody.contains("ALWAYS_FOLLOW_RULE_XYZ"))
        assertTrue("Expected Codex SUMMARY_PREFIX handoff", agentBody.contains("Another language model started to solve this problem"))
        assertTrue("Expected compacted summary in history", agentBody.contains("Compacted baseline summary"))
        assertTrue("Expected preserved verbatim user message", agentBody.contains("<preserved_user_messages>"))
        assertTrue(dao.getMessages(convId).any { it.role == MessageRole.COMPACT })
    }

    @Test
    fun `reactively compacts and retries step when streamChat hits context_length_exceeded`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "overflow", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "原始需求：保留所有测试", createdAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "好的，我先检查项目", createdAt = 2))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "现在修一下 bug", createdAt = 3))

        // 1st call: upstream rejects with context_length_exceeded
        server.enqueue(
            MockResponse()
                .setResponseCode(400)
                .setBody("""{"error":{"message":"This model's maximum context length is 8192 tokens (context_length_exceeded)"}}"""),
        )
        // 2nd call: reactive ContextCompactor summary succeeds
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"已完成项目检查，待修复 bug"}}]}"""),
        )
        // 3rd call: retried Agent stream succeeds cleanly
        enqueueText("已基于压缩上下文修复完成！")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 5,
            contextWindowTokens = 128_000,
            autoCompactEnabled = true,
        )

        val rows = dao.getMessages(convId)
        assertTrue(rows.any { it.role == MessageRole.COMPACT })
        assertEquals("已基于压缩上下文修复完成！", rows.last().content)
        assertEquals(MessageStatus.DONE, rows.last().status)
    }

    @Test
    fun `plan mode exposes only read-only tools and hard-blocks hallucinated writes`() = runBlocking {
        File(wsDir, "app.py").writeText("print('v1')\n")
        val convId = dao.insertConversation(ConversationEntity(title = "plan", createdAt = 1, updatedAt = 1, planMode = true))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "规划重构 app.py", createdAt = 2))

        // Even if the model hallucinates a write_file call in Plan mode, it must be blocked without touching disk
        enqueueToolCall("hallucinated_write", "write_file", """{"path":"app.py","content":"hacked"}""")
        enqueueText("## 实施方案\n1. 修改 app.py")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 5,
            planMode = true,
        )

        val firstReq = server.takeRequest().body.readUtf8()
        assertTrue("Expected PLAN system prompt", firstReq.contains("STRICTLY READ-ONLY PLANNING"))
        assertTrue("Expected read-only tool list_dir", firstReq.contains("\"name\":\"list_dir\""))
        assertFalse("write_file definition must not be sent in Plan mode", firstReq.contains("\"name\":\"write_file\""))
        assertFalse("edit_file definition must not be sent in Plan mode", firstReq.contains("\"name\":\"edit_file\""))

        // Disk remains untouched & tool result is rejected
        assertEquals("print('v1')\n", File(wsDir, "app.py").readText())
        val toolMsg = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertEquals(MessageStatus.REJECTED, toolMsg.status)
        assertFalse(toolMsg.toolSuccess)
        assertTrue(toolMsg.content.contains("read-only"))
        assertTrue(dao.getMessages(convId).last().content.contains("实施方案"))
    }

    @Test
    fun `emits notification events for approval completion and failure`() = runBlocking {
        val events = mutableListOf<AgentNotificationEvent>()
        val eventLoop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE),
            toolRegistry = ToolRegistry(listOf(ListDirTool(), ReadFileTool(), WriteFileTool(), EditFileTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
            onAgentEvent = { events += it },
        )

        val convId = dao.insertConversation(ConversationEntity(title = "后台重构", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "write x.txt", createdAt = 2))
        enqueueToolCall("ev1", "write_file", """{"path":"x.txt","content":"ok"}""")
        enqueueText("已经写好 x.txt")

        val job = async {
            eventLoop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.TIERED, maxSteps = 5)
        }
        eventLoop.state.first { it.pendingApproval != null }
        eventLoop.respondApproval(ApprovalDecision.APPROVE_ONCE)
        job.await()

        assertTrue(events.any { it is AgentNotificationEvent.ApprovalRequired && it.conversationId == convId })
        assertTrue(events.any { it is AgentNotificationEvent.ClearApproval && it.conversationId == convId })
        assertTrue(events.any { it is AgentNotificationEvent.Completed && it.conversationId == convId && it.preview.contains("x.txt") })

        // Failure case
        events.clear()
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"message":"upstream down"}}"""))
        eventLoop.runTurn(convId, "demo", testConfig(), ApprovalPolicy.AUTO_ALL, maxSteps = 5)
        assertTrue(events.any { it is AgentNotificationEvent.Failed && it.conversationId == convId })
    }

    private fun enqueueToolCall(id: String, name: String, rawArgs: String) {
        val escapedArgs = rawArgs.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun enqueueText(text: String) {
        val body = """data: {"choices":[{"delta":{"content":"$text"}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private class FakeChatDao : ChatDao {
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
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(title = title, updatedAt = updatedAt) else it }
        }
        override suspend fun touchConversation(id: Long, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(updatedAt = updatedAt) else it }
        }
        override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) {
            convs.value = convs.value.map { if (it.id == id) it.copy(workspaceId = workspaceId) else it }
        }
        override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) {
            convs.value = convs.value.map { if (it.id == id) it.copy(agentMode = agentMode) else it }
        }
        override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) {
            convs.value = convs.value.map { if (it.id == id) it.copy(planMode = planMode) else it }
        }
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) {
            convs.value = convs.value.map {
                if (it.id == id) it.copy(
                    lastPromptTokens = lastPromptTokens,
                    totalPromptTokens = it.totalPromptTokens + addPromptTokens,
                    totalCompletionTokens = it.totalCompletionTokens + addCompletionTokens,
                ) else it
            }
        }
        override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) {
            convs.value = convs.value.map {
                if (it.id == id) it.copy(
                    compactedSummary = summary,
                    compactedBeforeMessageId = beforeMessageId,
                    lastPromptTokens = estimatedPromptTokens,
                    updatedAt = updatedAt,
                ) else it
            }
        }
        override suspend fun deleteConversation(id: Long) {
            convs.value = convs.value.filterNot { it.id == id }
            msgs.value = msgs.value.filterNot { it.conversationId == id }
        }
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            msgs.map { list -> list.filter { it.conversationId == conversationId } }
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
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
            msgs.value = msgs.value.filterNot { it.conversationId == conversationId && it.id > afterMessageId }
        }
        override suspend fun deleteMessageById(id: Long) {
            msgs.value = msgs.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) {
            msgs.value = msgs.value.map { if (it.status == streamingStatus) it.copy(status = newStatus) else it }
        }
    }
}
