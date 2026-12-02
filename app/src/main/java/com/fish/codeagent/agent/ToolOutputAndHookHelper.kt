package com.fish.codeagent.agent

import com.fish.codeagent.agent.tools.ReadToolOutputTool
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.hooks.HookEngine
import com.fish.codeagent.hooks.HookEvent
import com.fish.codeagent.hooks.HookEventInput
import com.fish.codeagent.hooks.HookRunResult
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Shared lifecycle-hook evaluation and large-output spill formatting helpers
 * used identically by both parallel read-only batches and serial tool executions.
 */
internal object ToolOutputAndHookHelper {
    private const val READ_FILE_HARD_SPILL_LIMIT_CHARS = 64 * 1024
    private const val WEB_FETCH_INLINE_LIMIT_CHARS = 24 * 1024 + 1024

    suspend fun evaluatePreToolHook(
        hookEngine: HookEngine?,
        conversationId: Long,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        toolName: String,
        toolArgsJson: String,
        parsedArgs: JsonObject,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        planMode: Boolean = effectiveSandboxMode == SandboxMode.READ_ONLY,
    ): HookRunResult? = hookEngine?.evaluate(
        HookEventInput(
            event = HookEvent.PRE_TOOL_USE,
            conversationId = conversationId,
            workspaceId = workspaceId,
            workspaceHostDir = hostDir,
            workspaceGuestPath = guestPath,
            toolName = toolName,
            toolArgsJson = toolArgsJson,
            toolArgsObject = parsedArgs,
            sandboxMode = effectiveSandboxMode,
            sandboxConfig = sandboxConfig,
            planMode = planMode,
        ),
    )

    suspend fun evaluatePostToolHook(
        hookEngine: HookEngine?,
        conversationId: Long,
        workspaceId: String,
        hostDir: File,
        guestPath: String,
        toolName: String,
        toolArgsJson: String,
        parsedArgs: JsonObject,
        toolOutput: String,
        toolSuccess: Boolean,
        effectiveSandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        planMode: Boolean = effectiveSandboxMode == SandboxMode.READ_ONLY,
    ): HookRunResult? = hookEngine?.evaluate(
        HookEventInput(
            event = HookEvent.POST_TOOL_USE,
            conversationId = conversationId,
            workspaceId = workspaceId,
            workspaceHostDir = hostDir,
            workspaceGuestPath = guestPath,
            toolName = toolName,
            toolArgsJson = toolArgsJson,
            toolArgsObject = parsedArgs,
            toolOutput = toolOutput,
            toolSuccess = toolSuccess,
            sandboxMode = effectiveSandboxMode,
            sandboxConfig = sandboxConfig,
            planMode = planMode,
        ),
    )

    fun formatBlockedMessage(preHookResult: HookRunResult): String {
        val hookName = preHookResult.blockedByHookName ?: "hook"
        val hookReason = preHookResult.reason?.trim().orEmpty().ifEmpty { "Operation blocked by lifecycle hook" }
        return "Blocked by hook '$hookName': $hookReason"
    }

    suspend fun composeFinalToolOutputIo(
        toolOutputSpillStore: ToolOutputSpillStore?,
        conversationId: Long,
        toolName: String,
        rawOutput: String,
        guardianAuditNote: String?,
        preHookResult: HookRunResult?,
        postHookResult: HookRunResult?,
    ): String = withContext(Dispatchers.IO) {
        composeFinalToolOutput(toolOutputSpillStore, conversationId, toolName, rawOutput, guardianAuditNote, preHookResult, postHookResult)
    }

    fun composeFinalToolOutput(
        toolOutputSpillStore: ToolOutputSpillStore?,
        conversationId: Long,
        toolName: String,
        rawOutput: String,
        guardianAuditNote: String?,
        preHookResult: HookRunResult?,
        postHookResult: HookRunResult?,
    ): String {
        val baseOutput = when {
            guardianAuditNote == null -> rawOutput
            rawOutput.isBlank() -> guardianAuditNote
            else -> "$guardianAuditNote\n$rawOutput"
        }
        val spilledBase = maybeSpillOutput(toolOutputSpillStore, conversationId, toolName, baseOutput)
        val hookFeedback = formatHookFeedback(preHookResult, postHookResult)
        return when {
            hookFeedback.isEmpty() -> spilledBase
            spilledBase.isBlank() -> hookFeedback
            else -> "$spilledBase\n\n$hookFeedback"
        }
    }

    fun maybeSpillOutput(
        toolOutputSpillStore: ToolOutputSpillStore?,
        conversationId: Long,
        toolName: String,
        output: String,
    ): String {
        val store = toolOutputSpillStore ?: return output
        if (toolName == ReadToolOutputTool.NAME || ToolOutputSpillStore.alreadySpilled(output)) return output
        val limit = when (toolName) {
            "read_file" -> READ_FILE_HARD_SPILL_LIMIT_CHARS
            "web_fetch" -> WEB_FETCH_INLINE_LIMIT_CHARS
            else -> ToolOutputSpillStore.DEFAULT_INLINE_LIMIT_CHARS
        }
        return if (output.length <= limit) output else store.spillIfNeeded(conversationId, toolName, output, limit).text
    }

    fun formatHookFeedback(preResult: HookRunResult?, postResult: HookRunResult?): String = buildList {
        val contexts = (preResult?.additionalContext.orEmpty() + postResult?.additionalContext.orEmpty())
            .map(String::trim)
            .filter(String::isNotEmpty)
        if (contexts.isNotEmpty()) add("[Hook Context]\n${contexts.joinToString("\n")}")
        if (postResult != null && postResult.isBlocked) {
            val hookName = postResult.blockedByHookName ?: "hook"
            val reason = postResult.reason?.trim().orEmpty().ifEmpty { "PostToolUse hook reported an issue" }
            add("[Hook Feedback ($hookName)] $reason")
        }
        val warnings = (preResult?.warnings.orEmpty() + postResult?.warnings.orEmpty()).map(String::trim).filter(String::isNotEmpty)
        if (warnings.isNotEmpty()) add("[Hook Warning]\n${warnings.joinToString("\n")}")
    }.joinToString("\n")
}
