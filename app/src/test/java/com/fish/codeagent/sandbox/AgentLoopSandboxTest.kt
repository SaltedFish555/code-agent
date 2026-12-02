package com.fish.codeagent.sandbox

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

class AgentLoopSandboxTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: TestDao
    private lateinit var wsDir: File
    private lateinit var checkpoints: CheckpointManager
    private lateinit var fakeCmdTool: RecordingCommandTool
    private lateinit var loop: AgentLoop

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        dao = TestDao()
        val filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        checkpoints = CheckpointManager(filesDir)
        fakeCmdTool = RecordingCommandTool()
        val registry = ToolRegistry(listOf(ReadFileTool(), WriteFileTool(), fakeCmdTool))
        loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = registry,
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { true },
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(server.url("/v1").toString(), "sk-test", "mock")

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

    @Test
    fun `workspace-write auto-runs routine edits and blocks sensitive files while gating escalation`() = runBlocking {
        File(wsDir, ".env").writeText("DB_PASS=supersecret")
        val convId = dao.insertConversation(ConversationEntity(title = "sb", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "edit and run", createdAt = 2))

        // 1. Routine write_file -> auto-approved in workspace-write Codex mode
        enqueueToolCall("c1", "write_file", """{"path":"main.py","content":"print(1)\n"}""")
        // 2. Reading .env -> blocked by SensitiveFileGuard
        enqueueToolCall("c2", "read_file", """{"path":".env"}""")
        // 3. Escalated run_command -> MUST trigger escalation approval card
        enqueueToolCall("c3", "run_command", """{"command":"apt-get install -y jq","sandbox_escalation":true,"justification":"需要安装 jq"}""")
        enqueueText("全部完成")

        val sbConfig = SandboxConfig(
            mode = SandboxMode.WORKSPACE_WRITE,
            networkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
            protectSensitiveFiles = true,
            autoApproveInSandbox = true,
        )

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 8,
                sandboxConfig = sbConfig,
            )
        }

        // Wait for the escalation approval (c1 and c2 ran automatically without blocking!)
        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals("run_command", pending.toolName)
        assertTrue(pending.isEscalation)
        assertEquals("需要安装 jq", pending.escalationReason)
        loop.respondApproval(ApprovalDecision.APPROVE_ONCE)
        job.await()

        assertEquals("print(1)\n", File(wsDir, "main.py").readText())
        val toolRows = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertTrue(toolRows[0].toolSuccess)
        assertFalse(toolRows[1].toolSuccess)
        assertTrue(toolRows[1].content.contains("敏感文件"))
        assertTrue(fakeCmdTool.lastEscalationApproved)
    }

    @Test
    fun `plan mode enables read-only run_command and blocks writes and escalations`() = runBlocking {
        val convId = dao.insertConversation(ConversationEntity(title = "plan_ro", createdAt = 1, updatedAt = 1, planMode = true))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "inspect git", createdAt = 2))

        // 1. Read-only run_command in Plan mode -> auto-runs in READ_ONLY sandbox
        enqueueToolCall("p1", "run_command", """{"command":"git status"}""")
        // 2. Escalation attempt in Plan mode -> hard-rejected
        enqueueToolCall("p2", "run_command", """{"command":"apt-get install curl","sandbox_escalation":true}""")
        enqueueText("## 规划方案")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.TIERED,
            maxSteps = 5,
            planMode = true,
            sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE),
        )

        val req1 = server.takeRequest().body.readUtf8()
        assertTrue("Plan mode should expose run_command in read-only sandbox", req1.contains("\"name\":\"run_command\""))
        assertFalse("Plan mode must not expose write_file", req1.contains("\"name\":\"write_file\""))
        assertEquals(SandboxMode.READ_ONLY, fakeCmdTool.lastSandboxMode)
        assertFalse(fakeCmdTool.lastEscalationApproved)

        val toolRows = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertTrue(toolRows[0].toolSuccess)
        assertEquals(MessageStatus.REJECTED, toolRows[1].status)
        assertTrue(toolRows[1].content.contains("read-only"))
    }

    private class RecordingCommandTool : AgentTool {
        override val name = "run_command"
        override val risk = ToolRisk.SHELL_EXEC
        var lastSandboxMode: SandboxMode? = null
        var lastEscalationApproved: Boolean = false

        override fun definition() = ToolDefinition(
            function = FunctionDefinition(
                name = name,
                description = "mock run_command",
                parameters = buildJsonObject { put("type", "object") },
            ),
        )

        override suspend fun preview(args: JsonObject, ctx: ToolContext) = ToolPreview("run_command", args.toString())

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            lastSandboxMode = ctx.sandboxMode
            lastEscalationApproved = ctx.escalationApproved
            return ToolResult(true, "ok", "ok")
        }
    }

    private class TestDao : ChatDao {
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
