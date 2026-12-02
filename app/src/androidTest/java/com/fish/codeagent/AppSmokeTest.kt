package com.fish.codeagent

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.ChatRepository
import com.fish.codeagent.chat.data.ChatDatabase
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.settings.SecretCipher
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppSmokeTest {
    @Test
    fun keystoreEncryptsAndDecryptsApiKey() {
        val secret = "sk-code-agent-test-1234567890"
        val cipher = SecretCipher.encrypt(secret)
        assertNotEquals(secret, cipher)
        assertTrue(cipher.contains(":"))
        assertEquals(secret, SecretCipher.decrypt(cipher))
    }

    @Test
    fun chatRepositoryStreamsAndPersistsInRoom() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val server = MockWebServer()
        server.start()
        val db = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        try {
            val sse = listOf(
                """data: {"choices":[{"delta":{"reasoning_content":"分析问题"}}]}""",
                """data: {"choices":[{"delta":{"content":"答案是 42"}}]}""",
                "data: [DONE]",
            ).joinToString("\n\n") + "\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setBody(sse))

            val http = OkHttpClient()
            val paths = RuntimePaths.from(context)
            val runtime = LinuxRuntime(paths)
            val wsManager = WorkspaceManager(paths, runtime)
            val checkpoints = CheckpointManager(context.filesDir)
            val llm = OpenAiCompatClient(http)
            val loop = AgentLoop(
                dao = db.chatDao(),
                llmClient = llm,
                toolRegistry = ToolRegistry.createDefault(runtime, http),
                checkpointManager = checkpoints,
                resolveWorkspaceHostDir = wsManager::hostDirFor,
                resolveWorkspaceGuestPath = wsManager::guestPathFor,
                isLinuxReady = runtime::isReady,
            )
            val repo = ChatRepository(db.chatDao(), llm, loop, checkpoints, wsManager)
            val convId = repo.createConversation(agentMode = false)
            repo.sendUserMessageAndStream(
                conversationId = convId,
                userText = "6 乘以 7 等于多少？",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model"),
                agentMode = false,
            )

            val msgs = repo.observeMessages(convId).first()
            assertEquals(2, msgs.size)
            assertEquals("6 乘以 7 等于多少？", msgs[0].content)
            assertEquals("答案是 42", msgs[1].content)
            assertEquals("分析问题", msgs[1].reasoning)
            assertEquals(MessageStatus.DONE, msgs[1].status)
        } finally {
            db.close()
            server.shutdown()
        }
    }
}
