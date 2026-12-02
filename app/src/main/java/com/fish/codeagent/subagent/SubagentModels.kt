package com.fish.codeagent.subagent

enum class SubagentScope(
    val id: String,
    val displayName: String,
    val priority: Int,
) {
    BUILTIN("builtin", "内置", 1),
    GLOBAL("global", "全局", 2),
    PROJECT_CLAUDE("project_claude", "项目(.claude)", 3),
    PROJECT("project", "项目", 4);

    val isEditable: Boolean
        get() = this == GLOBAL || this == PROJECT
}

enum class SubagentRunStatus(val displayName: String) {
    RUNNING("执行中"),
    COMPLETED("已完成"),
    FAILED("失败"),
    CANCELLED("已取消");

    val isTerminal: Boolean
        get() = this != RUNNING
}

data class SubagentProfile(
    val name: String,
    val description: String,
    val systemPrompt: String,
    val readOnly: Boolean,
    val allowedTools: List<String>,
    val maxSteps: Int = DEFAULT_MAX_STEPS,
    val scope: SubagentScope = SubagentScope.BUILTIN,
    val sourcePath: String = "",
    val toolsExplicitlySpecified: Boolean = false,
) {
    val isEditable: Boolean
        get() = scope.isEditable

    /**
     * Effective allowlist with recursion/interactive tools always stripped and
     * read-only/write defaults applied ONLY when custom markdown omits `tools` entirely.
     * Explicit `tools: []` stays empty (never silently expands to default toolsets).
     */
    fun effectiveAllowedTools(): Set<String> {
        val base = when {
            toolsExplicitlySpecified -> allowedTools
            allowedTools.isNotEmpty() -> allowedTools
            readOnly -> DEFAULT_READ_ONLY_TOOLS
            else -> DEFAULT_CODER_TOOLS
        }
        return base
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it !in FORBIDDEN_TOOLS }
            .filterNot { readOnly && it in ALWAYS_MUTATING_TOOLS }
            .toCollection(linkedSetOf())
    }

    companion object {
        const val DEFAULT_MAX_STEPS = 8
        const val MAX_STEPS_CAP = 15

        val FORBIDDEN_TOOLS: Set<String> = setOf(
            "spawn_subagent",
            "ask_user",
        )

        val ALWAYS_MUTATING_TOOLS: Set<String> = setOf(
            "write_file",
            "edit_file",
            "apply_patch",
            "delete_file",
            "move_file",
            "memory_save",
            "memory_delete",
            "todo_write",
        )

        val DEFAULT_READ_ONLY_TOOLS: List<String> = listOf(
            "read_file",
            "glob",
            "grep",
            "web_search",
            "web_fetch",
            "load_skill",
            "memory",
        )

        val REVIEWER_TOOLS: List<String> = listOf(
            "read_file",
            "glob",
            "grep",
            "run_command",
            "load_skill",
            "memory",
        )

        val DEFAULT_CODER_TOOLS: List<String> = listOf(
            "read_file",
            "edit_file",
            "write_file",
            "apply_patch",
            "glob",
            "grep",
            "run_command",
            "load_skill",
            "memory",
        )

        val ALL_SELECTABLE_TOOLS: List<String> = listOf(
            "read_file",
            "glob",
            "grep",
            "edit_file",
            "write_file",
            "apply_patch",
            "run_command",
            "web_search",
            "web_fetch",
            "load_skill",
            "memory",
        )
    }
}

data class SubagentRunSnapshot(
    val runId: String,
    val conversationId: Long = 0L,
    val agentName: String,
    val description: String,
    val readOnly: Boolean,
    val status: SubagentRunStatus,
    val currentStep: Int,
    val maxSteps: Int,
    val activeTool: String? = null,
    val summary: String = "",
    val transcriptPreview: String = "",
    val toolsUsed: List<String> = emptyList(),
    val startedAt: Long,
    val endedAt: Long? = null,
)

data class SubagentExecutionResult(
    val runId: String,
    val agentName: String,
    val description: String,
    val readOnly: Boolean,
    val success: Boolean,
    val output: String,
    val summary: String,
    val stepsTaken: Int,
    val toolsUsed: List<String>,
    val modifiedFiles: List<String> = emptyList(),
    val diff: String = "",
)

data class ParsedSubagentDocument(
    val name: String?,
    val description: String?,
    val readOnly: Boolean,
    val tools: List<String>,
    val maxSteps: Int,
    val body: String,
    val hasFrontmatter: Boolean,
    val toolsExplicitlySpecified: Boolean = false,
)
