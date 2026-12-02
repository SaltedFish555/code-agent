package com.fish.codeagent.hooks

/**
 * Built-in one-tap preset templates for common lifecycle guards and checks.
 * Presets are never auto-enabled; users explicitly add them to global or project scope.
 */
object HookPresets {
    const val PRESET_PROTECT_LOCK_FILES = "preset_protect_lock_files"
    const val PRESET_BLOCK_GIT_FORCE = "preset_block_git_force"
    const val PRESET_PYTHON_SYNTAX_CHECK = "preset_python_syntax_check"
    const val PRESET_STOP_GIT_STATUS = "preset_stop_git_status"

    private const val PYTHON_SYNTAX_CMD =
        "python3 -c 'import json,os,py_compile; " +
            "d=json.loads(os.environ.get(\"CODEAGENT_HOOK_JSON\",\"{}\")); " +
            "p=(d.get(\"tool_input\") or {}).get(\"path\",\"\"); " +
            "p.endswith(\".py\") and os.path.isfile(p) and " +
            "(py_compile.compile(p, doraise=True), print(\"py_compile OK: \" + p))'"

    private const val STOP_GIT_STATUS_CMD =
        "if git rev-parse --is-inside-work-tree >/dev/null 2>&1; then " +
            "s=\"\$(git status --short)\"; " +
            "if [ -n \"\$s\" ]; then printf '当前工作区未提交变更：\\n%s\\n' \"\$s\"; fi; " +
            "fi"

    private const val LOCK_FILE_NAMES =
        """(?:package-lock\.json|yarn\.lock|pnpm-lock\.yaml|Cargo\.lock|poetry\.lock|Gemfile\.lock|composer\.lock|gradle\.lockfile|[^/\s"']+\.lock)"""

    private const val GIT_GLOBAL_OPTS =
        """(?:\s+(?:-[Cc]\s+\S+|--git-dir(?:=\S+|\s+\S+)|--work-tree(?:=\S+|\s+\S+)|--no-pager|-p|--paginate))*"""

    val templates: List<HookPresetTemplate> = listOf(
        HookPresetTemplate(
            id = PRESET_PROTECT_LOCK_FILES,
            title = "保护敏感/锁文件",
            description = "拦截直接写入、编辑、补丁、移动或删除 *.lock / package-lock.json 等锁文件（原生正则，免 Debian 环境）",
            buildRule = { scope ->
                HookRule(
                    id = "preset_${scope.name.lowercase()}_$PRESET_PROTECT_LOCK_FILES",
                    name = "保护敏感/锁文件",
                    event = HookEvent.PRE_TOOL_USE,
                    toolMatcher = "write_file|edit_file|apply_patch|delete_file|move_file",
                    actionType = HookActionType.REGEX_GUARD,
                    argPattern = """(?i)(?:"(?:path|from_path|to_path)"\s*:\s*"|\*\*\*\s+(?:Add|Update|Delete)\s+File:\s*|\*\*\*\s+Move\s+to:\s*|(?:---|\+\+\+)\s+"?(?:[ab]/)?)[^"\n]*?$LOCK_FILE_NAMES(?=["\s]|$)""",
                    blockMessage = "禁止直接修改锁文件（*.lock / package-lock.json）。请通过包管理器更新依赖或改用其他文件。",
                    enabled = true,
                    scope = scope,
                    regexDecision = HookDecision.BLOCK,
                    presetId = PRESET_PROTECT_LOCK_FILES,
                )
            },
        ),
        HookPresetTemplate(
            id = PRESET_BLOCK_GIT_FORCE,
            title = "拦截高危 Git 强推",
            description = "拦截 run_command 中的 git push --force / -f / +refspec / git reset --hard（原生正则）",
            buildRule = { scope ->
                HookRule(
                    id = "preset_${scope.name.lowercase()}_$PRESET_BLOCK_GIT_FORCE",
                    name = "拦截高危 Git 强推",
                    event = HookEvent.PRE_TOOL_USE,
                    toolMatcher = "run_command",
                    actionType = HookActionType.REGEX_GUARD,
                    argPattern = """(?i)\bgit$GIT_GLOBAL_OPTS\s+(push\b[^\n;&|]*(--force\b|--force-with-lease(?:=\S+)?\b|--force-if-includes\b|(?<!\S)-f\b|\s\+[A-Za-z0-9._/@:-]+)|reset\b[^\n;&|]*\s--hard\b)""",
                    blockMessage = "已拦截高危 Git 操作（git push --force / git reset --hard）。请改用安全的非破坏性方式或先与用户确认。",
                    enabled = true,
                    scope = scope,
                    regexDecision = HookDecision.BLOCK,
                    presetId = PRESET_BLOCK_GIT_FORCE,
                )
            },
        ),
        HookPresetTemplate(
            id = PRESET_PYTHON_SYNTAX_CHECK,
            title = "Python 改动后自动语法检查",
            description = "修改 .py 文件后自动运行 python3 -m py_compile 校验语法并反馈结果（需 Debian 环境）",
            buildRule = { scope ->
                HookRule(
                    id = "preset_${scope.name.lowercase()}_$PRESET_PYTHON_SYNTAX_CHECK",
                    name = "Python 改动后自动语法检查",
                    event = HookEvent.POST_TOOL_USE,
                    toolMatcher = "write_file|edit_file",
                    actionType = HookActionType.SHELL_COMMAND,
                    command = PYTHON_SYNTAX_CMD,
                    enabled = true,
                    scope = scope,
                    timeoutSeconds = 15,
                    presetId = PRESET_PYTHON_SYNTAX_CHECK,
                )
            },
        ),
        HookPresetTemplate(
            id = PRESET_STOP_GIT_STATUS,
            title = "结束前自动 git status 摘要",
            description = "Agent 完成回复前自动附带 git status --short 未提交变更提示（需 Debian 环境）",
            buildRule = { scope ->
                HookRule(
                    id = "preset_${scope.name.lowercase()}_$PRESET_STOP_GIT_STATUS",
                    name = "结束前自动 git status 摘要",
                    event = HookEvent.STOP,
                    toolMatcher = "*",
                    actionType = HookActionType.SHELL_COMMAND,
                    command = STOP_GIT_STATUS_CMD,
                    enabled = true,
                    scope = scope,
                    timeoutSeconds = 10,
                    presetId = PRESET_STOP_GIT_STATUS,
                )
            },
        ),
    )

    fun find(presetId: String): HookPresetTemplate? =
        templates.firstOrNull { it.id == presetId }
}
