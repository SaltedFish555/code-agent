package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File

enum class ToolRisk {
    READ_ONLY,
    FILE_WRITE,
    SHELL_EXEC,
}

data class ToolContext(
    val conversationId: Long,
    val turnId: String,
    val workspaceId: String,
    val workspaceHostDir: File,
    val workspaceGuestPath: String,
    val pathGuard: WorkspacePathGuard,
    val checkpointManager: CheckpointManager,
    val sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
    val sandboxConfig: SandboxConfig = SandboxConfig(),
    val escalationApproved: Boolean = false,
    val onStreamOutput: (String) -> Unit = {},
    val onAskUser: (suspend (question: String, options: List<String>, allowCustom: Boolean) -> String)? = null,
    val toolOutputSpillStore: ToolOutputSpillStore? = null,
    val llmConfig: LlmConfig? = null,
)

data class ToolPreview(
    val title: String,
    val detail: String,
    val diff: String = "",
)

data class ToolResult(
    val success: Boolean,
    val output: String,
    val summary: String,
    val diff: String = "",
)

interface AgentTool {
    val name: String
    val risk: ToolRisk
    fun definition(): ToolDefinition
    suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview
    suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.intVal(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.boolVal(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun parseArgumentsObject(json: Json, raw: String): Result<JsonObject> = SafeFileIo.safeRunCatching {
    val trimmed = raw.trim().ifEmpty { "{}" }
    val element = json.parseToJsonElement(trimmed)
    element as? JsonObject ?: error("Expected JSON object, got ${element.javaClass.simpleName}")
}

internal fun toolDef(
    name: String,
    description: String,
    required: List<String> = emptyList(),
    properties: JsonObjectBuilder.() -> Unit,
): ToolDefinition = ToolDefinition(
    function = FunctionDefinition(
        name = name,
        description = description,
        parameters = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject(properties))
            if (required.isNotEmpty()) {
                put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
            }
        },
    ),
)

internal fun JsonObjectBuilder.prop(name: String, type: String, description: String) {
    put(name, buildJsonObject {
        put("type", type)
        put("description", description)
    })
}

internal fun JsonObjectBuilder.enumProp(name: String, values: List<String>, description: String) {
    put(name, buildJsonObject {
        put("type", "string")
        put("enum", buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
        put("description", description)
    })
}
