package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AskUserTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.ConversationMarkdownExporter
import com.fish.codeagent.chat.ConversationMetadataStore
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.CodeLanguage
import com.fish.codeagent.workspace.CodeSyntaxHighlighter
import com.fish.codeagent.workspace.ProjectRules
import com.fish.codeagent.workspace.TokenKind
import com.fish.codeagent.workspace.WorkspaceManager
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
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

class PromptAndAskUserTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: InMemoryChatDao
    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private lateinit var checkpoints: CheckpointManager

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        dao = InMemoryChatDao()
        filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        checkpoints = CheckpointManager(filesDir)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(
        baseUrl = server.url("/v1").toString(),
        apiKey = "sk-test",
        model = "gpt-5-codex",
    )

    @Test
    fun `AgentSystemPrompt renders Codex and OpenCode sections across Execute Plan and Sandbox modes`() {
        val executePrompt = AgentSystemPrompt.build(
            userSystemPrompt = "优先输出中文结论",
            workspaceId = "demo-app",
            workspaceGuestPath = "/root/workspace/demo-app",
            linuxReady = true,
            projectRules = ProjectRules("AGENTS.md", "Run pytest before commit.", truncated = false),
            planMode = false,
            sandboxConfig = SandboxConfig(
                mode = SandboxMode.WORKSPACE_WRITE,
                networkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
                protectSensitiveFiles = true,
            ),
        )
        assertTrue(executePrompt.contains("## Environment"))
        assertTrue(executePrompt.contains("## Core Engineering Discipline"))
        assertTrue(executePrompt.contains("## Sandbox & Approval Etiquette"))
        assertTrue(executePrompt.contains("## Response Formatting (Mobile-Friendly)"))
        assertTrue(executePrompt.contains("Read before editing"))
        assertTrue(executePrompt.contains("Minimal, surgical diffs"))
        assertTrue(executePrompt.contains("Verify with real evidence"))
        assertTrue(executePrompt.contains("Never fabricate results"))
        assertTrue(executePrompt.contains("ask_user"))
        assertTrue(executePrompt.contains("sandbox_escalation: true"))
        assertTrue(executePrompt.contains("Sensitive file protection: ON"))
        assertTrue(executePrompt.contains("<project_rules source=\"AGENTS.md\">"))
        assertTrue(executePrompt.contains("Run pytest before commit."))
        assertTrue(executePrompt.contains("优先输出中文结论"))
        assertFalse(executePrompt.contains("STRICTLY READ-ONLY PLANNING"))

        val planPrompt = AgentSystemPrompt.build(
            userSystemPrompt = "",
            workspaceId = "demo-app",
            workspaceGuestPath = "/root/workspace/demo-app",
            linuxReady = false,
            planMode = true,
            sandboxConfig = SandboxConfig(
                mode = SandboxMode.WORKSPACE_WRITE,
                networkMode = SandboxNetworkMode.OFFLINE,
            ),
        )
        assertTrue(planPrompt.contains("STRICTLY READ-ONLY PLANNING"))
        assertTrue(planPrompt.contains("`read_only`"))
        assertTrue(planPrompt.contains("ask_user"))
        assertTrue(planPrompt.contains("OFFLINE"))
        assertTrue(planPrompt.contains("Verify honestly"))

        val fullAccessPrompt = AgentSystemPrompt.build(
            userSystemPrompt = "",
            workspaceId = "demo-app",
            workspaceGuestPath = "/root/workspace/demo-app",
            linuxReady = true,
            planMode = false,
            sandboxConfig = SandboxConfig(
                mode = SandboxMode.FULL_ACCESS,
                networkMode = SandboxNetworkMode.UNRESTRICTED,
                protectSensitiveFiles = true,
            ),
        )
        assertTrue(fullAccessPrompt.contains("Full-access sandbox is active"))
        assertTrue(fullAccessPrompt.contains("UNRESTRICTED"))
        assertFalse(fullAccessPrompt.contains("Sensitive file protection: ON"))
    }

    @Test
    fun `AskUserTool suspends AgentLoop emits notification receives answer and feeds back to LLM`() = runBlocking {
        val events = mutableListOf<AgentNotificationEvent>()
        val loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = ToolRegistry(listOf(ReadFileTool(), WriteFileTool(), AskUserTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
            onAgentEvent = { events += it },
        )

        val convId = dao.insertConversation(ConversationEntity(title = "存储选型", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "帮我加个置顶功能", createdAt = 2))

        enqueueToolCall(
            id = "ask_1",
            name = "ask_user",
            rawArgs = """{"question":"置顶状态希望存放在哪里？","options":["轻量 JSON 文件（免数据库迁移）","SharedPreferences","Room 数据库新列"],"allow_custom":true}""",
        )
        enqueueText("收到，已采用轻量 JSON 文件方案实现置顶功能。")

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 5,
            )
        }

        val pending = loop.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertEquals("ask_1", pending.toolCallId)
        assertEquals("置顶状态希望存放在哪里？", pending.question)
        assertEquals(3, pending.options.size)
        assertTrue(pending.allowCustom)
        assertTrue(events.any { it is AgentNotificationEvent.QuestionRequired && it.conversationId == convId })

        loop.respondUserQuestion("轻量 JSON 文件（免数据库迁移）")
        job.await()

        assertTrue(events.any { it is AgentNotificationEvent.ClearQuestion && it.conversationId == convId })
        assertTrue(events.any { it is AgentNotificationEvent.Completed && it.conversationId == convId })

        val req1 = server.takeRequest().body.readUtf8()
        val req2 = server.takeRequest().body.readUtf8()
        assertTrue(req1.contains("\"name\":\"ask_user\""))
        assertTrue(req2.contains("轻量 JSON 文件（免数据库迁移）"))

        val messages = dao.getMessages(convId)
        val toolMsg = messages.first { it.role == MessageRole.TOOL }
        assertEquals("ask_user", toolMsg.toolName)
        assertTrue(toolMsg.toolSuccess)
        assertEquals(MessageStatus.DONE, toolMsg.status)
        assertTrue(toolMsg.content.contains("User answer: 轻量 JSON 文件（免数据库迁移）"))
        assertEquals("收到，已采用轻量 JSON 文件方案实现置顶功能。", messages.last().content)
    }

    @Test
    fun `AskUserTool works inside strictly read-only Plan Mode with custom user reply`() = runBlocking {
        val loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = ToolRegistry(listOf(ReadFileTool(), WriteFileTool(), AskUserTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )

        val convId = dao.insertConversation(
            ConversationEntity(title = "规划重构", createdAt = 1, updatedAt = 1, planMode = true),
        )
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "帮我规划认证模块", createdAt = 2))

        enqueueToolCall(
            id = "ask_plan_1",
            name = "ask_user",
            rawArgs = """{"question":"是否需要支持离线 Token 刷新？","options":["需要（推荐）","暂不需要"],"allow_custom":true}""",
        )
        enqueueText("## 实施方案\n1. 先支持短期 Token，离线刷新留待二期。")

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 5,
                planMode = true,
            )
        }

        val pending = loop.state.first { it.pendingQuestion != null }.pendingQuestion!!
        assertEquals("是否需要支持离线 Token 刷新？", pending.question)
        loop.respondUserQuestion("一期仅做短期 Token，离线刷新留待二期")
        job.await()

        val req1 = server.takeRequest().body.readUtf8()
        val req2 = server.takeRequest().body.readUtf8()
        assertTrue("Plan mode must include ask_user tool", req1.contains("\"name\":\"ask_user\""))
        assertFalse("Plan mode must exclude write_file", req1.contains("\"name\":\"write_file\""))
        assertTrue(req2.contains("一期仅做短期 Token，离线刷新留待二期"))
        assertTrue(dao.getMessages(convId).last().content.contains("实施方案"))
    }

    @Test
    fun `AskUserTool validates arguments and missing handler cleanly`() = runBlocking {
        val tool = AskUserTool()
        val ctxWithoutHandler = ToolContext(
            conversationId = 1L,
            turnId = "t",
            workspaceId = "demo",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo"),
            checkpointManager = checkpoints,
        )

        val missingQuestion = tool.execute(
            buildJsonObject {
                put("options", buildJsonArray { add(JsonPrimitive("A")); add(JsonPrimitive("B")) })
            },
            ctxWithoutHandler,
        )
        assertFalse(missingQuestion.success)

        val tooFewOptions = tool.execute(
            buildJsonObject {
                put("question", "选哪个？")
                put("options", buildJsonArray { add(JsonPrimitive("唯一选项")) })
            },
            ctxWithoutHandler,
        )
        assertFalse(tooFewOptions.success)

        val noHandler = tool.execute(
            buildJsonObject {
                put("question", "选哪个？")
                put("options", buildJsonArray { add(JsonPrimitive("A")); add(JsonPrimitive("B")) })
            },
            ctxWithoutHandler,
        )
        assertFalse(noHandler.success)

        var receivedOptions: List<String> = emptyList()
        val cappedCtx = ctxWithoutHandler.copy(
            onAskUser = { _, options, _ ->
                receivedOptions = options
                options.first()
            },
        )
        val overMax = tool.execute(
            buildJsonObject {
                put("question", "选一个？")
                put("options", buildJsonArray {
                    for (i in 1..7) add(JsonPrimitive("选项 $i"))
                })
            },
            cappedCtx,
        )
        assertTrue(overMax.success)
        assertEquals(5, receivedOptions.size)
    }

    @Test
    fun `ConversationMetadataStore persists pins and sorts pinned conversations first`() {
        val storeDir = tmp.newFolder("meta")
        val store = ConversationMetadataStore(storeDir)

        val c1 = ConversationEntity(id = 1L, title = "较早会话", createdAt = 10, updatedAt = 100)
        val c2 = ConversationEntity(id = 2L, title = "最新会话", createdAt = 20, updatedAt = 300)
        val c3 = ConversationEntity(id = 3L, title = "中间会话", createdAt = 15, updatedAt = 200)
        val byRecency = listOf(c2, c3, c1)

        assertTrue(store.togglePin(1L))
        assertTrue(store.isPinned(1L))
        assertEquals(listOf(1L, 2L, 3L), store.sortWithPins(byRecency).map { it.id })

        // Verify persistence across reload from conv_meta.json
        assertTrue(File(storeDir, ConversationMetadataStore.FILE_NAME).isFile)
        val reloaded = ConversationMetadataStore(storeDir)
        assertTrue(reloaded.isPinned(1L))
        assertEquals(setOf(1L), reloaded.pinnedIds.value)

        // Pin another and verify relative recency order within pinned items
        reloaded.setPinned(3L, true)
        assertEquals(listOf(3L, 1L, 2L), reloaded.sortWithPins(byRecency).map { it.id })

        // Unpin & remove
        assertFalse(reloaded.togglePin(1L))
        reloaded.remove(3L)
        assertTrue(ConversationMetadataStore(storeDir).pinnedIds.value.isEmpty())
    }

    @Test
    fun `ConversationMarkdownExporter formats transcript with reasoning diffs and safe fences`() {
        val conv = ConversationEntity(
            id = 7L,
            title = "重构代码编辑器",
            createdAt = 1_700_000_000_000L,
            updatedAt = 1_700_000_100_000L,
            workspaceId = "my-app",
            agentMode = true,
            planMode = false,
        )
        val messages = listOf(
            MessageEntity(
                id = 1L,
                conversationId = 7L,
                role = MessageRole.USER,
                content = "请给文件预览加语法高亮",
                createdAt = 1_700_000_001_000L,
                attachmentsJson = """["/tmp/mockup.png"]""",
            ),
            MessageEntity(
                id = 2L,
                conversationId = 7L,
                role = MessageRole.ASSISTANT,
                content = "我先查看 `WorkspaceSheet.kt`。",
                reasoning = "检查现有代码结构与滚动容器",
                createdAt = 1_700_000_002_000L,
            ),
            MessageEntity(
                id = 3L,
                conversationId = 7L,
                role = MessageRole.TOOL,
                content = "Sample fence inside output:\n```kotlin\nval x = 1\n```",
                toolName = "edit_file",
                toolDiff = "--- a/Foo.kt\n+++ b/Foo.kt\n@@ -1 +1 @@\n-val a = 1\n+val a = 2",
                toolSuccess = true,
                status = MessageStatus.DONE,
                createdAt = 1_700_000_003_000L,
            ),
            MessageEntity(
                id = 4L,
                conversationId = 7L,
                role = MessageRole.COMPACT,
                content = "早期上下文摘要内容",
                createdAt = 1_700_000_004_000L,
            ),
        )

        val md = ConversationMarkdownExporter.format(conv, messages, exportedAtMs = 1_700_000_200_000L)
        assertTrue(md.startsWith("# 重构代码编辑器"))
        assertTrue(md.contains("- 工作区：`my-app`"))
        assertTrue(md.contains("## 用户"))
        assertTrue(md.contains("mockup.png"))
        assertTrue(md.contains("<summary>思考过程</summary>"))
        assertTrue(md.contains("### 工具：`edit_file` (成功)"))
        assertTrue(md.contains("```diff"))
        assertTrue("Fence should expand to 4 backticks when body contains triple backticks", md.contains("````text"))
        assertTrue(md.contains("> **[上下文压缩摘要]**"))
    }

    @Test
    fun `CodeSyntaxHighlighter detects languages and tokenizes keywords strings comments numbers`() {
        assertEquals(CodeLanguage.KOTLIN, CodeSyntaxHighlighter.detectLanguage("src/Main.kt"))
        assertEquals(CodeLanguage.PYTHON, CodeSyntaxHighlighter.detectLanguage("scripts/run.py"))
        assertEquals(CodeLanguage.TYPESCRIPT, CodeSyntaxHighlighter.detectLanguage("web/app.tsx"))
        assertEquals(CodeLanguage.JSON, CodeSyntaxHighlighter.detectLanguage("package.json"))
        assertEquals(CodeLanguage.BASH, CodeSyntaxHighlighter.detectLanguage("deploy.sh"))
        assertEquals(CodeLanguage.YAML, CodeSyntaxHighlighter.detectLanguage("config.yaml"))
        assertEquals(CodeLanguage.C_FAMILY, CodeSyntaxHighlighter.detectLanguage("native/mod.c"))

        val ktCode = """
            @Composable
            fun greet() { // line comment
                val count = 42
                val msg = "hello"
            }
        """.trimIndent()
        val ktSpans = CodeSyntaxHighlighter.tokenize(ktCode, CodeLanguage.KOTLIN)
        assertTrue(ktSpans.any { it.kind == TokenKind.ANNOTATION && ktCode.substring(it.start, it.end) == "@Composable" })
        assertTrue(ktSpans.any { it.kind == TokenKind.KEYWORD && ktCode.substring(it.start, it.end) == "fun" })
        assertTrue(ktSpans.any { it.kind == TokenKind.COMMENT && ktCode.substring(it.start, it.end).startsWith("// line comment") })
        assertTrue(ktSpans.any { it.kind == TokenKind.NUMBER && ktCode.substring(it.start, it.end) == "42" })
        assertTrue(ktSpans.any { it.kind == TokenKind.STRING && ktCode.substring(it.start, it.end) == "\"hello\"" })

        val jsonCode = """{"port": 8080, "enabled": true, "host": "localhost"}"""
        val jsonSpans = CodeSyntaxHighlighter.tokenize(jsonCode, CodeLanguage.JSON)
        assertTrue(jsonSpans.any { it.kind == TokenKind.KEY && jsonCode.substring(it.start, it.end) == "\"port\"" })
        assertTrue(jsonSpans.any { it.kind == TokenKind.NUMBER && jsonCode.substring(it.start, it.end) == "8080" })
        assertTrue(jsonSpans.any { it.kind == TokenKind.KEYWORD && jsonCode.substring(it.start, it.end) == "true" })
        assertTrue(jsonSpans.any { it.kind == TokenKind.STRING && jsonCode.substring(it.start, it.end) == "\"localhost\"" })

        val pyCode = "# comment\ndef add(a, b):\n    return a + 3.14\n"
        val pySpans = CodeSyntaxHighlighter.tokenize(pyCode, CodeLanguage.PYTHON)
        assertTrue(pySpans.any { it.kind == TokenKind.COMMENT })
        assertTrue(pySpans.any { it.kind == TokenKind.KEYWORD && pyCode.substring(it.start, it.end) == "def" })
        assertTrue(pySpans.any { it.kind == TokenKind.NUMBER && pyCode.substring(it.start, it.end) == "3.14" })
    }

    @Test
    fun `WorkspaceManager writeFileAtomically saves cleanly and blocks path escape`() {
        val baseDir = tmp.newFolder("rt")
        val paths = RuntimePaths(
            filesDir = baseDir,
            nativeLibDir = File(baseDir, "lib").absolutePath,
        )
        val manager = WorkspaceManager(paths, LinuxRuntime(paths))

        val saveRes = manager.writeFileAtomically("default", "src/config.yaml", "mode: fast\nretries: 3\n")
        assertTrue(saveRes.isSuccess)
        val snap = manager.readFileForEditor("default", "src/config.yaml")
        assertFalse(snap.isBinary)
        assertFalse(snap.isTruncated)
        assertEquals("mode: fast\nretries: 3\n", snap.content)

        // Ensure no leftover .tmp files
        val srcDir = File(manager.hostDirFor("default"), "src")
        assertTrue(srcDir.listFiles()?.none { it.name.endsWith(".tmp") } == true)

        // Reject path traversal
        val escapeRes = manager.writeFileAtomically("default", "../outside.txt", "bad")
        assertTrue(escapeRes.isFailure)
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

    private class InMemoryChatDao : ChatDao {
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
