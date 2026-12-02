package com.fish.codeagent.memory

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val TYPE_ENUM = listOf("user", "feedback", "project", "reference")
private val SCOPE_ENUM = listOf("global", "project")
private val SCOPE_ALL_ENUM = listOf("all", "global", "project")

private fun JsonObjectBuilder.putProp(
    key: String,
    type: String,
    description: String,
    enumValues: List<String>? = null,
) {
    put(key, buildJsonObject {
        put("type", type)
        if (enumValues != null) put("enum", buildJsonArray { enumValues.forEach { add(JsonPrimitive(it)) } })
        put("description", description)
    })
}

private fun memoryToolDef(
    name: String,
    description: String,
    required: List<String> = emptyList(),
    props: JsonObjectBuilder.() -> Unit,
): ToolDefinition = ToolDefinition(
    function = FunctionDefinition(
        name = name,
        description = description,
        parameters = buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject(props))
            if (required.isNotEmpty()) put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
        },
    ),
)

private suspend inline fun <T> runMemoryIo(crossinline block: () -> T): Result<T> =
    withContext(Dispatchers.IO) { SafeFileIo.safeRunCatching(block) }

class MemoryTool(private val store: MemoryStore) : AgentTool {
    private val searchTool = MemorySearchTool(store)
    private val saveTool = MemorySaveTool(store)
    private val deleteTool = MemoryDeleteTool(store)

    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = memoryToolDef(
        name = name,
        description = "Search, save, or delete persistent cross-session Markdown memories (user, feedback, project, reference). Never store secrets or API keys.",
        required = listOf("action"),
    ) {
        putProp("action", "string", "Operation: 'search' (list/query), 'save' (create or update), or 'delete'.", listOf("search", "save", "delete"))
        putProp("query", "string", "For action='search': keywords (leave empty to list top memories).")
        putProp("name", "string", "For action='save': short title or slug identifying this memory.")
        putProp("description", "string", "For action='save': concise one-line summary for MEMORY.md.")
        putProp("type", "string", "Memory category (required for 'save', optional filter for 'search').", TYPE_ENUM)
        putProp("content", "string", "For action='save': factual, durable Markdown memory body.")
        putProp("scope", "string", "Scope filter/target: 'global', 'project', or 'all' (search only).", SCOPE_ALL_ENUM)
        putProp("id", "string", "Memory id/filename (required for 'delete', optional for updating on 'save').")
        putProp("limit", "integer", "For action='search': max results (1..30, default 8).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        when (args.str("action")?.trim()?.lowercase().orEmpty()) {
            "save" -> saveTool.preview(args, ctx)
            "delete" -> deleteTool.preview(args, ctx)
            else -> searchTool.preview(args, ctx)
        }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        when (val action = args.str("action")?.trim()?.lowercase().orEmpty()) {
            "search" -> searchTool.execute(args, ctx)
            "save" -> saveTool.execute(args, ctx)
            "delete" -> deleteTool.execute(args, ctx)
            "" -> ToolResult(false, "Missing required argument: action (must be 'search', 'save', or 'delete').", "缺少 action")
            else -> ToolResult(false, "Unknown memory action '$action'. Must be 'search', 'save', or 'delete'.", "无效 action")
        }

    companion object {
        const val NAME = "memory"

        fun isMutatingAction(action: String?): Boolean =
            action?.trim()?.lowercase().let { it == "save" || it == "delete" }
    }
}

class MemorySearchTool(private val store: MemoryStore) : AgentTool {
    override val name: String = "memory_search"
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = memoryToolDef(
        name = name,
        description = "Search or list persistent cross-session memories (global preferences and project-specific context).",
    ) {
        putProp("query", "string", "Keywords to search across name, description, and body. Leave empty to list top memories.")
        putProp("scope", "string", "Optional scope filter: 'all' (default), 'global', or 'project'.", SCOPE_ALL_ENUM)
        putProp("type", "string", "Optional memory type filter.", TYPE_ENUM)
        putProp("limit", "integer", "Maximum memories to return (1..30, default 8).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("检索记忆", args.str("query")?.trim().orEmpty().ifBlank { "列出持久化记忆" })

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val query = args.str("query")?.trim().orEmpty()
        val rawScope = args.str("scope")?.trim()?.lowercase().orEmpty()
        val scope = if (rawScope.isEmpty() || rawScope == "all") null else MemoryScope.fromId(rawScope)
            ?: return ToolResult(false, "Invalid scope '$rawScope'. Use 'all', 'global', or 'project'.", "无效 scope")
        val rawType = args.str("type")?.trim()?.lowercase().orEmpty()
        val type = if (rawType.isEmpty()) null else MemoryType.fromId(rawType)
            ?: return ToolResult(false, "Invalid type '$rawType'. Use user, feedback, project, or reference.", "无效 type")
        val limit = (args.intVal("limit") ?: 8).coerceIn(1, 30)

        val hits = runMemoryIo { store.search(query, ctx.workspaceHostDir, scope, type, limit) }
            .getOrElse { return ToolResult(false, "Failed to search memory: ${it.message}", "检索记忆失败") }
        if (hits.isEmpty()) {
            val detail = if (query.isBlank()) "No persistent memories stored yet." else "No memories matched query: $query"
            return ToolResult(true, detail, "未找到匹配记忆")
        }
        val out = buildString {
            appendLine("Found ${hits.size} persistent memory item(s):")
            for (entry in hits) {
                appendLine()
                appendLine("### ${entry.name}")
                appendLine("- id: ${entry.id}")
                appendLine("- scope: ${entry.scope.id} | type: ${entry.type.id} | file: ${entry.fileName}")
                appendLine("- description: ${entry.description}")
                appendLine(entry.content)
            }
        }.trimEnd()
        return ToolResult(true, out, "找到 ${hits.size} 条记忆")
    }
}

class MemorySaveTool(private val store: MemoryStore) : AgentTool {
    override val name: String = "memory_save"
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = memoryToolDef(
        name = name,
        description = "Save or update a persistent cross-session memory as a Markdown file with YAML frontmatter and auto-updated MEMORY.md index. Never store secrets or API keys.",
        required = listOf("name", "description", "type", "content"),
    ) {
        putProp("name", "string", "Short title or slug identifying this memory (saving with an existing name updates it).")
        putProp("description", "string", "Concise one-line summary used in MEMORY.md index and relevance matching.")
        putProp("type", "string", "Memory category: user (profile/style), feedback (corrections/rules), project (decisions/state), or reference (external links/resources).", TYPE_ENUM)
        putProp("content", "string", "Markdown content of the memory. Keep it factual, durable, and concise.")
        putProp("scope", "string", "Optional scope: 'global' (default for user/feedback) or 'project' (default for project/reference).", SCOPE_ENUM)
        putProp("id", "string", "Optional existing memory id (e.g. 'global:concise-reply') when updating or renaming an existing entry.")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val memName = args.str("name")?.trim().orEmpty().ifBlank { "memory" }
        val memType = args.str("type")?.trim().orEmpty()
        return ToolPreview("保存记忆", "$memName${if (memType.isNotBlank()) " ($memType)" else ""}")
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val memName = args.str("name")?.trim().orEmpty().ifEmpty {
            return ToolResult(false, "Missing required argument: name", "缺少 name")
        }
        val rawType = args.str("type")?.trim().orEmpty()
        val type = MemoryType.fromId(rawType)
            ?: return ToolResult(false, "Invalid or missing type '$rawType'. Must be user, feedback, project, or reference.", "无效 type")
        val content = args.str("content")?.trim().orEmpty().ifEmpty {
            return ToolResult(false, "Missing required argument: content", "缺少 content")
        }
        val rawScope = args.str("scope")?.trim().orEmpty()
        val scope = if (rawScope.isEmpty()) type.defaultScope else MemoryScope.fromId(rawScope)
            ?: return ToolResult(false, "Invalid scope '$rawScope'. Must be 'global' or 'project'.", "无效 scope")

        return runMemoryIo {
            store.save(
                name = memName,
                description = args.str("description")?.trim().orEmpty(),
                type = type,
                scope = scope,
                content = content,
                workspaceHostDir = ctx.workspaceHostDir,
                existingId = args.str("id")?.trim()?.takeIf { it.isNotEmpty() },
            )
        }.fold(
            onSuccess = { saved ->
                val msg = "Saved memory '${saved.name}' (id: ${saved.id}, scope: ${saved.scope.id}, type: ${saved.type.id}, file: ${saved.fileName}). MEMORY.md index updated."
                ToolResult(true, msg, "已保存记忆 ${saved.name}")
            },
            onFailure = { ToolResult(false, "Failed to save memory: ${it.message}", "保存记忆失败") },
        )
    }
}

class MemoryDeleteTool(private val store: MemoryStore) : AgentTool {
    override val name: String = "memory_delete"
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = memoryToolDef(
        name = name,
        description = "Delete an outdated or incorrect persistent memory by its id, filename, or name, and update MEMORY.md.",
        required = listOf("id"),
    ) {
        putProp("id", "string", "Memory id (e.g. 'project:release-freeze'), filename, or name to delete.")
        putProp("scope", "string", "Optional scope ('global' or 'project') to narrow lookup when id has no scope prefix.", SCOPE_ENUM)
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("删除记忆", args.str("id")?.trim().orEmpty())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val id = args.str("id")?.trim().orEmpty().ifEmpty {
            return ToolResult(false, "Missing required argument: id", "缺少 id")
        }
        val rawScope = args.str("scope")?.trim().orEmpty()
        val scope = if (rawScope.isEmpty()) null else MemoryScope.fromId(rawScope)
            ?: return ToolResult(false, "Invalid scope '$rawScope'. Must be 'global' or 'project'.", "无效 scope")

        return runMemoryIo { store.delete(id, ctx.workspaceHostDir, scope) }.fold(
            onSuccess = { deleted ->
                if (deleted) ToolResult(true, "Deleted memory '$id' and updated MEMORY.md index.", "已删除记忆 $id")
                else ToolResult(false, "Memory not found: $id", "未找到记忆 $id")
            },
            onFailure = { ToolResult(false, "Failed to delete memory: ${it.message}", "删除记忆失败") },
        )
    }
}
