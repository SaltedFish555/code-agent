package com.fish.codeagent.commands

enum class CommandScope(
    val displayName: String,
    val tag: String,
    val priority: Int,
    val isEditable: Boolean,
) {
    PROJECT("项目", "project", 3, true),
    PROJECT_CLAUDE(".claude", "claude", 2, false),
    GLOBAL("全局", "global", 1, true),
    BUILTIN("内置", "builtin", 0, false);

    val isRepositoryScope: Boolean
        get() = this == PROJECT || this == PROJECT_CLAUDE
}

enum class CommandMode(val rawValue: String, val displayName: String) {
    AGENT("agent", "Agent"),
    PLAN("plan", "Plan"),
    GOAL("goal", "Goal");

    companion object {
        fun parse(raw: String?): CommandMode? = when (raw?.trim()?.lowercase()) {
            "agent", "execute", "exec" -> AGENT
            "plan" -> PLAN
            "goal" -> GOAL
            else -> null
        }
    }
}

data class ParsedCommandDocument(
    val description: String?,
    val argumentHint: String?,
    val mode: CommandMode?,
    val body: String,
    val hasFrontmatter: Boolean,
)

data class CustomCommand(
    val name: String,
    val description: String,
    val argumentHint: String = "",
    val mode: CommandMode? = null,
    val template: String,
    val scope: CommandScope,
    val sourcePath: String = "",
    val enabled: Boolean = true,
) {
    val isEditable: Boolean get() = scope.isEditable
    val slashCommand: String get() = "/$name"
}

data class CommandDiscoveryWarning(
    val commandName: String,
    val scope: CommandScope,
    val sourcePath: String,
    val message: String,
)

data class CommandDiscoveryResult(
    val effectiveCommands: List<CustomCommand>,
    val allCommands: List<CustomCommand>,
    val warnings: List<CommandDiscoveryWarning> = emptyList(),
)

data class ExpandedCommandInvocation(
    val command: CustomCommand,
    val rawArguments: String,
    val positionalArguments: List<String>,
    val expandedPrompt: String,
    val displayPrompt: String,
)
