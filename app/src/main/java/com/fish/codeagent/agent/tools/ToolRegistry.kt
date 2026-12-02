package com.fish.codeagent.agent.tools

import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.goal.TodoWriteTool
import com.fish.codeagent.intel.DiagnosticsTool
import com.fish.codeagent.intel.RepoMapTool
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.skills.LoadSkillTool
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.subagent.SpawnSubagentTool
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.tasks.TaskManageTool
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient

class ToolRegistry(
    tools: List<AgentTool>,
    private val dynamicToolsProvider: suspend () -> List<AgentTool> = { emptyList() },
) {
    private val byName: Map<String, AgentTool> = tools.associateBy { it.name }

    fun definitions(): List<ToolDefinition> = byName.values.map { it.definition() }

    fun readOnlyDefinitions(): List<ToolDefinition> =
        byName.values.filter { it.risk == ToolRisk.READ_ONLY }.map { it.definition() }

    fun find(name: String): AgentTool? = byName[name]

    suspend fun resolveAllTools(): Map<String, AgentTool> {
        val dynamic = try {
            dynamicToolsProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        if (dynamic.isEmpty()) return byName
        val merged = linkedMapOf<String, AgentTool>()
        merged.putAll(byName)
        for (tool in dynamic) {
            if (!merged.containsKey(tool.name)) {
                merged[tool.name] = tool
            }
        }
        return merged
    }

    companion object {
        fun createDefault(
            runtime: LinuxRuntime,
            httpClient: OkHttpClient,
            searchSettingsProvider: suspend () -> SearchSettings = { SearchSettings() },
            dynamicToolsProvider: suspend () -> List<AgentTool> = { emptyList() },
            skillManager: SkillManager? = null,
            memoryStore: MemoryStore? = null,
            todoStore: TodoStore? = null,
            toolOutputSpillStore: ToolOutputSpillStore? = null,
            backgroundTaskManager: BackgroundTaskManager? = null,
            subagentStore: SubagentStore? = null,
            subagentRunner: SubagentRunner? = null,
        ): ToolRegistry = ToolRegistry(
            tools = buildList {
                add(ReadFileTool(toolOutputSpillStore))
                add(EditFileTool())
                add(WriteFileTool())
                add(ApplyPatchTool())
                add(GlobTool())
                add(GrepTool())
                add(RepoMapTool())
                add(DiagnosticsTool.forLinuxRuntime(runtime))
                add(WebFetchTool(httpClient))
                add(WebSearchTool(httpClient, searchSettingsProvider))
                add(AskUserTool())
                add(RunCommandTool(runtime, backgroundTaskManager))
                if (backgroundTaskManager != null) {
                    add(TaskManageTool(backgroundTaskManager))
                }
                if (skillManager != null) {
                    add(LoadSkillTool(skillManager))
                }
                if (memoryStore != null) {
                    add(MemoryTool(memoryStore))
                }
                if (todoStore != null) {
                    add(TodoWriteTool(todoStore))
                }
                if (subagentStore != null && subagentRunner != null) {
                    add(SpawnSubagentTool(subagentStore, subagentRunner))
                }
            },
            dynamicToolsProvider = dynamicToolsProvider,
        )
    }
}
