package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.chat.llm.ToolFunctionCall
import com.fish.codeagent.hooks.HookActionType
import com.fish.codeagent.hooks.HookDecision
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookRule
import com.fish.codeagent.hooks.HookScope
import com.fish.codeagent.hooks.HookShellOutput
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.resilience.InMemoryChatDao
import com.fish.codeagent.resilience.InstrumentedTool
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SpawnSubagentTool
import com.fish.codeagent.subagent.SubagentRequest
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.TaskManageTool
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class Wave2IntegrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `partitionBatches isolates mutating task_manage and mutating spawn_subagent while batching read-only ones`() {
        val filesDir = tmp.newFolder("files_partition")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val subagentStore = SubagentStore(filesDir)
        File(subagentStore.projectCodeAgentDir(wsDir).apply { mkdirs() }, "custom-writer.md").writeText(
            """
            ---
            name: custom-writer
            description: Mutating custom subagent
            read_only: false
            ---
            Edit files.
            """.trimIndent(),
        )
        File(subagentStore.projectCodeAgentDir(wsDir), "custom-reader.md").writeText(
            """
            ---
            name: custom-reader
            description: Read-only custom subagent
            read_only: true
            ---
            Read files.
            """.trimIndent(),
        )

        val dao = InMemoryChatDao()
        val llmClient = OpenAiCompatClient(OkHttpClient())
        val executor = AgentToolExecutor(
            dao = dao,
            checkpointManager = CheckpointManager(filesDir),
            guardianReviewer = GuardianReviewer(llmClient),
            sessionAutoApproved = emptySet(),
            json = json,
            state = MutableStateFlow(AgentRuntimeState()),
            onForegroundStatus = { _, _ -> },
            onAgentEvent = {},
            subagentStore = subagentStore,
        )

        val tools: Map<String, AgentTool> = mapOf(
            TaskManageTool.NAME to InstrumentedTool(TaskManageTool.NAME, ToolRisk.READ_ONLY) { ToolResult(true, "ok", "ok") },
            SpawnSubagentTool.NAME to InstrumentedTool(SpawnSubagentTool.NAME, ToolRisk.READ_ONLY) { ToolResult(true, "ok", "ok") },
            "read_file" to InstrumentedTool("read_file", ToolRisk.READ_ONLY) { ToolResult(true, "ok", "ok") },
        )

        val calls = listOf(
            ToolCallPayload("c1", "function", ToolFunctionCall(TaskManageTool.NAME, """{"action":"list"}""")),
            ToolCallPayload("c2", "function", ToolFunctionCall(SpawnSubagentTool.NAME, """{"agent_type":"explore","prompt":"scan"}""")),
            ToolCallPayload("c3", "function", ToolFunctionCall(SpawnSubagentTool.NAME, """{"agent_type":"custom-reader","prompt":"scan"}""")),
            ToolCallPayload("c4", "function", ToolFunctionCall(TaskManageTool.NAME, """{"action":"kill","task_id":"bg_1"}""")),
            ToolCallPayload("c5", "function", ToolFunctionCall(SpawnSubagentTool.NAME, """{"agent_type":"coder","prompt":"edit"}""")),
            ToolCallPayload("c6", "function", ToolFunctionCall(SpawnSubagentTool.NAME, """{"agent_type":"custom-writer","prompt":"edit"}""")),
            ToolCallPayload("c7", "function", ToolFunctionCall(TaskManageTool.NAME, """{"action":"send_input","task_id":"bg_1","input":"y"}""")),
            ToolCallPayload("c8", "function", ToolFunctionCall(TaskManageTool.NAME, """{"action":"output","task_id":"bg_1"}""")),
            ToolCallPayload("c9", "function", ToolFunctionCall("read_file", """{"path":"a.txt"}""")),
        )

        val batches = executor.partitionBatches(calls, tools, wsDir)
        assertEquals(6, batches.size)
        // c1, c2, c3 batched in parallel
        assertTrue(batches[0].parallelReadOnly)
        assertEquals(listOf("c1", "c2", "c3"), batches[0].calls.map { it.id })
        // c4 (kill), c5 (coder), c6 (custom-writer), c7 (send_input) isolated sequentially
        assertFalse(batches[1].parallelReadOnly)
        assertEquals(listOf("c4"), batches[1].calls.map { it.id })
        assertFalse(batches[2].parallelReadOnly)
        assertEquals(listOf("c5"), batches[2].calls.map { it.id })
        assertFalse(batches[3].parallelReadOnly)
        assertEquals(listOf("c6"), batches[3].calls.map { it.id })
        assertFalse(batches[4].parallelReadOnly)
        assertEquals(listOf("c7"), batches[4].calls.map { it.id })
        // c8 (output) and c9 (read_file) batched in parallel
        assertTrue(batches[5].parallelReadOnly)
        assertEquals(listOf("c8", "c9"), batches[5].calls.map { it.id })
    }

    @Test
    fun `parallel read-only batch runs pre and post hooks and spills large output while keeping hook context inline`() = runBlocking {
        val filesDir = tmp.newFolder("files_parallel_hooks")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val hookStore = HookStore(filesDir)
        hookStore.saveRule(
            HookRule(
                name = "block-secret-grep",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "grep",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "SECRET_TOKEN",
                blockMessage = "Secret pattern blocked by hook",
                scope = HookScope.GLOBAL,
                regexDecision = HookDecision.BLOCK,
            ),
        )
        hookStore.saveRule(
            HookRule(
                name = "post-note",
                event = HookEvent.POST_TOOL_USE,
                toolMatcher = "big_reader",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = ".*",
                scope = HookScope.GLOBAL,
                regexDecision = HookDecision.ALLOW,
                additionalContext = "POST_HOOK_MARKER",
            ),
        )
        val hookEngine = HookEngine(hookStore) { _, _, _, _, _ -> HookShellOutput(exitCode = 0) }
        val spillStore = ToolOutputSpillStore(filesDir)
        val dao = InMemoryChatDao()
        val convId = dao.insertConversation(ConversationEntity(title = "t", createdAt = 1L, updatedAt = 1L))
        val llmClient = OpenAiCompatClient(OkHttpClient())

        val executor = AgentToolExecutor(
            dao = dao,
            checkpointManager = CheckpointManager(filesDir),
            guardianReviewer = GuardianReviewer(llmClient),
            sessionAutoApproved = emptySet(),
            json = json,
            state = MutableStateFlow(AgentRuntimeState()),
            onForegroundStatus = { _, _ -> },
            onAgentEvent = {},
            toolOutputSpillStore = spillStore,
            hookEngine = hookEngine,
        )

        val hugeLine = "X".repeat(200)
        val hugeOutput = (1..120).joinToString("\n") { "line $it: $hugeLine" }
        val tools: Map<String, AgentTool> = mapOf(
            "grep" to InstrumentedTool("grep", ToolRisk.READ_ONLY) { ToolResult(true, "should-not-run", "grep") },
            "big_reader" to InstrumentedTool("big_reader", ToolRisk.READ_ONLY) { ToolResult(true, hugeOutput, "big") },
        )

        val calls = listOf(
            ToolCallPayload("call_blocked", "function", ToolFunctionCall("grep", """{"pattern":"SECRET_TOKEN"}""")),
            ToolCallPayload("call_big", "function", ToolFunctionCall("big_reader", """{"q":"all"}""")),
        )

        executor.executeBatch(
            conversationId = convId,
            conversationTitle = "t",
            turnId = "turn_1",
            workspaceId = "demo",
            hostDir = wsDir,
            guestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo"),
            turnTools = tools,
            calls = calls,
            config = LlmConfig("http://localhost", "sk-test", "mock"),
            recentUserGoal = "inspect",
            approvalPolicy = ApprovalPolicy.TIERED,
            effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
            sandboxConfig = SandboxConfig(),
            step = 1,
            maxSteps = 5,
        )

        val msgs = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertEquals(listOf("call_blocked", "call_big"), msgs.map { it.toolCallId })
        assertEquals(MessageStatus.REJECTED, msgs[0].status)
        assertTrue(msgs[0].content.contains("Secret pattern blocked by hook"))
        assertEquals(MessageStatus.DONE, msgs[1].status)
        assertTrue(ToolOutputSpillStore.alreadySpilled(msgs[1].content))
        assertTrue(msgs[1].content.contains("POST_HOOK_MARKER"))
    }

    @Test
    fun `read-only subagent handles RetryNotice and blocks mutating task_manage and background run_command`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("files_subagent_retry")
            val wsDir = File(filesDir, "ws").apply { mkdirs() }
            val subagentStore = SubagentStore(filesDir)
            File(subagentStore.projectCodeAgentDir(wsDir).apply { mkdirs() }, "ro-ops.md").writeText(
                """
                ---
                name: ro-ops
                description: Read-only ops agent
                read_only: true
                tools: [run_command, task_manage]
                max_steps: 4
                ---
                Check system status.
                """.trimIndent(),
            )

            // First LLM call returns 429 (triggers ChatDelta.RetryNotice), then succeeds with two forbidden calls
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "0").setBody("""{"error":"rate limit"}"""))
            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"tc1\",\"type\":\"function\",\"function\":{\"name\":\"task_manage\",\"arguments\":\"{\\\"action\\\":\\\"kill\\\",\\\"task_id\\\":\\\"bg_1\\\"}\"}},{\"index\":1,\"id\":\"tc2\",\"type\":\"function\",\"function\":{\"name\":\"run_command\",\"arguments\":\"{\\\"command\\\":\\\"sleep 10\\\",\\\"background\\\":true}\"}}]}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"Blocked as expected.\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )

            val llmClient = OpenAiCompatClient(
                httpClient = OkHttpClient(),
                retryPolicy = LlmRetryPolicy(delayFn = { _ -> }),
            )
            var taskManageExecuted = false
            var runCmdExecuted = false
            val tools: Map<String, AgentTool> = mapOf(
                TaskManageTool.NAME to InstrumentedTool(TaskManageTool.NAME, ToolRisk.READ_ONLY) {
                    taskManageExecuted = true
                    ToolResult(true, "should-not-execute", "ok")
                },
                "run_command" to InstrumentedTool("run_command", ToolRisk.SHELL_EXEC) {
                    runCmdExecuted = true
                    ToolResult(true, "should-not-execute", "ok")
                },
            )
            val runner = SubagentRunner(
                llmClient = llmClient,
                subagentStore = subagentStore,
                toolProvider = { tools },
                isLinuxReady = { true },
            )
            val parentCtx = ToolContext(
                conversationId = 1L,
                turnId = "turn_1",
                workspaceId = "demo",
                workspaceHostDir = wsDir,
                workspaceGuestPath = "/root/workspace/demo",
                pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo"),
                checkpointManager = CheckpointManager(filesDir),
                sandboxMode = SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = SandboxConfig(),
                toolOutputSpillStore = ToolOutputSpillStore(filesDir),
            )

            val res = runner.run(
                SubagentRequest(
                    agentType = "ro-ops",
                    description = "Verify guards",
                    prompt = "Try killing task and starting background process",
                    parentContext = parentCtx,
                    llmConfig = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model"),
                ),
            )

            assertTrue(res.success)
            assertFalse("Read-only subagent must NOT execute mutating task_manage", taskManageExecuted)
            assertFalse("Read-only subagent must NOT execute background run_command", runCmdExecuted)
            assertEquals("Blocked as expected.", res.output)
        } finally {
            server.shutdown()
        }
    }
}
