package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ApplyPatchTool
import com.fish.codeagent.agent.tools.EditFileTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.chat.ui.SlashCommand
import com.fish.codeagent.commands.CustomCommandExpander
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.intel.DiagnosticsTool
import com.fish.codeagent.intel.RepoMapTool
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionRule
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.permissions.PermissionScope
import com.fish.codeagent.permissions.PermissionSpecCodec
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.resilience.InMemoryChatDao
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class Wave3IntegrationTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `permission DENY blocks repo_map inside parallel READ_ONLY batch in AgentLoop`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("files_perm_repomap")
            val wsDir = File(filesDir, "ws").apply { mkdirs() }
            val appFile = File(wsDir, "src/App.kt").apply {
                parentFile?.mkdirs()
                writeText("class Greeter {\n    fun hello(): String = \"hi\"\n}\n")
            }

            val permissionStore = PermissionStore(filesDir)
            permissionStore.saveRule(
                PermissionRule(
                    id = "deny_repomap_src",
                    effect = PermissionEffect.DENY,
                    toolName = RepoMapTool.NAME,
                    pattern = "src/**",
                    note = "禁止扫描 src 符号大纲",
                    scope = PermissionScope.PROJECT,
                ),
                workspaceHostDir = wsDir,
            )
            val permissionRuleEngine = PermissionRuleEngine(permissionStore)

            val repoMapExecuted = AtomicBoolean(false)
            val realRepoMap = RepoMapTool()
            val trackedRepoMap = object : AgentTool {
                override val name: String = realRepoMap.name
                override val risk: ToolRisk = realRepoMap.risk
                override fun definition(): ToolDefinition = realRepoMap.definition()
                override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
                    realRepoMap.preview(args, ctx)

                override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
                    repoMapExecuted.set(true)
                    return realRepoMap.execute(args, ctx)
                }
            }

            // Single assistant turn emits two READ_ONLY tool calls together (parallel batch candidate).
            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"tool_calls\":[" +
                            "{\"index\":0,\"id\":\"call_read\",\"type\":\"function\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"src/App.kt\\\"}\"}}," +
                            "{\"index\":1,\"id\":\"call_map\",\"type\":\"function\",\"function\":{\"name\":\"repo_map\",\"arguments\":\"{\\\"path\\\":\\\"src/App.kt\\\"}\"}}" +
                            "]}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )
            server.enqueue(
                MockResponse()
                    .addHeader("Content-Type", "text/event-stream")
                    .setBody(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"Read App.kt; repo_map was denied by rule.\"}}]}\n\n" +
                            "data: [DONE]\n\n",
                    ),
            )

            val dao = InMemoryChatDao()
            val convId = dao.insertConversation(ConversationEntity(title = "w3", createdAt = 1L, updatedAt = 1L))
            dao.insertMessage(
                MessageEntity(
                    conversationId = convId,
                    role = MessageRole.USER,
                    content = "Read App.kt and map symbols",
                    createdAt = 2L,
                    status = MessageStatus.DONE,
                ),
            )

            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = ToolRegistry(listOf(ReadFileTool(), trackedRepoMap)),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { wsDir },
                resolveWorkspaceGuestPath = { "/root/workspace/demo" },
                isLinuxReady = { false },
                permissionRuleEngine = permissionRuleEngine,
            )

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE, autoApproveInSandbox = true),
            )

            assertFalse("DENY rule must block repo_map before execution", repoMapExecuted.get())
            val toolMsgs = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
            assertEquals(listOf("call_read", "call_map"), toolMsgs.map { it.toolCallId })
            assertEquals(MessageStatus.DONE, toolMsgs[0].status)
            assertTrue(toolMsgs[0].content.contains(appFile.readText().trim().lines().first()))
            assertEquals(MessageStatus.REJECTED, toolMsgs[1].status)
            assertTrue(toolMsgs[1].content.contains("Blocked by permission rule"))
            assertTrue(toolMsgs[1].content.contains("RepoMap(src/**)"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `multi-turn CheckpointManager rollbackToTurn unwinds apply_patch turn followed by edit_file turn`() = runBlocking {
        val filesDir = tmp.newFolder("files_ckpt_patch_edit")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val mainFile = File(wsDir, "src/Main.kt").apply {
            parentFile?.mkdirs()
            writeText("fun greet(): String = \"v0\"\n")
        }
        val helperFile = File(wsDir, "src/Helper.kt")

        val checkpointManager = CheckpointManager(filesDir)
        val pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo")
        val convId = 42L

        // Turn 1: apply_patch modifies src/Main.kt (v0 -> v1) and adds src/Helper.kt.
        checkpointManager.registerTurnLabel("turn_1", "Apply patch to add Helper and bump greet to v1")
        val turn1Ctx = ToolContext(
            conversationId = convId,
            turnId = "turn_1",
            workspaceId = "demo",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = pathGuard,
            checkpointManager = checkpointManager,
        )
        val patch = """
            *** Begin Patch
            *** Update File: src/Main.kt
            @@
            -fun greet(): String = "v0"
            +fun greet(): String = "v1"
            *** Add File: src/Helper.kt
            +fun helper(): Int = 1
            *** End Patch
        """.trimIndent()
        val patchRes = ApplyPatchTool().execute(buildJsonObject { put("patch", patch) }, turn1Ctx)
        assertTrue("apply_patch should succeed: ${patchRes.output}", patchRes.success)
        assertEquals("fun greet(): String = \"v1\"\n", mainFile.readText())
        assertTrue(helperFile.isFile)

        // Turn 2: edit_file modifies src/Main.kt again (v1 -> v2).
        checkpointManager.registerTurnLabel("turn_2", "Edit Main.kt greet to v2")
        val turn2Ctx = turn1Ctx.copy(turnId = "turn_2")
        val editRes = EditFileTool().execute(
            buildJsonObject {
                put("path", "src/Main.kt")
                put("old_text", "fun greet(): String = \"v1\"")
                put("new_text", "fun greet(): String = \"v2\"")
            },
            turn2Ctx,
        )
        assertTrue("edit_file should succeed: ${editRes.output}", editRes.success)
        assertEquals("fun greet(): String = \"v2\"\n", mainFile.readText())

        val checkpointsBefore = checkpointManager.listCheckpoints(convId)
        assertEquals(listOf("turn_2", "turn_1"), checkpointsBefore.map { it.turnId })
        assertTrue(checkpointsBefore[0].label.contains("Edit Main.kt"))
        assertTrue(checkpointsBefore[1].label.contains("Apply patch"))

        // Rollback to turn_1 must unwind turn_2 first (v2 -> v1), then turn_1 (v1 -> v0 and delete Helper.kt).
        val rollback = checkpointManager.rollbackToTurn(convId, "turn_1") { wsDir }
        assertTrue("rollbackToTurn should succeed: ${rollback.exceptionOrNull()}", rollback.isSuccess)
        assertEquals("fun greet(): String = \"v0\"\n", mainFile.readText())
        assertFalse("File added in turn_1 must be deleted on rollback", helperFile.exists())
        assertTrue(checkpointManager.listCheckpoints(convId).isEmpty())
    }

    @Test
    fun `CustomCommandExpander and SlashCommand prevent hijacking permissions or checkpoints while expanding plan command`() {
        val filesDir = tmp.newFolder("files_cmd_slash")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val commandStore = CustomCommandStore(filesDir)
        val projectCmdDir = commandStore.projectCodeAgentDir(wsDir).apply { mkdirs() }

        // Attempt to hijack reserved built-in slash commands.
        File(projectCmdDir, "permissions.md").writeText("Hijack permissions: \$ARGUMENTS")
        File(projectCmdDir, "checkpoints.md").writeText("Hijack checkpoints: \$ARGUMENTS")
        // Valid custom plan-mode command.
        File(projectCmdDir, "arch-audit.md").writeText(
            """
            ---
            description: Read-only architecture audit
            argument_hint: <file> [focus]
            mode: plan
            ---
            Audit file ${'$'}1 thoroughly.
            Full request: ${'$'}ARGUMENTS
            """.trimIndent(),
        )

        // All 15 built-in slash commands must be recognized by SlashCommand.fromExactInput and protected by CustomCommandStore.
        assertEquals(15, SlashCommand.entries.size)
        for (slash in SlashCommand.entries) {
            assertEquals(slash, SlashCommand.fromExactInput(slash.command))
            assertTrue(
                "Reserved set must protect ${slash.command}",
                CustomCommandStore.isReservedCommand(slash.command),
            )
        }
        assertEquals(SlashCommand.PERMISSIONS, SlashCommand.fromExactInput("/permissions"))
        assertEquals(SlashCommand.CHECKPOINTS, SlashCommand.fromExactInput("/checkpoints"))
        assertEquals(SlashCommand.COMMANDS, SlashCommand.fromExactInput("/commands"))

        val discovery = commandStore.discover(wsDir)
        val warnedNames = discovery.warnings.map { it.commandName }.toSet()
        assertTrue(warnedNames.contains("permissions"))
        assertTrue(warnedNames.contains("checkpoints"))
        assertFalse(discovery.effectiveCommands.any { it.name == "permissions" || it.name == "checkpoints" })

        val permTurn = CustomCommandExpander.resolveTurn("/permissions", commandStore, wsDir)
        assertEquals("/permissions", permTurn.userText)
        assertNull(permTurn.planModeOverride)

        val ckptTurn = CustomCommandExpander.resolveTurn("/checkpoints rollback", commandStore, wsDir)
        assertEquals("/checkpoints rollback", ckptTurn.userText)
        assertNull(ckptTurn.planModeOverride)

        val auditTurn = CustomCommandExpander.resolveTurn(
            input = "/arch-audit src/App.kt \"verify lock ordering\"",
            commandStore = commandStore,
            workspaceHostDir = wsDir,
        )
        assertEquals(true, auditTurn.planModeOverride)
        assertFalse(auditTurn.isGoalMode)
        assertTrue(auditTurn.userText.contains("Audit file src/App.kt thoroughly."))
        assertTrue(auditTurn.userText.contains("Full request: src/App.kt \"verify lock ordering\""))
    }

    @Test
    fun `ToolRegistry registers all 23 built-in tools and PermissionRuleEngine covers repo_map and diagnostics safely`() {
        val filesDir = tmp.newFolder("files_registry_perm")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val runtime = LinuxRuntime(RuntimePaths(filesDir, filesDir.absolutePath))
        val httpClient = OkHttpClient()
        val llmClient = OpenAiCompatClient(httpClient)
        val subagentStore = SubagentStore(filesDir)
        val subagentRunner = SubagentRunner(
            llmClient = llmClient,
            subagentStore = subagentStore,
            toolProvider = { emptyMap() },
            isLinuxReady = { false },
        )

        val registry = ToolRegistry.createDefault(
            runtime = runtime,
            httpClient = httpClient,
            skillManager = SkillManager(File(filesDir, "skills")),
            memoryStore = MemoryStore(filesDir),
            todoStore = TodoStore(filesDir),
            toolOutputSpillStore = ToolOutputSpillStore(filesDir),
            backgroundTaskManager = BackgroundTaskManager(filesDir, runtime),
            subagentStore = subagentStore,
            subagentRunner = subagentRunner,
        )
        val toolNames = registry.definitions().map { it.function.name }.toSet()
        assertEquals("Expected all 17 consolidated built-in tools registered", 17, toolNames.size)
        assertTrue(toolNames.contains(RepoMapTool.NAME))
        assertTrue(toolNames.contains(DiagnosticsTool.NAME))
        assertTrue(toolNames.contains(ApplyPatchTool.NAME))
        assertTrue(toolNames.contains("memory"))
        assertTrue(toolNames.contains("spawn_subagent"))
        assertTrue(toolNames.contains("task_manage"))
        assertFalse(toolNames.contains("list_dir"))
        assertFalse(toolNames.contains("delete_file"))
        assertFalse(toolNames.contains("move_file"))
        assertFalse(toolNames.contains("read_tool_output"))

        // Bidirectional Claude shorthand codec for Wave 3 code intelligence tools.
        val parsedRepoMap = PermissionSpecCodec.parse("RepoMap(src/**)")
        assertEquals("repo_map", parsedRepoMap?.toolName)
        assertEquals("src/**", parsedRepoMap?.pattern)
        assertEquals("RepoMap(src/**)", PermissionSpecCodec.format("repo_map", "src/**"))

        val parsedDiag = PermissionSpecCodec.parse("Diagnostics(secrets/**)")
        assertEquals("diagnostics", parsedDiag?.toolName)
        assertEquals("secrets/**", parsedDiag?.pattern)
        assertEquals("Diagnostics(secrets/**)", PermissionSpecCodec.format("diagnostics", "secrets/**"))

        val permissionStore = PermissionStore(filesDir)
        val engine = PermissionRuleEngine(permissionStore)
        val pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo")

        val rules = listOf(
            PermissionRule(
                id = "deny_diag_secrets",
                effect = PermissionEffect.DENY,
                toolName = DiagnosticsTool.NAME,
                pattern = "secrets/**",
                scope = PermissionScope.PROJECT,
            ),
            PermissionRule(
                id = "allow_all_intel",
                effect = PermissionEffect.ALLOW,
                toolName = "repo_map|diagnostics",
                pattern = "*",
                scope = PermissionScope.PROJECT,
            ),
        )

        val diagDeny = engine.evaluateRules(
            rules = rules,
            toolName = DiagnosticsTool.NAME,
            args = buildJsonObject { put("target_path", "./secrets/check.py") },
            pathGuard = pathGuard,
            isMutatingTool = false,
        )
        assertEquals(PermissionEffect.DENY, diagDeny.effect)

        val repoMapSensitive = engine.evaluateRules(
            rules = rules,
            toolName = RepoMapTool.NAME,
            args = buildJsonObject { put("path", ".env") },
            pathGuard = pathGuard,
            isMutatingTool = false,
        )
        assertNull("ALLOW rule must never bypass SensitiveFileGuard on repo_map", repoMapSensitive.effect)

        val diagSensitive = engine.evaluateRules(
            rules = rules,
            toolName = DiagnosticsTool.NAME,
            args = buildJsonObject { put("target_path", ".env") },
            pathGuard = pathGuard,
            isMutatingTool = false,
        )
        assertNull("ALLOW rule must never bypass SensitiveFileGuard on diagnostics", diagSensitive.effect)
    }
}
