package com.fish.codeagent.goal

/**
 * Prompt policy and completion-audit rules for `/goal` autonomous execution loops.
 * Aligned with Claude Code / OpenCode structured checklists and strict verification-before-completion discipline.
 */
object GoalPromptPolicy {
    const val COMPLETION_MARKER = "<!-- GOAL_COMPLETE -->"
    private const val AUDIT_MARKER_PREFIX = "<!-- GOAL_AUDIT:"
    private const val AUDIT_MARKER_SUFFIX = " -->"

    fun buildSystemSection(
        objective: String = "",
        currentAuditRound: Int = 1,
        maxAuditRounds: Int = GoalState.DEFAULT_MAX_AUDIT_ROUNDS,
        currentTodos: List<TodoItem> = emptyList(),
    ): String = buildString {
        appendLine("Mode: AUTONOMOUS GOAL EXECUTION (SELF-AUDITING LOOP):")
        if (objective.isNotBlank()) {
            appendLine("- Goal objective: ${objective.trim()}")
        }
        appendLine("- Autonomous verification budget: up to $maxAuditRounds audit rounds (starting round $currentAuditRound/$maxAuditRounds).")
        appendLine("- Required workflow:")
        appendLine("  1. Decompose first: immediately call `todo_write` to break the goal into concrete, verifiable steps (`id`, `content`, `status`, `priority`).")
        appendLine("  2. Stay focused: keep at most ONE item `in_progress` at a time. Mark an item `completed` only after its changes are applied AND verified.")
        appendLine("  3. Verify rigorously: inspect modified files (`read_file` / `git diff` / `git status`) and, whenever the Linux runtime is available and code is runnable, execute tests, builds, or checks via `run_command` and inspect real outputs. Never guess or fabricate results.")
        appendLine("  4. Never stop early: do NOT stop to ask the user whether to continue while `pending` or `in_progress` checklist items remain or verification has not passed.")
        appendLine("  5. Strict completion gate: emit `$COMPLETION_MARKER` on its own line at the very end of your final response ONLY AFTER:")
        appendLine("     (a) every non-cancelled item in `todo_write` is marked `completed` (zero `pending` or `in_progress` items), AND")
        appendLine("     (b) every acceptance criterion and verification check has genuinely passed.")
        if (currentTodos.isNotEmpty()) {
            appendLine()
            append(buildTodoContextSnippet(currentTodos))
        }
    }.trimEnd()

    fun buildTodoContextSnippet(todos: List<TodoItem>): String {
        if (todos.isEmpty()) return ""
        val stats = todos.progressSummary()
        return buildString {
            appendLine("<current_todo_checklist completed=\"${stats.completed}/${stats.activeTotal}\">")
            for (item in todos) {
                appendLine("- [${item.status.wireName}] (${item.priority.wireName}) [${item.id}] ${item.content}")
            }
            append("</current_todo_checklist>")
        }
    }

    fun buildSelfAuditPrompt(
        nextAuditRound: Int,
        maxAuditRounds: Int,
        objective: String,
        todos: List<TodoItem>,
        missingMarker: Boolean,
    ): String {
        val incomplete = todos.incompleteItems()
        val stats = todos.progressSummary()
        return buildString {
            appendLine("$AUDIT_MARKER_PREFIX$nextAuditRound/$maxAuditRounds$AUDIT_MARKER_SUFFIX")
            appendLine("[Goal Self-Audit — Round $nextAuditRound/$maxAuditRounds]")
            if (objective.isNotBlank()) {
                appendLine("Goal objective: ${objective.trim()}")
            }
            appendLine()
            when {
                incomplete.isNotEmpty() -> {
                    appendLine(
                        "Cannot finish yet: ${incomplete.size} checklist item(s) are still incomplete " +
                            "(${stats.completed}/${stats.activeTotal} completed):",
                    )
                    for (item in incomplete) {
                        appendLine("- [${item.status.wireName}] (${item.priority.wireName}) [${item.id}] ${item.content}")
                    }
                }
                todos.isEmpty() -> {
                    appendLine(
                        "Cannot finish yet: no structured checklist was recorded via `todo_write` and " +
                            "the completion token `$COMPLETION_MARKER` was not emitted.",
                    )
                }
                missingMarker -> {
                    appendLine(
                        "All ${stats.completed}/${stats.activeTotal} checklist items are marked completed, " +
                            "but `$COMPLETION_MARKER` was not emitted yet.",
                    )
                }
                else -> {
                    appendLine("Verification audit required before concluding this goal.")
                }
            }
            appendLine()
            appendLine("Self-audit instructions:")
            appendLine("1. Audit every requirement in the goal objective and finish any remaining unfinished work.")
            appendLine("2. Update your checklist with `todo_write` so each verified item is `completed` (or `cancelled` if obsolete), with zero `pending` or `in_progress` items left.")
            appendLine("3. Run verification commands / inspect modified files to confirm there are no regressions, missing edge cases, or broken tests.")
            append(
                "4. Only when all criteria and checks pass, provide a concise final summary and end with `$COMPLETION_MARKER` on its own line.",
            )
        }.trimEnd()
    }

    fun containsCompletionMarker(text: String): Boolean {
        var inCodeFence = false
        for (rawLine in text.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence
                continue
            }
            if (!inCodeFence && trimmed == COMPLETION_MARKER) {
                return true
            }
        }
        return false
    }

    fun stripCompletionMarker(text: String): String =
        text.replace(COMPLETION_MARKER, "").trim()

    /**
     * Fail-closed completion check: requires BOTH the explicit [COMPLETION_MARKER]
     * AND zero remaining `PENDING` or `IN_PROGRESS` checklist items.
     */
    fun isGoalSatisfied(assistantText: String, todos: List<TodoItem>): Boolean =
        containsCompletionMarker(assistantText) && todos.incompleteItems().isEmpty()

    fun isSelfAuditMessage(text: String): Boolean =
        text.trimStart().startsWith(AUDIT_MARKER_PREFIX)

    fun parseAuditRoundLabel(text: String): String? {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith(AUDIT_MARKER_PREFIX)) return null
        val endIdx = trimmed.indexOf(AUDIT_MARKER_SUFFIX)
        if (endIdx <= AUDIT_MARKER_PREFIX.length) return null
        return trimmed.substring(AUDIT_MARKER_PREFIX.length, endIdx).trim().ifBlank { null }
    }

    fun stripAuditMarker(text: String): String {
        val trimmed = text.trimStart()
        if (!trimmed.startsWith(AUDIT_MARKER_PREFIX)) return text
        val endIdx = trimmed.indexOf(AUDIT_MARKER_SUFFIX)
        if (endIdx < 0) return text
        return trimmed.substring(endIdx + AUDIT_MARKER_SUFFIX.length).trimStart()
    }
}
