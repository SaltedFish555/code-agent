package com.fish.codeagent.hooks

import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.util.UUID

@Serializable
enum class HookEvent(
    val claudeKey: String,
    val displayName: String,
    val shortLabel: String,
    val supportsToolMatcher: Boolean,
) {
    PRE_TOOL_USE("PreToolUse", "工具执行前", "PreToolUse", true),
    POST_TOOL_USE("PostToolUse", "工具执行后", "PostToolUse", true),
    STOP("Stop", "结束回复前", "Stop", false),
    SESSION_START("SessionStart", "回合开始时", "SessionStart", false);

    companion object {
        fun fromClaudeKey(raw: String): HookEvent? {
            val normalized = raw.trim()
            return entries.firstOrNull {
                it.claudeKey.equals(normalized, ignoreCase = true) ||
                    it.name.equals(normalized, ignoreCase = true)
            }
        }
    }
}

@Serializable
enum class HookActionType(
    val displayName: String,
    val shortLabel: String,
) {
    REGEX_GUARD("原生正则守护", "正则"),
    SHELL_COMMAND("Shell 脚本 (Debian)", "Shell"),
}

@Serializable
enum class HookScope(
    val displayName: String,
) {
    GLOBAL("全局"),
    PROJECT("项目"),
}

@Serializable
enum class HookDecision {
    ALLOW,
    BLOCK,
}

@Serializable
data class HookRule(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val event: HookEvent,
    val toolMatcher: String = "*",
    val actionType: HookActionType,
    val command: String = "",
    val argPattern: String = "",
    val blockMessage: String = "",
    val enabled: Boolean = true,
    val scope: HookScope = HookScope.GLOBAL,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val regexDecision: HookDecision = HookDecision.BLOCK,
    val additionalContext: String = "",
    val presetId: String? = null,
    val readOnly: Boolean = false,
    val sourceLabel: String = "",
) {
    fun clampedTimeoutSeconds(): Int =
        timeoutSeconds.coerceIn(MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)

    companion object {
        const val MIN_TIMEOUT_SECONDS = 1
        const val DEFAULT_TIMEOUT_SECONDS = 15
        const val MAX_TIMEOUT_SECONDS = 60
    }
}

@Serializable
internal data class HookConfigFile(
    val version: Int = 1,
    val hooks: List<HookRule> = emptyList(),
)

data class HookExecutionRecord(
    val hookId: String,
    val hookName: String,
    val actionType: HookActionType,
    val decision: HookDecision,
    val reason: String? = null,
    val additionalContext: String? = null,
    val warning: String? = null,
)

data class HookRunResult(
    val decision: HookDecision = HookDecision.ALLOW,
    val reason: String? = null,
    val blockedByHookName: String? = null,
    val additionalContext: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val executedHooks: List<HookExecutionRecord> = emptyList(),
) {
    val isBlocked: Boolean get() = decision == HookDecision.BLOCK

    fun formattedAdditionalContext(): String =
        additionalContext.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    fun formattedWarnings(): String =
        warnings.map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    companion object {
        val EMPTY = HookRunResult()
    }
}

data class HookEventInput(
    val event: HookEvent,
    val conversationId: Long = 0L,
    val workspaceId: String = "",
    val workspaceHostDir: File? = null,
    val workspaceGuestPath: String = "/root",
    val toolName: String? = null,
    val toolArgsJson: String? = null,
    val toolArgsObject: JsonObject? = null,
    val toolOutput: String? = null,
    val toolSuccess: Boolean? = null,
    val assistantText: String? = null,
    val sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val sandboxConfig: SandboxConfig = SandboxConfig(),
    val planMode: Boolean = false,
)

data class HookShellOutput(
    val exitCode: Int,
    val stdout: String = "",
    val stderr: String = "",
    val timedOut: Boolean = false,
)

data class HookShellRequest(
    val command: String,
    val workspaceHostDir: File?,
    val workspaceGuestPath: String,
    val envJson: String,
    val timeoutSeconds: Int,
    val sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val sandboxConfig: SandboxConfig = SandboxConfig(),
)

typealias HookCommandRunner = suspend (
    command: String,
    workspaceHostDir: File?,
    workspaceGuestPath: String,
    envJson: String,
    timeoutSec: Int,
) -> HookShellOutput

data class HookPresetTemplate(
    val id: String,
    val title: String,
    val description: String,
    val buildRule: (scope: HookScope) -> HookRule,
)
