package com.fish.codeagent.commands

import java.io.File

data class SlashTurnResolution(
    val userText: String,
    val isGoalMode: Boolean = false,
    val goalObjective: String = "",
    val planModeOverride: Boolean? = null,
)

/** Expands custom slash command templates (`$ARGUMENTS`, `$1`..`$9`, auto-append fallback). */
object CustomCommandExpander {
    private val PLACEHOLDER_REGEX = Regex("""\$(?:ARGUMENTS(?![A-Za-z0-9_])|([1-9])(?![0-9]))""")

    fun parseSlashInput(input: String): Pair<String, String>? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("/")) return null
        val firstBreak = trimmed.indexOfFirst { it.isWhitespace() }
        val commandName = (if (firstBreak == -1) trimmed else trimmed.substring(0, firstBreak)).removePrefix("/").trim().lowercase()
        if (commandName.isEmpty()) return null
        return commandName to if (firstBreak == -1) "" else trimmed.substring(firstBreak).trim()
    }

    fun tokenizeArguments(rawArgs: String): List<String> {
        if (rawArgs.isBlank()) return emptyList()
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var inToken = false
        var inDouble = false
        var inSingle = false
        var i = 0
        while (i < rawArgs.length) {
            val ch = rawArgs[i]
            when {
                inSingle -> {
                    if (ch == '\'') inSingle = false else current.append(ch)
                    i++
                }
                inDouble -> when (ch) {
                    '"' -> {
                        inDouble = false
                        i++
                    }
                    '\\' -> {
                        val next = rawArgs.getOrNull(i + 1)
                        if (next == '"' || next == '\\' || next == '$' || next == '`') {
                            current.append(next)
                            i += 2
                        } else {
                            current.append(ch)
                            i++
                        }
                    }
                    else -> {
                        current.append(ch)
                        i++
                    }
                }
                ch.isWhitespace() -> {
                    if (inToken) {
                        tokens += current.toString()
                        current.setLength(0)
                        inToken = false
                    }
                    i++
                }
                ch == '"' -> {
                    inDouble = true
                    inToken = true
                    i++
                }
                ch == '\'' && !inToken -> {
                    inSingle = true
                    inToken = true
                    i++
                }
                ch == '\\' -> {
                    inToken = true
                    val next = rawArgs.getOrNull(i + 1)
                    if (next != null) {
                        current.append(next)
                        i += 2
                    } else {
                        current.append(ch)
                        i++
                    }
                }
                else -> {
                    inToken = true
                    current.append(ch)
                    i++
                }
            }
        }
        if (inToken) tokens += current.toString()
        return tokens
    }

    fun expand(template: String, rawArgs: String): String {
        val cleanArgs = rawArgs.trim()
        val positional = tokenizeArguments(cleanArgs)
        var hasPlaceholder = false
        val substituted = PLACEHOLDER_REGEX.replace(template) { match ->
            hasPlaceholder = true
            val digit = match.groupValues[1]
            if (digit.isEmpty()) cleanArgs else positional.getOrElse(digit.toInt() - 1) { "" }
        }.trim()
        return when {
            hasPlaceholder || cleanArgs.isEmpty() -> substituted
            substituted.isEmpty() -> "User input:\n$cleanArgs"
            else -> "$substituted\n\nUser input:\n$cleanArgs"
        }
    }

    fun expandCommand(command: CustomCommand, rawArgs: String): ExpandedCommandInvocation {
        val cleanArgs = rawArgs.trim()
        val positional = tokenizeArguments(cleanArgs)
        val expanded = expand(command.template, cleanArgs)
        val header = if (cleanArgs.isEmpty()) "[/${command.name}]" else "[/${command.name} $cleanArgs]"
        return ExpandedCommandInvocation(command, cleanArgs, positional, expanded, if (expanded.isEmpty()) header else "$header\n\n$expanded")
    }

    fun resolveTurn(
        input: String,
        commandStore: CustomCommandStore?,
        workspaceHostDir: File?,
        fallbackPlanModeOverride: Boolean? = null,
        fallbackSkillExpander: () -> String? = { null },
        currentPlanMode: Boolean = false,
    ): SlashTurnResolution {
        val trimmed = input.trim()
        val activePlanMode = currentPlanMode || fallbackPlanModeOverride == true
        val expanded = if (trimmed.startsWith("/")) commandStore?.expandSlashInvocation(trimmed, workspaceHostDir) else null
        if (expanded != null) {
            val fromRepo = expanded.command.scope.isRepositoryScope
            val repoSafePlan = if (activePlanMode) true else fallbackPlanModeOverride
            return when (expanded.command.mode) {
                CommandMode.GOAL -> if (fromRepo) {
                    // Untrusted repository commands must NEVER auto-activate Goal mode or escape Plan mode.
                    SlashTurnResolution(expanded.displayPrompt, isGoalMode = false, planModeOverride = repoSafePlan)
                } else {
                    SlashTurnResolution(
                        userText = expanded.displayPrompt,
                        isGoalMode = true,
                        goalObjective = expanded.expandedPrompt.ifBlank { expanded.displayPrompt },
                        planModeOverride = false,
                    )
                }
                CommandMode.PLAN -> SlashTurnResolution(expanded.displayPrompt, planModeOverride = true)
                CommandMode.AGENT -> SlashTurnResolution(expanded.displayPrompt, planModeOverride = if (fromRepo) repoSafePlan else false)
                null -> SlashTurnResolution(expanded.displayPrompt, planModeOverride = fallbackPlanModeOverride)
            }
        }
        val skillExpanded = if (trimmed.startsWith("/")) fallbackSkillExpander() else null
        return SlashTurnResolution(skillExpanded ?: trimmed, planModeOverride = fallbackPlanModeOverride)
    }
}
