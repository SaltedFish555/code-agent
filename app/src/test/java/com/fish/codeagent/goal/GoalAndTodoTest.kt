package com.fish.codeagent.goal

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.AgentNotificationEvent
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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

class GoalAndTodoTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private lateinit var server: MockWebServer
    private lateinit var dao: FakeChatDao
    private lateinit var checkpoints: CheckpointManager
    private lateinit var todoStore: TodoStore
    private lateinit var todoTool: TodoWriteTool
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        server = MockWebServer()
        server.start()
        dao = FakeChatDao()
        checkpoints = CheckpointManager(filesDir)
        todoStore = TodoStore(filesDir)
        todoTool = TodoWriteTool(todoStore)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(
        baseUrl = server.url("/v1").toString(),
        apiKey = "sk-test",
        model = "mock-goal-agent",
    )

    private fun toolContext(conversationId: Long) = ToolContext(
        conversationId = conversationId,
        turnId = "turn_test",
        workspaceId = "demo",
        workspaceHostDir = wsDir,
        workspaceGuestPath = "/root/workspace/demo",
        pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo"),
        checkpointManager = checkpoints,
    )

    @Test
    fun `TodoStore persists JSON round-trip and isolates conversations`() = runBlocking {
        val conv1Items = listOf(
            TodoItem("t1", "Inspect files", TodoStatus.COMPLETED, TodoPriority.HIGH),
            TodoItem("t2", "Implement feature", TodoStatus.IN_PROGRESS, TodoPriority.HIGH),
            TodoItem("t3", "Run tests", TodoStatus.PENDING, TodoPriority.MEDIUM),
        )
        val conv2Items = listOf(
            TodoItem("a1", "Fix typo", TodoStatus.PENDING, TodoPriority.LOW),
        )

        todoStore.updateTodos(1L, conv1Items)
        todoStore.startGoal(1L, "重构支付模块并跑通单测", maxAuditRounds = 4)
        val advanced = todoStore.advanceGoalRound(1L)
        todoStore.updateTodos(2L, conv2Items)

        assertEquals(2, advanced?.currentAuditRound)
        assertTrue(File(filesDir, "goals/todos_1.json").isFile)
        assertTrue(File(filesDir, "goals/todos_2.json").isFile)

        // Verify per-conversation isolation in StateFlow
        assertEquals(3, todoStore.todos.value[1L]?.size)
        assertEquals(1, todoStore.todos.value[2L]?.size)
        assertEquals("重构支付模块并跑通单测", todoStore.goals.value[1L]?.objective)
        assertNull(todoStore.goals.value[2L])

        // Re-create TodoStore pointing to same filesDir to verify disk persistence round-trip
        val reloaded = TodoStore(filesDir)
        reloaded.preload()
        assertEquals(conv1Items, reloaded.todos.value[1L])
        assertEquals(conv2Items, reloaded.todos.value[2L])
        val reloadedGoal = reloaded.goals.value[1L]
        assertNotNull(reloadedGoal)
        assertTrue(reloadedGoal!!.active)
        assertFalse(reloadedGoal.completed)
        assertEquals(2, reloadedGoal.currentAuditRound)
        assertEquals(4, reloadedGoal.maxAuditRounds)

        // Finish & cancel lifecycle + clearConversation isolation
        val finished = reloaded.finishGoal(1L, completed = true)
        assertFalse(finished!!.active)
        assertTrue(finished.completed)

        reloaded.startGoal(2L, "小修")
        val cancelled = reloaded.cancelGoal(2L)
        assertFalse(cancelled!!.active)
        assertFalse(cancelled.completed)

        reloaded.clearConversation(1L)
        assertFalse(File(filesDir, "goals/todos_1.json").exists())
        assertNull(reloaded.todos.value[1L])
        assertNull(reloaded.goals.value[1L])
        assertEquals(conv2Items, reloaded.todos.value[2L])
    }

    @Test
    fun `TodoStore handles concurrent updates safely across conversations`() = runBlocking {
        val jobs = (1L..10L).map { id ->
            async {
                todoStore.startGoal(id, "Goal $id", maxAuditRounds = 3)
                todoStore.updateTodos(
                    id,
                    listOf(TodoItem("step_$id", "Task for $id", TodoStatus.IN_PROGRESS, TodoPriority.HIGH)),
                )
            }
        }
        jobs.awaitAll()

        val reloaded = TodoStore(filesDir)
        reloaded.preload()
        for (id in 1L..10L) {
            assertEquals("Task for $id", reloaded.getTodos(id).single().content)
            assertEquals("Goal $id", reloaded.getGoalState(id)?.objective)
        }
    }

    @Test
    fun `TodoWriteTool parses checklist validates single in_progress hint and rejects invalid args`() = runBlocking {
        assertEquals("todo_write", todoTool.name)
        assertEquals(ToolRisk.READ_ONLY, todoTool.risk)

        // Valid checklist with two in_progress items -> succeeds AND emits single in_progress hint
        val multiInProgressArgs = json.parseToJsonElement(
            """
            {
              "todos": [
                {"id": "1", "content": "Analyze code", "status": "completed", "priority": "high"},
                {"content": "Edit logic", "status": "in_progress", "priority": "high"},
                {"content": "Write tests", "status": "in_progress"}
              ]
            }
            """.trimIndent(),
        ) as JsonObject

        val result = todoTool.execute(multiInProgressArgs, toolContext(42L))
        assertTrue(result.success)
        assertTrue("Expected checklist summary", result.output.contains("1/3 completed"))
        assertTrue("Expected single in_progress best-practice hint", result.output.contains("only ONE item in_progress"))
        val saved = todoStore.getTodos(42L)
        assertEquals(3, saved.size)
        assertEquals("1", saved[0].id)
        assertEquals("todo_2", saved[1].id)
        assertEquals(TodoPriority.MEDIUM, saved[2].priority)

        // Stringified JSON array coercion (OpenAI-compatible provider quirk)
        val stringifiedArgs = json.parseToJsonElement(
            """
            {
              "todos": "[{\"id\":\"s1\",\"content\":\"Verify build\",\"status\":\"completed\",\"priority\":\"low\"}]"
            }
            """.trimIndent(),
        ) as JsonObject
        val coerced = todoTool.execute(stringifiedArgs, toolContext(42L))
        assertTrue(coerced.success)
        assertEquals(1, todoStore.getTodos(42L).size)
        assertEquals(TodoStatus.COMPLETED, todoStore.getTodos(42L).single().status)

        // Invalid status should fail cleanly without wiping existing persisted checklist
        val badArgs = json.parseToJsonElement(
            """{"todos":[{"id":"x","content":"Broken","status":"unknown_state"}]}""",
        ) as JsonObject
        val failed = todoTool.execute(badArgs, toolContext(42L))
        assertFalse(failed.success)
        assertTrue(failed.output.contains("invalid status"))
        assertEquals("s1", todoStore.getTodos(42L).single().id)
    }

    @Test
    fun `GoalPromptPolicy enforces fail-closed completion checks`() {
        val allDone = listOf(
            TodoItem("1", "Done step", TodoStatus.COMPLETED),
            TodoItem("2", "Skipped step", TodoStatus.CANCELLED),
        )
        val hasPending = listOf(
            TodoItem("1", "Done step", TodoStatus.COMPLETED),
            TodoItem("2", "Open step", TodoStatus.PENDING),
        )

        assertFalse(GoalPromptPolicy.isGoalSatisfied("Finished without marker", allDone))
        assertFalse(
            GoalPromptPolicy.isGoalSatisfied(
                "Premature done\n${GoalPromptPolicy.COMPLETION_MARKER}",
                hasPending,
            ),
        )
        assertTrue(
            GoalPromptPolicy.isGoalSatisfied(
                "All verified!\n${GoalPromptPolicy.COMPLETION_MARKER}",
                allDone,
            ),
        )

        val auditPrompt = GoalPromptPolicy.buildSelfAuditPrompt(
            nextAuditRound = 2,
            maxAuditRounds = 5,
            objective = "Ship feature",
            todos = hasPending,
            missingMarker = false,
        )
        assertTrue(GoalPromptPolicy.isSelfAuditMessage(auditPrompt))
        assertEquals("2/5", GoalPromptPolicy.parseAuditRoundLabel(auditPrompt))
        assertTrue(auditPrompt.contains("Open step"))
    }

    @Test
    fun `AgentLoop goal mode auto-nudges self-audit when marker omitted on round 1 and finishes on round 2`() = runBlocking {
        val events = mutableListOf<AgentNotificationEvent>()
        val loop = createGoalLoop(onEvent = { events += it })
        val convId = dao.insertConversation(ConversationEntity(title = "Goal 测试", createdAt = 1, updatedAt = 1))
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.USER,
                content = "/goal 完成工具模块并验证通过",
                createdAt = 2,
            ),
        )

        // Round 1: model responds without <!-- GOAL_COMPLETE -->
        enqueueText("我先完成了初步改动，接下来还需要核验。")
        // Round 2: model updates todos via todo_write to COMPLETED, then emits <!-- GOAL_COMPLETE -->
        enqueueToolCall(
            "call_todo_done",
            TodoWriteTool.NAME,
            """{"todos":[{"id":"1","content":"实现模块","status":"completed","priority":"high"},{"id":"2","content":"验证通过","status":"completed","priority":"high"}]}""",
        )
        enqueueText("已核验全部验收标准并通过。\n<!-- GOAL_COMPLETE -->")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 10,
            goalMode = true,
            maxGoalAuditRounds = 3,
            todoStore = todoStore,
        )

        val req1 = server.takeRequest().body.readUtf8()
        val req2 = server.takeRequest().body.readUtf8()
        val req3 = server.takeRequest().body.readUtf8()

        assertTrue("Expected Goal system prompt", req1.contains("AUTONOMOUS GOAL EXECUTION"))
        assertTrue("Expected todo_write tool definition", req1.contains("\"name\":\"todo_write\""))
        assertTrue("Expected self-audit round 2/3 nudge", req2.contains("Round 2/3"))
        assertTrue("Expected todo_write result in round 2 step 2", req3.contains("2/2 completed"))

        val goalState = todoStore.getGoalState(convId)
        assertNotNull(goalState)
        assertFalse(goalState!!.active)
        assertTrue(goalState.completed)
        assertEquals(2, goalState.currentAuditRound)
        assertEquals(2, todoStore.getTodos(convId).size)
        assertTrue(todoStore.getTodos(convId).all { it.status == TodoStatus.COMPLETED })

        val completedEvent = events.filterIsInstance<AgentNotificationEvent.Completed>().single()
        assertTrue(completedEvent.isGoalCompleted)
        assertFalse(completedEvent.preview.contains(GoalPromptPolicy.COMPLETION_MARKER))
        assertTrue(completedEvent.preview.contains("已核验全部验收标准并通过"))
    }

    @Test
    fun `AgentLoop goal mode refuses premature completion marker while pending todos remain`() = runBlocking {
        val loop = createGoalLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "Premature Goal", createdAt = 1, updatedAt = 1))
        dao.insertMessage(
            MessageEntity(
                conversationId = convId,
                role = MessageRole.USER,
                content = "/goal 完成两步改动",
                createdAt = 2,
            ),
        )

        // Round 1: sets t2=pending yet prematurely emits <!-- GOAL_COMPLETE -->
        enqueueToolCall(
            "call_todo_partial",
            TodoWriteTool.NAME,
            """{"todos":[{"id":"t1","content":"第一步","status":"completed"},{"id":"t2","content":"补充回归测试","status":"pending"}]}""",
        )
        enqueueText("看起来都做完了\n<!-- GOAL_COMPLETE -->")
        // Round 2: self-audit forces finishing t2 and re-emitting marker
        enqueueToolCall(
            "call_todo_all",
            TodoWriteTool.NAME,
            """{"todos":[{"id":"t1","content":"第一步","status":"completed"},{"id":"t2","content":"补充回归测试","status":"completed"}]}""",
        )
        enqueueText("已补完 t2 并验证通过\n<!-- GOAL_COMPLETE -->")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 10,
            goalMode = true,
            maxGoalAuditRounds = 3,
            todoStore = todoStore,
        )

        server.takeRequest() // Round 1 step 1
        server.takeRequest() // Round 1 step 2
        val round2Req = server.takeRequest().body.readUtf8()
        server.takeRequest() // Round 2 step 2

        assertTrue("Audit nudge should list unfinished todo", round2Req.contains("补充回归测试"))
        assertEquals(2, todoStore.getGoalState(convId)?.currentAuditRound)
        assertTrue(todoStore.getGoalState(convId)?.completed == true)
        assertFalse(todoStore.getGoalState(convId)?.active == true)
    }

    @Test
    fun `AgentLoop goal mode stops cleanly at maxGoalAuditRounds cap`() = runBlocking {
        val events = mutableListOf<AgentNotificationEvent>()
        val loop = createGoalLoop(onEvent = { events += it })
        val convId = dao.insertConversation(ConversationEntity(title = "Cap Goal", createdAt = 1, updatedAt = 1))
        dao.insertMessage(
            MessageEntity(conversationId = convId, role = MessageRole.USER, content = "/goal 永不结束的目标", createdAt = 2),
        )

        enqueueText("第 1 轮未完成")
        enqueueText("第 2 轮仍未完成")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 5,
            goalMode = true,
            maxGoalAuditRounds = 2,
            todoStore = todoStore,
        )

        assertEquals(2, server.requestCount)
        val goal = todoStore.getGoalState(convId)!!
        assertFalse(goal.active)
        assertFalse(goal.completed)
        assertEquals(2, goal.currentAuditRound)
        assertTrue(dao.getMessages(convId).last().content.contains("最大轮数上限（2 轮）"))
        assertTrue(events.any { it is AgentNotificationEvent.Completed && !it.isGoalCompleted })
    }

    @Test
    fun `AgentLoop goal mode emits approval notification and cancels goal state when stopped`() = runBlocking {
        val events = mutableListOf<AgentNotificationEvent>()
        val loop = createGoalLoop(onEvent = { events += it })
        val convId = dao.insertConversation(ConversationEntity(title = "Cancel Goal", createdAt = 1, updatedAt = 1))
        dao.insertMessage(
            MessageEntity(conversationId = convId, role = MessageRole.USER, content = "/goal 写入文件", createdAt = 2),
        )

        enqueueToolCall("call_w", "write_file", """{"path":"out.txt","content":"hello"}""")

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 5,
                goalMode = true,
                maxGoalAuditRounds = 3,
                todoStore = todoStore,
            )
        }

        loop.state.first { it.pendingApproval != null }
        assertTrue(events.any { it is AgentNotificationEvent.ApprovalRequired && it.conversationId == convId })
        assertTrue(todoStore.getGoalState(convId)?.active == true)

        job.cancelAndJoin()

        val cancelledGoal = todoStore.getGoalState(convId)
        assertNotNull(cancelledGoal)
        assertFalse(cancelledGoal!!.active)
        assertFalse(cancelledGoal.completed)
    }

    private fun createGoalLoop(
        onEvent: (AgentNotificationEvent) -> Unit = {},
    ): AgentLoop {
        val registry = ToolRegistry(listOf(todoTool, WriteFileTool()))
        return AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = registry,
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
            onAgentEvent = onEvent,
            todoStore = todoStore,
        )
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
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        val body = """data: {"choices":[{"delta":{"content":"$escaped"}}]}""" +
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
