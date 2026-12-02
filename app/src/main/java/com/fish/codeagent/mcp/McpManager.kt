package com.fish.codeagent.mcp

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.ProcessSpec
import com.fish.codeagent.runtime.ProotCommand
import com.fish.codeagent.runtime.RuntimeCleaner
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

sealed interface McpServerStatus {
    data object Idle : McpServerStatus
    data object Connecting : McpServerStatus
    data class Connected(val toolNames: List<String>) : McpServerStatus
    data class Error(val message: String) : McpServerStatus
}

internal data class StdioRuntimeContext(
    val workspaceId: String,
    val workspaceCanonicalPath: String,
    val sandboxConfig: SandboxConfig,
) {
    companion object {
        fun from(workspaceId: String, workspaceHostDir: File, sandboxConfig: SandboxConfig): StdioRuntimeContext =
            StdioRuntimeContext(workspaceId, SafeFileIo.canonicalWorkspaceKey(workspaceHostDir), sandboxConfig)
    }
}

class McpManager internal constructor(
    private val httpClient: OkHttpClient,
    private val resolveStdioContext: (suspend () -> Pair<StdioRuntimeContext, File>)?,
    private val stdioHandleStarter: suspend (McpServerConfig, StdioRuntimeContext?, File?) -> StdioProcessHandle,
) {
    constructor(httpClient: OkHttpClient, stdioProcessBuilder: (McpServerConfig) -> ProcessSpec) : this(
        httpClient = httpClient,
        resolveStdioContext = null,
        stdioHandleStarter = { config, _, _ -> StdioMcpSession.startProcessFromSpec(config, stdioProcessBuilder(config)) },
    )

    private data class CachedEntry(
        val config: McpServerConfig,
        val runtimeContext: StdioRuntimeContext?,
        val session: McpClientSession,
        val tools: List<McpToolInfo>,
    )

    private val cache = ConcurrentHashMap<String, CachedEntry>()
    private val serverLocks = ConcurrentHashMap<String, Mutex>()
    private val serverEpochs = ConcurrentHashMap<String, AtomicLong>()
    private val _statuses = MutableStateFlow<Map<String, McpServerStatus>>(emptyMap())
    val statuses: StateFlow<Map<String, McpServerStatus>> = _statuses.asStateFlow()

    suspend fun testAndDiscover(config: McpServerConfig): Result<List<McpToolInfo>> =
        lockFor(config.id).withLock {
            val runtimePair = resolveRuntimeFor(config)
            connectAndCacheLocked(config, runtimePair?.first, runtimePair?.second).map { it.tools }
        }

    suspend fun resolveEnabledTools(configs: List<McpServerConfig>): List<AgentTool> {
        val enabledIds = configs.filter { it.enabled }.mapTo(HashSet()) { it.id }
        for (id in cache.keys.filterNot { it in enabledIds }) invalidate(id)

        val resolved = mutableListOf<AgentTool>()
        val usedNames = mutableSetOf<String>()
        for (config in configs) {
            if (!config.enabled) continue
            val entry = ensureConnected(config).getOrNull() ?: continue
            for (toolInfo in entry.tools) {
                resolved += McpAgentTool(buildUniqueLlmToolName(config, toolInfo.name, usedNames), config, toolInfo, this)
            }
        }
        return resolved
    }

    internal suspend fun callTool(
        config: McpServerConfig,
        toolName: String,
        arguments: JsonObject,
        readOnlyHint: Boolean = false,
    ): Result<McpCallResult> {
        val firstEntry = ensureConnected(config).getOrElse { return Result.failure(it) }
        val firstAttempt = firstEntry.session.callTool(toolName, arguments)
        if (firstAttempt.isSuccess || !shouldRetryAfterFailure(firstAttempt.exceptionOrNull(), readOnlyHint)) {
            return firstAttempt
        }
        if (cache.remove(config.id, firstEntry)) firstEntry.session.close()
        val retryEntry = ensureConnected(config).getOrElse { return firstAttempt }
        return retryEntry.session.callTool(toolName, arguments)
    }

    fun invalidate(serverId: String) {
        bumpEpoch(serverId)
        cache.remove(serverId)?.session?.close()
        setStatus(serverId, McpServerStatus.Idle)
    }

    fun closeAll() {
        for (id in (serverEpochs.keys + cache.keys).toSet()) invalidate(id)
    }

    private suspend fun resolveRuntimeFor(config: McpServerConfig): Pair<StdioRuntimeContext, File>? =
        if (config.transport == McpTransport.STDIO) resolveStdioContext?.invoke() else null

    private suspend fun ensureConnected(config: McpServerConfig): Result<CachedEntry> {
        val existing = cache[config.id]
        if (existing != null && existing.config == config && existing.runtimeContext == resolveRuntimeFor(config)?.first) {
            return Result.success(existing)
        }
        return lockFor(config.id).withLock {
            val freshPair = resolveRuntimeFor(config)
            val rechecked = cache[config.id]
            if (rechecked != null && rechecked.config == config && rechecked.runtimeContext == freshPair?.first) {
                Result.success(rechecked)
            } else {
                connectAndCacheLocked(config, freshPair?.first, freshPair?.second)
            }
        }
    }

    private suspend fun connectAndCacheLocked(
        config: McpServerConfig,
        runtimeContext: StdioRuntimeContext?,
        workspaceHostDir: File?,
    ): Result<CachedEntry> {
        val startEpoch = currentEpoch(config.id)
        val stale = cache[config.id]
        if (stale != null && (stale.config != config || stale.runtimeContext != runtimeContext)) {
            if (cache.remove(config.id, stale)) stale.session.close()
        }
        setStatus(config.id, McpServerStatus.Connecting)
        val result = try {
            SafeFileIo.safeRunCatching {
                val session = createSession(config, runtimeContext, workspaceHostDir)
                try {
                    session.initialize().getOrThrow()
                    val tools = session.listTools().getOrThrow()
                    if (currentEpoch(config.id) != startEpoch) throw McpSessionExpiredException("MCP session invalidated during connect")
                    val entry = CachedEntry(config, runtimeContext, session, tools)
                    cache.put(config.id, entry)?.session?.close()
                    if (currentEpoch(config.id) != startEpoch) {
                        cache.remove(config.id, entry)
                        throw McpSessionExpiredException("MCP session invalidated during connect")
                    }
                    entry
                } catch (e: Throwable) {
                    session.close()
                    throw e
                }
            }
        } catch (e: CancellationException) {
            setStatus(config.id, McpServerStatus.Idle)
            throw e
        }
        val finalStatus = when {
            currentEpoch(config.id) != startEpoch -> McpServerStatus.Idle
            result.isSuccess -> McpServerStatus.Connected(result.getOrNull()?.tools.orEmpty().map { it.name })
            else -> McpServerStatus.Error(result.exceptionOrNull()?.message ?: "连接失败")
        }
        setStatus(config.id, finalStatus)
        return result
    }

    private fun shouldRetryAfterFailure(error: Throwable?, readOnlyHint: Boolean): Boolean = when {
        error == null || error is McpJsonRpcException -> false
        error is McpSessionExpiredException -> true
        !readOnlyHint || error is McpTimeoutException -> false
        else -> error is IOException
    }

    private fun lockFor(serverId: String): Mutex = serverLocks.computeIfAbsent(serverId) { Mutex() }

    private fun currentEpoch(serverId: String): Long = serverEpochs.computeIfAbsent(serverId) { AtomicLong(0L) }.get()

    private fun bumpEpoch(serverId: String): Long = serverEpochs.computeIfAbsent(serverId) { AtomicLong(0L) }.incrementAndGet()

    private fun createSession(
        config: McpServerConfig,
        runtimeContext: StdioRuntimeContext?,
        workspaceHostDir: File?,
    ): McpClientSession = when (config.transport) {
        McpTransport.STREAMABLE_HTTP -> StreamableHttpMcpSession(config, httpClient)
        McpTransport.STDIO -> StdioMcpSession.fromHandleStarter(config) {
            stdioHandleStarter(config, runtimeContext, workspaceHostDir)
        }
    }

    private fun setStatus(serverId: String, status: McpServerStatus) {
        _statuses.update { it + (serverId to status) }
    }

    internal fun buildUniqueLlmToolName(
        config: McpServerConfig,
        rawToolName: String,
        used: MutableSet<String>,
    ): String {
        val toolSlug = rawToolName.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_').ifBlank { "tool" }
        val base = "mcp__${config.sanitizedSlug()}__$toolSlug"
        var candidate = base.take(64)
        var suffix = 2
        while (!used.add(candidate)) {
            val tag = "_${suffix++}"
            candidate = base.take(64 - tag.length) + tag
        }
        return candidate
    }

    companion object {
        private val RESERVED_SANDBOX_ENV_PREFIXES = listOf("LD_", "CA_SB_", "CA_LL_", "PROOT_")

        internal fun extractValidatedEnvVars(config: McpServerConfig): Map<String, String> = buildMap {
            for ((k, v) in config.parsedEnvVars()) {
                require(McpServerConfig.isValidEnvVarName(k)) { "非法的环境变量名称：$k" }
                require(RESERVED_SANDBOX_ENV_PREFIXES.none { k.startsWith(it, ignoreCase = true) }) { "禁止覆盖受保护的沙箱环境变量：$k" }
                require(!v.contains('\u0000')) { "环境变量 $k 包含非法空字符" }
                put(k, v)
            }
        }

        internal fun buildGuestStdioCommand(config: McpServerConfig, envFileGuestPath: String? = null): List<String> {
            val cmdText = config.command.trim()
            if (cmdText.isEmpty()) error("MCP stdio 启动命令不能为空")
            extractValidatedEnvVars(config)
            return listOf("/bin/sh", "-lc", buildGuestStdioShellScript(cmdText, envFileGuestPath))
        }

        internal fun buildGuestStdioShellScript(cmdText: String, envFileGuestPath: String? = null): String {
            if (envFileGuestPath.isNullOrBlank()) return cmdText
            val quoted = SafeFileIo.shellQuote(envFileGuestPath)
            return ". $quoted && rm -f $quoted && $cmdText"
        }

        internal fun buildSandboxedProotSpec(
            paths: RuntimePaths,
            config: McpServerConfig,
            workspaceId: String,
            workspaceHostDir: File,
            sandboxConfig: SandboxConfig,
            envFileGuestPath: String? = null,
            invocationTmpDir: File? = null,
            invocationShmDir: File? = null,
            proxyPort: Int? = null,
        ): ProcessSpec {
            val guestCwd = "${WorkspaceManager.GUEST_WORKSPACE_ROOT}/$workspaceId"
            val sandbox = SandboxExecOptions.forWorkspace(
                sandboxConfig.mode, sandboxConfig, workspaceHostDir, guestCwd, proxyPort,
            ).copy(invocationTmpDir = invocationTmpDir, invocationShmDir = invocationShmDir)
            return ProotCommand.build(
                paths = paths,
                cmd = buildGuestStdioCommand(config, envFileGuestPath),
                cwd = guestCwd,
                sandbox = sandbox,
            )
        }

        fun forLinuxRuntime(
            httpClient: OkHttpClient,
            paths: RuntimePaths,
            runtime: LinuxRuntime,
            resolveActiveWorkspace: (() -> Pair<String, File>)? = null,
            resolveSandboxConfig: (suspend () -> SandboxConfig)? = null,
        ): McpManager {
            val resolveContext: suspend () -> Pair<StdioRuntimeContext, File> = {
                withContext(Dispatchers.IO) {
                    val (wsId, wsHostDir) = resolveActiveWorkspace?.invoke() ?: (
                        WorkspaceManager.DEFAULT_ID to File(paths.workspaceDir, WorkspaceManager.DEFAULT_ID).apply { mkdirs() }
                    )
                    val sandboxConfig = resolveSandboxConfig?.invoke() ?: SandboxConfig(
                        mode = SandboxMode.WORKSPACE_WRITE,
                        networkMode = SandboxNetworkMode.OFFLINE,
                        protectSensitiveFiles = true,
                    )
                    StdioRuntimeContext.from(wsId, wsHostDir, sandboxConfig) to wsHostDir
                }
            }
            return McpManager(httpClient, resolveContext) { config, preResolvedCtx, preResolvedHostDir ->
                if (!runtime.isReady()) error("内置 Debian Linux 环境尚未安装，请先在「终端」或「设置」完成初始化")
                val cmdText = config.command.trim()
                if (cmdText.isEmpty()) error("MCP stdio 启动命令不能为空")
                val envVars = extractValidatedEnvVars(config)
                val (resolvedCtx, wsHostDir) = if (preResolvedCtx != null && preResolvedHostDir != null) {
                    preResolvedCtx to preResolvedHostDir
                } else resolveContext()
                val sandboxConfig = resolvedCtx.sandboxConfig
                val guestCwd = "${WorkspaceManager.GUEST_WORKSPACE_ROOT}/${resolvedCtx.workspaceId}"
                paths.ensureSupportDirs()
                val invocationDirs = if (sandboxConfig.mode != SandboxMode.FULL_ACCESS) paths.createInvocationSandboxDirs() else null
                var envHostFile: File? = null
                fun cleanupTemp() {
                    SafeFileIo.safeRunCatching { envHostFile?.delete() }
                    invocationDirs?.let { (tmp, shm) ->
                        SafeFileIo.safeRunCatching { RuntimeCleaner.deleteTreeNoFollow(tmp) }
                        SafeFileIo.safeRunCatching { RuntimeCleaner.deleteTreeNoFollow(shm) }
                    }
                }
                try {
                    val envGuestPath = if (envVars.isNotEmpty()) {
                        val hostTmpDir = invocationDirs?.first ?: File(paths.rootfsDir, "tmp").apply { mkdirs() }
                        val fileName = ".ca_mcp_env_${UUID.randomUUID().toString().take(12)}.sh"
                        val file = File(hostTmpDir, fileName)
                        writeOwnerOnlyEnvScript(file, envVars)
                        envHostFile = file
                        "/tmp/$fileName"
                    } else null
                    val sandbox = SandboxExecOptions.forWorkspace(
                        sandboxConfig.mode, sandboxConfig, wsHostDir, guestCwd,
                    ).copy(invocationTmpDir = invocationDirs?.first, invocationShmDir = invocationDirs?.second)
                    val managedHandle = runtime.startProcess(
                        command = buildGuestStdioShellScript(cmdText, envGuestPath),
                        cwd = guestCwd,
                        sandbox = sandbox,
                        isDomainAllowed = sandboxConfig::isDomainAllowed,
                        redirectErrorStream = false,
                    )
                    StdioProcessHandle(managedHandle.process) {
                        SafeFileIo.safeRunCatching { managedHandle.close() }
                        cleanupTemp()
                    }
                } catch (t: Throwable) {
                    cleanupTemp()
                    throw t
                }
            }
        }

        private fun writeOwnerOnlyEnvScript(file: File, envVars: Map<String, String>) {
            val content = buildString {
                envVars.forEach { (k, v) -> append("export ").append(k).append('=').append(SafeFileIo.shellQuote(v)).append('\n') }
            }
            SafeFileIo.writeOwnerOnlyText(file, content)
        }
    }
}
