package com.fish.codeagent.sandbox

import com.fish.codeagent.permissions.PermissionShellParser

data class CommandRiskAssessment(
    val isHighRisk: Boolean,
    val reason: String? = null,
)

/**
 * Classifies shell commands for destructive, remote-exec, or sandbox-evasion operations so that
 * Codex-style auto-run inside `workspace-write` still pauses for explicit confirmation on risky commands.
 */
object SandboxCommandClassifier {
    private val REMOTE_EXEC_PIPE = Regex(
        """\b(curl|wget)\b[^;&]*\|\s*(env\s+)?((ba|z|da|k|a)?sh|python[0-9.]*|perl|ruby|node)\b""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val REMOTE_EXEC_SUB = Regex(
        """(\b(ba|z|da|k|a)?sh\b|\bsource\b|(?<!\S)\.)\s+<\(\s*(curl|wget)\b|\beval\b[^;&]*(\$\(|`)\s*(curl|wget)\b""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val FORK_BOMB = Regex(""":\(\)\s*\{|\b([a-zA-Z_][a-zA-Z0-9_]*)\s*\(\)\s*\{\s*\1\s*\|\s*\1\s*&""")
    private const val SANDBOX_ENV_VARS =
        """(?:LD_PRELOAD|CA_SB_WRITE_ROOTS|CA_SB_NET_MODE|CA_SB_ALLOW_LOOPBACK|CA_LL_STRICT|CA_LL_RO_PATHS|CA_LL_RW_PATHS|CA_LL_NET_MODE|CA_LL_ALLOWED_TCP_PORTS)"""
    private val SANDBOX_ENV_TAMPER = Regex(
        """\bunset\s+[^\n;&|]*\b$SANDBOX_ENV_VARS\b|(?<![A-Za-z0-9_])$SANDBOX_ENV_VARS\s*=|\benv\s+[^\n;&|]*(?:-u\s*$SANDBOX_ENV_VARS\b|--unset=$SANDBOX_ENV_VARS\b)|\benv(?:\s+(?:[A-Za-z_][A-Za-z0-9_]*=\S+|-[0v]+|--null|--debug|-u\s+\S+|--unset=\S+|-C\s+\S+|--chdir=\S+|-S\s+\S+))*\s+(?:-[a-zA-Z]*i[a-zA-Z]*\b|--ignore-environment\b|-(?=\s|$))|\bexec(?:\s+(?:-[cl]+|-a\s+\S+))*\s+-[a-zA-Z]*c[a-zA-Z]*\b""",
    )
    private val RM_COMBINED_RF = Regex("""(?:^|[\s/\\])rm\s+[^\n;&|]*(?:-[a-zA-Z]*[rR][a-zA-Z]*f|-[a-zA-Z]*f[a-zA-Z]*[rR])\b""")
    private val RM_CMD_HEAD = Regex("""^(?:env\s+|command\s+|\\)?(?:[a-zA-Z0-9._-]+/)*rm\b""")
    private val ENV_ASSIGN_PREFIX = Regex("""^[A-Za-z_][A-Za-z0-9_]*=(?:'[^']*'|"[^"]*"|\S*)\s+""")
    private val GIT_GLOBAL_OPTS =
        """(?:\s+(?:-[Cc]\s+\S+|--git-dir(?:=\S+|\s+\S+)|--work-tree(?:=\S+|\s+\S+)|--no-pager|-p|--paginate))*"""

    private const val SANDBOX_ENV_TAMPER_REASON = "尝试清除或篡改沙箱环境变量（LD_PRELOAD / CA_SB_* / CA_LL_*）"

    private val SEGMENT_RULES: List<Pair<Regex, String>> = listOf(
        Regex("""\bgit$GIT_GLOBAL_OPTS\s+push\b[^\n;&|]*(?:\s--force\b|\s-f\b|\s--force-with-lease(?:=\S+)?\b|\s--force-if-includes\b|\s\+[A-Za-z0-9._/@:-]+)""") to
            "包含 Git 强制推送（git push --force / +refspec）",
        Regex("""\bgit$GIT_GLOBAL_OPTS\s+reset\b[^\n;&|]*\s--hard\b""") to
            "包含 Git 硬重置（git reset --hard），可能丢失未提交修改",
        Regex("""\bgit$GIT_GLOBAL_OPTS\s+clean\b[^\n;&|]*(?:\s-[a-zA-Z]*f\b|\s--force\b)""") to
            "包含 Git 强制清理未跟踪文件（git clean -f）",
        Regex("""\b(mkfs(\.[a-z0-9]+)?|fdisk|parted|shred)\b""") to "包含底层磁盘/擦除命令",
        Regex("""\bdd\b[^\n;&|]*\b(if|of)=""") to "包含底层块复制命令（dd）",
        Regex("""\bchmod\b[^\n;&|]*(-[a-zA-Z]*R|--recursive)\b[^\n;&|]*\b(0?777|a\+rwx|ugo\+rwx)\b""") to
            "包含递归放开全部权限（chmod -R 777）",
    )

    fun assess(command: String): CommandRiskAssessment {
        val normalized = PermissionShellParser.stripLineContinuations(command).trim()
        if (normalized.isEmpty()) return CommandRiskAssessment(false)
        if (FORK_BOMB.containsMatchIn(normalized)) return CommandRiskAssessment(true, "检测到疑似 Fork 炸弹语法")
        if (REMOTE_EXEC_PIPE.containsMatchIn(normalized) || REMOTE_EXEC_SUB.containsMatchIn(normalized)) {
            return CommandRiskAssessment(true, "包含直接下载并执行远程脚本（curl/wget | interpreter）")
        }
        if (SANDBOX_ENV_TAMPER.containsMatchIn(normalized)) return CommandRiskAssessment(true, SANDBOX_ENV_TAMPER_REASON)

        for (segment in PermissionShellParser.splitShellSegments(normalized)) {
            assessSegment(segment)?.let { return it }
            val trimmed = segment.trim()
            val dequoted = buildDequotedCandidate(trimmed)
            if (dequoted.isNotEmpty() && dequoted != trimmed) assessSegment(dequoted)?.let { return it }
        }
        return CommandRiskAssessment(false)
    }

    private fun assessSegment(segment: String): CommandRiskAssessment? {
        val trimmed = segment.trim()
        if (trimmed.isEmpty()) return null
        if (SANDBOX_ENV_TAMPER.containsMatchIn(trimmed)) return CommandRiskAssessment(true, SANDBOX_ENV_TAMPER_REASON)
        if (isRecursiveForceRm(trimmed)) return CommandRiskAssessment(true, "包含递归强制删除（rm -rf）")
        return SEGMENT_RULES.firstOrNull { (regex, _) -> regex.containsMatchIn(trimmed) }
            ?.let { (_, reason) -> CommandRiskAssessment(true, reason) }
    }

    private fun buildDequotedCandidate(segment: String): String =
        PermissionShellParser.tokenizeCommand(segment)
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" ") { tok -> if (tok.any { it.isWhitespace() }) "'$tok'" else tok }
            .orEmpty()

    private fun isRecursiveForceRm(segment: String): Boolean {
        if (RM_COMBINED_RF.containsMatchIn(segment)) return true
        val stripped = stripLeadingEnvAndSubshell(segment)
        if (!RM_CMD_HEAD.containsMatchIn(stripped)) return false
        var hasRecursive = false
        var hasForce = false
        for (tok in stripped.split(Regex("""\s+""")).drop(1)) {
            when {
                tok == "--" -> break
                tok == "--recursive" -> hasRecursive = true
                tok == "--force" -> hasForce = true
                tok.startsWith("-") && !tok.startsWith("--") -> {
                    val flags = tok.substring(1)
                    if ('r' in flags || 'R' in flags) hasRecursive = true
                    if ('f' in flags) hasForce = true
                }
            }
        }
        return hasRecursive && hasForce
    }

    private fun stripLeadingEnvAndSubshell(segment: String): String {
        var cur = segment.trim().trimStart('(').trim()
        while (true) {
            val m = ENV_ASSIGN_PREFIX.find(cur) ?: break
            cur = cur.substring(m.range.last + 1).trimStart()
        }
        return cur
    }
}
