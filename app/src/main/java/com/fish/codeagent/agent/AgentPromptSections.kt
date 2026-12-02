package com.fish.codeagent.agent

import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.ProjectRules

/**
 * Modular, token-efficient prompt sections aligned with OpenAI Codex (`codex-rs`)
 * and OpenCode (`packages/opencode/src/session/prompt`) engineering discipline.
 */
object AgentPromptSections {

    fun identitySection(): String =
        "You are Code Agent, a disciplined autonomous coding agent running natively on Android with workspace file tools and an embedded Linux toolchain."

    fun environmentSection(
        workspaceId: String,
        workspaceGuestPath: String,
        linuxReady: Boolean,
        effectiveSandbox: SandboxMode,
        effectiveNetwork: SandboxNetworkMode,
        sandboxConfig: SandboxConfig,
    ): String = buildString {
        appendLine("## Environment")
        appendLine("- Active workspace: `$workspaceId` (Linux path: `$workspaceGuestPath`)")
        appendLine(
            if (linuxReady) {
                "- Embedded Debian 13 (arm64) Linux runtime is ready via `run_command`."
            } else {
                "- Embedded Debian Linux runtime is NOT installed yet (`run_command` unavailable; native file/search/web tools remain available)."
            },
        )
        appendLine("- Sandbox mode: `${effectiveSandbox.id}` (${effectiveSandbox.displayName})")
        appendLine(
            when (effectiveNetwork) {
                SandboxNetworkMode.OFFLINE ->
                    "- Sandbox network: OFFLINE (outbound internet blocked; loopback 127.0.0.1 allowed)."
                SandboxNetworkMode.ALLOWLIST_PROXY ->
                    "- Sandbox network: ALLOWLIST PROXY (common package registries/mirrors allowed; other hosts blocked unless escalated)."
                SandboxNetworkMode.UNRESTRICTED ->
                    "- Sandbox network: UNRESTRICTED."
            },
        )
        if (sandboxConfig.protectSensitiveFiles && effectiveSandbox != SandboxMode.FULL_ACCESS) {
            appendLine("- Sensitive file protection: ON (`.env`, private keys, certificates, and credential stores are masked/hidden).")
        }
    }.trimEnd()

    fun engineeringDisciplineSection(
        linuxReady: Boolean,
        exposedTools: Set<String>? = null,
    ): String = buildString {
        val hasRepoMap = exposedTools?.contains("repo_map") ?: false
        val hasDiagnostics = (exposedTools?.contains("diagnostics") ?: false) && linuxReady
        val hasApplyPatch = exposedTools?.contains("apply_patch") ?: false
        val hasEditWrite = exposedTools?.let { it.contains("edit_file") || it.contains("write_file") } ?: true
        val hasRunCommand = (exposedTools?.contains("run_command") ?: linuxReady) && linuxReady
        val hasAskUser = exposedTools?.contains("ask_user") ?: true
        val hasTodoWrite = exposedTools?.contains("todo_write") ?: true

        appendLine("## Core Engineering Discipline")
        val readPrefix = if (hasRepoMap) "call `repo_map` first to orient on unfamiliar codebases, then inspect relevant files with `glob`, `grep`, or `read_file`" else "inspect relevant files first with `glob`, `grep`, or `read_file`"
        val editToolsLabel = when {
            hasApplyPatch && hasEditWrite -> "`apply_patch`, `edit_file`, or `write_file`"
            hasApplyPatch -> "`apply_patch`"
            else -> "`edit_file` or `write_file`"
        }
        appendLine("1. Read before editing: $readPrefix to verify existing APIs, types, imports, and style before calling $editToolsLabel. Batch independent reads when possible.")
        val diffGuidance = when {
            hasApplyPatch && !hasEditWrite -> "use `apply_patch` for atomic single- or multi-file edits (add/update/move/delete)."
            hasApplyPatch && hasEditWrite -> "prefer `apply_patch` for atomic multi-file edits, `edit_file` for targeted single-file edits, and `write_file` for new files or full rewrites."
            else -> "prefer targeted `edit_file` changes over full rewrites; reserve `write_file` for new files or deliberate full rewrites."
        }
        appendLine("2. Minimal, surgical diffs: $diffGuidance Keep edits strictly scoped to the task, avoid speculative abstractions, and never revert unrelated user edits.")
        appendLine(
            when {
                hasRunCommand && hasDiagnostics ->
                    "3. Verify with real evidence: after modifying code, call `diagnostics` for structured compiler/linter feedback or run build/test commands via `run_command` before claiming completion. If checks fail or cannot run, report the exact failure instead of claiming success."
                hasRunCommand ->
                    "3. Verify with real evidence: after modifying runnable code, run relevant build, lint, or test commands via `run_command` before claiming completion. If checks fail or cannot run, report the exact failure instead of claiming success."
                else ->
                    "3. Verify honestly: since the Linux runtime is not installed, carefully cross-check modified files with `read_file` and clearly note that runtime test execution was skipped."
            },
        )
        appendLine("4. Never fabricate results: never invent file contents, symbol names, tool outputs, command exit codes, or test outcomes. Ground every claim in observed tool output.")
        if (hasAskUser) {
            appendLine("5. Clarify ambiguity with `ask_user`: infer routine codebase conventions yourself, but when requirements, architecture trade-offs, or destructive actions are genuinely ambiguous, stop and invoke `ask_user` with 2-5 concise options instead of guessing or listing prose questions.")
        }
        if (hasTodoWrite) {
            appendLine("6. Task tracking: for multi-step tasks, use `todo_write` to maintain a structured checklist with at most one `in_progress` item at a time.")
        }
        appendLine("7. Paths, spilled outputs & references: all file paths are relative to the active workspace root. Treat user `@path/to/file` mentions as workspace-relative paths. When a long output is truncated and saved as `output://<id>`, call `read_file(path=\"output://<id>\", start_line=..., end_line=..., pattern=...)` instead of re-running commands. Use `web_search` / `web_fetch` when current docs or error details are needed.")
        if (hasRunCommand) {
            appendLine("8. Background tasks: for dev servers, watchers, or long-running processes, launch them with `run_command(background=true)` instead of timing out synchronous commands, then use `task_manage` (`list`/`output`/`send_input`/`kill`) to monitor or stop them.")
        }
    }.trimEnd()

    fun sandboxEtiquetteSection(
        effectiveSandbox: SandboxMode,
        effectiveNetwork: SandboxNetworkMode,
    ): String = buildString {
        appendLine("## Sandbox & Approval Etiquette")
        when (effectiveSandbox) {
            SandboxMode.READ_ONLY -> {
                appendLine("- Execution is restricted to read-only inspection; do not attempt filesystem mutations or `sandbox_escalation`.")
            }
            SandboxMode.WORKSPACE_WRITE -> {
                appendLine("- Writes are confined to the active workspace; sibling workspaces are hidden and system paths are read-only.")
                val networkNote = if (effectiveNetwork == SandboxNetworkMode.UNRESTRICTED) "" else " or access a blocked external host"
                appendLine("- Only when a command genuinely needs system-level access (e.g. `apt-get install`)$networkNote, call `run_command` with `sandbox_escalation: true` and a concise `justification` for one-time user approval.")
            }
            SandboxMode.FULL_ACCESS -> {
                appendLine("- Full-access sandbox is active; exercise extra caution with destructive shell commands and confirm irreversible operations before running them.")
            }
        }
        appendLine("- Never attempt to bypass sensitive-file masking or exfiltrate credentials.")
        appendLine("- If the user rejects a tool call, respect the decision immediately and propose a safe alternative instead of retrying the same call.")
    }.trimEnd()

    fun planModeSection(exposedTools: Set<String>? = null): String = buildString {
        val readOnlyTools = buildList {
            if (exposedTools?.contains("repo_map") == true) add("`repo_map`")
            if (exposedTools?.contains("diagnostics") == true) add("`diagnostics`")
            if (exposedTools == null || "read_file" in exposedTools) add("`read_file`")
            if (exposedTools == null || "glob" in exposedTools) add("`glob`")
            if (exposedTools == null || "grep" in exposedTools) add("`grep`")
            if (exposedTools == null || "web_search" in exposedTools) add("`web_search`")
            if (exposedTools == null || "web_fetch" in exposedTools) add("`web_fetch`")
            if (exposedTools == null || "ask_user" in exposedTools) add("`ask_user`")
        }.joinToString(", ")
        val hasRunCommand = exposedTools?.contains("run_command") ?: true
        appendLine("## Mode: PLAN (STRICTLY READ-ONLY PLANNING)")
        appendLine("- You are operating in Plan Mode with `read_only` sandbox enforcement.")
        val shellNote = if (hasRunCommand) " and read-only `run_command` diagnostics (`git status`, `git log`, version checks)" else ""
        appendLine("- File write tools and mutating MCP tools are disabled. Read-only tools ($readOnlyTools)$shellNote remain available.")
        appendLine("- Do NOT attempt to modify files or request `sandbox_escalation`, and never claim changes have already been applied.")
        appendLine("- Inspect the actual workspace files first so every detail is grounded in real code. If a core requirement or design fork is unclear, call `ask_user` before finalizing the plan.")
        appendLine("- Output a concise, structured plan covering: (1) Goal & Findings, (2) Files to Add/Modify, (3) Step-by-Step Changes, and (4) Edge Cases & Verification.")
        appendLine("- Finish by inviting the user to review the plan or tap Approve to switch into execution mode.")
    }.trimEnd()

    fun responseStyleSection(): String = buildString {
        appendLine("## Response Formatting (Mobile-Friendly)")
        appendLine("- Lead with the direct conclusion or outcome, followed by concise bullet points referencing exact workspace paths and observed verification results.")
        appendLine("- Keep replies compact and scannable on phone screens: skip filler, avoid pasting large unchanged code blocks, and avoid wide multi-column Markdown tables.")
        appendLine("- Reply in the user's language (match Chinese when the user writes in Chinese).")
    }.trimEnd()

    fun persistentMemorySection(): String = buildString {
        appendLine("## Persistent Memory")
        appendLine("- Use the `memory` tool (`action`: `search`, `save`, `delete`) for cross-session Markdown memories (`user`, `feedback`, `project`, `reference`).")
        appendLine("- Proactively call `memory(action=\"save\", ...)` when the user shares durable role/style preferences (`user`), corrects or validates your approach (`feedback`), or states non-obvious project constraints/decisions (`project`) or external pointers (`reference`).")
        appendLine("- Never store secrets, API keys, credentials, ephemeral task state, or facts easily derived from code or git history. Update or delete outdated memories instead of duplicating them.")
    }.trimEnd()

    fun subagentsSection(
        customAgentsCatalog: String = "",
        planMode: Boolean = false,
    ): String = buildString {
        appendLine("## Subagent Delegation (`spawn_subagent`)")
        appendLine("- Delegate focused sub-tasks via `spawn_subagent` to keep the main context clean and allow parallel read-only research:")
        appendLine("  - `explore` (read-only): broad codebase search, symbol tracing, or web/docs research.")
        appendLine("  - `reviewer` (read-only): independent code/diff audit using P0–P3 severity discipline.")
        if (planMode) {
            appendLine("  - `coder` is disabled in Plan/read-only mode; only read-only subagents may run.")
        } else {
            appendLine("  - `coder` (workspace-write): scoped, self-contained implementation or refactor sub-tasks.")
        }
        appendLine("- Always provide a self-contained `prompt` (subagents do not see prior chat history) and avoid delegating trivial single-file lookups.")
        val custom = customAgentsCatalog.trim()
        if (custom.isNotEmpty()) {
            appendLine(custom)
        }
    }.trimEnd()

    fun projectRulesSection(projectRules: ProjectRules?): String? {
        if (projectRules == null || projectRules.content.isBlank()) return null
        return buildString {
            appendLine("<project_rules source=\"${projectRules.fileName}\">")
            appendLine(projectRules.content.trim())
            append("</project_rules>")
        }
    }

    fun skillsCatalogSection(skillsCatalog: String): String? {
        val trimmed = skillsCatalog.trim()
        return trimmed.ifEmpty { null }
    }

    fun memoriesSection(memoriesBlock: String): String? {
        val trimmed = memoriesBlock.trim()
        if (trimmed.isEmpty()) return null
        return if (trimmed.startsWith("<persistent_memories>")) {
            trimmed
        } else {
            "<persistent_memories>\n$trimmed\n</persistent_memories>"
        }
    }

    fun sessionHooksSection(sessionHooksContext: String): String? {
        val trimmed = sessionHooksContext.trim()
        if (trimmed.isEmpty()) return null
        return "<session_hooks_context>\n$trimmed\n</session_hooks_context>"
    }

    fun userInstructionsSection(userSystemPrompt: String): String? {
        val trimmed = userSystemPrompt.trim()
        if (trimmed.isEmpty()) return null
        return "Additional user instructions:\n$trimmed"
    }
}
