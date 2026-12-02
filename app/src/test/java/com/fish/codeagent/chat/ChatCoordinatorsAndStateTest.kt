package com.fish.codeagent.chat

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.LlmRetryPolicy
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.review.CodeReviewEngine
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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

class ChatCoordinatorsAndStateTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var dao: FakeChatDao
    private lateinit var filesDir: File
    private lateinit var wsMgr: WorkspaceManager
    private lateinit var gitMgr: GitWorkspaceManager
    private lateinit var repo: ChatRepository
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        dao = FakeChatDao()
        filesDir = tmp.newFolder("coord_files")
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        val paths = RuntimePaths(filesDir, "/tmp")
        val runtime = LinuxRuntime(paths)
        wsMgr = WorkspaceManager(paths, runtime)
        val llm = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)
        gitMgr = GitWorkspaceManager(runtime, wsMgr, llm)
        val checkpoints = CheckpointManager(filesDir)
        val loop = AgentLoop(
            dao = dao,
            llmClient = llm,
            toolRegistry = ToolRegistry(listOf(ListDirTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsMgr.hostDirFor(it) },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
        repo = ChatRepository(dao, llm, loop, checkpoints, wsMgr)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        server.shutdown()
    }

    @Test
    fun `ChatSessionCoordinator initialize preserves deep-linked activeId instead of overwriting`() = runBlocking {
        val c1 = repo.createConversation(title = "first")
        val c2 = repo.createConversation(title = "deep-linked")
        val activeId = MutableStateFlow<Long?>(c2)
        val metaStore = ConversationMetadataStore(filesDir, eagerLoad = false)
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val settingsFlow = MutableStateFlow(AppSettings())
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            metadataStore = metaStore,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = {},
            onToast = {},
        )

        coordinator.initialize(scope)
        delay(200)
        assertEquals(c2, activeId.value)
        assertTrue(c1 != c2)
    }

    @Test
    fun `ChatSessionCoordinator importJson restores pinned metadata and lazy store loads asynchronously`() = runBlocking {
        val c1 = repo.createConversation(title = "pinned-src")
        val (_, exported) = repo.exportConversationJson(c1, pinned = true).getOrThrow()

        val metaStore = ConversationMetadataStore(filesDir, eagerLoad = false)
        val activeId = MutableStateFlow<Long?>(c1)
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = MutableStateFlow(AppSettings()),
            workspaceManager = wsMgr,
            metadataStore = metaStore,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = {},
            onToast = {},
        )

        var importedId: Long? = null
        coordinator.importJson(scope, exported) { importedId = it }
        repeat(40) {
            if (importedId != null) return@repeat
            delay(25)
        }
        assertTrue(importedId != null && importedId != c1)
        val newId = checkNotNull(importedId)
        assertTrue("Pinned flag from exported metadata should be restored", metaStore.isPinned(newId))

        // Verify lazy ConversationMetadataStore loads persisted pin after ensureLoaded()
        val freshLazyStore = ConversationMetadataStore(filesDir, eagerLoad = false)
        assertFalse(freshLazyStore.isPinned(newId))
        freshLazyStore.ensureLoaded()
        assertTrue(freshLazyStore.isPinned(newId))
    }

    @Test
    fun `ChatTurnLauncher blocks double-tap TOCTOU race and contains unexpected exceptions`() = runBlocking {
        val convId = repo.createConversation(title = "race", agentMode = false)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(300, TimeUnit.MILLISECONDS)
                .setBody("""data: {"choices":[{"delta":{"content":"ok"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )
        val settingsFlow = MutableStateFlow(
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
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val toasts = mutableListOf<String>()
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = { toasts += it },
        )

        val firstAccepted = launcher.launchSend(
            scope = scope,
            resolveOrCreateConversationId = { convId },
            trimmedInput = "hello",
            attachments = emptyList(),
            planModeOverride = null,
            isCompacting = { false },
        )
        val secondAccepted = launcher.launchSend(
            scope = scope,
            resolveOrCreateConversationId = { convId },
            trimmedInput = "duplicate tap",
            attachments = emptyList(),
            planModeOverride = null,
            isCompacting = { false },
        )
        assertTrue(firstAccepted)
        assertFalse("Second concurrent tap must be rejected synchronously", secondAccepted)

        repeat(40) {
            if (!launcher.streaming.value) return@repeat
            delay(25)
        }
        assertFalse(launcher.streaming.value)
        assertEquals(1, server.requestCount)

        // Verify unexpected exception in settingsFlow is caught and reported via toast instead of crashing scope
        val failingLauncher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = flow { error("boom settings") },
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = { toasts += it },
        )
        assertTrue(
            failingLauncher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convId },
                trimmedInput = "trigger error",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
            ),
        )
        repeat(40) {
            if (!failingLauncher.streaming.value) return@repeat
            delay(25)
        }
        assertFalse(failingLauncher.streaming.value)
        assertTrue(toasts.any { it.contains("boom settings") })
    }

    @Test
    fun `removeImageAttachment deletes abandoned file inside attachments dir`() = runBlocking {
        val attachDir = File(filesDir, "attachments").apply { mkdirs() }
        val img = File(attachDir, "abandoned.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = MutableStateFlow(AppSettings()),
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = MutableStateFlow(null),
            onStopStreaming = {},
            onToast = {},
        )
        coordinator.removeImageAttachment(scope, img.absolutePath)
        repeat(30) {
            if (!img.exists()) return@repeat
            delay(20)
        }
        assertFalse("Removed pending attachment must be cleaned up from disk", img.exists())
    }

    @Test
    fun `ChatTurnLauncher resets streaming to false on Dispatchers Unconfined immediate failure and cancelled scope`() = runBlocking {
        val convId = repo.createConversation(title = "unconfined", agentMode = false)
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val toasts = mutableListOf<String>()
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = flow { error("instant unconfined boom") },
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = { toasts += it },
        )

        val unconfinedScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val accepted = launcher.launchSend(
                scope = unconfinedScope,
                resolveOrCreateConversationId = { convId },
                trimmedInput = "hi",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
            )
            assertTrue(accepted)
            assertFalse("streaming must reset to false after immediate unconfined throw", launcher.streaming.value)
            assertTrue(toasts.any { it.contains("instant unconfined boom") })
        } finally {
            unconfinedScope.cancel()
        }

        // Also verify pre-cancelled scope cannot leave streaming stuck true
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.IO).apply { cancel() }
        launcher.launchSend(
            scope = cancelledScope,
            resolveOrCreateConversationId = { convId },
            trimmedInput = "cancelled",
            attachments = emptyList(),
            planModeOverride = null,
            isCompacting = { false },
        )
        assertFalse("streaming must reset to false on already-cancelled scope", launcher.streaming.value)
    }

    @Test
    fun `ChatSessionCoordinator cancels stale code review on workspace switch and ignores late result`() = runBlocking {
        val gate = CompletableDeferred<AppSettings>()
        val llm = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)
        val engine = CodeReviewEngine.fromGitManager(llm, gitMgr)
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = flow { emit(gate.await()) },
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = MutableStateFlow(null),
            onStopStreaming = {},
            onToast = {},
        )

        coordinator.startCodeReview(scope, engine, "wsA")
        assertEquals("wsA", coordinator.reviewState.value.workspaceId)
        assertTrue(coordinator.reviewState.value.isLoading)

        coordinator.resetReviewIfWorkspaceChanged("wsB")
        assertEquals("wsB", coordinator.reviewState.value.workspaceId)
        assertFalse(coordinator.reviewState.value.isLoading)

        gate.complete(AppSettings())
        delay(150)

        assertEquals("wsB", coordinator.reviewState.value.workspaceId)
        assertFalse(coordinator.reviewState.value.isLoading)
        assertEquals(null, coordinator.reviewState.value.error)
        assertEquals(null, coordinator.reviewState.value.report)
    }

    @Test
    fun `ChatTurnLauncher stopAndJoin waits for cancelled stream cleanup before deleteConversation`() = runBlocking {
        val convId = repo.createConversation(title = "stop-join", agentMode = false)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBodyDelay(500, TimeUnit.MILLISECONDS)
                .setBody("""data: {"choices":[{"delta":{"content":"slow"}}]}""" + "\n\ndata: [DONE]\n\n"),
        )
        val settingsFlow = MutableStateFlow(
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
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val launcher = ChatTurnLauncher(
            repository = repo,
            settingsFlow = settingsFlow,
            workspaceManager = wsMgr,
            signalCoordinator = signals,
            onToast = {},
        )
        assertTrue(
            launcher.launchSend(
                scope = scope,
                resolveOrCreateConversationId = { convId },
                trimmedInput = "hello slow",
                attachments = emptyList(),
                planModeOverride = null,
                isCompacting = { false },
            ),
        )
        // Wait until PureChatStreamer inserts the STREAMING placeholder
        repeat(40) {
            if (dao.getMessages(convId).any { it.status == MessageStatus.STREAMING }) return@repeat
            delay(20)
        }
        launcher.stopAndJoin()
        val assistantRows = dao.getMessages(convId).filter { it.role == MessageRole.ASSISTANT }
        assertTrue(
            "stopAndJoin must await NonCancellable STOPPED persistence before returning",
            assistantRows.all { it.status == MessageStatus.STOPPED },
        )
    }

    @Test
    fun `ChatSessionCoordinator rejects deleted notification conversation ID and falls back cleanly`() = runBlocking {
        val validId = repo.createConversation(title = "alive")
        val deletedId = 9999L
        val activeId = MutableStateFlow<Long?>(null)
        val toasts = mutableListOf<String>()
        val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
        val coordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = MutableStateFlow(AppSettings()),
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = activeId,
            onStopStreaming = {},
            onToast = { toasts += it },
        )

        coordinator.selectConversation(scope, deletedId, stopActiveStream = false)
        repeat(40) {
            if (toasts.isNotEmpty() && activeId.value == validId) return@repeat
            delay(25)
        }
        assertEquals(validId, activeId.value)
        assertTrue(toasts.any { it.contains("不存在") })

        // Preselected deleted ID during initialize must also fall back to validId
        val staleActiveId = MutableStateFlow<Long?>(deletedId)
        val initCoordinator = ChatSessionCoordinator(
            repository = repo,
            settingsFlow = MutableStateFlow(AppSettings()),
            workspaceManager = wsMgr,
            metadataStore = null,
            signalCoordinator = signals,
            activeId = staleActiveId,
            onStopStreaming = {},
            onToast = {},
        )
        initCoordinator.initialize(scope)
        repeat(40) {
            if (staleActiveId.value == validId) return@repeat
            delay(25)
        }
        assertEquals(validId, staleActiveId.value)
    }

    @Test
    fun `ChatSessionCoordinator addImageAttachments caps concurrent imports at 3 and cleans up stale late imports`() = runBlocking {
        ImageAttachmentHelper.configureAttachmentsDir(filesDir)
        try {
            val attachDir = File(filesDir, "attachments").apply { mkdirs() }
            val files = (1..5).map { idx ->
                File(attachDir, "img_$idx.jpg").apply { writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), idx.toByte())) }
            }
            val signals = ChatWorkspaceSignalCoordinator(wsMgr, gitMgr)
            val coordinator = ChatSessionCoordinator(
                repository = repo,
                settingsFlow = MutableStateFlow(AppSettings()),
                workspaceManager = wsMgr,
                metadataStore = null,
                signalCoordinator = signals,
                activeId = MutableStateFlow(1L),
                onStopStreaming = {},
                onToast = {},
            )

            // Two concurrent imports of 2 files each (4 total) -> capped atomically at 3, overflow 4th file deleted
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val dummyItems = listOf("u1", "u2")
            coordinator.addImageAttachmentsWithImporter(scope, dummyItems) {
                gate1.await()
                ImageImportResult(listOf(files[0].absolutePath, files[1].absolutePath))
            }
            coordinator.addImageAttachmentsWithImporter(scope, dummyItems) {
                gate2.await()
                ImageImportResult(listOf(files[2].absolutePath, files[3].absolutePath))
            }
            gate1.complete(Unit)
            gate2.complete(Unit)
            repeat(40) {
                if (coordinator.pendingAttachments.value.size == 3 && files.take(4).count { it.exists() } == 3) {
                    return@repeat
                }
                delay(25)
            }
            assertEquals(3, coordinator.pendingAttachments.value.size)
            val surviving = files.take(4).filter { it.exists() }
            assertEquals("Exactly 3 of 4 concurrently imported files must survive", 3, surviving.size)
            assertEquals(surviving.map { it.absolutePath }.toSet(), coordinator.pendingAttachments.value.toSet())

            // Late-finishing import after consumePendingAttachments must be discarded and deleted
            val lateGate = CompletableDeferred<Unit>()
            coordinator.consumePendingAttachments()
            coordinator.addImageAttachmentsWithImporter(scope, listOf("u5")) {
                lateGate.await()
                ImageImportResult(listOf(files[4].absolutePath))
            }
            delay(40)
            coordinator.consumePendingAttachments()
            lateGate.complete(Unit)
            repeat(40) {
                if (!files[4].exists()) return@repeat
                delay(25)
            }
            assertTrue(coordinator.pendingAttachments.value.isEmpty())
            assertFalse("Stale late import must be deleted from disk", files[4].exists())
        } finally {
            ImageAttachmentHelper.resetConfiguredAttachmentsDirForTest()
        }
    }

    @Test
    fun `ChatRepository deleteConversation cleans up ToolOutputSpillStore logs and invokes alert cleaner`() = runBlocking {
        val spillStore = ToolOutputSpillStore(filesDir)
        var clearedAlertConvId: Long? = null
        val llm = OpenAiCompatClient(OkHttpClient(), retryPolicy = LlmRetryPolicy.NONE)
        val checkpoints = CheckpointManager(filesDir)
        val loop = AgentLoop(
            dao = dao,
            llmClient = llm,
            toolRegistry = ToolRegistry(listOf(ListDirTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsMgr.hostDirFor(it) },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
        val repoWithSpill = ChatRepository(
            dao = dao,
            llmClient = llm,
            agentLoop = loop,
            checkpointManager = checkpoints,
            workspaceManager = wsMgr,
            toolOutputSpillStore = spillStore,
            onClearConversationAlerts = { clearedAlertConvId = it },
        )
        val convId = repoWithSpill.createConversation(title = "spill-cleanup")
        val spillRes = spillStore.spillIfNeeded(convId, "run_command", "x".repeat(40_000), inlineLimitChars = 100)
        assertTrue(spillRes.spilled)
        val outputId = requireNotNull(spillRes.outputId)
        assertTrue(spillStore.resolveOutputFile(convId, outputId).isSuccess)

        repoWithSpill.deleteConversation(convId)
        assertTrue(
            "Spill logs for deleted conversation must be removed",
            spillStore.resolveOutputFile(convId, outputId).isFailure,
        )
        assertEquals(convId, clearedAlertConvId)
    }

    @Test
    fun `buildChatUiStateFlow prevents cross-conversation message flash until target messages emit`() = runBlocking {
        val c1 = repo.createConversation(title = "conv-1")
        val c2 = repo.createConversation(title = "conv-2")
        val conv1 = dao.getConversation(c1)!!
        val conv2 = dao.getConversation(c2)!!
        val m1 = MessageEntity(id = 1, conversationId = c1, role = MessageRole.USER, content = "only in c1", createdAt = 1)
        val m2 = MessageEntity(id = 2, conversationId = c2, role = MessageRole.USER, content = "only in c2", createdAt = 2)

        val activeIdFlow = MutableStateFlow<Long?>(c1)
        val messagesFlow = MutableStateFlow<Pair<Long?, List<MessageEntity>>>(c1 to listOf(m1))
        val uiFlow = buildChatUiStateFlow(
            conversationsFlow = flowOf(listOf(conv1, conv2) to emptySet()),
            effectiveActiveIdFlow = activeIdFlow,
            messagesFlow = messagesFlow,
            streamingFlow = MutableStateFlow(false),
            compactingFlow = MutableStateFlow(false),
            settingsFlow = flowOf(AppSettings()),
            repository = repo,
            workspaceManager = wsMgr,
            rulesFileNameFlow = MutableStateFlow(null),
            gitChangesFlow = MutableStateFlow(0),
            workspaceFilesFlow = MutableStateFlow(emptyList()),
            invocableSkillsFlow = MutableStateFlow(emptyList()),
            enabledSkillCountFlow = MutableStateFlow(0),
            availableCommandsFlow = MutableStateFlow(emptyList()),
            pendingAttachmentsFlow = MutableStateFlow(emptyList()),
            toastFlow = MutableStateFlow(null),
        )

        val state1 = uiFlow.first()
        assertEquals(c1, state1.messagesLoadedForId)
        assertEquals(listOf(m1), state1.messages)

        // Switch activeId to c2 BEFORE messagesFlow emits c2's messages
        activeIdFlow.value = c2
        val intermediate = uiFlow.first()
        assertEquals(c2, intermediate.activeConversationId)
        assertEquals("Intermediate state must not mark c2 loaded yet", null, intermediate.messagesLoadedForId)
        assertTrue("Intermediate state must not flash c1 messages under c2", intermediate.messages.isEmpty())

        // Once c2's messages arrive, UI state exposes them cleanly
        messagesFlow.value = c2 to listOf(m2)
        val loaded = uiFlow.first()
        assertEquals(c2, loaded.messagesLoadedForId)
        assertEquals(listOf(m2), loaded.messages)
    }
}
