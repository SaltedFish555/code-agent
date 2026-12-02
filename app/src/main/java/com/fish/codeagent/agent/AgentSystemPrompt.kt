package com.fish.codeagent.agent

import com.fish.codeagent.goal.GoalPromptPolicy
import com.fish.codeagent.goal.GoalState
import com.fish.codeagent.goal.TodoItem
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.workspace.ProjectRules

object AgentSystemPrompt {
    fun build(
        userSystemPrompt: String,
        workspaceId: String,
        workspaceGuestPath: String,
        linuxReady: Boolean,
        projectRules: ProjectRules? = null,
        planMode: Boolean = false,
        sandboxConfig: SandboxConfig = SandboxConfig(),
        skillsCatalog: String = "",
        memoriesBlock: String = "",
        subagentsCatalog: String = "",
        goalMode: Boolean = false,
        goalObjective: String = "",
        goalAuditRound: Int = 1,
        goalMaxAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
        currentTodos: List<TodoItem> = emptyList(),
        sessionHooksContext: String = "",
        exposedToolNames: Set<String>? = null,
    ): String {
        val effectiveSandbox = sandboxConfig.effectiveMode(planMode)
        val effectiveNetwork = sandboxConfig.effectiveNetworkMode(effectiveSandbox)
        val showMemorySection = exposedToolNames == null || "memory" in exposedToolNames || "memory_save" in exposedToolNames
        val showSubagentsSection = exposedToolNames == null || "spawn_subagent" in exposedToolNames

        val sections = buildList {
            add(AgentPromptSections.identitySection())
            add(
                AgentPromptSections.environmentSection(
                    workspaceId = workspaceId,
                    workspaceGuestPath = workspaceGuestPath,
                    linuxReady = linuxReady,
                    effectiveSandbox = effectiveSandbox,
                    effectiveNetwork = effectiveNetwork,
                    sandboxConfig = sandboxConfig,
                ),
            )
            add(AgentPromptSections.engineeringDisciplineSection(linuxReady = linuxReady, exposedTools = exposedToolNames))
            add(
                AgentPromptSections.sandboxEtiquetteSection(
                    effectiveSandbox = effectiveSandbox,
                    effectiveNetwork = effectiveNetwork,
                ),
            )
            if (showMemorySection) {
                add(AgentPromptSections.persistentMemorySection())
            }
            if (showSubagentsSection) {
                add(
                    AgentPromptSections.subagentsSection(
                        customAgentsCatalog = subagentsCatalog,
                        planMode = planMode,
                    ),
                )
            }
            if (planMode) {
                add(AgentPromptSections.planModeSection(exposedTools = exposedToolNames))
            } else if (goalMode) {
                add(
                    GoalPromptPolicy.buildSystemSection(
                        objective = goalObjective,
                        currentAuditRound = goalAuditRound,
                        maxAuditRounds = goalMaxAuditRounds,
                        currentTodos = currentTodos,
                    ),
                )
            } else if (currentTodos.isNotEmpty()) {
                add(GoalPromptPolicy.buildTodoContextSnippet(currentTodos))
            }
            add(AgentPromptSections.responseStyleSection())
            AgentPromptSections.projectRulesSection(projectRules)?.let(::add)
            AgentPromptSections.skillsCatalogSection(skillsCatalog)?.let(::add)
            AgentPromptSections.memoriesSection(memoriesBlock)?.let(::add)
            AgentPromptSections.sessionHooksSection(sessionHooksContext)?.let(::add)
            AgentPromptSections.userInstructionsSection(userSystemPrompt)?.let(::add)
        }
        return sections.joinToString("\n\n")
    }
}
