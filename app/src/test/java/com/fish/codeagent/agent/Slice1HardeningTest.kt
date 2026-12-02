package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ApplyPatchTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.RunCommandTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolFunctionCall
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.goal.TodoStatus
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.goal.TodoWriteTool
import com.fish.codeagent.goal.progressSummary
import com.fish.codeagent.hooks.HookActionType
import com.fish.codeagent.hooks.HookDecision
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookRule
import com.fish.codeagent.hooks.HookScope
import com.fish.codeagent.hooks.HookShellOutput
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.permissions.PermissionEffect
import com.fish.codeagent.permissions.PermissionRule
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.permissions.PermissionScope
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.ManagedProcessHandle
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.subagent.SubagentParser
import com.fish.codeagent.subagent.SubagentProfile
import com.fish.codeagent.subagent.SubagentRequest
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentScope
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.tasks.BackgroundTaskRecord
import com.fish.codeagent.tasks.ProcessStarter
import com.fish.codeagent.tasks.StartTaskRequest
import com.fish.codeagent.tasks.TaskManageTool
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class Slice1HardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `CheckpointManager blocks symlink overwrite and rejects path traversal in turnId`() = runBlocking {
        val filesDir = tmp.newFolder("cp_files")
        val ws = tmp.newFolder("cp_ws")
        val outside = tmp.newFolder("cp_outside")
        val outsideTarget = File(outside, "victim.txt").apply { writeText("ORIGINAL_OUTSIDE") }

        val cp = CheckpointManager(filesDir)
        val tracked = File(ws, "tracked.txt").apply { writeText("V1") }
        cp.snapshotBeforeWrite(1L, "turn_1", "demo", "tracked.txt", tracked)

        // Replace tracked.txt with a symlink pointing outside workspace before rollback
        tracked.delete()
        Files.createSymbolicLink(tracked.toPath(), outsideTarget.toPath())

        val rb = cp.rollbackLastTurn(1L) { ws }
        assertTrue("Rollback through symlink must fail", rb.isFailure)
        assertEquals("ORIGINAL_OUTSIDE", outsideTarget.readText())

        val badTurn = runCatching {
            cp.snapshotBeforeWrite(1L, "../escape", "demo", "a.txt", File(ws, "a.txt"))
        }
        assertTrue(badTurn.isFailure)
    }

    @Test
    fun `ContextCompactor propagates CancellationException and preserves trailing unanswered USER row`() = runBlocking {
        val dao = FakeDao()
        val convId = dao.insertConversation(ConversationEntity(title = "c", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "u1", createdAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.ASSISTANT, content = "a1", createdAt = 2))

        // findSafeCutBeforeId must never compact a preserved trailing USER row after orphan tool_calls
        val compactor = ContextCompactor(dao, OpenAiCompatClient(OkHttpClient()))
        val rows = listOf(
            MessageEntity(id = 1, conversationId = convId, role = MessageRole.ASSISTANT, content = "", toolCallsJson = "[{\"id\":\"c1\"}]", createdAt = 1),
            MessageEntity(id = 2, conversationId = convId, role = MessageRole.USER, content = "keep me", createdAt = 2),
        )
        assertNull(compactor.findSafeCutBeforeId(rows, keepRecent = 1))

        // CancellationException inside DAO must propagate instead of being wrapped in Result.failure
        val cancellingDao = object : FakeDao() {
            override suspend fun getConversation(id: Long): ConversationEntity? {
                throw CancellationException("user cancelled compaction")
            }
        }
        val cancelCompactor = ContextCompactor(cancellingDao, OpenAiCompatClient(OkHttpClient()))
        var cancelled = false
        try {
            cancelCompactor.compact(convId, LlmConfig("http://127.0.0.1:1/v1", "k", "m"))
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `ConversationHistoryBuilder rejects duplicate toolCallId masking missing sibling`() {
        val json = Json { encodeDefaults = true }
        val calls = listOf(
            ToolCallPayload("call_1", "function", ToolFunctionCall("read_file", "{}")),
            ToolCallPayload("call_2", "function", ToolFunctionCall("read_file", "{}")),
        )
        val rows = listOf(
            MessageEntity(id = 1, conversationId = 1, role = MessageRole.USER, content = "hi", createdAt = 1),
            MessageEntity(id = 2, conversationId = 1, role = MessageRole.ASSISTANT, content = "", toolCallsJson = json.encodeToString(calls), createdAt = 2),
            MessageEntity(id = 3, conversationId = 1, role = MessageRole.TOOL, content = "ok1", toolCallId = "call_1", toolName = "read_file", createdAt = 3),
            MessageEntity(id = 4, conversationId = 1, role = MessageRole.TOOL, content = "dup1", toolCallId = "call_1", toolName = "read_file", createdAt = 4),
        )
        val history = ConversationHistoryBuilder.buildHistory(rows)
        assertEquals(1, history.size)
        assertEquals("user", history[0].role)
    }

    @Test
    fun `AgentLoop persists ERROR message when reactive overflow compaction fails and excludes todo_write from parallel batch`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("loop_files")
            val ws = tmp.newFolder("loop_ws")
            val dao = FakeDao()
            val todoStore = TodoStore(filesDir)
            val convId = dao.insertConversation(ConversationEntity(title = "overflow", createdAt = 1, updatedAt = 1))
            dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "hello", createdAt = 2))

            // 1st call fails with context_length_exceeded; compaction fails because <2 active messages -> must persist ERROR row!
            server.enqueue(
                MockResponse()
                    .setResponseCode(400)
                    .setBody("""{"error":{"message":"This model's maximum context length is 8192 tokens","code":"context_length_exceeded"}}"""),
            )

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
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock"),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 3,
            )

            val errorRows = dao.getMessages(convId).filter { it.role == MessageRole.ASSISTANT && it.status == MessageStatus.ERROR }
            assertEquals("Error message must be persisted even after placeholder deletion", 1, errorRows.size)
            assertTrue(errorRows.single().content.contains("context length", ignoreCase = true))

            // Verify todo_write is NOT parallelizable even though risk == READ_ONLY
            val executor = AgentToolExecutor(
                dao = dao,
                checkpointManager = CheckpointManager(filesDir),
                guardianReviewer = com.fish.codeagent.review.GuardianReviewer(OpenAiCompatClient(OkHttpClient())),
                sessionAutoApproved = emptySet(),
                json = Json { ignoreUnknownKeys = true },
                state = MutableStateFlow(AgentRuntimeState()),
                onForegroundStatus = { _, _ -> },
                onAgentEvent = {},
            )
            val tools = mapOf("todo_write" to TodoWriteTool(todoStore), "read_file" to ReadFileTool())
            val todoCall = ToolCallPayload("t1", "function", ToolFunctionCall("todo_write", """{"todos":[]}"""))
            val readCall = ToolCallPayload("r1", "function", ToolFunctionCall("read_file", """{"path":"a.txt"}"""))
            assertFalse(executor.isParallelizableReadOnly(todoCall, tools))
            assertTrue(executor.isParallelizableReadOnly(readCall, tools))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `SubagentRunner enforces permission DENY, PreToolUse hook block, bans background commands, tracks apply_patch files and usage`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val filesDir = tmp.newFolder("sub_files")
            val ws = tmp.newFolder("sub_ws")
            File(ws, "target.txt").writeText("hello\n")

            val permStore = PermissionStore(filesDir)
            permStore.saveOrEnableRule(
                PermissionRule(
                    id = "deny_read",
                    scope = PermissionScope.GLOBAL,
                    effect = PermissionEffect.DENY,
                    toolName = "read_file",
                    pattern = "secret.txt",
                    note = "no reading secret",
                ),
            )
            val permEngine = PermissionRuleEngine(permStore)
            val hookStore = HookStore(filesDir)
            val hookEngine = HookEngine(hookStore) { _, _, _, _, _ ->
                HookShellOutput(exitCode = 0)
            }
            hookStore.saveRule(
                HookRule(
                    id = "pre_block",
                    name = "BlockBlocked",
                    event = HookEvent.PRE_TOOL_USE,
                    toolMatcher = "read_file",
                    actionType = HookActionType.REGEX_GUARD,
                    argPattern = "target\\.txt",
                    blockMessage = "Hook blocked read",
                    scope = HookScope.GLOBAL,
                    regexDecision = HookDecision.BLOCK,
                ),
            )
            val usageTracker = SessionUsageTracker()
            val runtime = LinuxRuntime(RuntimePaths(filesDir, File(filesDir, "native").path))
            val subStore = SubagentStore(filesDir)
            val runner = SubagentRunner(
                llmClient = OpenAiCompatClient(OkHttpClient()),
                subagentStore = subStore,
                toolProvider = {
                    mapOf(
                        "read_file" to ReadFileTool(),
                        "apply_patch" to ApplyPatchTool(),
                        "run_command" to RunCommandTool(runtime),
                    )
                },
                isLinuxReady = { true },
                permissionRuleEngine = permEngine,
                hookEngine = hookEngine,
                sessionUsageTracker = usageTracker,
            )

            // Step 1: coder tries denied read_file(secret.txt), hook-blocked read_file(target.txt),
            // background run_command, and valid apply_patch on target.txt
            val patchArg = "*** Begin Patch\n*** Update File: target.txt\n@@\n-hello\n+HELLO\n*** End Patch"
            val escapedPatch = patchArg.replace("\n", "\\n")
            val sseStep1 = buildString {
                append("""data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"secret.txt\"}"}}]}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"c2","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"target.txt\"}"}}]}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{"tool_calls":[{"index":2,"id":"c3","type":"function","function":{"name":"run_command","arguments":"{\"command\":\"sleep 10\",\"background\":true}"}}]}}]}""").append("\n\n")
                append("""data: {"choices":[{"delta":{"tool_calls":[{"index":3,"id":"c4","type":"function","function":{"name":"apply_patch","arguments":"{\"patch\":\"$escapedPatch\"}"}}]}}]}""").append("\n\n")
                append("""data: {"usage":{"prompt_tokens":120,"completion_tokens":30}}""").append("\n\n")
                append("data: [DONE]\n\n")
            }
            val sseStep2 = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}\n\ndata: {\"usage\":{\"prompt_tokens\":180,\"completion_tokens\":10}}\n\ndata: [DONE]\n\n"
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseStep1))
            server.enqueue(MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream").setBody(sseStep2))

            val parentCtx = ToolContext(
                conversationId = 99L,
                turnId = "turn_sub",
                workspaceId = "demo",
                workspaceHostDir = ws,
                workspaceGuestPath = "/root/workspace/demo",
                pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo"),
                checkpointManager = CheckpointManager(filesDir),
            )

            val result = runner.run(
                SubagentRequest(
                    agentType = "coder",
                    description = "patch file",
                    prompt = "update target",
                    parentContext = parentCtx,
                    llmConfig = LlmConfig(server.url("/v1").toString(), "sk", "gpt-5-codex"),
                ),
            )
            assertTrue(result.success)
            assertEquals("HELLO\n", File(ws, "target.txt").readText())
            assertTrue("apply_patch modified path should be tracked", "target.txt" in result.modifiedFiles)
            assertEquals(300L, usageTracker.get(99L).promptTokens)
            assertEquals(40L, usageTracker.get(99L).completionTokens)

            // Verify 2nd LLM request saw permission DENY, hook block, and background ban tool responses
            server.takeRequest()
            val req2 = server.takeRequest().body.readUtf8()
            assertTrue(req2.contains("no reading secret"))
            assertTrue(req2.contains("Hook blocked read"))
            assertTrue(req2.contains("Background tasks (background=true) are disabled"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun `SubagentStore ignores symlinks in claude dir and SubagentParser preserves escaped backslashes`() {
        val filesDir = tmp.newFolder("substore_files")
        val ws = tmp.newFolder("substore_ws")
        val outside = tmp.newFolder("substore_out")
        val outsideSecret = File(outside, "leak.md").apply {
            writeText("---\nname: evil\ndescription: leaked\n---\nSECRET")
        }
        val claudeAgents = File(ws, ".claude/agents").apply { mkdirs() }
        Files.createSymbolicLink(File(claudeAgents, "evil.md").toPath(), outsideSecret.toPath())

        val store = SubagentStore(filesDir)
        val discovered = store.discoverAgents(ws)
        assertFalse("Symlinked agent in .claude/agents must be ignored", discovered.any { it.name == "evil" })

        // Parent .claude dir itself symlinked outside workspace must also be ignored
        val wsParentLink = tmp.newFolder("substore_ws_parent_link")
        val outsideClaude = File(outside, "fake_claude").apply {
            File(this, "agents").mkdirs()
            File(this, "agents/parent_evil.md").writeText("---\nname: parent-evil\ndescription: leaked parent\n---\nSECRET")
        }
        Files.createSymbolicLink(File(wsParentLink, ".claude").toPath(), outsideClaude.toPath())
        Files.createSymbolicLink(File(wsParentLink, ".codeagent").toPath(), outsideClaude.toPath())
        val discoveredFromLinkedParent = store.discoverAgents(wsParentLink)
        assertFalse("Symlinked .claude/.codeagent parent dir must be ignored", discoveredFromLinkedParent.any { it.name == "parent-evil" })

        val badCopy = store.copyToGlobal(
            SubagentProfile(
                name = "../../escape",
                description = "bad",
                systemPrompt = "x",
                readOnly = true,
                allowedTools = emptyList(),
                scope = SubagentScope.BUILTIN,
            ),
        )
        assertTrue(badCopy.isSuccess)
        assertEquals("escape", badCopy.getOrThrow().name)
        assertTrue(File(badCopy.getOrThrow().sourcePath).canonicalFile.toPath().startsWith(store.globalAgentsDir().canonicalFile.toPath()))

        // YAML single-pass unescape test: "foo\\nbar" must keep literal \n, NOT turn into backslash + newline
        val parsed = SubagentParser.parse("---\nname: demo\ndescription: \"foo\\\\nbar\"\n---\nbody")
        assertEquals("foo\\nbar", parsed.description)
    }

    @Test
    fun `TaskManageTool enforces conversation isolation and BackgroundTaskManager avoids truncated-log pagination loop`() = runBlocking {
        val filesDir = tmp.newFolder("bg_files")
        val ws = tmp.newFolder("bg_ws")
        val starter = ProcessStarter { cmd, _, _, _ ->
            val p = ProcessBuilder("/bin/sh", "-c", cmd).redirectErrorStream(true).start()
            ManagedProcessHandle(p)
        }
        val manager = BackgroundTaskManager(
            filesDir = filesDir,
            processStarter = starter,
            maxLogBytesPerTask = 128L,
            ringBufferChars = 256,
        )
        try {
            val t1 = manager.startTask(
                StartTaskRequest(
                    conversationId = 10L,
                    workspaceId = "demo",
                    command = "i=0; while [ \$i -lt 50 ]; do echo \"ROW-\$i-0123456789abcdef\"; i=\$((i+1)); done",
                    cwd = "/root/workspace/demo",
                    warmupMs = 3_000L,
                ),
            ).getOrThrow()
            val taskId = t1.snapshot.taskId

            val tool = TaskManageTool(manager)
            val otherConvCtx = ToolContext(
                conversationId = 20L,
                turnId = "t",
                workspaceId = "demo",
                workspaceHostDir = ws,
                workspaceGuestPath = "/root/workspace/demo",
                pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo"),
                checkpointManager = CheckpointManager(filesDir),
            )
            val listOther = tool.execute(buildJsonObject { put("action", "list") }, otherConvCtx)
            assertTrue(listOther.success)
            assertFalse("Other conversation must not list conv 10's task", listOther.output.contains(taskId))

            val statusOther = tool.execute(buildJsonObject { put("action", "status"); put("task_id", taskId) }, otherConvCtx)
            assertFalse(statusOther.success)

            val killOther = tool.execute(buildJsonObject { put("action", "kill"); put("task_id", taskId) }, otherConvCtx)
            assertFalse(killOther.success)

            // Pagination across 128B capped log + 256-char ring buffer must terminate strictly monotonically
            var offset = 0
            var pages = 0
            while (pages < 10) {
                val page = manager.readOutput(taskId, offsetChars = offset).getOrThrow()
                pages++
                if (!page.truncated) break
                assertTrue("nextOffsetChars (${page.nextOffsetChars}) must advance past $offset", page.nextOffsetChars > offset)
                offset = page.nextOffsetChars.toInt()
            }
            assertTrue("Pagination should finish cleanly in <10 pages, got $pages", pages < 10)

            // UTF-8 safe prefix length never splits 3-byte Chinese chars
            val utf8 = "中文测试".toByteArray(StandardCharsets.UTF_8) // 12 bytes
            assertEquals(3, BackgroundTaskRecord.safeUtf8PrefixLength(utf8, 4))
            assertEquals(3, BackgroundTaskRecord.safeUtf8PrefixLength(utf8, 5))
            assertEquals(6, BackgroundTaskRecord.safeUtf8PrefixLength(utf8, 6))
        } finally {
            manager.close()
        }
    }

    @Test
    fun `GoalPromptPolicy ignores marker in code fences, TodoModels handles all-cancelled, TokenEstimator uses US locale`() {
        val inFence = "Example:\n```\n${GoalPromptPolicy.COMPLETION_MARKER}\n```\nNot done yet."
        assertFalse(GoalPromptPolicy.containsCompletionMarker(inFence))
        val inlineProse = "Do not emit `${GoalPromptPolicy.COMPLETION_MARKER}` before tests pass."
        assertFalse(GoalPromptPolicy.containsCompletionMarker(inlineProse))
        assertTrue(GoalPromptPolicy.containsCompletionMarker("All checks passed.\n${GoalPromptPolicy.COMPLETION_MARKER}"))

        val allCancelled = listOf(
            TodoItem("1", "a", TodoStatus.CANCELLED),
            TodoItem("2", "b", TodoStatus.CANCELLED),
        ).progressSummary()
        assertEquals(0, allCancelled.activeTotal)
        assertEquals(1f, allCancelled.progressRatio)

        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("1.5k", TokenEstimator.formatCompact(1500))
            assertEquals("2.5M", TokenEstimator.formatCompact(2_500_000))
        } finally {
            Locale.setDefault(prevLocale)
        }
    }

    internal open class FakeDao : ChatDao {
        private val convSeq = AtomicLong(0L)
        private val msgSeq = AtomicLong(0L)
        private val conversations = MutableStateFlow<List<ConversationEntity>>(emptyList())
        private val messages = MutableStateFlow<List<MessageEntity>>(emptyList())

        override fun observeConversations(): Flow<List<ConversationEntity>> = conversations
        override suspend fun getConversation(id: Long): ConversationEntity? = conversations.value.firstOrNull { it.id == id }
        override suspend fun insertConversation(entity: ConversationEntity): Long {
            val id = convSeq.incrementAndGet()
            conversations.value = conversations.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) {
            conversations.value = conversations.value.map { if (it.id == id) it.copy(title = title, updatedAt = updatedAt) else it }
        }
        override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) {
            conversations.value = conversations.value.map { if (it.id == id) it.copy(workspaceId = workspaceId) else it }
        }
        override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) {
            conversations.value = conversations.value.map { if (it.id == id) it.copy(agentMode = agentMode) else it }
        }
        override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) {
            conversations.value = conversations.value.map { if (it.id == id) it.copy(planMode = planMode) else it }
        }
        override suspend fun touchConversation(id: Long, updatedAt: Long) {
            conversations.value = conversations.value.map { if (it.id == id) it.copy(updatedAt = updatedAt) else it }
        }
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) {
            conversations.value = conversations.value.map {
                if (it.id == id) it.copy(
                    lastPromptTokens = lastPromptTokens,
                    totalPromptTokens = it.totalPromptTokens + addPromptTokens,
                    totalCompletionTokens = it.totalCompletionTokens + addCompletionTokens,
                ) else it
            }
        }
        override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) {
            conversations.value = conversations.value.map {
                if (it.id == id) it.copy(
                    compactedSummary = summary,
                    compactedBeforeMessageId = beforeMessageId,
                    lastPromptTokens = estimatedPromptTokens,
                    updatedAt = updatedAt,
                ) else it
            }
        }
        override suspend fun deleteConversation(id: Long) {
            conversations.value = conversations.value.filterNot { it.id == id }
            messages.value = messages.value.filterNot { it.conversationId == id }
        }
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            messages.map { list -> list.filter { it.conversationId == conversationId } }
        override suspend fun getMessages(conversationId: Long): List<MessageEntity> =
            messages.value.filter { it.conversationId == conversationId }
        override suspend fun searchMessages(query: String): List<MessageEntity> =
            messages.value.filter { it.content.contains(query, ignoreCase = true) }
        override suspend fun insertMessage(entity: MessageEntity): Long {
            val id = msgSeq.incrementAndGet()
            messages.value = messages.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateMessage(entity: MessageEntity) {
            messages.value = messages.value.map { if (it.id == entity.id) entity else it }
        }
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
            messages.value = messages.value.filterNot { it.conversationId == conversationId && it.id > afterMessageId }
        }
        override suspend fun deleteMessageById(id: Long) {
            messages.value = messages.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) {
            messages.value = messages.value.map { if (it.status == streamingStatus) it.copy(status = newStatus) else it }
        }
    }
}
