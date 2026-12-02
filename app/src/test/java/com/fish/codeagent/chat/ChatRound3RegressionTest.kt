package com.fish.codeagent.chat

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.commands.CommandMode
import com.fish.codeagent.commands.CommandScope
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.settings.AppSettings
import com.fish.codeagent.settings.ModelProfile
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ChatRound3RegressionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var baseDao: FakeChatDao
    private lateinit var gatedDao: GatedChatDao
    private lateinit var filesDir: File
    private lateinit var wsMgr: WorkspaceManager
    private lateinit var gitMgr: GitWorkspaceManager
    private lateinit var repo: ChatRepository
    private lateinit var scope: CoroutineScope

    private class GatedChatDao(
        private val delegate: FakeChatDao,
    ) : ChatDao by delegate {
        @Volatile var getConversationGateForId: Long? = null
        @Volatile var getConversationGate: CompletableDeferred<Unit>? = null
        @Volatile var getConversationEntered: CompletableDeferred<Unit>? = null
        @Volatile var stoppedUpdateGateForConvId: Long? = null
        @Volatile var stoppedUpdateEntered: CompletableDeferred<Unit>? = null
        @Volatile var stoppedUpdateGate: CompletableDeferred<Unit>? = null
        val fkViolations = AtomicInteger(0)

        override suspend fun getConversation(id: Long): ConversationEntity? {
            if (getConversationGateForId == id) {
                getConversationEntered?.complete(Unit)
                getConversationGate?.await()
            }
            return delegate.getConversation(id)
        }

        override suspend fun insertMessage(entity: MessageEntity): Long {
            if (delegate.getConversation(entity.conversationId) == null) {
                fkViolations.incrementAndGet()
                throw IllegalStateException("FOREIGN KEY constraint failed for conv=${entity.conversationId}")
            }
            return delegate.insertMessage(entity)
        }

        override suspend fun updateMessage(entity: MessageEntity) {
            if (entity.status == MessageStatus.STOPPED && stoppedUpdateGateForConvId == entity.conversationId) {
                stoppedUpdateEntered?.complete(Unit)
                stoppedUpdateGate?.await()
            }
            if (delegate.getConversation(entity.conversationId) == null) {
                fkViolations.incrementAndGet()
                throw IllegalStateException("FOREIGN KEY constraint failed on update for conv=${entity.conversationId}")
            }
            delegate.updateMessage(entity)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        baseDao = FakeChatDao()
        gatedDao = GatedChatDao(baseDao)
        filesDir = tmp.newFolder("round3_files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val paths = RuntimePaths(filesDir, "/tmp")
        val runtime = LinuxRuntime(paths)
        wsMgr = WorkspaceManager(paths, runtime)
        val llm = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)
        gitMgr = GitWorkspaceManager(runtime, wsMgr, llm)
        val checkpoints = CheckpointManager(filesDir)
        val loop = AgentLoop(
            dao = gatedDao,
            llmClient = llm,
            toolRegistry = ToolRegistry(listOf(ListDirTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsMgr.hostDirFor(it) },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
        repo = ChatRepository(gatedDao, llm, loop, checkpoints, wsMgr)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        server.shutdown()
    }

    private fun testSettingsFlow(): MutableStateFlow<AppSettings> = MutableStateFlow(
        AppSettings(
            profiles = listOf(
                ModelProfile(
                    id = "default",
                    baseUrl = server.url("/v1").toString(),
                    apiKey = "sk-test",
                    model = "gpt-test",
                ),
            ),
        ),
    )

    @Test
    fun `deleteConversation stops and joins non-active streaming conversation without FK race`() = runBlocking {
        val convA = repo.createConversation(title = "streaming-A", agentMode = false)
        val convB = repo.createConversation(title = "notif-B", agentMode = false)
        val stoppedEntered = CompletableDeferred<Unit>()
        val stoppedGate = CompletableDeferred<Unit>()
        gatedDao.stoppedUpdateGateForConvId = convA
        gatedDao.stoppedUpdateEntered = stoppedEntered
        gatedDao.stoppedUpdateGate = stoppedGate

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(500, TimeUnit.MILLISECONDS)
                .setBody("""data: {"choices":[{"delta":{"content":"slow"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )

        val settingsFlow = testSettingsFlow()
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val activeId = MutableStateFlow<Long?>(convA)
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = {},
        )
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = { launcher.stop() },
            onToast = {},
            onStopStreamingAndJoin = { launcher.stopAndJoin(it) },
        )

        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convA },
                trimmedInput = "run on A",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = convA,
            ),
        )
        repeat(60) {
            if (baseDao.getMessages(convA).any { it.status == MessageStatus.STREAMING }) return@repeat
            delay(20)
        }
        assertTrue(baseDao.getMessages(convA).any { it.status == MessageStatus.STREAMING })

        // Notification opens convB without stopping convA's stream
        coordinator.selectConversation(scope, convB, stopActiveStream = false)
        repeat(40) {
            if (activeId.value == convB) return@repeat
            delay(20)
        }
        assertEquals(convB, activeId.value)
        assertTrue(launcher.streaming.value)

        // Delete non-active convA while its stream is still running
        coordinator.deleteConversation(scope, convA)
        stoppedEntered.await()
        // Conversation A must NOT be deleted until its NonCancellable STOPPED update completes
        delay(60)
        assertTrue("Conv A must remain until draining write completes", baseDao.getConversation(convA) != null)
        stoppedGate.complete(Unit)

        repeat(60) {
            if (baseDao.getConversation(convA) == null) return@repeat
            delay(20)
        }
        assertNull(baseDao.getConversation(convA))
        assertEquals(0, gatedDao.fkViolations.get())
        assertEquals(convB, activeId.value)
        assertFalse(launcher.streaming.value)
    }

    @Test
    fun `deleteConversation on unrelated conversation does not cancel active stream on another conversation`() = runBlocking {
        val convA = repo.createConversation(title = "streaming-A", agentMode = false)
        val convB = repo.createConversation(title = "other-B", agentMode = false)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(250, TimeUnit.MILLISECONDS)
                .setBody("""data: {"choices":[{"delta":{"content":"finished"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )
        val settingsFlow = testSettingsFlow()
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val activeId = MutableStateFlow<Long?>(convA)
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = {},
        )
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = { launcher.stop() },
            onToast = {},
            onStopStreamingAndJoin = { launcher.stopAndJoin(it) },
        )

        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convA },
                trimmedInput = "keep running",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = convA,
            ),
        )
        repeat(60) {
            if (baseDao.getMessages(convA).any { it.status == MessageStatus.STREAMING }) return@repeat
            delay(20)
        }
        // Switch active view to convB via notification, then delete convB
        coordinator.selectConversation(scope, convB, stopActiveStream = false)
        repeat(40) {
            if (activeId.value == convB) return@repeat
            delay(20)
        }
        coordinator.deleteConversation(scope, convB)

        repeat(80) {
            if (!launcher.streaming.value && baseDao.getConversation(convB) == null) return@repeat
            delay(25)
        }
        assertNull(baseDao.getConversation(convB))
        val assistantMsg = baseDao.getMessages(convA).lastOrNull { it.role == MessageRole.ASSISTANT }
        assertEquals(MessageStatus.DONE, assistantMsg?.status)
        assertEquals("finished", assistantMsg?.content)
    }

    @Test
    fun `cancelling queued Job 2 while Job 1 is draining does not drop Job 1 from stopAndJoin`() = runBlocking {
        val convA = repo.createConversation(title = "job1-A", agentMode = false)
        val convB = repo.createConversation(title = "job2-B", agentMode = false)
        val stoppedEntered = CompletableDeferred<Unit>()
        val stoppedGate = CompletableDeferred<Unit>()
        gatedDao.stoppedUpdateGateForConvId = convA
        gatedDao.stoppedUpdateEntered = stoppedEntered
        gatedDao.stoppedUpdateGate = stoppedGate

        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(500, TimeUnit.MILLISECONDS)
                .setBody("""data: {"choices":[{"delta":{"content":"first"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )
        val settingsFlow = testSettingsFlow()
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = {},
        )

        // Launch Job 1 on convA, wait until streaming, then stop() so Job 1 parks in NonCancellable cleanup
        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convA },
                trimmedInput = "msg1",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = convA,
            ),
        )
        repeat(60) {
            if (baseDao.getMessages(convA).any { it.status == MessageStatus.STREAMING }) return@repeat
            delay(20)
        }
        launcher.stop()
        stoppedEntered.await()

        // Launch Job 2 (which suspends waiting on Job 1), then immediately cancel Job 2
        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convB },
                trimmedInput = "msg2",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = convB,
            ),
        )
        delay(40)
        launcher.stop()
        delay(40)

        // stopAndJoin(convA) MUST still wait for Job 1 even though Job 2 already finished
        val joinJob = async { launcher.stopAndJoin(convA) }
        delay(80)
        assertFalse("stopAndJoin(convA) must remain suspended until Job 1 finishes draining", joinJob.isCompleted)

        stoppedGate.complete(Unit)
        joinJob.await()
        assertTrue(
            baseDao.getMessages(convA)
                .filter { it.role == MessageRole.ASSISTANT }
                .all { it.status == MessageStatus.STOPPED },
        )
    }

    @Test
    fun `rapid concurrent selectConversation calls never revert workspace or activeId to stale selection`() = runBlocking {
        wsMgr.createProject("ws-slow").getOrThrow()
        wsMgr.createProject("ws-fast").getOrThrow()
        val convSlow = repo.createConversation(title = "slow", workspaceId = "ws-slow")
        val convFast = repo.createConversation(title = "fast", workspaceId = "ws-fast")

        val slowEntered = CompletableDeferred<Unit>()
        val slowGate = CompletableDeferred<Unit>()
        gatedDao.getConversationGateForId = convSlow
        gatedDao.getConversationEntered = slowEntered
        gatedDao.getConversationGate = slowGate

        val activeId = MutableStateFlow<Long?>(null)
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = MutableStateFlow(AppSettings()),
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = {},
            onToast = {},
        )

        // Trigger slow notification open for convSlow, then immediately switch to convFast
        coordinator.selectConversation(scope, convSlow, stopActiveStream = false)
        slowEntered.await()

        coordinator.selectConversation(scope, convFast, stopActiveStream = true)
        repeat(50) {
            if (activeId.value == convFast && wsMgr.activeWorkspaceId.value == "ws-fast") return@repeat
            delay(20)
        }
        assertEquals(convFast, activeId.value)
        assertEquals("ws-fast", wsMgr.activeWorkspaceId.value)

        // Release slow convSlow DB read; it must NOT overwrite activeId or activeWorkspaceId
        slowGate.complete(Unit)
        delay(120)
        assertEquals(convFast, activeId.value)
        assertEquals("ws-fast", wsMgr.activeWorkspaceId.value)

        // Also test rapid drawer switch (stopActiveStream = true): convSlow -> convFast
        val slowEntered2 = CompletableDeferred<Unit>()
        val slowGate2 = CompletableDeferred<Unit>()
        gatedDao.getConversationEntered = slowEntered2
        gatedDao.getConversationGate = slowGate2

        coordinator.selectConversation(scope, convSlow, stopActiveStream = true)
        slowEntered2.await()
        coordinator.selectConversation(scope, convFast, stopActiveStream = true)
        repeat(50) {
            if (activeId.value == convFast && wsMgr.activeWorkspaceId.value == "ws-fast") return@repeat
            delay(20)
        }
        slowGate2.complete(Unit)
        delay(120)
        assertEquals(convFast, activeId.value)
        assertEquals("ws-fast", wsMgr.activeWorkspaceId.value)
    }

    @Test
    fun `pending attachments are restored on same-conversation pre-insert abort and deleted if switched`() = runBlocking {
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }
        val imgRestore = File(attachDir, "restore.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        }
        val imgDelete = File(attachDir, "delete_on_switch.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE1.toByte()))
        }
        val imgKeep = File(attachDir, "keep_committed.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE2.toByte()))
        }

        val pureConv = repo.createConversation(title = "pure", agentMode = false)
        val otherConv = repo.createConversation(title = "other", agentMode = true)
        val cmdStore = CustomCommandStore(filesDir)
        cmdStore.saveCommand(
            scope = CommandScope.GLOBAL,
            name = "goalcmd",
            description = "Goal command",
            template = "Ship \$ARGUMENTS",
            mode = CommandMode.GOAL,
        ).getOrThrow()

        val settingsFlow = testSettingsFlow()
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val activeId = MutableStateFlow<Long?>(pureConv)
        val toasts = CopyOnWriteArrayList<String>()
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            customCommandStore = cmdStore,
            onToast = { toasts += it },
        )
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = { launcher.stop() },
            onToast = { toasts += it },
            onStopStreamingAndJoin = { launcher.stopAndJoin(it) },
        )

        // Case A: Pure Chat + mode:goal custom command aborts before DB insert -> attachment restored on same conv
        coordinator.addImageAttachmentsWithImporter(scope, listOf("a")) { ImageImportResult(listOf(imgRestore.absolutePath)) }
        repeat(40) {
            if (coordinator.pendingAttachments.value.size == 1) return@repeat
            delay(20)
        }
        val claimedA = coordinator.pendingAttachments.value
        assertEquals(listOf(imgRestore.absolutePath), claimedA)
        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { pureConv },
                trimmedInput = "/goalcmd build",
                attachments = claimedA,
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = pureConv,
                onAttachmentsClaimed = coordinator::consumePendingAttachments,
                onAttachmentsReleased = { p, c -> coordinator.restoreOrDeletePendingAttachments(scope, c, p) },
            ),
        )
        repeat(60) {
            if (!launcher.streaming.value && coordinator.pendingAttachments.value.isNotEmpty()) return@repeat
            delay(20)
        }
        assertFalse(launcher.streaming.value)
        assertTrue("Toast should explain pure chat restriction", toasts.any { it.contains("纯对话模式不支持") })
        assertTrue("No message should be persisted on rejected goal command", baseDao.getMessages(pureConv).isEmpty())
        assertEquals(listOf(imgRestore.absolutePath), coordinator.pendingAttachments.value)
        assertTrue("Restored attachment file must stay on disk", imgRestore.exists())
        coordinator.consumePendingAttachments()

        // Case B: Conversation switches before launchGoal aborts -> orphaned file deleted instead of restored
        coordinator.addImageAttachmentsWithImporter(scope, listOf("b")) { ImageImportResult(listOf(imgDelete.absolutePath)) }
        repeat(40) {
            if (coordinator.pendingAttachments.value.size == 1) return@repeat
            delay(20)
        }
        val claimedB = coordinator.pendingAttachments.value
        val goalEntered = CompletableDeferred<Unit>()
        val goalGate = CompletableDeferred<Unit>()
        assertTrue(
            launcher.launchGoal(
                scope = scope,
                resolveOrCreateAgentConversationId = {
                    goalEntered.complete(Unit)
                    goalGate.await()
                    pureConv
                },
                cleanObjective = "should reject",
                maxAuditRounds = 2,
                attachments = claimedB,
                isCompacting = { false },
                initialConversationId = pureConv,
                onAttachmentsClaimed = coordinator::consumePendingAttachments,
                onAttachmentsReleased = { p, c -> coordinator.restoreOrDeletePendingAttachments(scope, c, p) },
            ),
        )
        goalEntered.await()
        activeId.value = otherConv
        goalGate.complete(Unit)
        repeat(60) {
            if (!launcher.streaming.value && !imgDelete.exists()) return@repeat
            delay(20)
        }
        assertFalse(launcher.streaming.value)
        assertTrue(coordinator.pendingAttachments.value.isEmpty())
        assertFalse("Orphaned file must be deleted when conversation switched before abort", imgDelete.exists())

        // Case C: Once user message is persisted, later HTTP error must NOT restore or delete attachment
        activeId.value = pureConv
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"error":{"message":"server err"}}"""))
        coordinator.addImageAttachmentsWithImporter(scope, listOf("c")) { ImageImportResult(listOf(imgKeep.absolutePath)) }
        repeat(40) {
            if (coordinator.pendingAttachments.value.size == 1) return@repeat
            delay(20)
        }
        val claimedC = coordinator.pendingAttachments.value
        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { pureConv },
                trimmedInput = "normal message",
                attachments = claimedC,
                planModeOverride = null,
                isCompacting = { false },
                initialConversationId = pureConv,
                onAttachmentsClaimed = coordinator::consumePendingAttachments,
                onAttachmentsReleased = { p, c -> coordinator.restoreOrDeletePendingAttachments(scope, c, p) },
            ),
        )
        repeat(60) {
            if (!launcher.streaming.value) return@repeat
            delay(25)
        }
        assertTrue(coordinator.pendingAttachments.value.isEmpty())
        assertTrue("Committed attachment file must remain on disk", imgKeep.exists())
        val savedUser = baseDao.getMessages(pureConv).firstOrNull { it.role == MessageRole.USER }
        assertTrue(savedUser?.attachmentsJson?.contains(imgKeep.name) == true)
    }
}
