package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.RunCommandTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.chat.llm.ToolFunctionCall
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.goal.TodoStatus
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.hooks.HookActionType
import com.fish.codeagent.hooks.HookDecision
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookRule
import com.fish.codeagent.hooks.HookScope
import com.fish.codeagent.hooks.HookShellOutput
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.subagent.SubagentParser
import com.fish.codeagent.subagent.SubagentProfile
import com.fish.codeagent.subagent.SubagentScope
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskRecord
import com.fish.codeagent.tasks.BoundedCharRingBuffer
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.nio.file.Files

class Slice1Round2HardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun stubMemoryTool(): AgentTool = object : AgentTool {
        override val name: String = MemoryTool.NAME
        override val risk: ToolRisk = ToolRisk.READ_ONLY
        override fun definition() = ToolDefinition(
            function = FunctionDefinition(name = name, description = "stub memory", parameters = buildJsonObject {}),
        )
        override suspend fun preview(args: JsonObject, ctx: ToolContext) = ToolPreview("memory", "")
        override suspend fun execute(args: JsonObject, ctx: ToolContext) = ToolResult(true, "ok", "ok")
    }

    @Test
    fun `ToolPolicyGate treats memory save and delete as FILE_WRITE, rejects in READ_ONLY, and blocks parallel batching`() {
        val filesDir = tmp.newFolder("policy_files")
        val ws = tmp.newFolder("policy_ws")
        val pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo")
        val memoryTool = stubMemoryTool()
        val tools = mapOf(MemoryTool.NAME to memoryTool, "read_file" to ReadFileTool())
        val json = Json { ignoreUnknownKeys = true }
        val batchRunner = ParallelReadOnlyBatchRunner(
            checkpointManager = CheckpointManager(filesDir),
            json = json,
            state = MutableStateFlow(AgentRuntimeState()),
            onForegroundStatus = { _, _ -> },
            toolOutputSpillStore = null,
            hookEngine = null,
            subagentStore = null,
            permissionRuleEngine = null,
        )

        for (mutAction in listOf("save", "delete")) {
            val args = buildJsonObject { put("action", mutAction) }
            val roAssess = ToolPolicyGate.assess(
                toolName = MemoryTool.NAME,
                tool = memoryTool,
                parsedArgs = args,
                hostDir = ws,
                pathGuard = pathGuard,
                effectiveSandboxMode = SandboxMode.READ_ONLY,
                subagentStore = null,
                permissionRuleEngine = null,
            )
            assertEquals(ToolRisk.FILE_WRITE, roAssess.effectiveToolRisk)
            assertNotNull("memory($mutAction) must be rejected in READ_ONLY", roAssess.readOnlyRejection)

            val wwAssess = ToolPolicyGate.assess(
                toolName = MemoryTool.NAME,
                tool = memoryTool,
                parsedArgs = args,
                hostDir = ws,
                pathGuard = pathGuard,
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                subagentStore = null,
                permissionRuleEngine = null,
            )
            assertEquals(ToolRisk.FILE_WRITE, wwAssess.effectiveToolRisk)
            assertNull(wwAssess.readOnlyRejection)
            assertTrue(
                "memory($mutAction) must require approval in TIERED when autoApproveInSandbox=false",
                wwAssess.needsApproval(
                    toolName = MemoryTool.NAME,
                    conversationId = 1L,
                    approvalPolicy = ApprovalPolicy.TIERED,
                    effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                    sandboxConfig = SandboxConfig(autoApproveInSandbox = false),
                    sessionAutoApproved = emptySet(),
                ),
            )

            val call = ToolCallPayload("c_$mutAction", "function", ToolFunctionCall(MemoryTool.NAME, """{"action":"$mutAction"}"""))
            assertFalse(
                "memory($mutAction) must not run in parallel read-only batch",
                batchRunner.isParallelizableReadOnly(call, tools),
            )
        }

        val searchArgs = buildJsonObject { put("action", "search") }
        val searchAssess = ToolPolicyGate.assess(
            toolName = MemoryTool.NAME,
            tool = memoryTool,
            parsedArgs = searchArgs,
            hostDir = ws,
            pathGuard = pathGuard,
            effectiveSandboxMode = SandboxMode.READ_ONLY,
            subagentStore = null,
            permissionRuleEngine = null,
        )
        assertEquals(ToolRisk.READ_ONLY, searchAssess.effectiveToolRisk)
        assertNull(searchAssess.readOnlyRejection)
        val searchCall = ToolCallPayload("c_search", "function", ToolFunctionCall(MemoryTool.NAME, """{"action":"search"}"""))
        assertTrue(batchRunner.isParallelizableReadOnly(searchCall, tools))
    }

    @Test
    fun `RunCommandTool buildSandboxOptions forces OFFLINE network in READ_ONLY mode`() {
        val filesDir = tmp.newFolder("cmd_files")
        val ws = tmp.newFolder("cmd_ws")
        val runtime = LinuxRuntime(RuntimePaths(filesDir, File(filesDir, "native").path))
        val tool = RunCommandTool(runtime)
        val cp = CheckpointManager(filesDir)
        val guard = WorkspacePathGuard(ws, "/root/workspace/demo")

        for (configuredNet in listOf(SandboxNetworkMode.ALLOWLIST_PROXY, SandboxNetworkMode.UNRESTRICTED)) {
            val roCtx = ToolContext(
                conversationId = 1L,
                turnId = "t1",
                workspaceId = "demo",
                workspaceHostDir = ws,
                workspaceGuestPath = "/root/workspace/demo",
                pathGuard = guard,
                checkpointManager = cp,
                sandboxMode = SandboxMode.READ_ONLY,
                sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE, networkMode = configuredNet),
            )
            val roOpts = tool.buildSandboxOptions(roCtx)
            assertEquals(SandboxMode.READ_ONLY, roOpts.mode)
            assertEquals("READ_ONLY run_command must force OFFLINE network", SandboxNetworkMode.OFFLINE, roOpts.networkMode)
        }

        val wwCtx = ToolContext(
            conversationId = 1L,
            turnId = "t2",
            workspaceId = "demo",
            workspaceHostDir = ws,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = guard,
            checkpointManager = cp,
            sandboxMode = SandboxMode.WORKSPACE_WRITE,
            sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE, networkMode = SandboxNetworkMode.ALLOWLIST_PROXY),
        )
        val wwOpts = tool.buildSandboxOptions(wwCtx)
        assertEquals(SandboxMode.WORKSPACE_WRITE, wwOpts.mode)
        assertEquals(SandboxNetworkMode.ALLOWLIST_PROXY, wwOpts.networkMode)
    }

    @Test
    fun `ToolOutputAndHookHelper caps read_file spill at 64KB and aligns web_fetch inline limit`() {
        val spillStore = ToolOutputSpillStore(tmp.newFolder("spill_files"))

        val readMedium = "L".repeat(40 * 1024)
        val readMediumOut = ToolOutputAndHookHelper.maybeSpillOutput(spillStore, 1L, "read_file", readMedium)
        assertFalse("40KB read_file should remain inline", ToolOutputSpillStore.alreadySpilled(readMediumOut))

        val readHuge = "L".repeat(70 * 1024)
        val readHugeOut = ToolOutputAndHookHelper.maybeSpillOutput(spillStore, 1L, "read_file", readHuge)
        assertTrue("70KB read_file must spill to protect Room/IPC", ToolOutputSpillStore.alreadySpilled(readHugeOut))

        val fetchWithin = "W".repeat(24 * 1024)
        val fetchWithinOut = ToolOutputAndHookHelper.maybeSpillOutput(spillStore, 1L, "web_fetch", fetchWithin)
        assertFalse("24KB web_fetch should not double-spill", ToolOutputSpillStore.alreadySpilled(fetchWithinOut))

        val fetchOver = "W".repeat(30 * 1024)
        val fetchOverOut = ToolOutputAndHookHelper.maybeSpillOutput(spillStore, 1L, "web_fetch", fetchOver)
        assertTrue("30KB web_fetch should spill cleanly", ToolOutputSpillStore.alreadySpilled(fetchOverOut))
    }

    @Test
    fun `SubagentParser handles 0-indent YAML lists and explicit empty tools while SubagentStore skips symlinked sourcePath`() {
        val zeroIndent = SubagentParser.parse(
            """
            ---
            name: zero-indent
            description: supports 0-indent YAML items
            readOnly: true
            tools:
            - read_file
            - grep
            ---
            Follow instructions.
            """.trimIndent(),
        )
        assertEquals(listOf("read_file", "grep"), zeroIndent.tools)
        assertTrue(zeroIndent.toolsExplicitlySpecified)

        val explicitEmpty = SubagentParser.parse(
            """
            ---
            name: no-tools
            description: strictly zero tools
            readOnly: true
            tools: []
            ---
            Answer from prompt only.
            """.trimIndent(),
        )
        assertTrue(explicitEmpty.tools.isEmpty())
        assertTrue(explicitEmpty.toolsExplicitlySpecified)

        val explicitProfile = SubagentProfile(
            name = explicitEmpty.name.orEmpty(),
            description = explicitEmpty.description.orEmpty(),
            systemPrompt = explicitEmpty.body,
            readOnly = true,
            allowedTools = explicitEmpty.tools,
            toolsExplicitlySpecified = explicitEmpty.toolsExplicitlySpecified,
            scope = SubagentScope.GLOBAL,
        )
        assertEquals(
            "Explicit tools: [] must stay empty instead of expanding to defaults",
            emptySet<String>(),
            explicitProfile.effectiveAllowedTools(),
        )

        val omittedTools = SubagentParser.parse("---\nname: default-ro\ndescription: uses defaults\nreadOnly: true\n---\nPrompt.")
        assertFalse(omittedTools.toolsExplicitlySpecified)
        val defaultProfile = SubagentProfile(
            name = omittedTools.name.orEmpty(),
            description = omittedTools.description.orEmpty(),
            systemPrompt = omittedTools.body,
            readOnly = true,
            allowedTools = emptyList(),
            toolsExplicitlySpecified = false,
            scope = SubagentScope.GLOBAL,
        )
        assertEquals(SubagentProfile.DEFAULT_READ_ONLY_TOOLS.toSet(), defaultProfile.effectiveAllowedTools())

        // SubagentStore.readRawContent must refuse symlinked sourcePath
        val filesDir = tmp.newFolder("sub_raw_files")
        val outside = tmp.newFolder("sub_raw_out")
        val secretFile = File(outside, "secret.md").apply { writeText("TOP_SECRET") }
        val linkFile = File(filesDir, "linked.md")
        Files.createSymbolicLink(linkFile.toPath(), secretFile.toPath())

        val store = SubagentStore(filesDir)
        val linkedProfile = defaultProfile.copy(sourcePath = linkFile.absolutePath)
        val raw = store.readRawContent(linkedProfile)
        assertFalse("readRawContent must not read symlinked sourcePath", raw.contains("TOP_SECRET"))
        assertTrue("readRawContent should fall back to formatted profile markdown", raw.contains("name: default-ro"))
    }

    @Test
    fun `SessionUsageTracker preserves parent lastPromptTokens when subagent records usage`() {
        val tracker = SessionUsageTracker()
        tracker.record(conversationId = 7L, promptTokens = 12_000, completionTokens = 500, cachedTokens = 8_000, updateLastPrompt = true)
        tracker.record(conversationId = 7L, promptTokens = 300, completionTokens = 50, cachedTokens = 100, updateLastPrompt = false)

        val stats = tracker.get(7L)
        assertEquals(12_300L, stats.promptTokens)
        assertEquals(550L, stats.completionTokens)
        assertEquals(8_100L, stats.cachedTokens)
        assertEquals(2, stats.requestCount)
        assertEquals("Subagent usage must not overwrite parent lastPromptTokens", 12_000, stats.lastPromptTokens)
        assertEquals("Subagent usage must not overwrite parent lastCachedTokens", 8_000, stats.lastCachedTokens)
    }

    @Test
    fun `BackgroundTaskRecord closeLogStream prevents late appendOutput from recreating deleted log file`() {
        val logDir = tmp.newFolder("bg_rec_logs")
        val logFile = File(logDir, "late.log")
        val record = BackgroundTaskRecord(
            seq = 1L,
            taskId = "bg_late",
            conversationId = 1L,
            workspaceId = "demo",
            command = "echo test",
            cwd = "/root/workspace/demo",
            startedAt = 1L,
            logFile = logFile,
            sandboxModeLabel = "workspace-write",
            handle = null,
            ringBuffer = BoundedCharRingBuffer(256),
        )

        record.appendOutput("first line\n", maxLogBytes = 4096L)
        assertTrue(logFile.exists())

        record.closeLogStream()
        assertTrue(logFile.delete())
        assertFalse(logFile.exists())

        record.appendOutput("late chunk after close\n", maxLogBytes = 4096L)
        assertFalse("Closed log stream must never reopen or recreate deleted log file", logFile.exists())
    }

    @Test
    fun `CheckpointManager writes manifest atomically and refreshes StateFlow on failed rollback`() = runBlocking {
        val filesDir = tmp.newFolder("cp_atomic_files")
        val ws = tmp.newFolder("cp_atomic_ws")
        val outside = tmp.newFolder("cp_atomic_out")
        val outsideTarget = File(outside, "outside.txt").apply { writeText("OUTSIDE") }

        val cp = CheckpointManager(filesDir)
        val fileA = File(ws, "a.txt").apply { writeText("A_V1") }
        val fileB = File(ws, "b.txt").apply { writeText("B_V1") }

        cp.snapshotBeforeWrite(1L, "turn_1", "demo", "a.txt", fileA)
        cp.snapshotBeforeWrite(1L, "turn_1", "demo", "b.txt", fileB)
        fileA.writeText("A_V2")
        fileB.writeText("B_V2")

        val leftovers = filesDir.walkTopDown().filter { it.name.contains(".codeagent.tmp") }.toList()
        assertTrue("Atomic manifest write must leave no temp files", leftovers.isEmpty())
        assertEquals(1, cp.checkpointsByConversation.value[1L]?.size)

        // Replace b.txt with symlink pointing outside -> rollback fails partway, StateFlow still refreshed cleanly
        fileB.delete()
        Files.createSymbolicLink(fileB.toPath(), outsideTarget.toPath())
        val rb = cp.rollbackLastTurn(1L) { ws }
        assertTrue(rb.isFailure)
        assertEquals("OUTSIDE", outsideTarget.readText())
        assertEquals(1, cp.checkpointsByConversation.value[1L]?.size)
    }

    @Test
    fun `AgentTurnExitCoordinator skips Stop Hook retry when step already reached maxAllowedSteps`() = runBlocking {
        val filesDir = tmp.newFolder("exit_files")
        val ws = tmp.newFolder("exit_ws")
        val dao = Slice1HardeningTest.FakeDao()
        val convId = dao.insertConversation(ConversationEntity(title = "stop", createdAt = 1, updatedAt = 1))

        val hookStore = HookStore(filesDir)
        hookStore.saveRule(
            HookRule(
                id = "stop_block",
                name = "RequireTests",
                event = HookEvent.STOP,
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "done",
                blockMessage = "Run tests first",
                scope = HookScope.GLOBAL,
                regexDecision = HookDecision.BLOCK,
            ),
        )
        val hookEngine = HookEngine(hookStore) { _, _, _, _, _ -> HookShellOutput(exitCode = 0) }
        val coordinator = AgentTurnExitCoordinator(
            dao = dao,
            steeringQueue = SteeringQueue(),
            hookEngine = hookEngine,
            state = MutableStateFlow(AgentRuntimeState()),
            onForegroundStatus = { _, _ -> },
            onAgentEvent = {},
        )

        val decision = coordinator.handleNoToolCallsExit(
            conversationId = convId,
            convTitle = "stop",
            workspaceId = "demo",
            hostDir = ws,
            guestPath = "/root/workspace/demo",
            effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
            sandboxConfig = SandboxConfig(),
            planMode = false,
            effectiveGoalMode = false,
            goalObjective = "",
            auditRound = 0,
            boundedMaxAuditRounds = 1,
            activeTodoStore = null,
            step = 10,
            effectiveMaxSteps = 10,
            maxAllowedSteps = 10,
            stopHookRetries = 0,
            contentBuf = StringBuilder("all done"),
            persistAssistant = {},
        )

        assertEquals(TurnExitDecision.Finish, decision)
        val userMsgs = dao.getMessages(convId)
        assertFalse(
            "Must not insert orphaned Stop-Hook audit prompt when step == maxAllowedSteps",
            userMsgs.any { it.content.contains(HookEngine.STOP_HOOK_AUDIT_PREFIX) },
        )
    }

    @Test
    fun `TodoStore implements Closeable and shuts down owned scope cleanly`() = runBlocking {
        val store = TodoStore(tmp.newFolder("todo_close"))
        val closeable: Closeable = store
        store.updateTodos(1L, listOf(TodoItem("1", "check close", TodoStatus.IN_PROGRESS)))
        assertEquals(1, store.getTodos(1L).size)
        closeable.close()
    }
}
