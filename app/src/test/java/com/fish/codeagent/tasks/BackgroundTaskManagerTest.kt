package com.fish.codeagent.tasks

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.RunCommandTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.ManagedProcessHandle
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class BackgroundTaskManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private val managersToCleanup = mutableListOf<BackgroundTaskManager>()

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
    }

    @After
    fun tearDown() = runBlocking {
        managersToCleanup.forEach { it.stopAllRunning() }
        managersToCleanup.clear()
    }

    private fun hostShellStarter(
        onHandleClosed: () -> Unit = {},
        blockedDomains: () -> List<String> = { emptyList() },
    ): ProcessStarter = ProcessStarter { command, _, _, _ ->
        val pb = ProcessBuilder("/bin/sh", "-c", command)
        pb.directory(wsDir)
        pb.redirectErrorStream(true)
        ManagedProcessHandle(
            process = pb.start(),
            closeAction = onHandleClosed,
            blockedDomainsProvider = blockedDomains,
        )
    }

    private fun newManager(
        starter: ProcessStarter = hostShellStarter(),
        maxConcurrent: Int = BackgroundTaskManager.DEFAULT_MAX_CONCURRENT_TASKS,
        maxRetainedLogs: Int = BackgroundTaskManager.DEFAULT_MAX_RETAINED_LOGS,
        maxLogBytesPerTask: Long = BackgroundTaskManager.DEFAULT_MAX_LOG_BYTES_PER_TASK,
        ringBufferChars: Int = BackgroundTaskManager.DEFAULT_RING_BUFFER_CHARS,
    ): BackgroundTaskManager = BackgroundTaskManager(
        filesDir = filesDir,
        processStarter = starter,
        maxConcurrentTasks = maxConcurrent,
        maxRetainedLogs = maxRetainedLogs,
        maxLogBytesPerTask = maxLogBytesPerTask,
        ringBufferChars = ringBufferChars,
        stopGracePeriodMs = 400L,
    ).also { managersToCleanup.add(it) }

    private fun toolContext(sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE): ToolContext =
        ToolContext(
            conversationId = 42L,
            turnId = "turn_test",
            workspaceId = "demo",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo", protectSensitiveFiles = false),
            checkpointManager = CheckpointManager(filesDir),
            sandboxMode = sandboxMode,
            sandboxConfig = SandboxConfig(mode = sandboxMode),
        )

    @Test
    fun `start captures warm-up output and natural exit with exit code`() = runBlocking {
        val handleClosed = AtomicBoolean(false)
        val manager = newManager(starter = hostShellStarter(onHandleClosed = { handleClosed.set(true) }))

        val outcome = manager.startTask(
            StartTaskRequest(
                conversationId = 1L,
                workspaceId = "demo",
                command = "echo hello-stdout; echo hello-stderr >&2; exit 7",
                cwd = "/root/workspace/demo",
                warmupMs = 3_000L,
            ),
        ).getOrThrow()

        assertEquals(BackgroundTaskStatus.EXITED, outcome.snapshot.status)
        assertEquals(7, outcome.snapshot.exitCode)
        assertTrue(outcome.warmupOutput.contains("hello-stdout"))
        assertTrue(outcome.warmupOutput.contains("hello-stderr"))
        assertTrue("Handle/proxy must be closed after natural exit", handleClosed.get())

        val logFile = File(outcome.snapshot.logFilePath)
        assertTrue(logFile.exists())
        assertTrue(logFile.parentFile?.name == BackgroundTaskManager.LOGS_DIR_NAME)
        assertTrue(logFile.readText().contains("hello-stdout"))
    }

    @Test
    fun `long-running task stays running supports incremental output and stopTask kills and closes proxy`() = runBlocking {
        val proxyClosed = AtomicBoolean(false)
        val manager = newManager(
            starter = hostShellStarter(
                onHandleClosed = { proxyClosed.set(true) },
                blockedDomains = { listOf("blocked.example.com") },
            ),
        )

        val outcome = manager.startTask(
            StartTaskRequest(
                conversationId = 1L,
                workspaceId = "demo",
                command = "printf 'boot-1\\nboot-2\\n'; while IFS= read -r line; do printf 'ack:%s\\n' \"\$line\"; done",
                cwd = "/root/workspace/demo",
                warmupMs = 250L,
            ),
        ).getOrThrow()

        val taskId = outcome.snapshot.taskId
        assertEquals(BackgroundTaskStatus.RUNNING, outcome.snapshot.status)
        assertFalse(proxyClosed.get())

        val firstPage = waitForOutputContaining(manager, taskId, "boot-2", offsetChars = 0)
        assertTrue(firstPage.content.contains("boot-1"))
        assertTrue(firstPage.content.contains("boot-2"))
        assertTrue(firstPage.blockedDomains.contains("blocked.example.com"))

        // Send a line to produce new incremental output and read only from nextOffsetChars
        assertTrue(manager.sendInput(taskId, "ping\n").isSuccess)
        val deltaPage = waitForOutputContaining(manager, taskId, "ack:ping", offsetChars = firstPage.nextOffsetChars.toInt())
        assertFalse("Incremental page must not re-include earlier boot output", deltaPage.content.contains("boot-1"))
        assertTrue(deltaPage.content.contains("ack:ping"))

        // Tail read returns only the latest line
        val tailPage = manager.readOutput(taskId, tailLines = 1).getOrThrow()
        assertTrue(tailPage.content.contains("ack:ping"))
        assertFalse(tailPage.content.contains("boot-1"))
        assertTrue(tailPage.truncated)

        // Stop task -> transitions to KILLED and closes proxy handle
        val stopped = manager.stopTask(taskId).getOrThrow()
        assertEquals(BackgroundTaskStatus.KILLED, stopped.status)
        assertNotNull(stopped.endedAt)
        assertTrue("Proxy handle must be closed on stopTask", proxyClosed.get())
    }

    @Test
    fun `sendInput delivers stdin to interactive child process until clean exit`() = runBlocking {
        val manager = newManager()
        val outcome = manager.startTask(
            StartTaskRequest(
                conversationId = 2L,
                workspaceId = "demo",
                command = "while IFS= read -r line; do echo \"REPLY:\$line\"; [ \"\$line\" = \"bye\" ] && exit 0; done",
                cwd = "/root/workspace/demo",
                warmupMs = 150L,
            ),
        ).getOrThrow()

        val taskId = outcome.snapshot.taskId
        assertEquals(BackgroundTaskStatus.RUNNING, outcome.snapshot.status)

        assertTrue(manager.sendInput(taskId, "alpha\n").isSuccess)
        val p1 = waitForOutputContaining(manager, taskId, "REPLY:alpha")
        assertTrue(p1.content.contains("REPLY:alpha"))

        assertTrue(manager.sendInput(taskId, "bye\n").isSuccess)
        val finalSnap = waitForTerminalStatus(manager, taskId)
        assertEquals(BackgroundTaskStatus.EXITED, finalSnap.status)
        assertEquals(0, finalSnap.exitCode)

        // Sending input after exit must fail cleanly
        assertTrue(manager.sendInput(taskId, "late\n").isFailure)
    }

    @Test
    fun `concurrency cap rejects excess running tasks and frees slot on stop`() = runBlocking {
        val manager = newManager(maxConcurrent = 2)
        val longCmd = "while IFS= read -r line; do :; done"

        val t1 = manager.startTask(StartTaskRequest(1L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L)).getOrThrow()
        val t2 = manager.startTask(StartTaskRequest(1L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L)).getOrThrow()
        assertEquals(BackgroundTaskStatus.RUNNING, t1.snapshot.status)
        assertEquals(BackgroundTaskStatus.RUNNING, t2.snapshot.status)

        val rejected = manager.startTask(StartTaskRequest(1L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L))
        assertTrue(rejected.isFailure)
        assertTrue(rejected.exceptionOrNull()?.message.orEmpty().contains("上限"))

        manager.stopTask(t1.snapshot.taskId).getOrThrow()
        val t3 = manager.startTask(StartTaskRequest(1L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L))
        assertTrue(t3.isSuccess)
        assertEquals(BackgroundTaskStatus.RUNNING, t3.getOrThrow().snapshot.status)
    }

    @Test
    fun `TaskManageTool handles list status output send_input and kill and blocks mutations in READ_ONLY`() = runBlocking {
        val manager = newManager()
        val tool = TaskManageTool(manager)
        val ctxWrite = toolContext(SandboxMode.WORKSPACE_WRITE)
        val ctxReadOnly = toolContext(SandboxMode.READ_ONLY)

        val started = manager.startTask(
            StartTaskRequest(
                conversationId = 42L,
                workspaceId = "demo",
                command = "echo server-up; while IFS= read -r line; do echo \"IN:\$line\"; done",
                cwd = "/root/workspace/demo",
                warmupMs = 200L,
            ),
        ).getOrThrow()
        val taskId = started.snapshot.taskId
        waitForOutputContaining(manager, taskId, "server-up")

        val listRes = tool.execute(buildJsonObject { put("action", "list") }, ctxReadOnly)
        assertTrue(listRes.success)
        assertTrue(listRes.output.contains(taskId))

        val statusRes = tool.execute(buildJsonObject {
            put("action", "status")
            put("task_id", taskId)
        }, ctxReadOnly)
        assertTrue(statusRes.success)
        assertTrue(statusRes.output.contains("status: RUNNING"))

        val outRes = tool.execute(buildJsonObject {
            put("action", "output")
            put("task_id", taskId)
            put("tail_lines", 20)
        }, ctxReadOnly)
        assertTrue(outRes.success)
        assertTrue(outRes.output.contains("server-up"))

        // READ_ONLY blocks send_input and kill
        val blockedInput = tool.execute(buildJsonObject {
            put("action", "send_input")
            put("task_id", taskId)
            put("input", "hello")
        }, ctxReadOnly)
        assertFalse(blockedInput.success)
        assertTrue(blockedInput.output.contains("read-only"))

        val blockedKill = tool.execute(buildJsonObject {
            put("action", "kill")
            put("task_id", taskId)
        }, ctxReadOnly)
        assertFalse(blockedKill.success)
        assertTrue(blockedKill.output.contains("read-only"))

        // WORKSPACE_WRITE allows send_input (auto-appending newline) and kill
        val sendRes = tool.execute(buildJsonObject {
            put("action", "send_input")
            put("task_id", taskId)
            put("input", "hello-tool")
        }, ctxWrite)
        assertTrue(sendRes.success)
        waitForOutputContaining(manager, taskId, "IN:hello-tool")

        val killRes = tool.execute(buildJsonObject {
            put("action", "kill")
            put("task_id", taskId)
        }, ctxWrite)
        assertTrue(killRes.success)
        assertTrue(killRes.output.contains("status=KILLED"))
        assertEquals(BackgroundTaskStatus.KILLED, manager.getTask(taskId)?.status)
    }

    @Test
    fun `RunCommandTool rejects background in READ_ONLY mode and launches in WORKSPACE_WRITE`() = runBlocking {
        val starterCalls = AtomicInteger(0)
        val manager = newManager(
            starter = ProcessStarter { cmd, cwd, sb, allow ->
                starterCalls.incrementAndGet()
                hostShellStarter().start(cmd, cwd, sb, allow)
            },
        )
        val runtime = LinuxRuntime(RuntimePaths(filesDir, File(filesDir, "native").path))
        val runCmdTool = RunCommandTool(runtime, manager)

        val rejected = runCmdTool.execute(
            args = buildJsonObject {
                put("command", "echo should-not-run")
                put("background", true)
            },
            ctx = toolContext(SandboxMode.READ_ONLY),
        )
        assertFalse(rejected.success)
        assertTrue(rejected.output.contains("read-only", ignoreCase = true))
        assertEquals(0, starterCalls.get())

        val launched = runCmdTool.execute(
            args = buildJsonObject {
                put("command", "echo bg-ok")
                put("background", true)
            },
            ctx = toolContext(SandboxMode.WORKSPACE_WRITE),
        )
        assertTrue(launched.success)
        assertTrue(launched.output.contains("task_id: bg_"))
        assertTrue(launched.output.contains("bg-ok"))
        assertEquals(1, starterCalls.get())
    }

    @Test
    fun `log pruning bounds retained finished log files and per-task cap limits disk usage`() = runBlocking {
        val manager = newManager(
            maxRetainedLogs = 4,
            maxLogBytesPerTask = 256L,
            ringBufferChars = 512,
        )

        repeat(7) { idx ->
            val res = manager.startTask(
                StartTaskRequest(
                    conversationId = 10L,
                    workspaceId = "demo",
                    command = "echo task-$idx",
                    cwd = "/root/workspace/demo",
                    warmupMs = 3_000L,
                ),
            ).getOrThrow()
            assertEquals(BackgroundTaskStatus.EXITED, res.snapshot.status)
        }

        val retained = manager.listTasks()
        assertEquals(4, retained.size)
        val logsDir = File(filesDir, BackgroundTaskManager.LOGS_DIR_NAME)
        val onDisk = logsDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }?.toList().orEmpty()
        assertEquals(4, onDisk.size)

        // Verify per-task disk cap keeps log file bounded while ring buffer preserves newest tail
        val heavy = manager.startTask(
            StartTaskRequest(
                conversationId = 10L,
                workspaceId = "demo",
                command = "i=0; while [ \$i -lt 40 ]; do echo \"LINE-\$i-0123456789abcdef\"; i=\$((i+1)); done",
                cwd = "/root/workspace/demo",
                warmupMs = 3_000L,
            ),
        ).getOrThrow()
        assertEquals(BackgroundTaskStatus.EXITED, heavy.snapshot.status)
        val heavyLog = File(heavy.snapshot.logFilePath)
        assertTrue(heavyLog.length() <= 400L) // 256B cap + short truncation marker
        val tail = manager.readOutput(heavy.snapshot.taskId, tailLines = 3).getOrThrow()
        assertTrue(tail.content.contains("LINE-39"))
    }

    @Test
    fun `stopAllForConversation isolates conversations and starter failure records FAILED status`() = runBlocking {
        val failOnce = AtomicBoolean(true)
        val manager = newManager(
            starter = ProcessStarter { cmd, cwd, sb, allow ->
                if (failOnce.compareAndSet(true, false)) {
                    throw IllegalStateException("simulated launch error")
                }
                hostShellStarter().start(cmd, cwd, sb, allow)
            },
        )

        val failedRes = manager.startTask(StartTaskRequest(100L, "demo", "echo x", "/root/workspace/demo", warmupMs = 100L))
        assertTrue(failedRes.isFailure)
        val failedSnap = manager.listTasks(100L).single()
        assertEquals(BackgroundTaskStatus.FAILED, failedSnap.status)

        val longCmd = "while IFS= read -r line; do :; done"
        val c1 = manager.startTask(StartTaskRequest(101L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L)).getOrThrow()
        val c2 = manager.startTask(StartTaskRequest(202L, "demo", longCmd, "/root/workspace/demo", warmupMs = 100L)).getOrThrow()

        manager.stopAllForConversation(101L)
        assertEquals(BackgroundTaskStatus.KILLED, manager.getTask(c1.snapshot.taskId)?.status)
        assertEquals(BackgroundTaskStatus.RUNNING, manager.getTask(c2.snapshot.taskId)?.status)
    }

    @Test
    fun `pruneFinishedLogs snapshots disk before stateLock and never unlinks concurrently started live task log`() = runBlocking {
        val logsDir = File(filesDir, "prune_race_logs").apply { mkdirs() }
        val stateLock = Any()
        val records = LinkedHashMap<String, BackgroundTaskRecord>()

        fun makeRecord(seq: Long, id: String, terminal: Boolean): BackgroundTaskRecord {
            val file = File(logsDir, "$id.log").apply { writeText("log-$id\n") }
            val rec = BackgroundTaskRecord(
                seq = seq,
                taskId = id,
                conversationId = 1L,
                workspaceId = "demo",
                command = "echo $id",
                cwd = "/root/workspace/demo",
                startedAt = 1000L + seq,
                logFile = file,
                sandboxModeLabel = "workspace-write",
                handle = null,
                ringBuffer = BoundedCharRingBuffer(256),
            )
            if (terminal) {
                rec.markTerminal(BackgroundTaskStatus.EXITED, 0, emptyList(), 2000L + seq)
            }
            return rec
        }

        val r1 = makeRecord(1L, "bg_1_a", terminal = true)
        val r2 = makeRecord(2L, "bg_2_b", terminal = true)
        records[r1.taskId] = r1
        records[r2.taskId] = r2
        val staleOrphan = File(logsDir, "stale_orphan.log").apply { writeText("orphan\n") }

        val startedPrune = CountDownLatch(1)
        var liveLogFile: File? = null
        val pruneThread = Thread {
            startedPrune.countDown()
            BackgroundTaskLogStore.pruneFinishedLogs(logsDir, stateLock, records, maxRetainedLogs = 2)
        }

        // Hold stateLock while pruneFinishedLogs scans disk, then register & create a new live task log
        // before releasing stateLock — verifying the newly started task log is never treated as an orphan.
        synchronized(stateLock) {
            pruneThread.start()
            assertTrue(startedPrune.await(2, TimeUnit.SECONDS))
            Thread.sleep(60L)
            val liveRec = makeRecord(3L, "bg_3_live", terminal = false)
            records[liveRec.taskId] = liveRec
            liveLogFile = liveRec.logFile
        }
        pruneThread.join(3_000L)
        assertFalse("Prune thread should have completed", pruneThread.isAlive)
        assertFalse("Stale pre-existing orphan log must be deleted", staleOrphan.exists())
        assertTrue("Retained finished log r1 must remain", r1.logFile.exists())
        assertTrue("Retained finished log r2 must remain", r2.logFile.exists())
        assertTrue("Concurrently started live task log must never be deleted", liveLogFile?.exists() == true)

        // Also verify failed start at retention cap keeps its own failure log and prunes oldest completed log.
        val failOnThird = AtomicInteger(0)
        val manager = newManager(
            maxRetainedLogs = 2,
            starter = ProcessStarter { cmd, cwd, sb, allow ->
                if (failOnThird.incrementAndGet() == 3) {
                    throw IllegalStateException("boom on third")
                }
                hostShellStarter().start(cmd, cwd, sb, allow)
            },
        )
        manager.startTask(StartTaskRequest(9L, "demo", "echo one", "/root/workspace/demo", warmupMs = 2_000L)).getOrThrow()
        manager.startTask(StartTaskRequest(9L, "demo", "echo two", "/root/workspace/demo", warmupMs = 2_000L)).getOrThrow()
        assertTrue(manager.startTask(StartTaskRequest(9L, "demo", "echo fail", "/root/workspace/demo", warmupMs = 100L)).isFailure)
        val failedSnap = manager.listTasks(9L).first { it.status == BackgroundTaskStatus.FAILED }
        assertTrue("Failed task log file must remain intact", File(failedSnap.logFilePath).isFile)
        assertTrue(File(failedSnap.logFilePath).readText().contains("boom on third"))
    }

    @Test
    fun `AgentToolExecutor enforces READ_ONLY rejection and SHELL_EXEC approval on mutating task_manage`() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val manager = newManager()
            val running = manager.startTask(
                StartTaskRequest(
                    conversationId = 1L,
                    workspaceId = "demo",
                    command = "echo live; while IFS= read -r line; do :; done",
                    cwd = "/root/workspace/demo",
                    warmupMs = 150L,
                ),
            ).getOrThrow()
            val taskId = running.snapshot.taskId

            val dao = InMemoryDao()
            val runtime = LinuxRuntime(RuntimePaths(filesDir, File(filesDir, "native").path))
            val registry = ToolRegistry(listOf(RunCommandTool(runtime, manager), TaskManageTool(manager)))
            val loop = AgentLoop(
                dao = dao,
                llmClient = OpenAiCompatClient(OkHttpClient()),
                toolRegistry = registry,
                checkpointManager = CheckpointManager(filesDir),
                resolveWorkspaceHostDir = { wsDir },
                resolveWorkspaceGuestPath = { "/root/workspace/$it" },
                isLinuxReady = { true },
            )

            // 1) In Plan/READ_ONLY mode: list succeeds, run_command(background=true) & task_manage(kill) are REJECTED
            val planConv = dao.insertConversation(ConversationEntity(title = "plan", createdAt = 1, updatedAt = 1, planMode = true))
            dao.insertMessage(MessageEntity(conversationId = planConv, role = MessageRole.USER, content = "check tasks", createdAt = 2))
            enqueueToolCall(server, "p1", "task_manage", """{"action":"list"}""")
            enqueueToolCall(server, "p2", "run_command", """{"command":"echo x","background":true}""")
            enqueueToolCall(server, "p3", "task_manage", """{"action":"kill","task_id":"$taskId"}""")
            enqueueText(server, "done plan")

            loop.runTurn(
                conversationId = planConv,
                workspaceId = "demo",
                config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock"),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 6,
                planMode = true,
                sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE),
            )

            val planTools = dao.getMessages(planConv).filter { it.role == MessageRole.TOOL }
            assertEquals(3, planTools.size)
            assertTrue(planTools[0].toolSuccess)
            assertTrue(planTools[0].content.contains(taskId))
            assertEquals(MessageStatus.REJECTED, planTools[1].status)
            assertEquals(MessageStatus.REJECTED, planTools[2].status)
            assertEquals(BackgroundTaskStatus.RUNNING, manager.getTask(taskId)?.status)

            // 2) In WORKSPACE_WRITE (autoApproveInSandbox=false, TIERED): list auto-runs, kill prompts SHELL_EXEC approval
            val execConv = dao.insertConversation(ConversationEntity(title = "exec", createdAt = 10, updatedAt = 10))
            val execTaskId = manager.startTask(
                StartTaskRequest(
                    conversationId = execConv,
                    workspaceId = "demo",
                    command = "echo exec-live; while IFS= read -r line; do :; done",
                    cwd = "/root/workspace/demo",
                    warmupMs = 150L,
                ),
            ).getOrThrow().snapshot.taskId
            dao.insertMessage(MessageEntity(conversationId = execConv, role = MessageRole.USER, content = "stop task", createdAt = 11))
            enqueueToolCall(server, "e1", "task_manage", """{"action":"list"}""")
            enqueueToolCall(server, "e2", "task_manage", """{"action":"kill","task_id":"$execTaskId"}""")
            enqueueText(server, "stopped")

            val job = async {
                loop.runTurn(
                    conversationId = execConv,
                    workspaceId = "demo",
                    config = LlmConfig(server.url("/v1").toString(), "sk-test", "mock"),
                    approvalPolicy = ApprovalPolicy.TIERED,
                    maxSteps = 6,
                    planMode = false,
                    sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE, autoApproveInSandbox = false),
                )
            }

            val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
            assertEquals("task_manage", pending.toolName)
            assertEquals(ToolRisk.SHELL_EXEC, pending.risk)
            loop.respondApproval(ApprovalDecision.APPROVE_ONCE)
            job.await()

            assertEquals(BackgroundTaskStatus.KILLED, manager.getTask(execTaskId)?.status)
            assertEquals(BackgroundTaskStatus.RUNNING, manager.getTask(taskId)?.status)
        } finally {
            server.shutdown()
        }
    }

    private suspend fun waitForOutputContaining(
        manager: BackgroundTaskManager,
        taskId: String,
        expected: String,
        offsetChars: Int? = null,
    ): TaskOutputPage {
        val deadline = System.currentTimeMillis() + 5_000L
        var lastPage: TaskOutputPage? = null
        while (System.currentTimeMillis() < deadline) {
            val page = manager.readOutput(taskId, tailLines = 80, offsetChars = offsetChars).getOrThrow()
            lastPage = page
            if (page.content.contains(expected)) return page
            delay(40L)
        }
        throw AssertionError("Timed out waiting for '$expected' in task $taskId; last output='${lastPage?.content}'")
    }

    private suspend fun waitForTerminalStatus(
        manager: BackgroundTaskManager,
        taskId: String,
    ): BackgroundTaskSnapshot {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            val snap = manager.getTask(taskId)
            if (snap != null && snap.status.isTerminal) return snap
            delay(40L)
        }
        throw AssertionError("Timed out waiting for terminal status on $taskId")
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

    private class InMemoryDao : ChatDao {
        private var nextConv = 1L
        private var nextMsg = 1L
        private val convs = MutableStateFlow<List<ConversationEntity>>(emptyList())
        private val msgs = MutableStateFlow<List<MessageEntity>>(emptyList())

        override fun observeConversations(): Flow<List<ConversationEntity>> = convs
        override suspend fun getConversation(id: Long) = convs.value.firstOrNull { it.id == id }
        override suspend fun insertConversation(entity: ConversationEntity): Long {
            val id = nextConv++
            convs.value = convs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(title = title, updatedAt = updatedAt) else it }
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
        override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) {
            convs.value = convs.value.map {
                if (it.id == id) it.copy(compactedSummary = summary, compactedBeforeMessageId = beforeMessageId, lastPromptTokens = estimatedPromptTokens, updatedAt = updatedAt)
                else it
            }
        }
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) {
            convs.value = convs.value.map {
                if (it.id == id) it.copy(lastPromptTokens = lastPromptTokens, totalPromptTokens = it.totalPromptTokens + addPromptTokens, totalCompletionTokens = it.totalCompletionTokens + addCompletionTokens)
                else it
            }
        }
        override suspend fun touchConversation(id: Long, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(updatedAt = updatedAt) else it }
        }
        override suspend fun deleteConversation(id: Long) {
            convs.value = convs.value.filterNot { it.id == id }
            msgs.value = msgs.value.filterNot { it.conversationId == id }
        }
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            msgs.map { list -> list.filter { it.conversationId == conversationId } }
        override suspend fun getMessages(conversationId: Long) =
            msgs.value.filter { it.conversationId == conversationId }
        override suspend fun searchMessages(query: String): List<MessageEntity> =
            msgs.value.filter { it.content.contains(query, ignoreCase = true) }.sortedByDescending { it.createdAt }.take(50)
        override suspend fun insertMessage(entity: MessageEntity): Long {
            val id = nextMsg++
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
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) {}
    }
}
