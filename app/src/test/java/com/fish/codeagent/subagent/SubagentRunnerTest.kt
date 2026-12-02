package com.fish.codeagent.subagent

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.AgentSystemPrompt
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.AskUserTool
import com.fish.codeagent.agent.tools.EditFileTool
import com.fish.codeagent.agent.tools.GlobTool
import com.fish.codeagent.agent.tools.GrepTool
import com.fish.codeagent.agent.tools.ListDirTool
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
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SubagentRunnerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private lateinit var checkpoints: CheckpointManager
    private lateinit var store: SubagentStore
    private lateinit var llmClient: OpenAiCompatClient

    @Before
    fun setUp() {
        server = MockWebServer().apply { start() }
        filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        checkpoints = CheckpointManager(filesDir)
        store = SubagentStore(filesDir)
        llmClient = OpenAiCompatClient(OkHttpClient())
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun testConfig() = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model")

    private fun baseParentContext(
        conversationId: Long = 1L,
        turnId: String = "turn_parent_1",
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        protectSensitiveFiles: Boolean = true,
    ): ToolContext = ToolContext(
        conversationId = conversationId,
        turnId = turnId,
        workspaceId = "demo",
        workspaceHostDir = wsDir,
        workspaceGuestPath = "/root/workspace/demo",
        pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo", protectSensitiveFiles = protectSensitiveFiles),
        checkpointManager = checkpoints,
        sandboxMode = sandboxMode,
        sandboxConfig = SandboxConfig(mode = sandboxMode, protectSensitiveFiles = protectSensitiveFiles),
        llmConfig = testConfig(),
    )

    private fun buildRegistry(
        runner: SubagentRunner,
        extraTools: List<AgentTool> = emptyList(),
    ): ToolRegistry = ToolRegistry(
        listOf(
            ReadFileTool(),
            EditFileTool(),
            WriteFileTool(),
            ListDirTool(),
            GlobTool(),
            GrepTool(),
            AskUserTool(),
            SpawnSubagentTool(store, runner),
        ) + extraTools,
    )

    @Test
    fun `custom markdown agent parsing and scope priority override`() {
        // 1. Global overrides built-in 'explore'
        val globalDir = store.globalAgentsDir().apply { mkdirs() }
        File(globalDir, "explore.md").writeText(
            """
            ---
            name: explore
            description: Global custom explorer
            read_only: true
            tools: [read_file, grep, spawn_subagent, ask_user]
            max_steps: 6
            ---
            Global explore prompt body.
            """.trimIndent(),
        )

        // 2. Project .claude overrides global for 'explore' and defines 'claude-only'
        val claudeDir = store.projectClaudeDir(wsDir).apply { mkdirs() }
        File(claudeDir, "explore.md").writeText(
            """
            ---
            name: explore
            description: Claude project explorer
            read_only: true
            tools: Read, Grep, Glob
            max_steps: 9
            ---
            Claude project prompt.
            """.trimIndent(),
        )
        File(claudeDir, "claude-auditor.md").writeText(
            """
            ---
            description: Audits security issues
            read_only: true
            tools:
              - read_file
              - grep
            max_steps: 20
            ---
            Check for auth flaws.
            """.trimIndent(),
        )

        // 3. Project .codeagent overrides .claude for 'explore'
        val projectDir = store.projectCodeAgentDir(wsDir).apply { mkdirs() }
        File(projectDir, "explore.md").writeText(
            """
            ---
            name: explore
            description: CodeAgent project explorer
            read_only: true
            tools:
              - read_file
              - glob
              - write_file
            max_steps: 7
            ---
            CodeAgent highest priority prompt.
            """.trimIndent(),
        )

        val resolvedExplore = store.resolveAgent("explore", wsDir)
        assertNotNull(resolvedExplore)
        assertEquals(SubagentScope.PROJECT, resolvedExplore!!.scope)
        assertEquals("CodeAgent project explorer", resolvedExplore.description)
        assertEquals(7, resolvedExplore.maxSteps)
        assertEquals("CodeAgent highest priority prompt.", resolvedExplore.systemPrompt)
        // Even if markdown listed write_file, read_only=true strips mutating tools
        assertFalse("write_file" in resolvedExplore.effectiveAllowedTools())
        assertTrue("read_file" in resolvedExplore.effectiveAllowedTools())

        // Verify .claude read-only discovery & max_steps cap (20 -> 15) + fallback name from filename
        val claudeAuditor = store.resolveAgent("claude-auditor", wsDir)
        assertNotNull(claudeAuditor)
        assertEquals(SubagentScope.PROJECT_CLAUDE, claudeAuditor!!.scope)
        assertFalse(claudeAuditor.isEditable)
        assertEquals(SubagentProfile.MAX_STEPS_CAP, claudeAuditor.maxSteps)
        assertEquals(setOf("read_file", "grep"), claudeAuditor.effectiveAllowedTools())

        // Verify global explore still stripped forbidden tools when resolved without workspace
        val globalOnlyExplore = store.resolveAgent("explore", null)
        assertEquals(SubagentScope.GLOBAL, globalOnlyExplore!!.scope)
        assertFalse("spawn_subagent" in globalOnlyExplore.effectiveAllowedTools())
        assertFalse("ask_user" in globalOnlyExplore.effectiveAllowedTools())

        // Verify prompt section injects custom agents catalog
        val catalog = store.buildCustomAgentsCatalog(wsDir)
        assertTrue(catalog.contains("claude-auditor"))
        val fullPrompt = AgentSystemPrompt.build(
            userSystemPrompt = "",
            workspaceId = "demo",
            workspaceGuestPath = "/root/workspace/demo",
            linuxReady = false,
            subagentsCatalog = catalog,
        )
        assertTrue(fullPrompt.contains("Subagent Delegation (`spawn_subagent`)"))
        assertTrue(fullPrompt.contains("claude-auditor"))
    }

    @Test
    fun `explore subagent executes multi-step read-only research and updates snapshot`() = runBlocking {
        File(wsDir, "src").mkdirs()
        File(wsDir, "src/Auth.kt").writeText("package demo\nfun verifyToken(t: String) = t.startsWith(\"ok_\")\n")

        lateinit var registry: ToolRegistry
        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { registry.resolveAllTools() },
        )
        registry = buildRegistry(runner)

        // Step 1: glob -> Step 2: read_file -> Step 3: final report
        enqueueToolCall("s1", "glob", """{"pattern":"**/*.kt"}""")
        enqueueToolCall("s2", "read_file", """{"path":"src/Auth.kt"}""")
        enqueueText("Found verifyToken in src/Auth.kt line 2.")

        val result = runner.run(
            SubagentRequest(
                agentType = "explore",
                description = "Locate token verifier",
                prompt = "Find where verifyToken is implemented.",
                maxSteps = 6,
                parentContext = baseParentContext(),
                llmConfig = testConfig(),
            ),
        )

        assertTrue(result.success)
        assertTrue(result.readOnly)
        assertEquals(3, result.stepsTaken)
        assertEquals(listOf("glob", "read_file"), result.toolsUsed)
        assertTrue(result.output.contains("src/Auth.kt"))

        // Verify snapshot recorded in live StateFlow
        val snap = runner.runs.value.single()
        assertEquals("explore", snap.agentName)
        assertEquals(SubagentRunStatus.COMPLETED, snap.status)
        assertEquals(3, snap.currentStep)
        assertEquals(6, snap.maxSteps)
        assertNull(snap.activeTool)
        assertNotNull(snap.endedAt)

        // Verify first LLM request only exposed read-only tools (no write_file/edit_file/spawn_subagent/ask_user)
        val req1 = server.takeRequest().body.readUtf8()
        assertTrue(req1.contains("\"name\":\"read_file\""))
        assertTrue(req1.contains("\"name\":\"glob\""))
        assertFalse(req1.contains("\"name\":\"write_file\""))
        assertFalse(req1.contains("\"name\":\"edit_file\""))
        assertFalse(req1.contains("\"name\":\"spawn_subagent\""))
        assertFalse(req1.contains("\"name\":\"ask_user\""))
    }

    @Test
    fun `recursion guard excludes and blocks spawn_subagent and ask_user inside subagents`() = runBlocking {
        lateinit var registry: ToolRegistry
        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { registry.resolveAllTools() },
        )
        registry = buildRegistry(runner)

        // Mock LLM hallucinates calls to spawn_subagent and ask_user despite them not being in toolDefs
        enqueueToolCall("rec1", "spawn_subagent", """{"agent_type":"explore","description":"nested","prompt":"loop"}""")
        enqueueToolCall("ask1", "ask_user", """{"question":"which?","options":["A","B"]}""")
        enqueueText("Completed without recursion.")

        val result = runner.run(
            SubagentRequest(
                agentType = "coder",
                description = "Attempt nested calls",
                prompt = "Do task directly.",
                parentContext = baseParentContext(),
                llmConfig = testConfig(),
            ),
        )

        assertTrue(result.success)
        assertEquals(3, result.stepsTaken)
        assertTrue("Forbidden tools must not count as executed", result.toolsUsed.isEmpty())

        val req1 = server.takeRequest().body.readUtf8()
        val req2 = server.takeRequest().body.readUtf8()
        val req3 = server.takeRequest().body.readUtf8()
        assertFalse(req1.contains("\"name\":\"spawn_subagent\""))
        assertFalse(req1.contains("\"name\":\"ask_user\""))
        assertTrue(req2.contains("strictly forbidden inside subagents"))
        assertTrue(req3.contains("strictly forbidden inside subagents"))
        assertEquals(1, runner.runs.value.size)
    }

    @Test
    fun `plan mode blocks coder subagent while allowing explore and tiered mode gates coder approval`() = runBlocking {
        File(wsDir, "README.md").writeText("# Demo Project\n")
        val dao = InMemoryChatDao()
        lateinit var registry: ToolRegistry
        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { registry.resolveAllTools() },
        )
        registry = buildRegistry(runner)
        val loop = AgentLoop(
            dao = dao,
            llmClient = llmClient,
            toolRegistry = registry,
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
            subagentStore = store,
        )

        // Part 1: Plan / READ_ONLY mode blocks 'coder' and allows 'explore'
        val planConv = dao.insertConversation(ConversationEntity(title = "plan", createdAt = 1, updatedAt = 1, planMode = true))
        dao.insertMessage(MessageEntity(conversationId = planConv, role = MessageRole.USER, content = "inspect", createdAt = 2))

        // Parent calls coder (blocked!) then explore (runs!)
        enqueueToolCall("p_coder", "spawn_subagent", """{"agent_type":"coder","description":"edit readme","prompt":"edit README.md"}""")
        enqueueToolCall("p_explore", "spawn_subagent", """{"agent_type":"explore","description":"read readme","prompt":"read README.md"}""")
        // Subagent 'explore' reads README.md and reports back
        enqueueToolCall("sub_r1", "read_file", """{"path":"README.md"}""")
        enqueueText("README contains # Demo Project.")
        // Parent final reply
        enqueueText("Plan ready based on explore findings.")

        loop.runTurn(
            conversationId = planConv,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.TIERED,
            maxSteps = 6,
            planMode = true,
        )

        val planToolMsgs = dao.getMessages(planConv).filter { it.role == MessageRole.TOOL }
        assertEquals(2, planToolMsgs.size)
        assertFalse(planToolMsgs[0].toolSuccess)
        assertEquals(MessageStatus.REJECTED, planToolMsgs[0].status)
        assertTrue(planToolMsgs[0].content.contains("blocks mutating subagent"))
        assertTrue(planToolMsgs[1].toolSuccess)
        assertTrue(planToolMsgs[1].content.contains("# Demo Project"))

        // Part 2: Execute mode + TIERED (autoApproveInSandbox=false) requires approval for 'coder' like FILE_WRITE
        val execConv = dao.insertConversation(ConversationEntity(title = "exec", createdAt = 10, updatedAt = 10))
        dao.insertMessage(MessageEntity(conversationId = execConv, role = MessageRole.USER, content = "delegate write", createdAt = 11))

        enqueueToolCall("e_coder", "spawn_subagent", """{"agent_type":"coder","description":"write note","prompt":"create note.txt"}""")
        enqueueToolCall("sub_w1", "write_file", """{"path":"note.txt","content":"hello\n"}""")
        enqueueText("Created note.txt.")
        enqueueText("All done.")

        val execJob = async {
            loop.runTurn(
                conversationId = execConv,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 6,
                planMode = false,
                sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE, autoApproveInSandbox = false),
            )
        }

        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals("spawn_subagent", pending.toolName)
        assertEquals(ToolRisk.FILE_WRITE, pending.risk)
        loop.respondApproval(ApprovalDecision.APPROVE_ONCE)
        execJob.await()

        assertEquals("hello\n", File(wsDir, "note.txt").readText())
    }

    @Test
    fun `coder subagent edits are recorded in parent CheckpointManager for rollback and respect SensitiveFileGuard`() = runBlocking {
        File(wsDir, "app.txt").writeText("original content\n")
        File(wsDir, ".env").writeText("API_SECRET=topsecret\n")

        lateinit var registry: ToolRegistry
        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { registry.resolveAllTools() },
        )
        registry = buildRegistry(runner)
        val spawnTool = SpawnSubagentTool(store, runner)

        // Coder tries reading .env (blocked), edits app.txt, and creates generated.txt
        enqueueToolCall("c_env", "read_file", """{"path":".env"}""")
        enqueueToolCall("c_edit", "edit_file", """{"path":"app.txt","old_text":"original content","new_text":"updated by coder"}""")
        enqueueToolCall("c_new", "write_file", """{"path":"generated.txt","content":"new file\n"}""")
        enqueueText("Updated app.txt and created generated.txt; .env was protected.")

        val parentCtx = baseParentContext(conversationId = 42L, turnId = "parent_turn_99", protectSensitiveFiles = true)
        val toolResult = spawnTool.execute(
            buildJsonObject {
                put("agent_type", "coder")
                put("description", "Update app and add file")
                put("prompt", "Check .env, update app.txt, and create generated.txt.")
            },
            parentCtx,
        )

        assertTrue(toolResult.success)
        assertEquals("updated by coder\n", File(wsDir, "app.txt").readText())
        assertEquals("new file\n", File(wsDir, "generated.txt").readText())
        assertTrue(toolResult.output.contains("Modified files:"))
        assertTrue(toolResult.diff.contains("updated by coder"))

        // Verify .env was blocked by SensitiveFileGuard
        server.takeRequest()
        val reqAfterEnv = server.takeRequest().body.readUtf8()
        assertTrue(reqAfterEnv.contains("敏感文件"))

        // Verify parent CheckpointManager captured BOTH edits under parent turnId and rollback reverts them
        val rollback = checkpoints.rollbackLastTurn(42L) { wsDir }.getOrThrow()
        assertEquals(1, rollback.restoredCount)
        assertEquals(1, rollback.deletedNewCount)
        assertEquals("original content\n", File(wsDir, "app.txt").readText())
        assertFalse(File(wsDir, "generated.txt").exists())
    }

    @Test
    fun `cancellation propagates cleanly and marks snapshot cancelled via NonCancellable`() = runBlocking {
        val toolEntered = CompletableDeferred<Unit>()
        val neverReturns = CompletableDeferred<Unit>()
        val blockingReadTool = object : AgentTool {
            override val name = "read_file"
            override val risk = ToolRisk.READ_ONLY
            override fun definition() = ToolDefinition(
                function = FunctionDefinition(name, "blocking read", buildJsonObject { put("type", "object") }),
            )
            override suspend fun preview(args: JsonObject, ctx: ToolContext) = ToolPreview("read", "read")
            override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
                toolEntered.complete(Unit)
                neverReturns.await()
                return ToolResult(true, "done", "done")
            }
        }

        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { mapOf("read_file" to blockingReadTool) },
        )

        enqueueToolCall("hang_1", "read_file", """{"path":"slow.txt"}""")

        var caughtCancellation = false
        val job = launch {
            try {
                runner.run(
                    SubagentRequest(
                        agentType = "explore",
                        description = "Slow inspection",
                        prompt = "Read slow.txt",
                        parentContext = baseParentContext(),
                        llmConfig = testConfig(),
                    ),
                )
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }

        toolEntered.await()
        val runningSnap = runner.runs.value.single()
        assertEquals(SubagentRunStatus.RUNNING, runningSnap.status)
        assertEquals("read_file", runningSnap.activeTool)

        job.cancelAndJoin()

        assertTrue("CancellationException must propagate cleanly", caughtCancellation)
        val cancelledSnap = runner.runs.value.single()
        assertEquals(SubagentRunStatus.CANCELLED, cancelledSnap.status)
        assertNull(cancelledSnap.activeTool)
        assertNotNull(cancelledSnap.endedAt)
    }

    @Test
    fun `SubagentStore CRUD persistence across global and project scopes`() {
        // Create global custom agent
        val createdGlobal = store.createAgent(
            scope = SubagentScope.GLOBAL,
            name = "Docs Helper",
            description = "Summarizes API docs",
            systemPrompt = "Read docs and summarize concisely.",
            readOnly = true,
            allowedTools = listOf("read_file", "web_fetch", "write_file"),
            maxSteps = 6,
        ).getOrThrow()
        assertEquals("docs-helper", createdGlobal.name)
        assertEquals(SubagentScope.GLOBAL, createdGlobal.scope)
        assertTrue(File(createdGlobal.sourcePath).isFile)

        // Create project custom agent
        val createdProject = store.createAgent(
            scope = SubagentScope.PROJECT,
            name = "test-writer",
            description = "Writes targeted unit tests",
            systemPrompt = "Focus on deterministic JUnit tests.",
            readOnly = false,
            allowedTools = listOf("read_file", "write_file", "run_command"),
            maxSteps = 10,
            workspaceHostDir = wsDir,
        ).getOrThrow()
        assertEquals(SubagentScope.PROJECT, createdProject.scope)
        assertTrue(File(wsDir, ".codeagent/agents/test-writer.md").isFile)

        // Reload via fresh SubagentStore instance
        val reloadedStore = SubagentStore(filesDir)
        val fetchedGlobal = reloadedStore.resolveAgent("docs-helper", wsDir)!!
        assertEquals("Summarizes API docs", fetchedGlobal.description)
        assertTrue(fetchedGlobal.readOnly)
        assertEquals(setOf("read_file", "web_fetch"), fetchedGlobal.effectiveAllowedTools())

        // Update project agent
        val updated = reloadedStore.updateAgent(
            existing = createdProject,
            description = "Writes JUnit and coroutine tests",
            systemPrompt = "Ensure zero warnings.",
            readOnly = false,
            allowedTools = listOf("read_file", "edit_file", "write_file"),
            maxSteps = 9,
        ).getOrThrow()
        assertEquals("Writes JUnit and coroutine tests", updated.description)
        assertEquals(9, updated.maxSteps)

        // Copy built-in to global
        val copied = reloadedStore.copyToGlobal(SubagentStore.REVIEWER_PROFILE).getOrThrow()
        assertEquals(SubagentScope.GLOBAL, copied.scope)
        assertEquals("reviewer", copied.name)

        // Built-in cannot be deleted directly
        assertTrue(reloadedStore.deleteAgent(SubagentStore.EXPLORE_PROFILE).isFailure)

        // Delete custom agents & verify built-in reviewer is restored
        assertTrue(reloadedStore.deleteAgent(copied).isSuccess)
        assertEquals(SubagentScope.BUILTIN, reloadedStore.resolveAgent("reviewer", wsDir)?.scope)
        assertTrue(reloadedStore.deleteAgent(updated).isSuccess)
        assertNull(reloadedStore.resolveAgent("test-writer", wsDir))
    }

    @Test
    fun `SubagentStore updateAgent preserves explicit empty tools list instead of expanding defaults`() {
        val created = store.createAgent(
            scope = SubagentScope.PROJECT,
            name = "pure-reasoner",
            description = "Pure reasoning helper",
            systemPrompt = "Reason without tools.",
            readOnly = false,
            allowedTools = listOf("read_file", "edit_file"),
            maxSteps = 4,
            workspaceHostDir = wsDir,
            explicitTools = true,
        ).getOrThrow()

        val updatedEmpty = store.updateAgent(
            existing = created,
            description = "Pure reasoning helper updated",
            systemPrompt = "Still reason without tools.",
            readOnly = false,
            allowedTools = emptyList(),
            maxSteps = 5,
        ).getOrThrow()
        assertTrue(updatedEmpty.toolsExplicitlySpecified)
        assertTrue("Explicit empty tools must stay empty (not expand to DEFAULT_CODER_TOOLS)", updatedEmpty.effectiveAllowedTools().isEmpty())
        assertTrue(File(updatedEmpty.sourcePath).readText().contains("tools: []"))

        val reloaded = SubagentStore(filesDir).resolveAgent("pure-reasoner", wsDir)
        assertNotNull(reloaded)
        assertEquals(true, reloaded?.toolsExplicitlySpecified)
        assertTrue(reloaded?.effectiveAllowedTools().orEmpty().isEmpty())

        // Passing explicitTools=false explicitly omits `tools:` so defaults apply when desired.
        val updatedDefault = store.updateAgent(
            existing = updatedEmpty,
            description = "Reset to defaults",
            systemPrompt = "Use default coder tools.",
            readOnly = false,
            allowedTools = emptyList(),
            maxSteps = 5,
            explicitTools = false,
        ).getOrThrow()
        assertFalse(updatedDefault.toolsExplicitlySpecified)
        assertEquals(SubagentProfile.DEFAULT_CODER_TOOLS.toSet(), updatedDefault.effectiveAllowedTools())
    }

    @Test
    fun `concurrent read-only subagents execute safely in parallel`() = runBlocking {
        File(wsDir, "a.txt").writeText("alpha")
        File(wsDir, "b.txt").writeText("beta")

        lateinit var registry: ToolRegistry
        val runner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = store,
            toolProvider = { registry.resolveAllTools() },
        )
        registry = buildRegistry(runner)

        enqueueText("Report from worker 1")
        enqueueText("Report from worker 2")

        val results = coroutineScope {
            listOf(
                async {
                    runner.run(
                        SubagentRequest(
                            agentType = "explore",
                            description = "Check alpha",
                            prompt = "Inspect a.txt",
                            parentContext = baseParentContext(conversationId = 7L),
                            llmConfig = testConfig(),
                        ),
                    )
                },
                async {
                    runner.run(
                        SubagentRequest(
                            agentType = "reviewer",
                            description = "Audit beta",
                            prompt = "Inspect b.txt",
                            parentContext = baseParentContext(conversationId = 7L),
                            llmConfig = testConfig(),
                        ),
                    )
                },
            ).awaitAll()
        }

        assertEquals(2, results.size)
        assertTrue(results.all { it.success && it.readOnly })
        assertEquals(2, runner.runs.value.size)
        assertEquals(2, runner.runs.value.map { it.runId }.distinct().size)
        assertTrue(runner.runs.value.all { it.status == SubagentRunStatus.COMPLETED })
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
