package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.AgentSystemPrompt
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.goal.TodoStore
import com.fish.codeagent.memory.MemoryStore
import com.fish.codeagent.memory.MemoryTool
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.skills.SkillManager
import com.fish.codeagent.subagent.SubagentRunner
import com.fish.codeagent.subagent.SubagentStore
import com.fish.codeagent.tasks.BackgroundTaskManager
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ToolExposurePolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildDefaultRegistry(): ToolRegistry {
        val filesDir = tmp.newFolder("app_files")
        val runtime = LinuxRuntime(RuntimePaths(filesDir, File(filesDir, "native").absolutePath))
        val http = OkHttpClient()
        val skillManager = SkillManager(filesDir)
        val memoryStore = MemoryStore(filesDir)
        val todoStore = TodoStore(filesDir)
        val spillStore = ToolOutputSpillStore(filesDir)
        val bgManager = BackgroundTaskManager(filesDir, runtime)
        val subagentStore = SubagentStore(filesDir)
        val subagentRunner = SubagentRunner(
            llmClient = OpenAiCompatClient(http),
            subagentStore = subagentStore,
            toolProvider = { emptyMap() },
            isLinuxReady = { false },
        )
        return ToolRegistry.createDefault(
            runtime = runtime,
            httpClient = http,
            skillManager = skillManager,
            memoryStore = memoryStore,
            todoStore = todoStore,
            toolOutputSpillStore = spillStore,
            backgroundTaskManager = bgManager,
            subagentStore = subagentStore,
            subagentRunner = subagentRunner,
        )
    }

    @Test
    fun `default new session exposes 13 lean tools for non-patch models and 12 for codex gpt-5 models`() = runBlocking {
        val registry = buildDefaultRegistry()
        val allTools = registry.resolveAllTools()

        // Non-patch model (Claude / Gemini / DeepSeek / GPT-4o) with Linux + Skills ready
        val claudeExposed = ToolExposurePolicy.selectExposedTools(
            allTools = allTools,
            ctx = ToolExposureContext(
                modelName = "claude-sonnet-4",
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                linuxReady = true,
                hasEnabledSkills = true,
                hasBackgroundTasks = false,
            ),
        ).map { it.name }.toSet()

        assertEquals(13, claudeExposed.size)
        assertTrue("edit_file" in claudeExposed)
        assertTrue("write_file" in claudeExposed)
        assertTrue("memory" in claudeExposed)
        assertTrue("load_skill" in claudeExposed)
        assertTrue("run_command" in claudeExposed)
        assertFalse("apply_patch" in claudeExposed)
        assertFalse("task_manage" in claudeExposed)
        assertFalse("repo_map" in claudeExposed)
        assertFalse("diagnostics" in claudeExposed)
        assertFalse("list_dir" in claudeExposed)
        assertFalse("delete_file" in claudeExposed)
        assertFalse("move_file" in claudeExposed)
        assertFalse("read_tool_output" in claudeExposed)

        // Codex / GPT-5 / o3 model swaps edit_file + write_file for single apply_patch
        val codexExposed = ToolExposurePolicy.selectExposedTools(
            allTools = allTools,
            ctx = ToolExposureContext(
                modelName = "openai/gpt-5-codex",
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                linuxReady = true,
                hasEnabledSkills = true,
                hasBackgroundTasks = false,
            ),
        ).map { it.name }.toSet()

        assertEquals(12, codexExposed.size)
        assertTrue("apply_patch" in codexExposed)
        assertFalse("edit_file" in codexExposed)
        assertFalse("write_file" in codexExposed)
    }

    @Test
    fun `conditional tools hide when prerequisites absent and unlock when enabled`() = runBlocking {
        val registry = buildDefaultRegistry()
        val allTools = registry.resolveAllTools()

        // No Linux, no skills, no bg tasks, no code intel -> 11 tools
        val minimal = ToolExposurePolicy.selectExposedTools(
            allTools = allTools,
            ctx = ToolExposureContext(
                modelName = "deepseek-chat",
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                linuxReady = false,
                hasEnabledSkills = false,
                hasBackgroundTasks = false,
            ),
        ).map { it.name }.toSet()

        assertEquals(11, minimal.size)
        assertFalse("run_command" in minimal)
        assertFalse("load_skill" in minimal)
        assertFalse("task_manage" in minimal)
        assertFalse("repo_map" in minimal)
        assertFalse("diagnostics" in minimal)

        // Unlock bg task + opt-in code intel + Linux ready
        val expanded = ToolExposurePolicy.selectExposedTools(
            allTools = allTools,
            ctx = ToolExposureContext(
                modelName = "deepseek-chat",
                effectiveSandboxMode = SandboxMode.WORKSPACE_WRITE,
                linuxReady = true,
                hasEnabledSkills = true,
                hasBackgroundTasks = true,
                options = ToolExposureOptions(
                    editToolMode = EditToolMode.APPLY_PATCH,
                    enableCodeIntelTools = true,
                ),
            ),
        ).map { it.name }.toSet()

        assertTrue("task_manage" in expanded)
        assertTrue("repo_map" in expanded)
        assertTrue("diagnostics" in expanded)
        assertTrue("apply_patch" in expanded)
        assertFalse("edit_file" in expanded)
        assertFalse("write_file" in expanded)

        // READ_ONLY / Plan mode hides all edit/write/patch tools
        val readOnly = ToolExposurePolicy.selectExposedTools(
            allTools = allTools,
            ctx = ToolExposureContext(
                modelName = "gpt-5",
                effectiveSandboxMode = SandboxMode.READ_ONLY,
                linuxReady = true,
                hasEnabledSkills = true,
                hasBackgroundTasks = false,
            ),
        ).map { it.name }.toSet()

        assertFalse("apply_patch" in readOnly)
        assertFalse("edit_file" in readOnly)
        assertFalse("write_file" in readOnly)
        assertTrue("run_command" in readOnly)
    }

    @Test
    fun `unified memory tool handles search save and delete cleanly`() = runBlocking {
        val filesDir = tmp.newFolder("mem_files")
        val wsDir = tmp.newFolder("mem_ws")
        val store = MemoryStore(filesDir)
        val tool = MemoryTool(store)
        val ctx = ToolContext(
            conversationId = 1L,
            turnId = "t1",
            workspaceId = "ws",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/ws",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/ws"),
            checkpointManager = CheckpointManager(filesDir),
        )

        val saved = tool.execute(
            buildJsonObject {
                put("action", "save")
                put("name", "Build Tool")
                put("description", "Use Gradle daemon off")
                put("type", "project")
                put("content", "Always pass --no-daemon on CI.")
            },
            ctx,
        )
        assertTrue(saved.success)
        assertTrue(saved.output.contains("Build Tool"))

        val found = tool.execute(
            buildJsonObject {
                put("action", "search")
                put("query", "Gradle")
            },
            ctx,
        )
        assertTrue(found.success)
        assertTrue(found.output.contains("--no-daemon"))

        val deleted = tool.execute(
            buildJsonObject {
                put("action", "delete")
                put("id", "project:build-tool")
            },
            ctx,
        )
        assertTrue(deleted.success)

        val afterDelete = tool.execute(
            buildJsonObject {
                put("action", "search")
                put("query", "Gradle")
            },
            ctx,
        )
        assertTrue(afterDelete.output.contains("No memories matched"))
    }

    @Test
    fun `read_file reads spilled output via output URI and glob lists directories without pattern`() = runBlocking {
        val filesDir = tmp.newFolder("read_files")
        val wsDir = tmp.newFolder("read_ws")
        File(wsDir, "src").mkdirs()
        File(wsDir, "src/Main.kt").writeText("fun main() {}\n")
        File(wsDir, "README.md").writeText("# Hello\n")

        val spillStore = ToolOutputSpillStore(filesDir)
        val bigText = (1..200).joinToString("\n") { i -> "line-$i payload " + "x".repeat(120) }
        val spilled = spillStore.spillIfNeeded(
            conversationId = 7L,
            toolName = "run_command",
            rawOutput = bigText,
            inlineLimitChars = 1024,
        )
        assertTrue(spilled.spilled)
        assertTrue(spilled.text.contains("read_file(path=\"output://${spilled.outputId}\""))

        val ctx = ToolContext(
            conversationId = 7L,
            turnId = "t2",
            workspaceId = "ws",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/ws",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/ws"),
            checkpointManager = CheckpointManager(filesDir),
            toolOutputSpillStore = spillStore,
        )

        val readTool = ReadFileTool(spillStore)
        val rangeRes = readTool.execute(
            buildJsonObject {
                put("path", "output://${spilled.outputId}")
                put("start_line", 100)
                put("end_line", 105)
            },
            ctx,
        )
        assertTrue(rangeRes.success)
        assertTrue(rangeRes.output.contains("line-100"))
        assertTrue(rangeRes.output.contains("line-105"))

        val patternRes = readTool.execute(
            buildJsonObject {
                put("path", "output://${spilled.outputId}")
                put("pattern", "line-150")
            },
            ctx,
        )
        assertTrue(patternRes.success)
        assertTrue(patternRes.output.contains("line-150"))

        val globTool = GlobTool()
        val listRes = globTool.execute(buildJsonObject {}, ctx)
        assertTrue(listRes.success)
        assertTrue(listRes.output.contains("src/"))
        assertTrue(listRes.output.contains("README.md"))
    }

    @Test
    fun `system prompt dynamically omits instructions for unexposed tools`() {
        val leanPrompt = AgentSystemPrompt.build(
            userSystemPrompt = "",
            workspaceId = "ws",
            workspaceGuestPath = "/root/workspace/ws",
            linuxReady = false,
            sandboxConfig = SandboxConfig(),
            exposedToolNames = setOf("read_file", "edit_file", "write_file", "glob", "grep", "memory"),
        )
        assertTrue(leanPrompt.contains("`edit_file`"))
        assertTrue(leanPrompt.contains("`memory`"))
        assertFalse(leanPrompt.contains("`apply_patch`"))
        assertFalse(leanPrompt.contains("`repo_map`"))
        assertFalse(leanPrompt.contains("`diagnostics`"))
        assertFalse(leanPrompt.contains("`spawn_subagent`"))

        val patchPrompt = AgentSystemPrompt.build(
            userSystemPrompt = "",
            workspaceId = "ws",
            workspaceGuestPath = "/root/workspace/ws",
            linuxReady = true,
            sandboxConfig = SandboxConfig(),
            exposedToolNames = setOf("read_file", "apply_patch", "glob", "grep", "run_command", "repo_map", "diagnostics"),
        )
        assertTrue(patchPrompt.contains("`apply_patch`"))
        assertTrue(patchPrompt.contains("`repo_map`"))
        assertTrue(patchPrompt.contains("`diagnostics`"))
        assertFalse(patchPrompt.contains("`edit_file`"))
        assertFalse(patchPrompt.contains("## Persistent Memory"))
    }
}
