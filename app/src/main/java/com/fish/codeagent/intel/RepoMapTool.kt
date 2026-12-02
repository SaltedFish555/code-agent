package com.fish.codeagent.intel

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

class RepoMapTool(private val generator: RepoMapGenerator = RepoMapGenerator()) : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Generate a compact Aider-style symbol outline (classes, interfaces, structs, traits, functions, methods with line numbers) across the workspace or a subdirectory. Pure native Kotlin — works even without Debian Linux installed. Use this first to orient quickly on unfamiliar codebases.",
    ) {
        prop(
            name = "path",
            type = "string",
            description = "Optional workspace-relative subdirectory or file path (default '.').",
        )
        prop(
            name = "query",
            type = "string",
            description = "Optional keywords to boost and rank matching file paths and symbol names first.",
        )
        prop(
            name = "max_files",
            type = "integer",
            description = "Maximum number of files to include (default 60, max 200).",
        )
        prop(
            name = "max_chars",
            type = "integer",
            description = "Maximum output length in characters (default 8000, max 24000).",
        )
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val path = args.str("path")?.trim().orEmpty().ifEmpty { "." }
        val query = args.str("query")?.trim().orEmpty()
        return ToolPreview("代码地图", if (query.isNotEmpty()) "$path (query: $query)" else path)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val request = RepoMapRequest(
            path = args.str("path"),
            query = args.str("query"),
            maxFiles = args.intVal("max_files") ?: RepoMapGenerator.DEFAULT_MAX_FILES,
            maxChars = args.intVal("max_chars") ?: RepoMapGenerator.DEFAULT_MAX_CHARS,
        )
        try {
            val mapResult = generator.generate(ctx.pathGuard, request)
            val suffix = if (mapResult.truncated) "（已截断）" else ""
            ToolResult(true, mapResult.rendered, "${mapResult.includedFiles} 个文件 / ${mapResult.totalSymbolCount} 个符号$suffix")
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ToolResult(false, e.message ?: "Invalid repo_map arguments", "路径不存在或无效")
        }
    }

    companion object {
        const val NAME = "repo_map"
    }
}
