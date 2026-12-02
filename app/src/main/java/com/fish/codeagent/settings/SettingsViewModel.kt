package com.fish.codeagent.settings

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.tools.EditToolMode
import com.fish.codeagent.agent.tools.SearchProvider
import com.fish.codeagent.agent.tools.SearchSettings
import com.fish.codeagent.agent.tools.WebSearchTool
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.mcp.McpManager
import com.fish.codeagent.mcp.McpServerConfig
import com.fish.codeagent.mcp.McpServerStatus
import com.fish.codeagent.runtime.AptMirror
import com.fish.codeagent.runtime.InstallState
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RootfsInstaller
import com.fish.codeagent.runtime.RootfsSource
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SettingsUiState(
    val isLoaded: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val installState: InstallState = InstallState.NotInstalled,
    val diskUsageBytes: Long = 0L,
    val testingConnection: Boolean = false,
    val connectionMessage: String? = null,
    val discoveredModels: List<String> = emptyList(),
    val testingSearch: Boolean = false,
    val searchTestMessage: String? = null,
    val mcpStatuses: Map<String, McpServerStatus> = emptyMap(),
    val runningSelfCheck: Boolean = false,
    val selfCheckOutput: String? = null,
    val toastMessage: String? = null,
)

class SettingsViewModel(
    private val settingsStore: SettingsStore,
    private val llmClient: OpenAiCompatClient,
    private val webSearchTool: WebSearchTool,
    private val mcpManager: McpManager,
    private val installer: RootfsInstaller,
    private val runtime: LinuxRuntime,
) : ViewModel() {
    private val diskUsage = MutableStateFlow(0L)
    private val testingConn = MutableStateFlow(false)
    private val connMsg = MutableStateFlow<String?>(null)
    private val models = MutableStateFlow<List<String>>(emptyList())
    private val testingSearch = MutableStateFlow(false)
    private val searchMsg = MutableStateFlow<String?>(null)
    private val checkingEnv = MutableStateFlow(false)
    private val checkOut = MutableStateFlow<String?>(null)
    private val toast = MutableStateFlow<String?>(null)

    private val probeState = combine(testingConn, connMsg, models, checkingEnv, checkOut) { tc, cm, m, ce, co ->
        ProbeSnapshot(tc, cm, m, ce, co)
    }

    private val auxState = combine(testingSearch, searchMsg, mcpManager.statuses, toast) { ts, sm, mcp, t ->
        AuxSnapshot(ts, sm, mcp, t)
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        settingsStore.settings,
        installer.state,
        diskUsage,
        probeState,
        auxState,
    ) { settings, installState, usage, probe, aux ->
        SettingsUiState(
            isLoaded = true,
            settings = settings,
            installState = installState,
            diskUsageBytes = usage,
            testingConnection = probe.testingConn,
            connectionMessage = probe.connMsg,
            discoveredModels = probe.models,
            testingSearch = aux.testingSearch,
            searchTestMessage = aux.searchMsg,
            mcpStatuses = aux.mcpStatuses,
            runningSelfCheck = probe.checkingEnv,
            selfCheckOutput = probe.checkOut,
            toastMessage = aux.toast,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = SettingsUiState(),
    )

    init {
        refreshDiskUsage()
    }

    fun consumeToast() {
        toast.value = null
    }

    fun clearConnectionProbe() {
        connMsg.value = null
        models.value = emptyList()
    }

    private fun launchSafe(errorPrefix: String, block: suspend () -> Unit) {
        viewModelScope.launch {
            SafeFileIo.safeRunCatching { block() }.onFailure { e ->
                toast.value = "$errorPrefix：${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun saveSetting(errorPrefix: String, successToast: String, action: suspend () -> Unit) =
        launchSafe(errorPrefix) {
            action()
            toast.value = successToast
        }

    private fun launchGuarded(
        flag: MutableStateFlow<Boolean>,
        onError: (String) -> Unit,
        block: suspend () -> Unit,
    ) {
        if (!flag.compareAndSet(expect = false, update = true)) return
        viewModelScope.launch {
            try {
                SafeFileIo.safeRunCatching { block() }
                    .onFailure { e -> onError(e.message ?: e.javaClass.simpleName) }
            } finally {
                flag.value = false
            }
        }
    }

    fun saveProfile(profile: ModelProfile, systemPrompt: String) =
        saveSetting("保存模型配置失败", "模型配置「${profile.name.ifBlank { profile.model }}」已保存并启用") {
            settingsStore.saveProfile(profile = profile, systemPrompt = systemPrompt, makeActive = true)
        }

    fun selectActiveProfile(profileId: String) = launchSafe("切换模型配置失败") {
        clearConnectionProbe()
        settingsStore.selectActiveProfile(profileId)
    }

    fun deleteProfile(profileId: String) = launchSafe("删除模型配置失败") {
        val deleted = settingsStore.deleteProfile(profileId)
        if (deleted) clearConnectionProbe()
        toast.value = if (deleted) "已删除模型配置" else "至少保留一个模型配置"
    }

    fun testConnection(
        baseUrl: String,
        apiKey: String,
        model: String,
        customHeaders: Map<String, String> = emptyMap(),
    ) = launchGuarded(testingConn, onError = { connMsg.value = "连接失败：$it" }) {
        connMsg.value = null
        models.value = emptyList()
        llmClient.testConnection(
            LlmConfig(
                baseUrl = baseUrl,
                apiKey = apiKey,
                model = model,
                customHeaders = ModelProfile.sanitizeHeaders(customHeaders),
            ),
        ).fold(
            onSuccess = { list ->
                models.value = list.take(15)
                connMsg.value = if (list.isNotEmpty()) "连接成功，获取到 ${list.size} 个可用模型" else "连接成功（服务未返回模型列表）"
            },
            onFailure = { err -> connMsg.value = "连接失败：${err.message}" },
        )
    }

    fun saveSearch(provider: SearchProvider, apiKey: String) =
        saveSetting("保存搜索配置失败", "搜索引擎已保存为 ${provider.displayName}") {
            settingsStore.saveSearchSettings(provider, apiKey)
        }

    fun saveMcpServer(server: McpServerConfig) =
        saveSetting("保存 MCP 服务失败", "MCP 服务「${server.name.ifBlank { "MCP 服务" }}」已保存") {
            mcpManager.invalidate(server.id)
            settingsStore.saveMcpServer(server)
        }

    fun toggleMcpServer(serverId: String, enabled: Boolean) = launchSafe("更新 MCP 状态失败") {
        if (!enabled) mcpManager.invalidate(serverId)
        settingsStore.toggleMcpServer(serverId, enabled)
    }

    fun deleteMcpServer(serverId: String) = saveSetting("删除 MCP 服务失败", "已删除 MCP 服务") {
        mcpManager.invalidate(serverId)
        settingsStore.deleteMcpServer(serverId)
    }

    fun testMcpServer(server: McpServerConfig) = launchSafe("MCP 测试异常") {
        mcpManager.testAndDiscover(server).fold(
            onSuccess = { tools -> toast.value = "MCP 连接成功，发现 ${tools.size} 个工具" },
            onFailure = { err -> toast.value = "MCP 连接失败：${err.message?.take(80)}" },
        )
    }

    fun testSearch(provider: SearchProvider, apiKey: String) =
        launchGuarded(testingSearch, onError = { searchMsg.value = "测试失败：$it" }) {
            searchMsg.value = null
            val res = webSearchTool.searchDirect("Python official documentation", 3, SearchSettings(provider, apiKey))
            searchMsg.value = if (res.success) "测试成功：${res.summary}" else "测试失败：${res.output.take(160)}"
        }

    fun saveRootfsUrl(url: String) = saveSetting("保存镜像地址失败", "镜像地址已保存") {
        settingsStore.saveRootfsUrl(url)
    }

    fun selectMirror(mirror: AptMirror) = saveSetting("切换软件源失败", "apt 软件源已切换为 ${mirror.displayName}") {
        settingsStore.saveAptMirror(mirror)
        installer.updateMirror(mirror)
    }

    fun updateApprovalPolicy(policy: ApprovalPolicy) =
        saveSetting("更新审批策略失败", "审批策略已切换为 ${policy.displayName}") {
            settingsStore.saveApprovalPolicy(policy)
        }

    fun updateMaxAgentSteps(maxSteps: Int) =
        saveSetting("更新最大步数失败", "单次任务最大步数已设为 $maxSteps") {
            settingsStore.saveMaxAgentSteps(maxSteps)
        }

    fun updateAutoCompact(enabled: Boolean) = saveSetting(
        "更新自动压缩失败",
        if (enabled) "已开启 80% 自动上下文压缩" else "已关闭自动压缩（仍可手动 /compact）",
    ) { settingsStore.saveAutoCompactEnabled(enabled) }

    fun updateEditToolMode(mode: EditToolMode) =
        saveSetting("更新编辑策略失败", "文件编辑工具策略已切换为 ${mode.displayName}") {
            settingsStore.saveEditToolMode(mode)
        }

    fun updateEnableCodeIntelTools(enabled: Boolean) = saveSetting(
        "更新扩展工具开关失败",
        if (enabled) "已启用 repo_map / diagnostics 代码智能工具" else "已隐藏代码智能扩展工具（保持精简上下文）",
    ) { settingsStore.saveEnableCodeIntelTools(enabled) }

    fun updateSandboxConfig(config: SandboxConfig, toastText: String = "沙箱配置已保存") =
        saveSetting("保存沙箱配置失败", toastText) { settingsStore.saveSandboxConfig(config) }

    fun updateSandboxMode(mode: SandboxMode) =
        saveSetting("保存沙箱档位失败", "沙箱已切换为 ${mode.displayName}") { settingsStore.saveSandboxMode(mode) }

    fun updateSandboxNetworkMode(networkMode: SandboxNetworkMode) =
        saveSetting("保存网络策略失败", "沙箱网络已设为 ${networkMode.displayName}") {
            settingsStore.saveSandboxNetworkMode(networkMode)
        }

    fun updateSandboxAllowedDomains(domains: List<String>, toastText: String) =
        saveSetting("保存域名白名单失败", toastText) { settingsStore.saveSandboxAllowedDomains(domains) }

    fun updateSandboxProtectSensitiveFiles(enabled: Boolean) = saveSetting(
        "保存敏感文件保护失败",
        if (enabled) "已开启敏感文件保护" else "已关闭敏感文件保护",
    ) { settingsStore.saveSandboxProtectSensitiveFiles(enabled) }

    fun updateSandboxAutoApprove(enabled: Boolean) = saveSetting(
        "保存沙箱自动执行设置失败",
        if (enabled) "已开启工作区沙箱自动执行" else "已切换为沙箱内仍逐次审批",
    ) { settingsStore.saveSandboxAutoApprove(enabled) }

    fun startInstall(urlOverride: String? = null) = launchSafe("启动安装失败") {
        val current = settingsStore.settings.first()
        val candidate = urlOverride?.trim()?.takeIf { it.isNotEmpty() }
        if (candidate != null && candidate != current.rootfsUrl) settingsStore.saveRootfsUrl(candidate)
        val url = candidate ?: current.rootfsUrl.ifBlank { RootfsSource.DEFAULT_URL }
        val expectedSha = if (url == RootfsSource.DEFAULT_URL) RootfsSource.DEFAULT_SHA256 else null
        installer.installFromUrl(url = url, expectedSha256 = expectedSha, mirror = current.aptMirror)
        refreshDiskUsage()
    }

    fun importLocalRootfs(context: Context, uri: Uri) {
        val resolver = context.applicationContext.contentResolver
        launchSafe("导入本地包失败") {
            val current = settingsStore.settings.first()
            val (name, size) = withContext(Dispatchers.IO) { queryDocumentMeta(resolver, uri) }
            installer.installFromLocalStream(
                streamProvider = { resolver.openInputStream(uri) ?: error("无法打开所选文件") },
                displayName = name,
                totalBytes = size,
                mirror = current.aptMirror,
            )
            refreshDiskUsage()
        }
    }

    fun runSelfCheck() = launchGuarded(checkingEnv, onError = { checkOut.value = "自检异常：$it" }) {
        checkOut.value = null
        val res = runtime.selfCheck()
        checkOut.value = if (res.isSuccess) {
            "自检通过 (exit=0)\n${res.stdout.trim()}"
        } else {
            "自检失败 (exit=${res.exitCode})\n${res.stderr.ifBlank { res.stdout }.trim()}"
        }
    }

    fun resetEnvironment() = saveSetting("重置环境失败", "Linux 环境已重置") {
        installer.reset()
        checkOut.value = null
        refreshDiskUsage()
    }

    fun refreshDiskUsage() = launchSafe("统计空间失败") {
        diskUsage.value = installer.computeDiskUsageBytes()
    }

    private fun queryDocumentMeta(resolver: ContentResolver, uri: Uri): Pair<String, Long> {
        var name = "local-rootfs.tar.xz"
        var size = -1L
        SafeFileIo.safeRunCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: name
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    private data class ProbeSnapshot(
        val testingConn: Boolean,
        val connMsg: String?,
        val models: List<String>,
        val checkingEnv: Boolean,
        val checkOut: String?,
    )

    private data class AuxSnapshot(
        val testingSearch: Boolean,
        val searchMsg: String?,
        val mcpStatuses: Map<String, McpServerStatus>,
        val toast: String?,
    )

    companion object {
        fun factory(
            settingsStore: SettingsStore,
            llmClient: OpenAiCompatClient,
            webSearchTool: WebSearchTool,
            mcpManager: McpManager,
            installer: RootfsInstaller,
            runtime: LinuxRuntime,
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                require(modelClass.isAssignableFrom(SettingsViewModel::class.java)) {
                    "Unknown ViewModel class: ${modelClass.name}"
                }
                return SettingsViewModel(settingsStore, llmClient, webSearchTool, mcpManager, installer, runtime) as T
            }
        }
    }
}
