package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolFunctionCall
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.goal.TodoWriteTool
import com.fish.codeagent.hooks.HookActionType
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookRule
import com.fish.codeagent.hooks.HookScope
import com.fish.codeagent.hooks.HookShellOutput
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

class AgentLoopHardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `AgentLoop extends effectiveMaxSteps when Stop Hook blocks at final step`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("stop_hook_files")
            val ws = tmp.newFolder("stop_hook_ws")
            val dao = Slice1HardeningTest.FakeDao()
            val convId = dao.insertConversation(ConversationEntity(title = "stop-hook", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "implement feature", createdAt = 2))

            val hookStore = HookStore(filesDir)
            hookStore.saveRule(
                HookRule(
                    id = "stop_verify",
                    name = "StopVerify",
                    event = HookEvent.STOP,
                    toolMatcher = "*",
                    actionType = HookActionType.SHELL_COMMAND,
                    command = "verify-tests",
                    scope = HookScope.GLOBAL,
                ),
            )
            val stopCalls = AtomicInteger(0)
            val hookEngine = HookEngine(hookStore) { _, _, _, _, _ ->
                if (stopCalls.incrementAndGet() == 1) {
                    HookShellOutput(exitCode = 2, stderr = "Missing test verification")
                } else {
                    HookShellOutput(exitCode = 0)
                }
            }

            server.enqueue(sseText("Initial draft"))
            server.enqueue(sseText("Final verified output"))

            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = ToolRegistry(listOf(ReadFileTool())),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { ws },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { false },
                hookEngine = hookEngine,
            )

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk", "mock"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 1,
            )

            assertEquals("Stop hook should run twice (block then allow)", 2, stopCalls.get())
            assertEquals("LLM should be invoked for the retry step beyond maxSteps=1", 2, server.requestCount)
            val assistantTexts = dao.getMessages(convId)
                .filter { it.role == MessageRole.ASSISTANT }
                .map { it.content }
            assertTrue(assistantTexts.any { it.contains("Final verified output") })
            assertFalse("Must not emit max-steps cap message after Stop Hook retry succeeds", assistantTexts.any { it.contains("最大步数上限") })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `AgentLoop refreshes goalAuditRound and updated todos in system prompt on audit round 2`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("goal_round_files")
            val ws = tmp.newFolder("goal_round_ws")
            val dao = Slice1HardeningTest.FakeDao()
            val todoStore = TodoStore(filesDir)
            val convId = dao.insertConversation(ConversationEntity(title = "goal-refresh", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "/goal ship clean build", createdAt = 2))

            // Round 1 Step 1: call todo_write to record a pending task
            val addTodoArgs = """{"todos":[{"id":"t1","content":"Verify build","status":"pending","priority":"high"}]}"""
            server.enqueue(sseToolCall("call_todo_1", "todo_write", addTodoArgs))
            // Round 1 Step 2: assistant replies without completion marker & pending todo remains -> triggers audit round 2
            server.enqueue(sseText("Draft complete"))
            // Round 2 Step 1: mark t1 completed
            val doneTodoArgs = """{"todos":[{"id":"t1","content":"Verify build","status":"completed","priority":"high"}]}"""
            server.enqueue(sseToolCall("call_todo_2", "todo_write", doneTodoArgs))
            // Round 2 Step 2: emit standalone completion marker
            server.enqueue(sseText("All verified\n${GoalPromptPolicy.COMPLETION_MARKER}"))

            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = ToolRegistry(listOf(ReadFileTool(), TodoWriteTool(todoStore))),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { ws },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { false },
                todoStore = todoStore,
            )

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk", "mock"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 5,
                goalMode = true,
                maxGoalAuditRounds = 2,
            )

            assertEquals(4, server.requestCount)
            val req1 = server.takeRequest().body.readUtf8()
            server.takeRequest()
            val req3 = server.takeRequest().body.readUtf8()
            assertTrue("Round 1 system prompt should report round 1/2", req1.contains("round 1/2"))
            assertTrue("Round 2 system prompt should refresh to round 2/2", req3.contains("round 2/2"))
            assertTrue("Round 2 system prompt should include updated todo checklist", req3.contains("Verify build"))
            assertFalse("Goal should finish after audit round 2 completes", todoStore.getGoalState(convId)?.active == true)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `AgentToolExecutor persists STOPPED rows on mid-approval cancel without duplicates and clears activeTool on REJECT`() = runBlocking {
        val filesDir = tmp.newFolder("exec_files")
        val ws = tmp.newFolder("exec_ws")
        val dao = Slice1HardeningTest.FakeDao()
        val state = MutableStateFlow(AgentRuntimeState())
        val executor = AgentToolExecutor(
            dao = dao,
            checkpointManager = CheckpointManager(filesDir),
            guardianReviewer = GuardianReviewer(OpenAiCompatClient(OkHttpClient())),
            sessionAutoApproved = emptySet(),
            json = Json { ignoreUnknownKeys = true },
            state = state,
            onForegroundStatus = { _, _ -> },
            onAgentEvent = {},
        )
        val writeTool = WriteFileTool()
        val tools = mapOf(writeTool.name to writeTool)
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")
        val config = LlmConfig("http://127.0.0.1:1/v1", "sk", "mock")
        val sandboxConfig = SandboxConfig(autoApproveInSandbox = false, protectSensitiveFiles = false)

        // Part A: cancel while awaiting approval for call_1 -> BOTH call_1 and call_2 get STOPPED rows once
        val convCancel = dao.insertConversation(ConversationEntity(title = "cancel-batch", createdAt = 1, updatedAt = 1))
        val cancelCalls = listOf(
            ToolCallPayload("call_1", "function", ToolFunctionCall("write_file", """{"path":"a.txt","content":"1"}""")),
            ToolCallPayload("call_2", "function", ToolFunctionCall("write_file", """{"path":"b.txt","content":"2"}""")),
        )
        val cancelJob = launch {
            executor.executeBatch(
                conversationId = convCancel,
                conversationTitle = "cancel-batch",
                turnId = "turn_cancel",
                workspaceId = "demo",
                hostDir = ws,
                guestPath = "/root/workspace/demo",
                pathGuard = guard,
                turnTools = tools,
                calls = cancelCalls,
                config = config,
                recentUserGoal = "write files",
                approvalPolicy = ApprovalPolicy.TIERED,
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = sandboxConfig,
                step = 1,
                maxSteps = 3,
            )
        }
        withTimeout(5_000) {
            state.first { it.pendingApproval != null }
        }
        cancelJob.cancelAndJoin()

        val stoppedRows = dao.getMessages(convCancel).filter { it.role == MessageRole.TOOL }
        assertEquals("Every unexecuted call must persist exactly one STOPPED row", 2, stoppedRows.size)
        assertEquals(setOf("call_1", "call_2"), stoppedRows.map { it.toolCallId }.toSet())
        assertTrue(stoppedRows.all { it.status == MessageStatus.STOPPED })

        // Part B: user REJECT clears activeToolName / activeToolTitle cleanly
        val convReject = dao.insertConversation(ConversationEntity(title = "reject-call", createdAt = 2, updatedAt = 2))
        val rejectCalls = listOf(
            ToolCallPayload("call_reject", "function", ToolFunctionCall("write_file", """{"path":"c.txt","content":"3"}""")),
        )
        val rejectJob = launch {
            executor.executeBatch(
                conversationId = convReject,
                conversationTitle = "reject-call",
                turnId = "turn_reject",
                workspaceId = "demo",
                hostDir = ws,
                guestPath = "/root/workspace/demo",
                pathGuard = guard,
                turnTools = tools,
                calls = rejectCalls,
                config = config,
                recentUserGoal = "write c",
                approvalPolicy = ApprovalPolicy.TIERED,
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = sandboxConfig,
                step = 1,
                maxSteps = 3,
            )
        }
        val pending = withTimeout(5_000) {
            state.first { it.pendingApproval != null }.pendingApproval!!
        }
        pending.respond(ApprovalDecision.REJECT)
        rejectJob.join()

        assertNull("activeToolName must be cleared after REJECT", state.value.activeToolName)
        assertNull("activeToolTitle must be cleared after REJECT", state.value.activeToolTitle)
        val rejectedRows = dao.getMessages(convReject).filter { it.role == MessageRole.TOOL }
        assertEquals(1, rejectedRows.size)
        assertEquals("call_reject", rejectedRows.single().toolCallId)
        assertFalse(ws.resolve("c.txt").exists())
    }

    @Test
    fun `AgentStepStreamer reactive overflow deletes only placeholder by id without clobbering sibling rows`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("overflow_sibling_files")
            val ws = tmp.newFolder("overflow_sibling_ws")
            var placeholderId = -1L
            var siblingId = -1L
            val deletedByIdCalls = mutableListOf<Long>()
            val deleteAfterCalls = mutableListOf<Pair<Long, Long>>()

            val dao = object : Slice1HardeningTest.FakeDao() {
                private var injectedSibling = false

                override suspend fun insertMessage(entity: MessageEntity): Long {
                    val insertedId = super.insertMessage(entity)
                    if (!injectedSibling &&
                        entity.role == MessageRole.ASSISTANT &&
                        entity.status == MessageStatus.STREAMING
                    ) {
                        injectedSibling = true
                        placeholderId = insertedId
                        siblingId = super.insertMessage(
                            MessageEntity(
                                conversationId = entity.conversationId,
                                role = MessageRole.USER,
                                content = "sibling row after placeholder",
                                status = MessageStatus.DONE,
                                createdAt = entity.createdAt + 1,
                            ),
                        )
                    }
                    return insertedId
                }

                override suspend fun deleteMessageById(id: Long) {
                    deletedByIdCalls += id
                    super.deleteMessageById(id)
                }

                override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
                    deleteAfterCalls += conversationId to afterMessageId
                    super.deleteMessagesAfter(conversationId, afterMessageId)
                }
            }

            val convId = dao.insertConversation(ConversationEntity(title = "reactive-delete-by-id", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "u1 " + "x".repeat(400), createdAt = 2))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "a1 " + "y".repeat(400), createdAt = 3))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "u2 " + "x".repeat(400), createdAt = 4))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "a2 " + "y".repeat(400), createdAt = 5))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "u3 latest question", createdAt = 6))

            // 1. Trigger reactive context overflow on initial step
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"This model's maximum context length is 4096 tokens","code":"context_length_exceeded"}}"""),
            )
            // 2. ContextCompactor summarization call (non-streaming completeOnce) succeeds
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "application/json")
                    .setBody("""{"choices":[{"message":{"role":"assistant","content":"Compacted summary of turns 1-2."}}]}"""),
            )
            // 3. Retried agent step succeeds
            server.enqueue(sseText("Recovered response after reactive compaction."))

            val llmClient = OpenAiCompatClient(OkHttpClient())
            val loop = AgentLoop(
                dao = dao,
                llmClient = llmClient,
                toolRegistry = ToolRegistry(listOf(ReadFileTool())),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { ws },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { false },
                contextCompactor = ContextCompactor(dao, llmClient),
            )

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 3,
            )

            assertTrue("Placeholder should have been created", placeholderId > 0L)
            assertTrue("Sibling row should have id > placeholderId", siblingId > placeholderId)
            assertEquals("Reactive overflow must call deleteMessageById(placeholderId)", listOf(placeholderId), deletedByIdCalls)
            assertTrue("Reactive overflow must not call deleteMessagesAfter", deleteAfterCalls.isEmpty())

            val finalRows = dao.getMessages(convId)
            assertFalse("Deleted placeholder row must be gone", finalRows.any { it.id == placeholderId })
            assertTrue("Sibling row with id > placeholderId must survive untouched", finalRows.any { it.id == siblingId && it.content == "sibling row after placeholder" })
            assertTrue(
                "Retried assistant reply should be persisted",
                finalRows.any { it.role == MessageRole.ASSISTANT && it.status == MessageStatus.DONE && it.content.contains("Recovered response") },
            )
        } finally {
            server.shutdown()
        }
    }

    private fun sseText(text: String): MockResponse {
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"$escaped\"}}]}\n\ndata: [DONE]\n\n")
    }

    private fun sseToolCall(id: String, name: String, rawArgsJson: String): MockResponse {
        val escapedArgs = rawArgsJson.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}""" +
            "\n\ndata: [DONE]\n\n"
        return MockResponse()
            .setResponseCode(200)
            .setHeader("Content-Type", "text/event-stream")
            .setBody(body)
    }
}
