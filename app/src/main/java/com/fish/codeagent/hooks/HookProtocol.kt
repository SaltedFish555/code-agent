package com.fish.codeagent.hooks

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.permissions.ScopedRuleStoreSupport.stringVal
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import kotlin.time.Duration.Companion.seconds

internal data class SingleHookOutcome(
    val decision: HookDecision,
    val reason: String? = null,
    val additionalContext: String? = null,
    val warning: String? = null,
    val record: HookExecutionRecord? = null,
)

internal fun HookRule.toOutcome(
    decision: HookDecision,
    reason: String? = null,
    additionalContext: String? = null,
    warning: String? = null,
    includeRecord: Boolean = true,
): SingleHookOutcome = SingleHookOutcome(
    decision = decision,
    reason = reason,
    additionalContext = additionalContext,
    warning = warning,
    record = if (includeRecord) {
        HookExecutionRecord(
            hookId = id,
            hookName = name,
            actionType = actionType,
            decision = decision,
            reason = reason,
            additionalContext = additionalContext,
            warning = warning,
        )
    } else {
        null
    },
)

/**
 * Payload serialization, Claude Code JSON stdout protocol parsing, bounded regex target assembly,
 * and Debian PRoot shell command wrapping for [HookEngine].
 */
internal object HookProtocol {
    const val MAX_CONTEXT_CHARS = 2048
    const val MAX_REASON_CHARS = 1024
    const val MAX_WARNING_DETAIL_CHARS = 512
    private const val MAX_PAYLOAD_FIELD_CHARS = 4096
    private const val MAX_PAYLOAD_TOTAL_BYTES = 32 * 1024
    private const val MAX_JSON_DEPTH = 4
    private const val MAX_REGEX_FIELD_CHARS = 8192
    private const val MAX_REGEX_TARGET_CHARS = 32 * 1024
    private const val MAX_TARGET_OUTPUT_CHARS = 4096
    private const val MAX_PATCH_HEADERS_CHARS = 4096

    private val PATCH_HEADER_PREFIXES = listOf(
        "*** Add File:", "*** Update File:", "*** Delete File:", "*** Move to:", "+++ ", "--- ",
    )

    private val PAYLOAD_TIERS = listOf(
        Triple(MAX_PAYLOAD_FIELD_CHARS, true, true),
        Triple(1024, false, true),
        Triple(256, false, true),
    )

    fun parseExitZeroOutput(rule: HookRule, event: HookEvent, rawStdout: String, json: Json): SingleHookOutcome {
        val trimmed = rawStdout.trim()
        if (trimmed.isEmpty()) return rule.toOutcome(HookDecision.ALLOW)

        val parsedObj = tryParseDecisionJson(trimmed, json)
        if (parsedObj != null) {
            val specific = parsedObj["hookSpecificOutput"] as? JsonObject
            val decisionStr = parsedObj.stringVal("decision") ?: specific?.stringVal("permissionDecision")
            val continueFlag = (parsedObj["continue"] as? JsonPrimitive)?.booleanOrNull
            val isBlock = decisionStr.equals("block", ignoreCase = true) ||
                decisionStr.equals("deny", ignoreCase = true) ||
                continueFlag == false
            val extraContext = (
                parsedObj.stringVal("additionalContext")
                    ?: specific?.stringVal("additionalContext")
                    ?: parsedObj.stringVal("systemMessage")
                )?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_CONTEXT_CHARS)

            if (isBlock) {
                val reason = (
                    parsedObj.stringVal("reason")
                        ?: specific?.stringVal("permissionDecisionReason")
                        ?: parsedObj.stringVal("stopReason")
                        ?: parsedObj.stringVal("systemMessage")
                    )?.trim().orEmpty().ifEmpty { "Hook '${rule.name}' 拦截了当前操作" }.take(MAX_REASON_CHARS)
                return rule.toOutcome(HookDecision.BLOCK, reason = reason, additionalContext = extraContext)
            }
            return rule.toOutcome(HookDecision.ALLOW, additionalContext = extraContext)
        }

        val plainContext = if (event == HookEvent.PRE_TOOL_USE) null else trimmed.take(MAX_CONTEXT_CHARS)
        return rule.toOutcome(HookDecision.ALLOW, additionalContext = plainContext)
    }

    /** Parses either full-body JSON or the last non-blank JSON object line in stdout. */
    private fun tryParseDecisionJson(trimmed: String, json: Json): JsonObject? {
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()?.let { return it }
        }
        val lastLine = trimmed.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: return null
        if (lastLine != trimmed && lastLine.startsWith("{") && lastLine.endsWith("}")) {
            return runCatching { json.parseToJsonElement(lastLine) as? JsonObject }.getOrNull()
        }
        return null
    }

    fun buildRegexTargetText(input: HookEventInput): String = buildString {
        fun appendCapped(text: String, perFieldCap: Int = MAX_REGEX_FIELD_CHARS) {
            if (length >= MAX_REGEX_TARGET_CHARS || text.isEmpty()) return
            appendLine(text.take(minOf(perFieldCap, MAX_REGEX_TARGET_CHARS - length)))
        }

        val obj = input.toolArgsObject
        // Extract all patch file headers across the full patch before field truncation so large
        // multi-file apply_patch payloads cannot push lockfile targets past the regex cap.
        if (input.toolName.equals("apply_patch", ignoreCase = true) && obj != null) {
            val patchText = obj.stringVal("patch") ?: obj.stringVal("input")
            if (!patchText.isNullOrEmpty()) {
                val headers = extractPatchHeaderLines(patchText)
                if (headers.isNotEmpty()) appendCapped(headers, MAX_PATCH_HEADERS_CHARS)
            }
        }
        obj?.values?.forEach { v ->
            val prim = v as? JsonPrimitive
            if (prim != null && prim.isString) appendCapped(prim.content)
        }
        val rawArgs = input.toolArgsJson?.takeIf { it.isNotBlank() } ?: obj?.toString()
        if (!rawArgs.isNullOrBlank()) appendCapped(rawArgs, MAX_REGEX_FIELD_CHARS * 2)
        if (input.event == HookEvent.STOP && !input.assistantText.isNullOrBlank()) appendCapped(input.assistantText)
        if (input.event == HookEvent.POST_TOOL_USE && !input.toolOutput.isNullOrBlank()) {
            appendCapped(input.toolOutput, MAX_TARGET_OUTPUT_CHARS)
        }
    }

    private fun extractPatchHeaderLines(patchText: String): String = buildString {
        for (line in patchText.lineSequence()) {
            val trimmed = line.trimStart()
            if (PATCH_HEADER_PREFIXES.any(trimmed::startsWith)) {
                if (length + trimmed.length + 1 > MAX_PATCH_HEADERS_CHARS) break
                appendLine(trimmed)
            }
        }
    }

    fun buildEventPayloadJson(input: HookEventInput, json: Json): String {
        for ((fieldCap, includeOutput, includeToolInput) in PAYLOAD_TIERS) {
            val candidate = buildPayloadWithCap(input, json, fieldCap, includeOutput, includeToolInput)
            if (candidate.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_TOTAL_BYTES) return candidate
        }
        return buildPayloadWithCap(input, json, 128, includeOutput = false, includeToolInput = false)
    }

    private fun buildPayloadWithCap(
        input: HookEventInput,
        json: Json,
        fieldCap: Int,
        includeOutput: Boolean,
        includeToolInput: Boolean,
    ): String = buildJsonObject {
        put("hook_event_name", input.event.claudeKey)
        put("event", input.event.name)
        put("conversation_id", input.conversationId)
        put("workspace_id", input.workspaceId)
        put("workspace_path", input.workspaceGuestPath)
        put("sandbox_mode", input.sandboxMode.id)
        put("plan_mode", input.planMode)
        input.toolName?.let { put("tool_name", it) }
        if (includeToolInput) {
            val argsObj = input.toolArgsObject ?: input.toolArgsJson?.let { raw ->
                runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
            }
            if (argsObj != null) {
                put("tool_input", sanitizeJsonElement(argsObj, fieldCap, maxKeys = 24, depth = 0))
            } else if (!input.toolArgsJson.isNullOrBlank()) {
                put("tool_input_raw", input.toolArgsJson.take(fieldCap))
            }
        } else {
            put("tool_input_truncated", true)
        }
        if (includeOutput) {
            input.toolOutput?.let { put("tool_output", it.take(fieldCap)) }
            input.assistantText?.let { put("assistant_message", it.take(fieldCap)) }
        }
        input.toolSuccess?.let { put("tool_success", it) }
    }.toString()

    private fun sanitizeJsonElement(
        element: JsonElement,
        fieldCap: Int,
        maxKeys: Int,
        depth: Int = 0,
    ): JsonElement = when (element) {
        is JsonObject -> if (depth >= MAX_JSON_DEPTH) JsonPrimitive("<truncated>") else buildJsonObject {
            var count = 0
            for ((k, v) in element) {
                if (count++ >= maxKeys) break
                put(k, sanitizeJsonElement(v, fieldCap, maxKeys, depth + 1))
            }
        }
        is JsonArray -> if (depth >= MAX_JSON_DEPTH) JsonPrimitive("<truncated>") else buildJsonArray {
            element.take(32).forEach { add(sanitizeJsonElement(it, fieldCap, maxKeys, depth + 1)) }
        }
        is JsonPrimitive -> if (element.isString && element.content.length > fieldCap) {
            JsonPrimitive(element.content.take(fieldCap))
        } else {
            element
        }
    }

    fun buildWrappedShellCommand(command: String, envJson: String): String {
        val encodedJson = Base64.getEncoder().encodeToString(envJson.toByteArray(Charsets.UTF_8))
        val escapedCmd = SafeFileIo.shellQuote(command)
        return "export CODEAGENT_HOOK_JSON=\"\$(printf '%s' '$encodedJson' | base64 -d)\"; " +
            "bash -c $escapedCmd <<< \"\$CODEAGENT_HOOK_JSON\""
    }

    internal fun buildSandboxOptionsForHook(req: HookShellRequest): SandboxExecOptions {
        val guestRoot = req.workspaceGuestPath.trimEnd('/').ifEmpty { "/root" }
        val effectiveConfig = if (req.sandboxMode == SandboxMode.READ_ONLY) {
            req.sandboxConfig.copy(networkMode = SandboxNetworkMode.OFFLINE)
        } else {
            req.sandboxConfig
        }
        return SandboxExecOptions.forWorkspace(
            mode = req.sandboxMode,
            sandboxConfig = effectiveConfig,
            workspaceHostDir = req.workspaceHostDir,
            workspaceGuestPath = guestRoot,
        )
    }

    fun createLinuxShellExecutor(runtime: LinuxRuntime): suspend (HookShellRequest) -> HookShellOutput = { req ->
        if (!runtime.isReady()) {
            HookShellOutput(-1, "", "Debian Linux 环境尚未安装，无法运行 Shell Hook", timedOut = false)
        } else {
            val guestRoot = req.workspaceGuestPath.trimEnd('/').ifEmpty { "/root" }
            val res = runtime.exec(
                command = buildWrappedShellCommand(req.command, req.envJson),
                cwd = guestRoot,
                timeout = req.timeoutSeconds.seconds,
                sandbox = buildSandboxOptionsForHook(req),
                isDomainAllowed = req.sandboxConfig::isDomainAllowed,
            )
            HookShellOutput(res.exitCode, res.stdout, res.stderr, res.timedOut)
        }
    }
}
