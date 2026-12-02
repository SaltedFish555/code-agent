package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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

class ContextCompactorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `findSafeCutBeforeId never splits an assistant tool_calls group and supports keepRecent zero`() {
        val compactor = ContextCompactor(InMemoryDao(), OpenAiCompatClient(OkHttpClient()))
        val rows = listOf(
            MessageEntity(id = 1, conversationId = 1, role = MessageRole.USER, content = "q1", createdAt = 1),
            MessageEntity(id = 2, conversationId = 1, role = MessageRole.ASSISTANT, content = "a1", createdAt = 2),
            MessageEntity(
                id = 3,
                conversationId = 1,
                role = MessageRole.ASSISTANT,
                content = "",
                toolCallsJson = """[{"id":"c1","type":"function","function":{"name":"list_dir","arguments":"{}"}}]""",
                createdAt = 3,
            ),
            MessageEntity(id = 4, conversationId = 1, role = MessageRole.TOOL, content = "res", toolCallId = "c1", toolName = "list_dir", createdAt = 4),
            MessageEntity(id = 5, conversationId = 1, role = MessageRole.ASSISTANT, content = "done", createdAt = 5),
            MessageEntity(id = 6, conversationId = 1, role = MessageRole.USER, content = "q2", createdAt = 6),
        )
        // Keeping 3 recent rows puts desiredCutIndex at idx 2 (id=3, assistant tool_calls).
        // Safe cut must back up to id=2 so id=3 and id=4 stay together.
        assertEquals(2L, compactor.findSafeCutBeforeId(rows, keepRecent = 3))
        // Codex mode keepRecent = 0 compacts all completed turns up to the last message.
        assertEquals(6L, compactor.findSafeCutBeforeId(rows, keepRecent = 0))
    }

    @Test
    fun `compacts natively with prompt cache prefix clears old tool outputs and preserves verbatim user messages`() = runBlocking {
        val dao = InMemoryDao()
        val convId = dao.insertConversation(ConversationEntity(title = "demo", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "约束：不要加 SSH", createdAt = 1))
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.ASSISTANT,
                content = "",
                toolCallsJson = """[{"id":"t1","type":"function","function":{"name":"list_dir","arguments":"{}"}}]""",
                createdAt = 2,
            ),
        )
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.TOOL,
                content = "HUGE_OLD_TOOL_OUTPUT_" + "x".repeat(4000),
                toolCallId = "t1",
                toolName = "list_dir",
                createdAt = 3,
            ),
        )
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "已完成目录调研", createdAt = 4))

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"已完成目录调研，准备进入编码。"}}]}"""),
        )

        val compactor = ContextCompactor(dao, OpenAiCompatClient(OkHttpClient()))
        val outcome = compactor.compact(
            conversationId = convId,
            config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test", systemPrompt = "KEEP_EXACT_SYSTEM_PROMPT"),
            toolDefs = listOf(ListDirTool().definition()),
        ).getOrThrow()

        assertEquals(4, outcome.compactedCount)
        val reqBody = server.takeRequest().body.readUtf8()
        assertTrue("System prompt must stay unchanged for Prefix Prompt Cache", reqBody.contains("KEEP_EXACT_SYSTEM_PROMPT"))
        assertTrue("tool_choice must be none during compaction", reqBody.contains("\"tool_choice\":\"none\""))
        assertTrue("Native tool role must be sent instead of flattened text", reqBody.contains("\"role\":\"tool\""))
        assertTrue("Codex checkpoint prompt expected", reqBody.contains("CONTEXT CHECKPOINT COMPACTION"))

        val updatedConv = dao.getConversation(convId)!!
        assertEquals(4L, updatedConv.compactedBeforeMessageId)

        // Rebuild history after compaction: old huge tool output is gone, verbatim user message + SUMMARY_PREFIX retained!
        val rebuilt = ConversationHistoryBuilder.buildHistory(
            rows = dao.getMessages(convId),
            compactedSummary = updatedConv.compactedSummary,
            compactedBeforeMessageId = updatedConv.compactedBeforeMessageId,
        )
        assertEquals(1, rebuilt.size)
        val handoff = rebuilt[0].content!!
        assertTrue(handoff.contains("<preserved_user_messages>"))
        assertTrue(handoff.contains("约束：不要加 SSH"))
        assertTrue(handoff.contains(ConversationHistoryBuilder.SUMMARY_PREFIX))
        assertTrue(handoff.contains("已完成目录调研，准备进入编码。"))
        assertFalse("Old bulky tool output must be purged after compaction", handoff.contains("HUGE_OLD_TOOL_OUTPUT"))

        // UI history preserved + 1 COMPACT divider row
        val allRows = dao.getMessages(convId)
        assertEquals(5, allRows.size)
        assertEquals(MessageRole.COMPACT, allRows.last().role)
    }

    @Test
    fun `drain-retries by trimming tool outputs and dropping oldest turns on context_length_exceeded`() = runBlocking {
        val dao = InMemoryDao()
        val convId = dao.insertConversation(ConversationEntity(title = "huge", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "FIRST_VERY_OLD_TURN", createdAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "reply 1", createdAt = 2))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "LATEST_GOAL", createdAt = 3))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "reply 2", createdAt = 4))

        // Attempt 1 & 2 both return context_length_exceeded -> trims tools then drops oldest turn, attempt 3 succeeds!
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"context_length_exceeded"}}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"context_length_exceeded"}}"""))
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"role":"assistant","content":"Drain recovered summary"}}]}"""),
        )

        val compactor = ContextCompactor(dao, OpenAiCompatClient(OkHttpClient()))
        val outcome = compactor.compact(
            conversationId = convId,
            config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test"),
        ).getOrThrow()

        assertEquals("Drain recovered summary", outcome.summary)
        server.takeRequest()
        server.takeRequest()
        val thirdBody = server.takeRequest().body.readUtf8()
        assertFalse("Oldest turn should be drained on retry", thirdBody.contains("FIRST_VERY_OLD_TURN"))
        assertTrue("Newest turn should still be present", thirdBody.contains("LATEST_GOAL"))
    }

    @Test
    fun `includes native user image attachments in compaction and falls back for text-only models`() = runBlocking {
        val attachmentsDir = File(tmp.root, "attachments").apply { mkdirs() }
        val imgFile = File(attachmentsDir, "shot.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        ImageAttachmentHelper.configureAttachmentsDir(tmp.root)
        try {
            val dao = InMemoryDao()
            val convId = dao.insertConversation(ConversationEntity(title = "img", createdAt = 1, updatedAt = 1))
            dao.insertMessage(
                MessageEntity(
                    conversationId = convId,
                    role = MessageRole.USER,
                    content = "帮我看下这个报错截图",
                    attachmentsJson = ImageAttachmentHelper.encodePathsJson(listOf(imgFile.absolutePath)),
                    createdAt = 1,
                ),
            )
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "截图中显示 NullPointerException", createdAt = 2))

            // First attempt returns HTTP 400 (text-only model rejects image_url), fallback succeeds!
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"image_url not supported"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"role":"assistant","content":"摘要：用户上传了报错截图，显示 NullPointerException"}}]}"""),
            )

            val compactor = ContextCompactor(dao, OpenAiCompatClient(OkHttpClient()))
            val outcome = compactor.compact(
                conversationId = convId,
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test"),
            ).getOrThrow()

            val firstBody = server.takeRequest().body.readUtf8()
            assertTrue("Expected Vision image_url in native multi-turn request", firstBody.contains("\"type\":\"image_url\""))
            assertTrue("Expected base64 data url", firstBody.contains("data:image/jpeg;base64,"))

            val fallbackBody = server.takeRequest().body.readUtf8()
            assertTrue("Fallback text request must keep image marker", fallbackBody.contains("[attached 1 image(s)]"))
            assertTrue(outcome.summary.contains("NullPointerException"))
        } finally {
            ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        }
    }

    @Test
    fun `image 400 fallback strips images in place without undoing prior context-length drain progress`() = runBlocking {
        val attachmentsDir = File(tmp.root, "attachments").apply { mkdirs() }
        val imgFile = File(attachmentsDir, "shot2.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        ImageAttachmentHelper.configureAttachmentsDir(tmp.root)
        try {
            val dao = InMemoryDao()
            val convId = dao.insertConversation(ConversationEntity(title = "drain_img", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "FIRST_DRAINED_TURN", createdAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "reply 1", createdAt = 2))
            dao.insertMessage(
                MessageEntity(
                    conversationId = convId,
                    role = MessageRole.USER,
                    content = "LATEST_IMAGE_TURN",
                    attachmentsJson = ImageAttachmentHelper.encodePathsJson(listOf(imgFile.absolutePath)),
                    createdAt = 3,
                ),
            )
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "reply 2", createdAt = 4))

            // Attempt 1: overflow -> trims tools; Attempt 2: overflow -> drops FIRST_DRAINED_TURN;
            // Attempt 3: text-only model rejects image_url -> must strip images IN PLACE (keeping FIRST_DRAINED_TURN dropped!)
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"context_length_exceeded"}}"""))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"context_length_exceeded"}}"""))
            server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":{"message":"image_url is not supported"}}"""))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"choices":[{"message":{"role":"assistant","content":"Drained + stripped summary"}}]}"""),
            )

            val compactor = ContextCompactor(dao, OpenAiCompatClient(OkHttpClient()))
            val outcome = compactor.compact(
                conversationId = convId,
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "gpt-test"),
            ).getOrThrow()

            assertEquals("Drained + stripped summary", outcome.summary)
            server.takeRequest()
            server.takeRequest()
            server.takeRequest()
            val fourthBody = server.takeRequest().body.readUtf8()
            assertFalse("Prior drain progress must not be undone when stripping images", fourthBody.contains("FIRST_DRAINED_TURN"))
            assertTrue("Latest user turn must remain", fourthBody.contains("LATEST_IMAGE_TURN"))
            assertTrue("Image placeholder must remain after in-place stripping", fourthBody.contains("[attached 1 image(s)]"))
            assertFalse("Stripped request must not contain image_url", fourthBody.contains("\"type\":\"image_url\""))
        } finally {
            ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        }
    }

    @Test
    fun `collectUserMessages enforces newest-first token budget and restores chronological order`() {
        val rows = listOf(
            MessageEntity(id = 1, conversationId = 1, role = MessageRole.USER, content = "OLD_" + "a".repeat(2000), createdAt = 1),
            MessageEntity(id = 2, conversationId = 1, role = MessageRole.USER, content = "MID_MSG", createdAt = 2),
            MessageEntity(id = 3, conversationId = 1, role = MessageRole.USER, content = "NEW_MSG", createdAt = 3),
        )
        val collected = ConversationHistoryBuilder.collectUserMessages(rows, maxTokens = 100)
        assertEquals(listOf("MID_MSG", "NEW_MSG"), collected)
    }

    private class InMemoryDao : ChatDao {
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
        override suspend fun updateMessage(entity: MessageEntity) = Unit
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
            msgs.value = msgs.value.filterNot { it.conversationId == conversationId && it.id > afterMessageId }
        }
        override suspend fun deleteMessageById(id: Long) {
            msgs.value = msgs.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) = Unit
    }
}
