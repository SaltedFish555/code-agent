package com.fish.codeagent

import android.content.Context
import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.AgentNotificationEvent
import com.fish.codeagent.agent.AgentNotificationManager
import com.fish.codeagent.agent.AgentRunService
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.ContextCompactor
import com.fish.codeagent.agent.SessionUsageTracker
import com.fish.codeagent.agent.SteeringQueue
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.WebSearchTool
import com.fish.codeagent.chat.ChatRepository
import com.fish.codeagent.chat.ConversationMetadataStore
import com.fish.codeagent.chat.ImageAttachmentHelper
import com.fish.codeagent.chat.data.ChatDatabase
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.commands.CustomCommandStore
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookStore
import com.fish.codeagent.mcp.McpManager
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.permissions.PermissionRuleEngine
import com.fish.codeagent.permissions.PermissionStore
import com.fish.codeagent.review.CodeReviewEngine
import com.fish.codeagent.review.GuardianReviewer
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RootfsInstaller
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.settings.SettingsStore
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.workspace.GitWorkspaceManager
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.Closeable
import java.util.concurrent.TimeUnit

class AppContainer(context: Context) : Closeable {
    val appContext: Context = context.applicationContext
    private val backgroundInitScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        ImageAttachmentHelper.configureAttachmentsDir(appContext.filesDir)
    }

    val notificationManager: AgentNotificationManager = AgentNotificationManager(appContext)

    private val _pendingOpenConversationId = MutableStateFlow<Long?>(null)
    val pendingOpenConversationId: StateFlow<Long?> = _pendingOpenConversationId.asStateFlow()

    fun requestOpenConversation(conversationId: Long) {
        if (conversationId > 0L) {
            _pendingOpenConversationId.value = conversationId
        }
    }

    fun consumePendingOpenConversation() {
        _pendingOpenConversationId.value = null
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val settingsStore: SettingsStore = SettingsStore(appContext)
    val runtimePaths: RuntimePaths = RuntimePaths.from(appContext)
    val rootfsInstaller: RootfsInstaller = RootfsInstaller(
        paths = runtimePaths,
        httpClient = httpClient,
        eagerReadState = false,
    )
    val linuxRuntime: LinuxRuntime = LinuxRuntime(runtimePaths)
    val backgroundTaskManager: BackgroundTaskManager = BackgroundTaskManager(appContext.filesDir, linuxRuntime)
    val workspaceManager: WorkspaceManager = WorkspaceManager(runtimePaths, linuxRuntime)
    val checkpointManager: CheckpointManager = CheckpointManager(appContext.filesDir)
    val conversationMetadataStore: ConversationMetadataStore =
        ConversationMetadataStore(appContext.filesDir, eagerLoad = false)
    val memoryStore: MemoryStore = MemoryStore(appContext.filesDir)
    val todoStore: TodoStore = TodoStore(appContext.filesDir, preloadScope = backgroundInitScope)
    val sessionUsageTracker: SessionUsageTracker = SessionUsageTracker()
    val steeringQueue: SteeringQueue = SteeringQueue()
    val toolOutputSpillStore: ToolOutputSpillStore = ToolOutputSpillStore(appContext.filesDir)
    val hookStore: HookStore = HookStore(appContext.filesDir)
    val hookEngine: HookEngine = HookEngine.forLinuxRuntime(hookStore, linuxRuntime)
    val permissionStore: PermissionStore = PermissionStore(appContext.filesDir)
    val permissionRuleEngine: PermissionRuleEngine = PermissionRuleEngine(permissionStore)
    val subagentStore: SubagentStore = SubagentStore(appContext.filesDir)
    val customCommandStore: CustomCommandStore = CustomCommandStore(appContext.filesDir)

    val chatDatabase: ChatDatabase = ChatDatabase.create(appContext)
    val llmClient: OpenAiCompatClient = OpenAiCompatClient(httpClient)
    val gitWorkspaceManager: GitWorkspaceManager = GitWorkspaceManager(linuxRuntime, workspaceManager, llmClient)
    val gitBranchStashManager = gitWorkspaceManager.branchStashManager
    val guardianReviewer: GuardianReviewer = GuardianReviewer(llmClient)
    val codeReviewEngine: CodeReviewEngine = CodeReviewEngine.fromGitManager(llmClient, gitWorkspaceManager)
    val contextCompactor: ContextCompactor = ContextCompactor(chatDatabase.chatDao(), llmClient)

    val mcpManager: McpManager = McpManager.forLinuxRuntime(
        httpClient = httpClient,
        paths = runtimePaths,
        runtime = linuxRuntime,
        resolveActiveWorkspace = {
            val hostDir = workspaceManager.hostDirFor(workspaceManager.activeWorkspaceId.value)
            hostDir.name to hostDir
        },
        resolveSandboxConfig = { settingsStore.settings.first().toSandboxConfig() },
    )
    val skillManager: SkillManager = SkillManager.forContext(appContext)

    private val searchSettingsProvider: suspend () -> com.fish.codeagent.agent.tools.SearchSettings = {
        settingsStore.settings.first().toSearchSettings()
    }

    val subagentRunner: SubagentRunner = SubagentRunner(
        llmClient = llmClient,
        subagentStore = subagentStore,
        toolProvider = { toolRegistry.resolveAllTools() },
        isLinuxReady = linuxRuntime::isReady,
        permissionRuleEngine = permissionRuleEngine,
        hookEngine = hookEngine,
        sessionUsageTracker = sessionUsageTracker,
    )
    val toolRegistry: ToolRegistry = ToolRegistry.createDefault(
        runtime = linuxRuntime,
        httpClient = httpClient,
        searchSettingsProvider = searchSettingsProvider,
        dynamicToolsProvider = { mcpManager.resolveEnabledTools(settingsStore.settings.first().mcpServers) },
        skillManager = skillManager,
        memoryStore = memoryStore,
        todoStore = todoStore,
        toolOutputSpillStore = toolOutputSpillStore,
        backgroundTaskManager = backgroundTaskManager,
        subagentStore = subagentStore,
        subagentRunner = subagentRunner,
    )
    val webSearchTool: WebSearchTool = (toolRegistry.find("web_search") as? WebSearchTool)
        ?: WebSearchTool(httpClient = httpClient, settingsProvider = searchSettingsProvider)

    init {
        backgroundInitScope.launch {
            SafeFileIo.safeRunCatching { rootfsInstaller.refreshStatusAsync() }
            SafeFileIo.safeRunCatching { workspaceManager.refreshWorkspaces() }
            SafeFileIo.safeRunCatching { ImageAttachmentHelper.warmCanonicalAttachmentsDir() }
            SafeFileIo.safeRunCatching { conversationMetadataStore.ensureLoaded() }
            SafeFileIo.safeRunCatching { runtimePaths.ensureSandboxPreloadExtracted(appContext) }
        }
    }
    val agentLoop: AgentLoop = AgentLoop(
        dao = chatDatabase.chatDao(),
        llmClient = llmClient,
        toolRegistry = toolRegistry,
        checkpointManager = checkpointManager,
        resolveWorkspaceHostDir = workspaceManager::hostDirFor,
        resolveWorkspaceGuestPath = workspaceManager::guestPathFor,
        isLinuxReady = linuxRuntime::isReady,
        contextCompactor = contextCompactor,
        memoryStore = memoryStore,
        onForegroundStatus = { convId, status -> AgentRunService.updateStatus(appContext, status, convId) },
        onAgentEvent = notificationManager::onEvent,
        resolveSkillsCatalog = skillManager::buildPromptCatalog,
        guardianReviewer = guardianReviewer,
        todoStore = todoStore,
        sessionUsageTracker = sessionUsageTracker,
        steeringQueue = steeringQueue,
        toolOutputSpillStore = toolOutputSpillStore,
        hookEngine = hookEngine,
        subagentStore = subagentStore,
        permissionRuleEngine = permissionRuleEngine,
        resolveToolExposureOptions = { settingsStore.settings.first().toToolExposureOptions() },
        hasBackgroundTasksForConversation = { convId -> backgroundTaskManager.listTasks(convId).isNotEmpty() },
    )
    val chatRepository: ChatRepository = ChatRepository(
        dao = chatDatabase.chatDao(),
        llmClient = llmClient,
        agentLoop = agentLoop,
        checkpointManager = checkpointManager,
        workspaceManager = workspaceManager,
        contextCompactor = contextCompactor,
        todoStore = todoStore,
        sessionUsageTracker = sessionUsageTracker,
        steeringQueue = steeringQueue,
        backgroundTaskManager = backgroundTaskManager,
        subagentRunner = subagentRunner,
        toolOutputSpillStore = toolOutputSpillStore,
        onClearConversationAlerts = { convId ->
            notificationManager.onEvent(AgentNotificationEvent.ClearApproval(convId))
            notificationManager.onEvent(AgentNotificationEvent.ClearQuestion(convId))
            notificationManager.clearAllAlerts()
        },
    )

    override fun close() {
        SafeFileIo.safeRunCatching { backgroundInitScope.cancel() }
        SafeFileIo.safeRunCatching { todoStore.close() }
        SafeFileIo.safeRunCatching { mcpManager.closeAll() }
        SafeFileIo.safeRunCatching { backgroundTaskManager.close() }
    }
}
