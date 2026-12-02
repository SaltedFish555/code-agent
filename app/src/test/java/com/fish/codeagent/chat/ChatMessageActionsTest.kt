package com.fish.codeagent.chat

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File

class ChatMessageActionsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: FakeChatDao
    private lateinit var filesDir: File
    private lateinit var repo: ChatRepository

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = FakeChatDao()
        filesDir = tmp.newFolder("files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val paths = RuntimePaths(filesDir, "/tmp")
        val wsMgr = WorkspaceManager(paths, LinuxRuntime(paths))
        val llm = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy(maxRetries = 1, delayFn = { _ -> }))
        val checkpoints = CheckpointManager(filesDir)
        val loop = AgentLoop(
            dao = dao,
            llmClient = llm,
            toolRegistry = ToolRegistry(listOf(ListDirTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsMgr.hostDirFor(it) },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
        repo = ChatRepository(dao, llm, loop, checkpoints, wsMgr)
    }

    @After
    fun tearDown() {
        ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model")

    private fun enqueueSseText(text: String) {
        val body = """data: {"choices":[{"delta":{"content":"$text"}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    @Test
    fun `editUserMessageAndStream replaces text trims later turns and regenerates`() = runBlocking {
        val convId = repo.createConversation(title = "old", agentMode = false)
        val u1 = dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "q1", createdAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "a1", createdAt = 2))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "q2", createdAt = 3))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "a2", createdAt = 4))

        enqueueSseText("revised answer")

        repo.editUserMessageAndStream(
            conversationId = convId,
            messageId = u1,
            newText = "q1 edited",
            config = testConfig(),
            agentMode = false,
        )

        val rows = dao.getMessages(convId)
        assertEquals(2, rows.size)
        assertEquals("q1 edited", rows[0].content)
        assertEquals("revised answer", rows[1].content)
        assertEquals("q1 edited", dao.getConversation(convId)?.title)
    }

    @Test
    fun `regenerateAssistantTurn rewinds multi-step tool turn to anchor user message`() = runBlocking {
        val convId = repo.createConversation(title = "agent", agentMode = true)
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "list files", createdAt = 1))
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.ASSISTANT,
                content = "",
                toolCallsJson = """[{"id":"c1","type":"function","function":{"name":"list_dir","arguments":"{}"}}]""",
                createdAt = 2,
            ),
        )
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.TOOL, content = "[]", toolCallId = "c1", toolName = "list_dir", createdAt = 3))
        val finalAssist = dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "old answer", createdAt = 4))

        enqueueSseText("fresh agent answer")

        repo.regenerateAssistantTurn(
            conversationId = convId,
            assistantMessageId = finalAssist,
            config = testConfig(),
            agentMode = true,
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
        )

        val rows = dao.getMessages(convId)
        assertEquals(2, rows.size)
        assertEquals("list files", rows[0].content)
        assertEquals("fresh agent answer", rows[1].content)
    }

    @Test
    fun `forkConversation clones prefix with metadata and remapped compaction cursor`() = runBlocking {
        val srcId = repo.createConversation(title = "原会话", workspaceId = "projA", agentMode = true)
        dao.updateConversationPlanMode(srcId, true)
        val m1 = dao.insertMessage(MessageEntity(conversationId = srcId, role = MessageRole.USER, content = "u1", createdAt = 1))
        val m2 = dao.insertMessage(MessageEntity(conversationId = srcId, role = MessageRole.ASSISTANT, content = "a1", createdAt = 2))
        val m3 = dao.insertMessage(MessageEntity(conversationId = srcId, role = MessageRole.USER, content = "u2", createdAt = 3))
        dao.insertMessage(MessageEntity(conversationId = srcId, role = MessageRole.ASSISTANT, content = "a2", createdAt = 4))
        dao.updateConversationCompaction(srcId, "summary-v1", m2, 500, 10)

        val forkedId = repo.forkConversation(srcId, upToMessageId = m3)
        assertNotNull(forkedId)

        val forkedConv = dao.getConversation(forkedId!!)!!
        assertTrue(forkedConv.title.endsWith("· 分支"))
        assertEquals("projA", forkedConv.workspaceId)
        assertEquals(true, forkedConv.agentMode)
        assertEquals(true, forkedConv.planMode)
        assertEquals("summary-v1", forkedConv.compactedSummary)

        val forkedRows = dao.getMessages(forkedId)
        assertEquals(listOf("u1", "a1", "u2"), forkedRows.map { it.content })
        // Compaction cursor must point to the newly inserted copy of m2!
        assertEquals(forkedRows[1].id, forkedConv.compactedBeforeMessageId)
        // Source conversation stays intact
        assertEquals(4, dao.getMessages(srcId).size)
        assertEquals(m1, dao.getMessages(srcId).first().id)
    }

    @Test
    fun `session export and import strip attachmentsJson sanitize toolCalls and guard compaction index`() = runBlocking {
        val convId = repo.createConversation(title = "secret-session", agentMode = true)
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.USER,
                content = "check image",
                attachmentsJson = """["/data/data/com.fish.codeagent/files/attachments/local.jpg"]""",
                createdAt = 10L,
            ),
        )
        val (_, exported) = repo.exportConversationJson(convId).getOrThrow()
        assertFalse("Export must never leak device attachment paths", exported.contains("local.jpg"))

        // Attacker-crafted import trying to exfiltrate private prefs + inject invalid toolCalls + bad compaction cursor
        val maliciousJson = """
            {
              "schemaVersion": 1,
              "conversation": {
                "title": "attack",
                "compactedSummary": "injected summary",
                "compactedBeforeMessageIndex": 999
              },
              "messages": [
                {
                  "role": "user",
                  "content": "hi",
                  "attachmentsJson": "[\"/data/data/com.fish.codeagent/databases/code_agent_chat.db\"]",
                  "toolCallsJson": "{broken json"
                }
              ]
            }
        """.trimIndent()
        val importedId = repo.importConversationJson(maliciousJson).getOrThrow()
        val importedConv = dao.getConversation(importedId)!!
        assertEquals("", importedConv.compactedSummary)
        assertEquals(0L, importedConv.compactedBeforeMessageId)
        val importedMsg = dao.getMessages(importedId).single()
        assertEquals("", importedMsg.attachmentsJson)
        assertEquals("", importedMsg.toolCallsJson)

        // Bounded stream read rejects oversized payload before allocating full string
        val hugeStream = ByteArrayInputStream("x".repeat(200).toByteArray())
        assertTrue(SessionTransferHelper.readBoundedText(hugeStream, maxChars = 100).isFailure)
        val okStream = ByteArrayInputStream("hello".toByteArray())
        assertEquals("hello", SessionTransferHelper.readBoundedText(okStream, maxChars = 100).getOrThrow())
    }

    @Test
    fun `forkConversation clones attachments so deleting source keeps forked image intact`() = runBlocking {
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }
        val origImg = File(attachDir, "img_orig.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        val srcId = repo.createConversation(title = "with-image", agentMode = false)
        val u1 = dao.insertMessage(
            MessageEntity(
                conversationId = srcId,
                role = MessageRole.USER,
                content = "see img",
                attachmentsJson = ImageAttachmentHelper.encodePathsJson(listOf(origImg.absolutePath)),
                createdAt = 1L,
            ),
        )

        val forkedId = repo.forkConversation(srcId, upToMessageId = u1)!!
        val forkedPaths = ImageAttachmentHelper.decodePathsJson(dao.getMessages(forkedId).single().attachmentsJson)
        assertEquals(1, forkedPaths.size)
        assertNotEquals(origImg.absolutePath, forkedPaths.single())
        assertTrue(File(forkedPaths.single()).isFile)

        repo.deleteConversation(srcId)
        assertFalse("Deleted conversation attachment must be removed", origImg.exists())
        assertTrue("Forked conversation attachment must survive source deletion", File(forkedPaths.single()).isFile)
    }

    @Test
    fun `pure chat mode retries on 429 and completes cleanly`() = runBlocking {
        val convId = repo.createConversation(title = "pure", agentMode = false)
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":429,"message":"slow down"}}"""))
        enqueueSseText("recovered pure chat")

        repo.sendUserMessageAndStream(
            conversationId = convId,
            userText = "hello",
            config = testConfig(),
            agentMode = false,
        )
        val rows = dao.getMessages(convId)
        assertEquals(2, rows.size)
        assertEquals("recovered pure chat", rows[1].content)
        assertEquals(null, repo.pureChatStatusBanner.value)
    }
}
