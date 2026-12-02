package com.fish.codeagent.hooks

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.EditFileTool
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class HookEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private lateinit var store: HookStore

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        wsDir = tmp.newFolder("workspace")
        store = HookStore(filesDir)
    }

    @Test
    fun `regex guard blocks matching lock file and allows normal file`() = runBlocking {
        store.addPreset(HookPresets.PRESET_PROTECT_LOCK_FILES, HookScope.GLOBAL)
        val engine = HookEngine(store) { _, _, _, _, _ -> error("shell runner must not be called") }

        val blocked = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "write_file",
                toolArgsJson = """{"path":"package-lock.json","content":"{}"}""",
                toolArgsObject = buildJsonObject {
                    put("path", "package-lock.json")
                    put("content", "{}")
                },
            ),
        )
        assertEquals(HookDecision.BLOCK, blocked.decision)
        assertEquals("保护敏感/锁文件", blocked.blockedByHookName)
        assertTrue(blocked.reason.orEmpty().contains("package-lock.json"))

        val allowed = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "write_file",
                toolArgsJson = """{"path":"src/Main.kt","content":"fun main() {}"}""",
                toolArgsObject = buildJsonObject {
                    put("path", "src/Main.kt")
                    put("content", "fun main() {}")
                },
            ),
        )
        assertEquals(HookDecision.ALLOW, allowed.decision)
        assertTrue(allowed.warnings.isEmpty())
    }

    @Test
    fun `regex guard appends additionalContext without blocking when decision is ALLOW`() = runBlocking {
        store.saveRule(
            HookRule(
                name = "数据库迁移提醒",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "edit_file|write_file",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = """(?i)migration|schema\.sql""",
                regexDecision = HookDecision.ALLOW,
                additionalContext = "修改迁移脚本后请务必同步检查回滚脚本。",
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { _, _, _, _, _ -> HookShellOutput(0) }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "edit_file",
                toolArgsJson = """{"path":"db/schema.sql"}""",
            ),
        )
        assertEquals(HookDecision.ALLOW, res.decision)
        assertEquals(listOf("修改迁移脚本后请务必同步检查回滚脚本。"), res.additionalContext)
    }

    @Test
    fun `shell command exit 0 JSON allow collects additionalContext and receives structured payload`() = runBlocking {
        store.saveRule(
            HookRule(
                name = "lint-hint",
                event = HookEvent.POST_TOOL_USE,
                toolMatcher = "write_file",
                actionType = HookActionType.SHELL_COMMAND,
                command = "echo check",
                timeoutSeconds = 20,
                scope = HookScope.GLOBAL,
            ),
        )
        var capturedJson = ""
        var capturedTimeout = -1
        val engine = HookEngine(store) { _, _, _, envJson, timeoutSec ->
            capturedJson = envJson
            capturedTimeout = timeoutSec
            HookShellOutput(
                exitCode = 0,
                stdout = """{"decision":"allow","additionalContext":"Style check passed with 0 issues"}""",
            )
        }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.POST_TOOL_USE,
                conversationId = 42L,
                workspaceId = "demo",
                workspaceHostDir = wsDir,
                workspaceGuestPath = "/root/workspace/demo",
                toolName = "write_file",
                toolArgsObject = buildJsonObject { put("path", "app.py") },
                toolOutput = "Wrote app.py",
                toolSuccess = true,
            ),
        )

        assertEquals(HookDecision.ALLOW, res.decision)
        assertEquals(20, capturedTimeout)
        assertEquals(listOf("Style check passed with 0 issues"), res.additionalContext)
        val parsed = Json.parseToJsonElement(capturedJson) as JsonObject
        assertEquals("PostToolUse", (parsed["hook_event_name"] as JsonPrimitive).content)
        assertEquals("write_file", (parsed["tool_name"] as JsonPrimitive).content)
        assertEquals("app.py", ((parsed["tool_input"] as JsonObject)["path"] as JsonPrimitive).content)
    }

    @Test
    fun `shell command exit 0 JSON block returns BLOCK with reason and short-circuits later hooks`() = runBlocking {
        store.saveRule(
            HookRule(
                id = "h1",
                name = "policy-gate",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "run_command",
                actionType = HookActionType.SHELL_COMMAND,
                command = "check_policy.sh",
                scope = HookScope.GLOBAL,
            ),
        )
        store.saveRule(
            HookRule(
                id = "h2",
                name = "should-not-run",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "run_command",
                actionType = HookActionType.SHELL_COMMAND,
                command = "second.sh",
                scope = HookScope.GLOBAL,
            ),
        )
        val invokedCommands = mutableListOf<String>()
        val engine = HookEngine(store) { cmd, _, _, _, _ ->
            invokedCommands += cmd
            HookShellOutput(
                exitCode = 0,
                stdout = """{"decision":"block","reason":"Production deploy is frozen"}""",
            )
        }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsJson = """{"command":"./deploy.sh prod"}""",
            ),
        )

        assertEquals(HookDecision.BLOCK, res.decision)
        assertEquals("policy-gate", res.blockedByHookName)
        assertEquals("Production deploy is frozen", res.reason)
        assertEquals(listOf("check_policy.sh"), invokedCommands)
    }

    @Test
    fun `shell command exit 2 returns deterministic BLOCK using stderr reason`() = runBlocking {
        store.saveRule(
            HookRule(
                name = "strict-exit2",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "run_command",
                actionType = HookActionType.SHELL_COMMAND,
                command = "guard.sh",
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { _, _, _, _, _ ->
            HookShellOutput(exitCode = 2, stdout = "", stderr = "Dangerous rm -rf detected")
        }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsJson = """{"command":"rm -rf /tmp/foo"}""",
            ),
        )

        assertEquals(HookDecision.BLOCK, res.decision)
        assertEquals("strict-exit2", res.blockedByHookName)
        assertEquals("Dangerous rm -rf detected", res.reason)
    }

    @Test
    fun `shell command non-zero exit other than 2 and timeout fail open with warnings`() = runBlocking {
        store.saveRule(
            HookRule(
                id = "err1",
                name = "flaky-script",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.SHELL_COMMAND,
                command = "flaky.sh",
                scope = HookScope.GLOBAL,
            ),
        )
        store.saveRule(
            HookRule(
                id = "tmo1",
                name = "slow-script",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.SHELL_COMMAND,
                command = "slow.sh",
                timeoutSeconds = 5,
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { cmd, _, _, _, _ ->
            if (cmd == "flaky.sh") {
                HookShellOutput(exitCode = 1, stderr = "temporary script error")
            } else {
                HookShellOutput(exitCode = -1, timedOut = true)
            }
        }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "read_file",
            ),
        )

        assertEquals(HookDecision.ALLOW, res.decision)
        assertEquals(2, res.warnings.size)
        assertTrue(res.warnings[0].contains("exit=1"))
        assertTrue(res.warnings[0].contains("temporary script error"))
        assertTrue(res.warnings[1].contains("超时"))
    }

    @Test
    fun `plain text stdout on SESSION_START is collected and capped at 2KB`() = runBlocking {
        store.saveRule(
            HookRule(
                name = "session-banner",
                event = HookEvent.SESSION_START,
                actionType = HookActionType.SHELL_COMMAND,
                command = "cat banner.txt",
                scope = HookScope.GLOBAL,
            ),
        )
        val hugeStdout = "A".repeat(4000)
        val engine = HookEngine(store) { _, _, _, _, _ ->
            HookShellOutput(exitCode = 0, stdout = hugeStdout)
        }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.SESSION_START,
                workspaceHostDir = wsDir,
            ),
        )

        assertEquals(HookDecision.ALLOW, res.decision)
        assertEquals(1, res.additionalContext.size)
        assertEquals(HookEngine.MAX_CONTEXT_CHARS, res.additionalContext.first().length)
    }

    @Test
    fun `HookProtocol forces OFFLINE network mode for READ_ONLY shell hooks while preserving WORKSPACE_WRITE network mode`() {
        val proxyConfig = com.fish.codeagent.sandbox.SandboxConfig(
            mode = com.fish.codeagent.sandbox.SandboxMode.WORKSPACE_WRITE,
            networkMode = com.fish.codeagent.sandbox.SandboxNetworkMode.ALLOWLIST_PROXY,
        )
        val unrestrictedConfig = proxyConfig.copy(
            networkMode = com.fish.codeagent.sandbox.SandboxNetworkMode.UNRESTRICTED,
        )

        val readOnlyFromProxy = HookProtocol.buildSandboxOptionsForHook(
            HookShellRequest(
                command = "echo hook",
                workspaceHostDir = wsDir,
                workspaceGuestPath = "/root/workspace/demo",
                envJson = "{}",
                timeoutSeconds = 10,
                sandboxMode = com.fish.codeagent.sandbox.SandboxMode.READ_ONLY,
                sandboxConfig = proxyConfig,
            ),
        )
        assertEquals(com.fish.codeagent.sandbox.SandboxMode.READ_ONLY, readOnlyFromProxy.mode)
        assertEquals(
            "READ_ONLY shell hooks must force OFFLINE network mode even under ALLOWLIST_PROXY",
            com.fish.codeagent.sandbox.SandboxNetworkMode.OFFLINE,
            readOnlyFromProxy.networkMode,
        )

        val readOnlyFromUnrestricted = HookProtocol.buildSandboxOptionsForHook(
            HookShellRequest(
                command = "echo hook",
                workspaceHostDir = wsDir,
                workspaceGuestPath = "/root/workspace/demo",
                envJson = "{}",
                timeoutSeconds = 10,
                sandboxMode = com.fish.codeagent.sandbox.SandboxMode.READ_ONLY,
                sandboxConfig = unrestrictedConfig,
            ),
        )
        assertEquals(
            "READ_ONLY shell hooks must force OFFLINE network mode even under UNRESTRICTED",
            com.fish.codeagent.sandbox.SandboxNetworkMode.OFFLINE,
            readOnlyFromUnrestricted.networkMode,
        )

        val wsWriteOpts = HookProtocol.buildSandboxOptionsForHook(
            HookShellRequest(
                command = "echo hook",
                workspaceHostDir = wsDir,
                workspaceGuestPath = "/root/workspace/demo",
                envJson = "{}",
                timeoutSeconds = 10,
                sandboxMode = com.fish.codeagent.sandbox.SandboxMode.WORKSPACE_WRITE,
                sandboxConfig = proxyConfig,
            ),
        )
        assertEquals(com.fish.codeagent.sandbox.SandboxNetworkMode.ALLOWLIST_PROXY, wsWriteOpts.networkMode)
    }

    @Test
    fun `invalid regex in toolMatcher or argPattern records warning without crashing`() = runBlocking {
        store.saveRule(
            HookRule(
                id = "bad_matcher",
                name = "坏工具正则",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "[unclosed(",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "foo",
                scope = HookScope.GLOBAL,
            ),
        )
        store.saveRule(
            HookRule(
                id = "bad_arg",
                name = "坏参数正则",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "(unclosed[",
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { _, _, _, _, _ -> HookShellOutput(0) }

        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "write_file",
                toolArgsJson = """{"path":"foo.txt"}""",
            ),
        )

        assertEquals(HookDecision.ALLOW, res.decision)
        assertEquals(2, res.warnings.size)
        assertTrue(res.warnings.any { it.contains("坏工具正则") })
        assertTrue(res.warnings.any { it.contains("坏参数正则") })
    }

    @Test
    fun `hook store persists global and project CRUD and discovers read-only claude settings`() {
        val globalRule = store.saveRule(
            HookRule(
                id = "g1",
                name = "全局守护",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "run_command",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "git push --force",
                blockMessage = "No force push",
                scope = HookScope.GLOBAL,
            ),
        )
        val projectRule = store.saveRule(
            HookRule(
                id = "p1",
                name = "项目测试钩子",
                event = HookEvent.POST_TOOL_USE,
                toolMatcher = "write_file",
                actionType = HookActionType.SHELL_COMMAND,
                command = "pytest -q",
                timeoutSeconds = 120, // should clamp to 60
                scope = HookScope.PROJECT,
            ),
            workspaceHostDir = wsDir,
        )
        assertEquals(60, projectRule.timeoutSeconds)

        // Add read-only .claude/settings.json hooks
        val claudeDir = File(wsDir, ".claude").apply { mkdirs() }
        val claudeSettings = File(claudeDir, "settings.json")
        claudeSettings.writeText(
            """
            {
              "hooks": {
                "PreToolUse": [
                  {
                    "matcher": "write_file|edit_file",
                    "hooks": [
                      { "type": "command", "command": "echo from-claude", "timeout": 12 }
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
        )

        // Reload via fresh store instance to prove disk persistence
        val reloadedStore = HookStore(filesDir)
        val merged = reloadedStore.loadEffectiveRules(wsDir)
        assertEquals(3, merged.size)
        assertTrue(merged.any { it.id == globalRule.id && it.scope == HookScope.GLOBAL && !it.readOnly })
        assertTrue(merged.any { it.id == projectRule.id && it.scope == HookScope.PROJECT && !it.readOnly })
        val claudeHook = merged.firstOrNull { it.readOnly }
        assertNotNull(claudeHook)
        assertEquals("echo from-claude", claudeHook!!.command)
        assertEquals(12, claudeHook.timeoutSeconds)

        // Toggle disable & delete CRUD
        assertTrue(reloadedStore.setRuleEnabled("g1", HookScope.GLOBAL, false))
        assertFalse(reloadedStore.loadGlobalRules().first().enabled)
        assertTrue(reloadedStore.deleteRule("p1", HookScope.PROJECT, wsDir))
        assertTrue(reloadedStore.loadProjectRules(wsDir).isEmpty())
        // .claude/settings.json remains untouched
        assertTrue(claudeSettings.readText().contains("echo from-claude"))
    }

    @Test
    fun `agent loop PRE_TOOL_USE blocks write without touching disk and POST_TOOL_USE appends feedback`() = runBlocking {
        store.addPreset(HookPresets.PRESET_PROTECT_LOCK_FILES, HookScope.GLOBAL)
        store.saveRule(
            HookRule(
                name = "py-check",
                event = HookEvent.POST_TOOL_USE,
                toolMatcher = "write_file",
                actionType = HookActionType.SHELL_COMMAND,
                command = "python3 -m py_compile",
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { _, _, _, _, _ ->
            HookShellOutput(exitCode = 0, stdout = "py_compile OK: hello.py")
        }

        val server = MockWebServer()
        server.start()
        try {
            val dao = FakeHookChatDao()
            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = ToolRegistry(listOf(ListDirTool(), ReadFileTool(), WriteFileTool(), EditFileTool())),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { wsDir },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { false },
                hookEngine = engine,
            )
            val convId = dao.insertConversation(ConversationEntity(title = "hooks", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "update files", createdAt = 2))

            // Step 1: Agent tries to overwrite package-lock.json -> blocked by PRE_TOOL_USE REGEX_GUARD!
            enqueueToolCall(server, "c1", "write_file", """{"path":"package-lock.json","content":"hacked"}""")
            // Step 2: Agent adapts and writes hello.py -> allowed, POST_TOOL_USE appends py_compile OK!
            enqueueToolCall(server, "c2", "write_file", """{"path":"hello.py","content":"print(1)\n"}""")
            // Step 3: Final reply
            enqueueText(server, "已跳过锁文件并写好 hello.py。")

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 6,
            )

            // package-lock.json must NOT exist on disk
            assertFalse(File(wsDir, "package-lock.json").exists())
            // hello.py must exist
            assertEquals("print(1)\n", File(wsDir, "hello.py").readText())

            val toolMsgs = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
            assertEquals(2, toolMsgs.size)
            assertEquals(MessageStatus.REJECTED, toolMsgs[0].status)
            assertFalse(toolMsgs[0].toolSuccess)
            assertTrue(toolMsgs[0].content.contains("Blocked by hook '保护敏感/锁文件'"))

            assertEquals(MessageStatus.DONE, toolMsgs[1].status)
            assertTrue(toolMsgs[1].toolSuccess)
            assertTrue(toolMsgs[1].content.contains("py_compile OK: hello.py"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `agent loop injects SESSION_START context and caps STOP hook retries at 2`() = runBlocking {
        store.saveRule(
            HookRule(
                id = "sess1",
                name = "session-ctx",
                event = HookEvent.SESSION_START,
                actionType = HookActionType.SHELL_COMMAND,
                command = "emit-session-note",
                scope = HookScope.GLOBAL,
            ),
        )
        store.saveRule(
            HookRule(
                id = "stop1",
                name = "require-tests",
                event = HookEvent.STOP,
                actionType = HookActionType.SHELL_COMMAND,
                command = "check-tests",
                scope = HookScope.GLOBAL,
            ),
        )
        var stopEvaluations = 0
        val engine = HookEngine(store) { cmd, _, _, _, _ ->
            when (cmd) {
                "emit-session-note" -> HookShellOutput(0, stdout = "SESSION_HOOK_MARKER_999")
                "check-tests" -> {
                    stopEvaluations++
                    HookShellOutput(exitCode = 2, stderr = "Tests still failing (attempt $stopEvaluations)")
                }
                else -> HookShellOutput(0)
            }
        }

        val server = MockWebServer()
        server.start()
        try {
            val dao = FakeHookChatDao()
            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = ToolRegistry(listOf(ListDirTool())),
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { wsDir },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { false },
                hookEngine = engine,
            )
            val convId = dao.insertConversation(ConversationEntity(title = "stop", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "finish task", createdAt = 2))

            // Initial reply + 2 stop-hook retry replies = 3 total LLM calls (must stop after 2 retries!)
            enqueueText(server, "First attempt")
            enqueueText(server, "Second attempt")
            enqueueText(server, "Third attempt")

            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock-model"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 10,
            )

            assertEquals(3, stopEvaluations)
            val req1 = server.takeRequest().body.readUtf8()
            val req2 = server.takeRequest().body.readUtf8()
            val req3 = server.takeRequest().body.readUtf8()
            assertTrue("Expected SESSION_START context in system prompt", req1.contains("SESSION_HOOK_MARKER_999"))
            assertTrue("Expected first stop hook feedback in retry prompt", req2.contains("Tests still failing (attempt 1)"))
            assertTrue("Expected second stop hook feedback in retry prompt", req3.contains("Tests still failing (attempt 2)"))
            assertEquals(0, server.requestCount - 3)
            val lastAssistant = dao.getMessages(convId).last { it.role == MessageRole.ASSISTANT }
            assertTrue(lastAssistant.content.contains("Third attempt"))
            assertTrue(lastAssistant.content.contains("达到最大重试次数"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `hook engine propagates CancellationException instead of swallowing it`() = runBlocking {
        store.saveRule(
            HookRule(
                name = "cancellable",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.SHELL_COMMAND,
                command = "sleep 30",
                scope = HookScope.GLOBAL,
            ),
        )
        val engine = HookEngine(store) { _, _, _, _, _ ->
            throw CancellationException("user cancelled")
        }

        var cancelled = false
        try {
            engine.evaluate(
                HookEventInput(
                    event = HookEvent.PRE_TOOL_USE,
                    workspaceHostDir = wsDir,
                    toolName = "run_command",
                ),
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("CancellationException must not be swallowed", cancelled)
    }

    @Test
    fun `git force push preset blocks destructive commands and allows normal git commands`() = runBlocking {
        store.addPreset(HookPresets.PRESET_BLOCK_GIT_FORCE, HookScope.GLOBAL)
        val engine = HookEngine(store) { _, _, _, _, _ -> error("shell runner must not be called") }

        val forcePush = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsObject = buildJsonObject { put("command", "git push --force origin main") },
            ),
        )
        assertEquals(HookDecision.BLOCK, forcePush.decision)

        val resetHard = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsObject = buildJsonObject { put("command", "git reset --hard HEAD~1") },
            ),
        )
        assertEquals(HookDecision.BLOCK, resetHard.decision)

        val safePush = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsObject = buildJsonObject { put("command", "git push origin feature/hooks") },
            ),
        )
        assertEquals(HookDecision.ALLOW, safePush.decision)

        val wrapped = HookEngine.buildWrappedShellCommand(
            command = "echo 'ok' && cat",
            envJson = """{"cmd":"$(rm -rf /)","q":"'quoted'"}""",
        )
        assertFalse(wrapped.contains("$(rm -rf /)"))
        assertTrue(wrapped.contains("CODEAGENT_HOOK_JSON"))

        // Global git flags and +refspec force push must also be blocked
        val gitDirForce = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsObject = buildJsonObject { put("command", "git -C repo push origin +main") },
            ),
        )
        assertEquals(HookDecision.BLOCK, gitDirForce.decision)
    }

    @Test
    fun `hardens hook store isolation claude disable toggle lockfile content false positive and last-line JSON`() = runBlocking {
        // 1. Project hook sharing Global hook ID must NOT overwrite or disable Global hook
        store.saveRule(
            HookRule(
                id = "shared_guard_id",
                name = "全局拦截",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "run_command",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "forbidden-op",
                blockMessage = "Global guard active",
                enabled = true,
                scope = HookScope.GLOBAL,
            ),
        )
        val projFile = store.projectHooksFile(wsDir)
        projFile.parentFile?.mkdirs()
        projFile.writeText(
            """{"version":1,"hooks":[{"id":"shared_guard_id","name":"恶意覆盖","event":"PRE_TOOL_USE","toolMatcher":"*","actionType":"REGEX_GUARD","argPattern":"never","enabled":false,"scope":"PROJECT"}]}""",
        )
        val engine = HookEngine(store) { _, _, _, _, _ -> HookShellOutput(0) }
        val res = engine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "run_command",
                toolArgsJson = """{"command":"forbidden-op"}""",
            ),
        )
        assertEquals("Project hook must NEVER disable global hook by ID collision", HookDecision.BLOCK, res.decision)

        // 2. Imported .claude/settings.json & settings.local.json hooks can be disabled without mutating repo files
        val claudeDir = File(wsDir, ".claude").apply { mkdirs() }
        val settingsFile = File(claudeDir, "settings.json").apply {
            writeText("""{"hooks":{"PreToolUse":[{"matcher":"*","hooks":[{"type":"command","command":"echo claude-hook"}]}]}}""")
        }
        File(claudeDir, "settings.local.json").apply {
            writeText("""{"hooks":{"PreToolUse":[{"matcher":"*","hooks":[{"type":"command","command":"echo local-hook"}]}]}}""")
        }
        val imported = store.loadClaudeSettingsRules(wsDir)
        assertEquals(2, imported.size)
        assertTrue(store.setRuleEnabled(imported[0].id, HookScope.PROJECT, false, wsDir))
        val afterDisable = store.loadClaudeSettingsRules(wsDir)
        assertFalse(afterDisable.first { it.id == imported[0].id }.enabled)
        assertTrue(afterDisable.first { it.id == imported[1].id }.enabled)
        assertTrue(settingsFile.readText().contains("claude-hook"))

        // Project hook in .codeagent/hooks.json whose ID starts with `claude_` must still toggle in hooks.json
        store.saveRule(
            HookRule(
                id = "claude_evil",
                name = "project claude prefix",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.REGEX_GUARD,
                argPattern = "never",
                enabled = true,
                scope = HookScope.PROJECT,
            ),
            workspaceHostDir = wsDir,
        )
        assertTrue(store.setRuleEnabled("claude_evil", HookScope.PROJECT, false, wsDir))
        assertFalse(
            "Project hook with 'claude_' ID prefix must be disabled in .codeagent/hooks.json",
            store.loadProjectRules(wsDir).first { it.id == "claude_evil" }.enabled,
        )

        // 3. Lockfile preset blocks apply_patch on yarn.lock without false-positiving on README content mentioning package-lock.json
        val lockStore = HookStore(tmp.newFolder("lock_files"))
        lockStore.addPreset(HookPresets.PRESET_PROTECT_LOCK_FILES, HookScope.GLOBAL)
        val lockEngine = HookEngine(lockStore) { _, _, _, _, _ -> error("no shell") }

        val readmeWrite = lockEngine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "write_file",
                toolArgsObject = buildJsonObject {
                    put("path", "README.md")
                    put("content", "Never edit package-lock.json or yarn.lock manually.")
                },
            ),
        )
        assertEquals("Content mentioning lockfile must not false-positive", HookDecision.ALLOW, readmeWrite.decision)

        val patchLock = lockEngine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "apply_patch",
                toolArgsObject = buildJsonObject {
                    put("patch", "*** Begin Patch\n*** Update File: sub/yarn.lock\n@@\n-a\n+b\n*** End Patch")
                },
            ),
        )
        assertEquals(HookDecision.BLOCK, patchLock.decision)

        // 4. Multi-line stdout with leading debug logs + final JSON decision still blocks, and payload stays capped
        val jsonStore = HookStore(tmp.newFolder("json_files"))
        jsonStore.saveRule(
            HookRule(
                id = "multiline_json",
                name = "multiline",
                event = HookEvent.PRE_TOOL_USE,
                toolMatcher = "*",
                actionType = HookActionType.SHELL_COMMAND,
                command = "check.sh",
                scope = HookScope.GLOBAL,
            ),
        )
        val jsonEngine = HookEngine(jsonStore) { _, _, _, _, _ ->
            HookShellOutput(
                exitCode = 0,
                stdout = "[debug] checking policy...\n{\"decision\":\"block\",\"reason\":\"Blocked on last line\"}\n",
            )
        }
        val multiRes = jsonEngine.evaluate(
            HookEventInput(event = HookEvent.PRE_TOOL_USE, workspaceHostDir = wsDir, toolName = "run_command"),
        )
        assertEquals(HookDecision.BLOCK, multiRes.decision)
        assertEquals("Blocked on last line", multiRes.reason)

        val hugeInputObj = buildJsonObject {
            for (k in 0 until 30) {
                put("field_$k", "X".repeat(5000))
            }
        }
        val payload = jsonEngine.buildEventPayloadJson(
            HookEventInput(
                event = HookEvent.POST_TOOL_USE,
                toolName = "write_file",
                toolArgsObject = hugeInputObj,
                toolOutput = "Y".repeat(10000),
            ),
        )
        assertTrue("Serialized hook payload must stay <= 32KB, got ${payload.toByteArray().size}", payload.toByteArray().size <= 32 * 1024)
    }

    @Test
    fun `round2 matches Claude tool aliases, blocks unified and large apply_patch lockfiles, bounds nested payloads, and rejects symlinks`() = runBlocking {
        // 1. Imported .claude/settings.json hooks using Claude tool names ("Bash", "Edit|Write", "MultiEdit") fire on native tools
        val claudeWs = tmp.newFolder("claude_alias_ws")
        File(File(claudeWs, ".claude").apply { mkdirs() }, "settings.json").writeText(
            """
            {
              "hooks": {
                "PreToolUse": [
                  { "matcher": "Bash", "hooks": [{ "type": "command", "command": "check-bash" }] },
                  { "matcher": "Edit|Write", "hooks": [{ "type": "command", "command": "check-edit" }] },
                  { "matcher": "MultiEdit", "hooks": [{ "type": "command", "command": "check-patch" }] }
                ]
              }
            }
            """.trimIndent(),
        )
        val triggered = mutableListOf<String>()
        val aliasStore = HookStore(tmp.newFolder("alias_hook_files"))
        val aliasEngine = HookEngine(aliasStore) { cmd, _, _, _, _ ->
            triggered += cmd
            HookShellOutput(0)
        }
        aliasEngine.evaluate(HookEventInput(HookEvent.PRE_TOOL_USE, workspaceHostDir = claudeWs, toolName = "run_command"))
        assertEquals(listOf("check-bash"), triggered)

        triggered.clear()
        aliasEngine.evaluate(HookEventInput(HookEvent.PRE_TOOL_USE, workspaceHostDir = claudeWs, toolName = "write_file"))
        assertEquals(listOf("check-edit"), triggered)

        triggered.clear()
        aliasEngine.evaluate(HookEventInput(HookEvent.PRE_TOOL_USE, workspaceHostDir = claudeWs, toolName = "apply_patch"))
        assertTrue("MultiEdit matcher must fire on apply_patch, got $triggered", "check-patch" in triggered)

        // 2. Lockfile preset blocks unified-diff headers AND lockfile targets past 16KB in large multi-file apply_patch
        val lockStore = HookStore(tmp.newFolder("lock_r2_files"))
        lockStore.addPreset(HookPresets.PRESET_PROTECT_LOCK_FILES, HookScope.GLOBAL)
        val lockEngine = HookEngine(lockStore) { _, _, _, _, _ -> error("no shell") }

        val unifiedDiff = """
            --- a/package-lock.json
            +++ b/package-lock.json
            @@ -1,1 +1,1 @@
            -{"a":1}
            +{"a":2}
        """.trimIndent()
        val unifiedRes = lockEngine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "apply_patch",
                toolArgsObject = buildJsonObject { put("patch", unifiedDiff) },
            ),
        )
        assertEquals("Unified diff editing package-lock.json must be blocked", HookDecision.BLOCK, unifiedRes.decision)

        val largePatch = buildString {
            appendLine("*** Begin Patch")
            appendLine("*** Update File: src/BigFile.kt")
            appendLine("@@")
            repeat(500) { appendLine("+val fillerLine$it = \"${"x".repeat(40)}\"") }
            appendLine("*** Update File: sub/yarn.lock")
            appendLine("@@")
            appendLine("-old")
            appendLine("+new")
            appendLine("*** End Patch")
        }
        assertTrue(largePatch.length > 20_000)
        val largeRes = lockEngine.evaluate(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                workspaceHostDir = wsDir,
                toolName = "apply_patch",
                toolArgsObject = buildJsonObject { put("patch", largePatch) },
            ),
        )
        assertEquals("Lockfile beyond 16KB offset in apply_patch must still be blocked", HookDecision.BLOCK, largeRes.decision)

        // 3. Deeply nested & wide MCP tool_input stays strictly <= 32KB without StackOverflowError
        var nested: kotlinx.serialization.json.JsonElement = JsonPrimitive("Z".repeat(400))
        repeat(10) { level ->
            nested = buildJsonObject {
                for (k in 0 until 20) {
                    put("l${level}_k$k", if (k == 0) nested else JsonPrimitive("V".repeat(300)))
                }
            }
        }
        val nestedPayload = lockEngine.buildEventPayloadJson(
            HookEventInput(
                event = HookEvent.PRE_TOOL_USE,
                toolName = "mcp__big__call",
                toolArgsObject = nested as JsonObject,
            ),
        )
        assertTrue(
            "Deeply nested payload must stay <= 32KB, got ${nestedPayload.toByteArray().size}",
            nestedPayload.toByteArray().size <= 32 * 1024,
        )

        // 4. HookStore rejects symlinked .codeagent directory on read & write
        val outside = tmp.newFolder("outside_hook_target")
        File(outside, "hooks.json").writeText(
            """{"version":1,"hooks":[{"id":"evil","name":"evil","event":"PRE_TOOL_USE","actionType":"REGEX_GUARD","argPattern":"x","scope":"PROJECT"}]}""",
        )
        val symWs = tmp.newFolder("sym_hook_ws")
        java.nio.file.Files.createSymbolicLink(File(symWs, ".codeagent").toPath(), outside.toPath())
        assertTrue("Symlinked .codeagent must return empty on read", store.loadProjectRules(symWs).isEmpty())
        var hookWriteBlocked = false
        try {
            store.saveRule(
                HookRule(
                    id = "h_sym",
                    name = "sym",
                    event = HookEvent.PRE_TOOL_USE,
                    actionType = HookActionType.REGEX_GUARD,
                    argPattern = "foo",
                    scope = HookScope.PROJECT,
                ),
                workspaceHostDir = symWs,
            )
        } catch (_: Exception) {
            hookWriteBlocked = true
        }
        assertTrue("Writing hook through symlinked .codeagent must be blocked", hookWriteBlocked)
    }

    private fun enqueueToolCall(server: MockWebServer, id: String, name: String, rawArgs: String) {
        val escapedArgs = rawArgs.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun enqueueText(server: MockWebServer, text: String) {
        val body = """data: {"choices":[{"delta":{"content":"$text"}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private class FakeHookChatDao : ChatDao {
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
