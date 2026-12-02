package com.fish.codeagent.mcp

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.ToolDefinition
import kotlinx.serialization.json.JsonObject

internal class McpAgentTool(
    exposedName: String,
    private val config: McpServerConfig,
    private val info: McpToolInfo,
    private val manager: McpManager,
) : AgentTool {
    override val name: String = exposedName
    override val risk: ToolRisk = if (info.readOnlyHint) ToolRisk.READ_ONLY else ToolRisk.SHELL_EXEC

    override fun definition(): ToolDefinition = ToolDefinition(
        function = FunctionDefinition(
            name = name,
            description = "[MCP: ${info.serverName}] ${info.description.ifBlank { "Call MCP tool ${info.name}" }}",
            parameters = info.inputSchema,
        ),
    )

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("MCP · ${info.serverName} / ${info.name}", args.toString().take(400))

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult =
        manager.callTool(config, info.name, args, info.readOnlyHint).fold(
            onSuccess = { ToolResult(!it.isError, it.text, if (it.isError) "MCP 工具报错" else "MCP ${info.name} 完成") },
            onFailure = { ToolResult(false, "MCP call failed (${info.serverName}/${info.name}): ${it.message}", "MCP 调用失败") },
        )
}
