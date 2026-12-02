package com.fish.codeagent.permissions

import com.fish.codeagent.permissions.PermissionPatternMatcher.str
import com.fish.codeagent.sandbox.SandboxCommandClassifier
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SensitiveFileGuard
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.serialization.json.JsonObject
import java.io.File

// Evaluates declarative Claude Code-style permission rules (DENY > ASK > ALLOW)
// with strict non-bypassable safety boundaries for Plan/READ_ONLY mode, SensitiveFileGuard,
// protected agent configs (.codeagent / .claude), sandbox_escalation, and high-risk shell commands.
class PermissionRuleEngine(
    private val store: PermissionStore,
) {
    fun store(): PermissionStore = store

    fun evaluate(
        toolName: String,
        args: JsonObject,
        workspaceHostDir: File?,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        wantsEscalation: Boolean = false,
        isMutatingTool: Boolean = true,
    ): PermissionEvaluation = evaluateRules(
        rules = store.loadEffectiveRules(workspaceHostDir),
        toolName = toolName,
        args = args,
        pathGuard = pathGuard,
        sandboxMode = sandboxMode,
        wantsEscalation = wantsEscalation,
        isMutatingTool = isMutatingTool,
    )

    fun evaluateRules(
        rules: List<PermissionRule>,
        toolName: String,
        args: JsonObject,
        pathGuard: WorkspacePathGuard? = null,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        wantsEscalation: Boolean = false,
        isMutatingTool: Boolean = true,
    ): PermissionEvaluation {
        val enabledRules = rules.filter { it.enabled }
        if (enabledRules.isEmpty()) return PermissionEvaluation()

        val canonicalTool = PermissionSpecCodec.canonicalizeToolName(toolName)
        val effectiveTargets = PermissionPatternMatcher.extractTargets(canonicalTool, args, pathGuard).ifEmpty { listOf("") }
        val isRunCommand = canonicalTool == "run_command"
        val isFileTool = canonicalTool in PermissionPatternMatcher.FILE_TOOLS
        val cmdRisk = if (isRunCommand) SandboxCommandClassifier.assess(effectiveTargets.first()) else null

        // 1. DENY always wins; 2. ASK always wins over ALLOW.
        matchPrecedenceRule(
            rules = enabledRules,
            effect = PermissionEffect.DENY,
            canonicalTool = canonicalTool,
            targets = effectiveTargets,
            defaultNote = "已由声明式权限规则拦截",
            reasonPrefix = "Blocked by permission rule",
        )?.let { return it }

        matchPrecedenceRule(
            rules = enabledRules,
            effect = PermissionEffect.ASK,
            canonicalTool = canonicalTool,
            targets = effectiveTargets,
            defaultNote = "权限规则要求人工确认",
            reasonPrefix = "Permission rule",
            reasonMiddle = " requires confirmation",
        )?.let { return it }

        // 3. ALLOW hard safety guards: NEVER bypass READ_ONLY mutating ops, escalation,
        //    SensitiveFileGuard, workspace-escaping paths, or mutating .codeagent/.claude configs.
        if (wantsEscalation) {
            return PermissionEvaluation(reason = "ALLOW rules cannot bypass sandbox_escalation confirmation.")
        }
        if (sandboxMode == SandboxMode.READ_ONLY && isMutatingTool) {
            return PermissionEvaluation(reason = "ALLOW rules cannot bypass READ_ONLY / Plan mode guard.")
        }
        if (isFileTool && effectiveTargets.any { it == ".." || it.startsWith("../") }) {
            return PermissionEvaluation(reason = "ALLOW rules cannot approve workspace-escaping paths.")
        }
        if (isFileTool && effectiveTargets.any { it.isNotEmpty() && SensitiveFileGuard.isSensitiveRelativePath(it) }) {
            return PermissionEvaluation(reason = "ALLOW rules cannot bypass SensitiveFileGuard.")
        }
        if (isFileTool && isMutatingTool &&
            effectiveTargets.any { it.isNotEmpty() && SensitiveFileGuard.isProtectedAgentConfigPath(it) }
        ) {
            return PermissionEvaluation(reason = "ALLOW rules cannot auto-approve modifying agent config (.codeagent / .claude).")
        }

        val matchingAllow = findCoveringAllowRule(
            allowRules = enabledRules.filter { it.effect == PermissionEffect.ALLOW },
            canonicalTool = canonicalTool,
            targets = effectiveTargets,
            isHighRiskCommand = cmdRisk?.isHighRisk == true,
        )
        if (matchingAllow != null) {
            val note = matchingAllow.note.trim().ifEmpty { "已按权限规则自动放行" }
            return PermissionEvaluation(
                matchedRule = matchingAllow,
                effect = PermissionEffect.ALLOW,
                reason = "Allowed by permission rule (${matchingAllow.toClaudeSpec()}): $note",
            )
        }
        if (cmdRisk?.isHighRisk == true) {
            return PermissionEvaluation(reason = "High-risk command cannot be auto-approved by wildcard ALLOW rules.")
        }
        return PermissionEvaluation()
    }

    private fun matchPrecedenceRule(
        rules: List<PermissionRule>,
        effect: PermissionEffect,
        canonicalTool: String,
        targets: List<String>,
        defaultNote: String,
        reasonPrefix: String,
        reasonMiddle: String = "",
    ): PermissionEvaluation? {
        for (rule in rules) {
            if (rule.effect != effect) continue
            if (!PermissionPatternMatcher.matchesToolName(rule.toolName, canonicalTool)) continue
            if (matchesAnyTarget(rule, canonicalTool, targets, isAllowCheck = false)) {
                val note = rule.note.trim().ifEmpty { defaultNote }
                return PermissionEvaluation(
                    matchedRule = rule,
                    effect = effect,
                    reason = "$reasonPrefix (${rule.toClaudeSpec()})$reasonMiddle: $note",
                )
            }
        }
        return null
    }

    private fun findCoveringAllowRule(
        allowRules: List<PermissionRule>,
        canonicalTool: String,
        targets: List<String>,
        isHighRiskCommand: Boolean,
    ): PermissionRule? {
        val candidateRules = allowRules.filter { rule ->
            PermissionPatternMatcher.matchesToolName(rule.toolName, canonicalTool) &&
                (!isHighRiskCommand || isNarrowExplicitHighRiskAllow(rule))
        }
        if (candidateRules.isEmpty()) return null

        if (canonicalTool == "run_command") {
            val command = PermissionShellParser.stripLineContinuations(targets.firstOrNull().orEmpty().trim()).trim()
            if (command.isEmpty()) return null
            if (PermissionShellParser.hasUnclosedQuoteOrEscape(command) ||
                PermissionShellParser.containsUnquotedCommandSubstitution(command) ||
                PermissionShellParser.containsUnquotedOutputRedirection(command)
            ) {
                return null
            }
            val segments = PermissionShellParser.splitShellSegments(command)
            if (segments.size == 1) {
                return candidateRules.firstOrNull { matchesAllowCommandSegment(it, command, isHighRiskCommand) }
            }

            // Explicit chained rule match: require exact segment-count alignment so `*` cannot swallow extra commands.
            candidateRules.firstOrNull { rule ->
                val ruleSegments = PermissionShellParser.splitShellSegments(rule.pattern)
                ruleSegments.size == segments.size && ruleSegments.size > 1 &&
                    segments.indices.all { idx ->
                        val seg = segments[idx]
                        val segRisk = SandboxCommandClassifier.assess(seg).isHighRisk
                        val subRule = rule.copy(pattern = ruleSegments[idx])
                        (!segRisk || isNarrowExplicitHighRiskAllow(subRule)) &&
                            matchesAllowCommandSegment(subRule, seg, segRisk)
                    }
            }?.let { return it }

            var firstRule: PermissionRule? = null
            for (seg in segments) {
                val segHighRisk = SandboxCommandClassifier.assess(seg).isHighRisk
                val matched = candidateRules.firstOrNull { rule ->
                    (!segHighRisk || isNarrowExplicitHighRiskAllow(rule)) &&
                        matchesAllowCommandSegment(rule, seg, segHighRisk)
                } ?: return null
                if (firstRule == null) firstRule = matched
            }
            return firstRule
        }

        var firstRule: PermissionRule? = null
        for (target in targets) {
            val matched = candidateRules.firstOrNull { matchesSingleTarget(it, canonicalTool, target) } ?: return null
            if (firstRule == null) firstRule = matched
        }
        return firstRule
    }

    private fun matchesAllowCommandSegment(rule: PermissionRule, segment: String, isHighRisk: Boolean): Boolean {
        if (!PermissionPatternMatcher.matchesCommandPattern(rule.pattern, segment)) return false
        if (!isHighRisk) return true
        val pat = rule.pattern.trim()
        if (!pat.endsWith("*")) return true
        // For narrow high-risk trailing wildcard rules (e.g. `rm -rf build/*`), require path-attached wildcard
        // and forbid spaces, extra args, `/` or `-` prefix, or `..`.
        val fixedPrefix = pat.removeSuffix("*")
        if (fixedPrefix.lastOrNull()?.isWhitespace() == true) return false
        val trimmedSeg = segment.trim()
        if (!trimmedSeg.startsWith(fixedPrefix)) return false
        val suffix = trimmedSeg.substring(fixedPrefix.length)
        return !suffix.contains("..") && !suffix.startsWith("/") && !suffix.startsWith("-") &&
            suffix.none { it.isWhitespace() || it in HIGH_RISK_FORBIDDEN_SUFFIX_CHARS }
    }

    private fun matchesAnyTarget(
        rule: PermissionRule,
        canonicalTool: String,
        targets: List<String>,
        isAllowCheck: Boolean,
    ): Boolean {
        if (canonicalTool == "run_command") {
            val command = targets.firstOrNull().orEmpty().trim()
            if (PermissionPatternMatcher.matchesCommandPattern(rule.pattern, command)) return true
            return !isAllowCheck &&
                PermissionShellParser.extractCommandCandidatesForDenyAsk(command)
                    .any { PermissionPatternMatcher.matchesCommandPattern(rule.pattern, it) }
        }
        return targets.any { matchesSingleTarget(rule, canonicalTool, it) }
    }

    private fun matchesSingleTarget(rule: PermissionRule, canonicalTool: String, target: String): Boolean {
        val pattern = rule.pattern.trim().ifEmpty { "*" }
        if (pattern == "*" || pattern == "**") return true
        return when {
            canonicalTool == "run_command" -> PermissionPatternMatcher.matchesCommandPattern(pattern, target)
            canonicalTool == "web_fetch" -> PermissionPatternMatcher.matchesWebFetchPattern(pattern, target)
            canonicalTool in PermissionPatternMatcher.FILE_TOOLS -> PermissionPatternMatcher.matchesPathGlob(pattern, target)
            else -> PermissionPatternMatcher.matchesStringGlob(pattern, target, ignoreCase = true)
        }
    }

    companion object {
        private const val HIGH_RISK_FORBIDDEN_SUFFIX_CHARS = ";|&<>`\$()'\""

        private val UNSAFE_SUGGEST_SHELL_BINS = setOf(
            "sh", "bash", "zsh", "dash", "ksh", "fish",
            "sudo", "su", "doas", "eval", "exec", "xargs", "env", "nohup", "timeout", "stdbuf",
            "node", "nodejs", "perl", "ruby", "php", "lua", "awk", "gawk", "mawk", "find",
            "rm", "rmdir", "dd", "mkfs", "fdisk", "parted", "shred",
            "chmod", "chown", "curl", "wget", "nc", "netcat",
        )
        private val SUBCOMMAND_BINS = setOf(
            "git", "npm", "pnpm", "yarn", "npx", "bun", "cargo", "go", "docker", "kubectl", "helm",
            "pip", "pip3", "uv", "poetry", "conda", "gradle", "./gradlew", "gradlew", "mvn", "./mvnw",
            "make", "cmake", "adb", "flutter", "dart",
        )
        private val UNSAFE_GIT_SUBCOMMANDS = setOf("push", "reset", "clean", "rebase", "force-push", "filter-branch")
        private val NODE_RUNNERS = setOf("npm", "pnpm", "yarn", "bun")

        fun matchesToolName(ruleToolPattern: String, actualToolName: String): Boolean =
            PermissionPatternMatcher.matchesToolName(ruleToolPattern, actualToolName)

        fun matchesCommandPattern(pattern: String, command: String): Boolean =
            PermissionPatternMatcher.matchesCommandPattern(pattern, command)

        fun matchesWebFetchPattern(pattern: String, url: String): Boolean =
            PermissionPatternMatcher.matchesWebFetchPattern(pattern, url)

        fun matchesPathGlob(pattern: String, relativePath: String): Boolean =
            PermissionPatternMatcher.matchesPathGlob(pattern, relativePath)

        fun isNarrowExplicitHighRiskAllow(rule: PermissionRule): Boolean {
            if (rule.effect != PermissionEffect.ALLOW) return false
            if (PermissionSpecCodec.canonicalizeToolName(rule.toolName) != "run_command") return false
            val pattern = rule.pattern.trim()
            if (pattern.isEmpty() || pattern == "*" || pattern == "**" || pattern.startsWith("*") || pattern.startsWith("?")) {
                return false
            }
            if (!pattern.contains('*') && !pattern.contains('?')) {
                return PermissionShellParser.tokenizeCommand(pattern).size >= 2
            }
            if (!pattern.endsWith("*")) return false
            val withoutTrailing = pattern.removeSuffix("*")
            if (withoutTrailing.isEmpty() || withoutTrailing.last().isWhitespace() ||
                withoutTrailing.contains('*') || withoutTrailing.contains('?')
            ) {
                return false
            }
            val prefix = withoutTrailing.trim()
            return prefix.isNotEmpty() &&
                PermissionShellParser.tokenizeCommand(prefix).size >= 3 &&
                SandboxCommandClassifier.assess(prefix).isHighRisk
        }

        fun suggestAllowRule(
            toolName: String,
            args: JsonObject,
            scope: PermissionScope = PermissionScope.PROJECT,
            wantsEscalation: Boolean = false,
            pathGuard: WorkspacePathGuard? = null,
        ): PermissionRule? {
            if (wantsEscalation) return null
            val canonicalTool = PermissionSpecCodec.canonicalizeToolName(toolName)
            val pattern = when (canonicalTool) {
                "run_command" -> suggestCommandPattern(args.str("command").orEmpty())
                "edit_file", "write_file", "delete_file", "read_file" -> {
                    val rel = PermissionPatternMatcher.normalizeRelPath(args.str("path").orEmpty(), pathGuard)
                    if (isUnsafeAllowPath(rel)) return null
                    suggestFilePattern(rel)
                }
                "move_file" -> {
                    val fromRel = PermissionPatternMatcher.normalizeRelPath(args.str("from_path").orEmpty(), pathGuard)
                    val toRel = PermissionPatternMatcher.normalizeRelPath(args.str("to_path").orEmpty(), pathGuard)
                    if (isUnsafeAllowPath(fromRel) || isUnsafeAllowPath(toRel)) return null
                    val commonDir = commonParentDir(listOf(fromRel, toRel)) ?: return null
                    "$commonDir/**"
                }
                "apply_patch" -> {
                    val paths = PermissionPatternMatcher.extractTargets("apply_patch", args, pathGuard)
                    if (paths.isEmpty() || paths.any(::isUnsafeAllowPath)) return null
                    if (paths.size == 1) suggestFilePattern(paths.first())
                    else (commonParentDir(paths) ?: return null) + "/**"
                }
                "web_fetch" -> PermissionPatternMatcher.extractHost(args.str("url").orEmpty())?.let { "domain:$it" } ?: return null
                "task_manage" -> args.str("action")?.trim()?.lowercase()?.ifEmpty { null } ?: return null
                "spawn_subagent" -> args.str("agent_type")?.trim()?.ifEmpty { null } ?: return null
                else -> if (canonicalTool == "*") return null else "*"
            } ?: return null

            return PermissionRule(
                id = "",
                effect = PermissionEffect.ALLOW,
                toolName = canonicalTool,
                pattern = pattern,
                note = "由审批卡片一键允许生成",
                enabled = true,
                scope = if (scope == PermissionScope.CLAUDE_IMPORT) PermissionScope.PROJECT else scope,
            )
        }

        private fun isUnsafeAllowPath(rel: String): Boolean =
            rel.isEmpty() || rel == ".." || rel.startsWith("../") || rel.startsWith("..") ||
                SensitiveFileGuard.isSensitiveRelativePath(rel) ||
                SensitiveFileGuard.isProtectedAgentConfigPath(rel)

        private fun suggestCommandPattern(rawCommand: String): String? {
            val trimmed = rawCommand.trim()
            if (trimmed.isEmpty() ||
                SandboxCommandClassifier.assess(trimmed).isHighRisk ||
                PermissionShellParser.hasUnclosedQuoteOrEscape(trimmed) ||
                PermissionShellParser.containsUnquotedCommandSubstitution(trimmed) ||
                PermissionShellParser.containsUnquotedOutputRedirection(trimmed) ||
                PermissionShellParser.splitShellSegments(trimmed).size > 1
            ) return null

            val tokens = PermissionShellParser.tokenizeCommand(trimmed)
            if (tokens.isEmpty()) return null
            val bin = tokens[0]
            val binBase = bin.substringAfterLast('/').lowercase()
            if (binBase in UNSAFE_SUGGEST_SHELL_BINS) return null

            if (binBase == "python" || binBase == "python3") {
                return when {
                    tokens.size >= 3 && tokens[1] == "-m" && !tokens[2].startsWith("-") -> "$bin -m ${tokens[2]} *"
                    tokens.size >= 2 && tokens[1].endsWith(".py") && !tokens[1].startsWith("-") -> "$bin ${tokens[1]} *"
                    else -> null
                }
            }
            if (binBase in SUBCOMMAND_BINS || bin in SUBCOMMAND_BINS) {
                if (tokens.size < 2 || tokens[1].startsWith("-")) return null
                val sub = tokens[1]
                if (binBase == "git" && sub.lowercase() in UNSAFE_GIT_SUBCOMMANDS) return null
                if (binBase in NODE_RUNNERS && sub == "run" && tokens.size >= 3 && !tokens[2].startsWith("-")) {
                    return "$bin run ${tokens[2]} *"
                }
                return "$bin $sub *"
            }
            return "$bin *"
        }

        private fun suggestFilePattern(relPath: String): String {
            val clean = relPath.trim().trimStart('/')
            val slashIdx = clean.lastIndexOf('/')
            return if (slashIdx > 0) "${clean.substring(0, slashIdx)}/**" else clean
        }

        private fun commonParentDir(paths: List<String>): String? {
            val dirParts = paths.map { p ->
                val clean = p.trimStart('/')
                val idx = clean.lastIndexOf('/')
                if (idx > 0) clean.substring(0, idx).split('/') else emptyList()
            }
            if (dirParts.any { it.isEmpty() }) return null
            val common = mutableListOf<String>()
            for (i in 0 until dirParts.minOf { it.size }) {
                val seg = dirParts[0][i]
                if (dirParts.all { it[i] == seg }) common += seg else break
            }
            return common.takeIf { it.isNotEmpty() }?.joinToString("/")
        }
    }
}
