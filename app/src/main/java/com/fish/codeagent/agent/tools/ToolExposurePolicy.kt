package com.fish.codeagent.agent.tools

import com.fish.codeagent.sandbox.SandboxMode

/**
 * Controls which file-modification tool family is exposed to the LLM so the model
 * never has to choose between overlapping `edit_file`/`write_file` and `apply_patch` schemas.
 */
enum class EditToolMode(
    val id: String,
    val displayName: String,
) {
    AUTO("auto", "自动（按模型匹配）"),
    EDIT_WRITE("edit_write", "edit_file + write_file"),
    APPLY_PATCH("apply_patch", "Codex apply_patch");

    companion object {
        fun fromId(id: String?): EditToolMode =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: AUTO
    }
}

data class ToolExposureOptions(
    val editToolMode: EditToolMode = EditToolMode.AUTO,
    val enableCodeIntelTools: Boolean = false,
)

data class ToolExposureContext(
    val modelName: String,
    val effectiveSandboxMode: SandboxMode,
    val linuxReady: Boolean,
    val hasEnabledSkills: Boolean,
    val hasBackgroundTasks: Boolean,
    val options: ToolExposureOptions = ToolExposureOptions(),
)

/**
 * OpenCode / Claude Code / Codex aligned tool exposure policy.
 *
 * Keeps the default prompt toolset lean (~11–13 tools) by:
 * 1. Exposing mutually exclusive file-edit tools (`apply_patch` for Codex/GPT-5/o-series vs
 *    `edit_file` + `write_file` for Claude/Gemini/DeepSeek/Qwen/default).
 * 2. Hiding environment-dependent tools when their prerequisite is absent (`run_command` when Linux
 *    is not installed, `load_skill` when no skills are enabled, `task_manage` until a background
 *    task exists in the conversation).
 * 3. Gating optional code-intelligence tools (`repo_map`, `diagnostics`) behind an opt-in setting.
 */
object ToolExposurePolicy {
    private val PATCH_PREFERRED_MODEL_REGEX = Regex(
        pattern = "(^|[/:_\\-\\s])(gpt-5|codex|o1|o3|o4)([.:_\\-\\s]|$)",
        option = RegexOption.IGNORE_CASE,
    )

    private val LEGACY_REDUNDANT_TOOLS = setOf(
        "delete_file",
        "move_file",
        "read_tool_output",
    )

    private val CODE_INTEL_TOOLS = setOf(
        "repo_map",
        "diagnostics",
    )

    fun prefersApplyPatch(modelName: String): Boolean {
        val clean = modelName.trim()
        if (clean.isEmpty()) return false
        return PATCH_PREFERRED_MODEL_REGEX.containsMatchIn(clean)
    }

    fun resolveUseApplyPatch(
        modelName: String,
        editToolMode: EditToolMode,
    ): Boolean = when (editToolMode) {
        EditToolMode.APPLY_PATCH -> true
        EditToolMode.EDIT_WRITE -> false
        EditToolMode.AUTO -> prefersApplyPatch(modelName)
    }

    fun selectExposedTools(
        allTools: Map<String, AgentTool>,
        ctx: ToolExposureContext,
    ): List<AgentTool> {
        val hasApplyPatch = allTools.containsKey(ApplyPatchTool.NAME)
        val hasEditOrWrite = allTools.containsKey("edit_file") || allTools.containsKey("write_file")
        val mutuallyExclusiveEdit = hasApplyPatch && hasEditOrWrite
        val useApplyPatch = resolveUseApplyPatch(ctx.modelName, ctx.options.editToolMode)

        return allTools.values.filter { tool ->
            val name = tool.name
            if (name in LEGACY_REDUNDANT_TOOLS) return@filter false

            if (ctx.effectiveSandboxMode == SandboxMode.READ_ONLY) {
                if (tool.risk != ToolRisk.READ_ONLY && name != "run_command") {
                    return@filter false
                }
            }

            when (name) {
                "run_command" -> ctx.linuxReady
                "task_manage" -> ctx.linuxReady && ctx.hasBackgroundTasks
                "load_skill" -> ctx.hasEnabledSkills
                "repo_map" -> ctx.options.enableCodeIntelTools
                "diagnostics" -> ctx.options.enableCodeIntelTools && ctx.linuxReady
                ApplyPatchTool.NAME -> if (mutuallyExclusiveEdit) useApplyPatch else true
                "edit_file", "write_file" -> if (mutuallyExclusiveEdit) !useApplyPatch else true
                else -> true
            }
        }
    }

    fun isCodeIntelTool(toolName: String): Boolean = toolName in CODE_INTEL_TOOLS
}
