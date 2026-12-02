package com.fish.codeagent.hooks

import com.fish.codeagent.permissions.PermissionSpecCodec
import com.fish.codeagent.runtime.LinuxRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/**
 * Evaluates lifecycle hooks (`PreToolUse`, `PostToolUse`, `Stop`, `SessionStart`)
 * supporting zero-latency Kotlin `REGEX_GUARD` rules and Debian PRoot `SHELL_COMMAND` rules
 * following the Claude Code hook exit-code & JSON decision protocol.
 */
class HookEngine private constructor(
    private val hookStore: HookStore,
    private val shellExecutor: suspend (HookShellRequest) -> HookShellOutput,
) {
    constructor(
        hookStore: HookStore,
        commandRunner: HookCommandRunner,
    ) : this(
        hookStore = hookStore,
        shellExecutor = { req ->
            commandRunner(req.command, req.workspaceHostDir, req.workspaceGuestPath, req.envJson, req.timeoutSeconds)
        },
    )

    private val json = Json { ignoreUnknownKeys = true }
    private val regexCacheLock = Any()
    private val regexCache = object : LinkedHashMap<String, Regex>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex>): Boolean =
            size > MAX_REGEX_CACHE_SIZE
    }

    suspend fun evaluate(input: HookEventInput): HookRunResult {
        val rules = withContext(Dispatchers.IO) { hookStore.loadEffectiveRules(input.workspaceHostDir) }
        val candidates = rules.filter { it.enabled && it.event == input.event }
        if (candidates.isEmpty()) return HookRunResult.EMPTY

        val additionalContexts = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val executed = mutableListOf<HookExecutionRecord>()
        val toolName = input.toolName.orEmpty()
        val matchTargetText by lazy { HookProtocol.buildRegexTargetText(input) }
        val serializedPayload by lazy { HookProtocol.buildEventPayloadJson(input, json) }

        for (rule in candidates) {
            val matchOutcome = matchesTool(rule, toolName)
            if (matchOutcome.warning != null) {
                warnings += matchOutcome.warning
                continue
            }
            if (!matchOutcome.matched) continue

            val outcome = when (rule.actionType) {
                HookActionType.REGEX_GUARD -> evaluateRegexGuard(rule, matchTargetText)
                HookActionType.SHELL_COMMAND -> evaluateShellCommand(rule, input, serializedPayload)
            }

            outcome.warning?.let(warnings::add)
            outcome.additionalContext?.takeIf { it.isNotBlank() }?.let { additionalContexts += it.take(MAX_CONTEXT_CHARS) }
            outcome.record?.let(executed::add)

            if (outcome.decision == HookDecision.BLOCK) {
                val blockReason = outcome.reason?.trim().orEmpty().ifEmpty { "Hook '${rule.name}' 拦截了当前操作" }
                return HookRunResult(
                    decision = HookDecision.BLOCK,
                    reason = blockReason,
                    blockedByHookName = rule.name,
                    additionalContext = additionalContexts,
                    warnings = warnings,
                    executedHooks = executed,
                )
            }
        }

        return HookRunResult(
            decision = HookDecision.ALLOW,
            additionalContext = additionalContexts,
            warnings = warnings,
            executedHooks = executed,
        )
    }

    internal fun buildEventPayloadJson(input: HookEventInput): String =
        HookProtocol.buildEventPayloadJson(input, json)

    private fun evaluateRegexGuard(rule: HookRule, targetText: String): SingleHookOutcome {
        if (rule.argPattern.isBlank()) {
            return rule.toOutcome(HookDecision.ALLOW, warning = "Hook '${rule.name}' 未配置匹配正则表达式（argPattern），已跳过", includeRecord = false)
        }
        val regex = compileRegexOrNull(rule.argPattern) ?: return rule.toOutcome(
            decision = HookDecision.ALLOW,
            warning = "Hook '${rule.name}' 正则表达式无效（${rule.argPattern}），已跳过",
            includeRecord = false,
        )

        if (!regex.containsMatchIn(targetText)) return rule.toOutcome(HookDecision.ALLOW)

        return if (rule.regexDecision == HookDecision.BLOCK) {
            val reason = rule.blockMessage.trim().ifEmpty { "命中正则守护规则「${rule.name}」" }
            val extra = rule.additionalContext.trim().takeIf { it.isNotEmpty() }
            rule.toOutcome(HookDecision.BLOCK, reason = reason, additionalContext = extra)
        } else {
            val ctx = rule.additionalContext.trim().ifEmpty { rule.blockMessage.trim() }.takeIf { it.isNotEmpty() }
            rule.toOutcome(HookDecision.ALLOW, additionalContext = ctx)
        }
    }

    private suspend fun evaluateShellCommand(
        rule: HookRule,
        input: HookEventInput,
        envJson: String,
    ): SingleHookOutcome {
        val cmd = rule.command.trim()
        if (cmd.isEmpty()) {
            return rule.toOutcome(HookDecision.ALLOW, warning = "Hook '${rule.name}' 未配置 Shell 命令，已跳过", includeRecord = false)
        }
        val timeoutSec = rule.clampedTimeoutSeconds()
        val output = try {
            shellExecutor(
                HookShellRequest(
                    command = cmd,
                    workspaceHostDir = input.workspaceHostDir,
                    workspaceGuestPath = input.workspaceGuestPath,
                    envJson = envJson,
                    timeoutSeconds = timeoutSec,
                    sandboxMode = input.sandboxMode,
                    sandboxConfig = input.sandboxConfig,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return rule.toOutcome(HookDecision.ALLOW, warning = "Hook '${rule.name}' 执行异常（已放行）：${e.message ?: e.javaClass.simpleName}")
        }

        if (output.timedOut) {
            return rule.toOutcome(HookDecision.ALLOW, warning = "Hook '${rule.name}' 执行超时（>${timeoutSec}s），已放行")
        }
        if (output.exitCode == EXIT_CODE_BLOCK) {
            val reason = output.stderr.trim()
                .ifEmpty { output.stdout.trim() }
                .ifEmpty { "Hook '${rule.name}' 返回退出码 2 拦截了操作" }
                .take(HookProtocol.MAX_REASON_CHARS)
            return rule.toOutcome(HookDecision.BLOCK, reason = reason)
        }
        if (output.exitCode == 0) {
            return HookProtocol.parseExitZeroOutput(rule, input.event, output.stdout, json)
        }

        val detail = output.stderr.trim().ifEmpty { output.stdout.trim() }.take(HookProtocol.MAX_WARNING_DETAIL_CHARS)
        val warn = buildString {
            append("Hook '${rule.name}' 非零退出（exit=${output.exitCode}，已放行）")
            if (detail.isNotEmpty()) append("：").append(detail)
        }
        return rule.toOutcome(HookDecision.ALLOW, warning = warn)
    }

    private fun matchesTool(rule: HookRule, toolName: String): ToolMatchResult {
        val matcher = rule.toolMatcher.trim()
        if (!rule.event.supportsToolMatcher || matcher.isEmpty() || matcher == "*") {
            return ToolMatchResult(matched = true)
        }
        val regex = compileRegexOrNull(matcher) ?: return ToolMatchResult(
            matched = false,
            warning = "Hook '${rule.name}' 工具匹配正则无效（$matcher），已跳过",
        )
        return ToolMatchResult(matched = toolMatchCandidates(toolName).any(regex::containsMatchIn))
    }

    private fun toolMatchCandidates(toolName: String): List<String> {
        if (toolName.isEmpty()) return listOf("")
        val candidates = linkedSetOf(toolName)
        PermissionSpecCodec.claudeToolLabel(toolName).takeIf { it.isNotEmpty() }?.let(candidates::add)
        when (toolName.lowercase()) {
            "apply_patch" -> candidates += "MultiEdit"
            "spawn_subagent" -> candidates += listOf("Task", "Agent")
            "list_dir" -> candidates += "LS"
        }
        return candidates.toList()
    }

    private fun compileRegexOrNull(pattern: String): Regex? {
        synchronized(regexCacheLock) { regexCache[pattern]?.let { return it } }
        val compiled = try { Regex(pattern) } catch (_: IllegalArgumentException) { return null }
        synchronized(regexCacheLock) { regexCache[pattern] = compiled }
        return compiled
    }

    private data class ToolMatchResult(val matched: Boolean, val warning: String? = null)

    companion object {
        const val EXIT_CODE_BLOCK = 2
        const val MAX_CONTEXT_CHARS = HookProtocol.MAX_CONTEXT_CHARS
        const val MAX_STOP_HOOK_RETRIES = 2
        const val STOP_HOOK_AUDIT_PREFIX = "[Stop Hook 拦截"
        private const val MAX_REGEX_CACHE_SIZE = 128

        fun isStopHookAuditMessage(content: String): Boolean =
            content.trimStart().startsWith(STOP_HOOK_AUDIT_PREFIX)

        fun isValidRegex(pattern: String): Boolean {
            if (pattern.isBlank()) return false
            return try {
                Regex(pattern)
                true
            } catch (_: IllegalArgumentException) {
                false
            }
        }

        fun forLinuxRuntime(hookStore: HookStore, runtime: LinuxRuntime): HookEngine =
            HookEngine(hookStore = hookStore, shellExecutor = HookProtocol.createLinuxShellExecutor(runtime))

        internal fun buildWrappedShellCommand(command: String, envJson: String): String =
            HookProtocol.buildWrappedShellCommand(command, envJson)
    }
}
