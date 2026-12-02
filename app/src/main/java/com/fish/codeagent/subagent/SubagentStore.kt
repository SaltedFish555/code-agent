package com.fish.codeagent.subagent

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * Discovers built-in and Markdown-defined subagent profiles across global and workspace directories,
 * and manages CRUD operations for custom agents (`filesDir/agents/<name>.md`, `<ws>/.codeagent/agents/<name>.md`).
 *
 * Priority order (highest overrides lowest on name collision):
 * 1. `<workspace>/.codeagent/agents/<name>.md` ([SubagentScope.PROJECT])
 * 2. `<workspace>/.claude/agents/<name>.md` ([SubagentScope.PROJECT_CLAUDE], read-only discovery)
 * 3. `filesDir/agents/<name>.md` ([SubagentScope.GLOBAL])
 * 4. Built-in profiles (`explore`, `reviewer`, `coder`) ([SubagentScope.BUILTIN])
 */
class SubagentStore(
    private val filesDir: File,
) {
    fun globalAgentsDir(): File = File(filesDir, GLOBAL_AGENTS_DIR_NAME)

    fun projectCodeAgentDir(workspaceHostDir: File): File = File(File(workspaceHostDir, ".codeagent"), "agents")

    fun projectClaudeDir(workspaceHostDir: File): File = File(File(workspaceHostDir, ".claude"), "agents")

    /** Returns deduplicated effective agents with higher-priority scopes overriding lower ones. */
    fun discoverAgents(workspaceHostDir: File? = null): List<SubagentProfile> {
        val byName = linkedMapOf<String, SubagentProfile>()
        for (profile in discoverAllAgents(workspaceHostDir).sortedBy { it.scope.priority }) {
            byName[profile.name.lowercase()] = profile
        }
        return byName.values.sortedWith(
            compareBy<SubagentProfile> { BUILTIN_ORDER[it.name.lowercase()] ?: 100 }
                .thenByDescending { it.scope.priority }
                .thenBy { it.name.lowercase() },
        )
    }

    /** Returns all profiles across every scope (including shadowed ones) for inspection in UI. */
    fun discoverAllAgents(workspaceHostDir: File? = null): List<SubagentProfile> {
        val out = mutableListOf<SubagentProfile>()
        out += BUILTIN_PROFILES
        out += scanMarkdownDir(globalAgentsDir(), SubagentScope.GLOBAL, allowedRoot = filesDir)
        if (workspaceHostDir != null && workspaceHostDir.isDirectory) {
            out += scanMarkdownDir(projectClaudeDir(workspaceHostDir), SubagentScope.PROJECT_CLAUDE, allowedRoot = workspaceHostDir)
            out += scanMarkdownDir(projectCodeAgentDir(workspaceHostDir), SubagentScope.PROJECT, allowedRoot = workspaceHostDir)
        }
        return out.sortedWith(
            compareByDescending<SubagentProfile> { it.scope.priority }
                .thenBy { BUILTIN_ORDER[it.name.lowercase()] ?: 100 }
                .thenBy { it.name.lowercase() },
        )
    }

    fun resolveAgent(name: String, workspaceHostDir: File? = null): SubagentProfile? {
        val target = name.trim().lowercase()
        if (target.isEmpty()) return null
        return discoverAgents(workspaceHostDir).firstOrNull { it.name.equals(target, ignoreCase = true) }
    }

    fun createAgent(
        scope: SubagentScope,
        name: String,
        description: String,
        systemPrompt: String,
        readOnly: Boolean,
        allowedTools: List<String>,
        maxSteps: Int = SubagentProfile.DEFAULT_MAX_STEPS,
        workspaceHostDir: File? = null,
        explicitTools: Boolean = false,
    ): Result<SubagentProfile> = SafeFileIo.safeRunCatching {
        require(scope.isEditable) { "仅支持创建全局或项目（.codeagent）子代理" }
        val slug = SubagentParser.normalizeAgentName(name)
        require(SubagentParser.isValidAgentName(slug)) { "子代理名称无效，请使用小写字母、数字和连字符" }
        val cleanDesc = description.trim()
        require(cleanDesc.isNotEmpty()) { "描述不能为空" }

        val (targetDir, allowedRoot) = resolveEditableDir(scope, workspaceHostDir)
        val targetFile = resolveSafeChildMarkdown(targetDir, allowedRoot, slug)
        require(!targetFile.exists()) { "当前作用域已存在同名子代理：$slug" }

        val markdown = SubagentParser.formatMarkdown(
            slug, cleanDesc, readOnly, allowedTools, maxSteps,
            systemPrompt.trim().ifEmpty { defaultTemplatePrompt(slug, readOnly) }, explicitTools,
        )
        SafeFileIo.writeTextAtomically(targetFile, markdown)
        parseFileToProfile(targetFile, scope) ?: error("写入后解析子代理配置失败")
    }

    fun updateAgent(
        existing: SubagentProfile,
        description: String,
        systemPrompt: String,
        readOnly: Boolean,
        allowedTools: List<String>,
        maxSteps: Int,
        explicitTools: Boolean = true,
    ): Result<SubagentProfile> = SafeFileIo.safeRunCatching {
        require(existing.isEditable && existing.sourcePath.isNotBlank()) { "内置或 .claude 发现的子代理为只读" }
        val cleanDesc = description.trim()
        require(cleanDesc.isNotEmpty()) { "描述不能为空" }
        val targetFile = validateEditableSourceFile(existing)
        val markdown = SubagentParser.formatMarkdown(
            existing.name, cleanDesc, readOnly, allowedTools, maxSteps,
            systemPrompt.trim().ifEmpty { defaultTemplatePrompt(existing.name, readOnly) }, explicitTools,
        )
        SafeFileIo.writeTextAtomically(targetFile, markdown)
        parseFileToProfile(targetFile, existing.scope) ?: error("更新后解析子代理配置失败")
    }

    fun updateAgentRaw(existing: SubagentProfile, rawMarkdown: String): Result<SubagentProfile> = SafeFileIo.safeRunCatching {
        require(existing.isEditable && existing.sourcePath.isNotBlank()) { "该子代理为只读，无法直接保存" }
        val cleanDesc = SubagentParser.parse(rawMarkdown, fallbackName = existing.name).description?.trim().orEmpty()
        require(cleanDesc.isNotEmpty()) { "YAML frontmatter 必须包含非空的 description 字段" }
        val targetFile = validateEditableSourceFile(existing)
        SafeFileIo.writeTextAtomically(targetFile, rawMarkdown.trimEnd() + "\n")
        parseFileToProfile(targetFile, existing.scope) ?: error("保存后解析子代理配置失败")
    }

    fun deleteAgent(profile: SubagentProfile): Result<Unit> = SafeFileIo.safeRunCatching {
        require(profile.isEditable && profile.sourcePath.isNotBlank()) { "仅可删除自定义全局或项目子代理" }
        val file = validateEditableSourceFile(profile)
        if (file.exists() && !file.delete()) error("无法删除文件：${file.name}")
    }

    fun copyToGlobal(profile: SubagentProfile): Result<SubagentProfile> = SafeFileIo.safeRunCatching {
        val slug = SubagentParser.normalizeAgentName(profile.name)
        require(SubagentParser.isValidAgentName(slug)) { "子代理名称无效：${profile.name}" }
        val targetFile = resolveSafeChildMarkdown(globalAgentsDir(), filesDir, slug)
        val markdown = SubagentParser.formatMarkdown(
            slug, profile.description, profile.readOnly, profile.allowedTools,
            profile.maxSteps, profile.systemPrompt, profile.toolsExplicitlySpecified,
        )
        SafeFileIo.writeTextAtomically(targetFile, markdown)
        parseFileToProfile(targetFile, SubagentScope.GLOBAL) ?: error("复制到全局子代理失败")
    }

    fun readRawContent(profile: SubagentProfile): String {
        if (profile.sourcePath.isNotBlank()) {
            val file = File(profile.sourcePath)
            if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                return SafeFileIo.safeRunCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            }
        }
        return SubagentParser.formatMarkdown(
            profile.name, profile.description, profile.readOnly, profile.allowedTools,
            profile.maxSteps, profile.systemPrompt, profile.toolsExplicitlySpecified,
        )
    }

    fun buildCustomAgentsCatalog(workspaceHostDir: File? = null): String {
        val customs = discoverAgents(workspaceHostDir).filter { it.scope != SubagentScope.BUILTIN }
        if (customs.isEmpty()) return ""
        return buildString {
            appendLine("- Custom subagents available in this environment:")
            customs.take(MAX_CATALOG_CUSTOM_AGENTS).forEach { agent ->
                val modeTag = if (agent.readOnly) "read-only" else "workspace-write"
                appendLine("  - `${agent.name}` ($modeTag, ${agent.scope.displayName}): ${agent.description.take(120)}")
            }
        }.trimEnd()
    }

    private fun resolveEditableDir(scope: SubagentScope, workspaceHostDir: File?): Pair<File, File> = when (scope) {
        SubagentScope.GLOBAL -> globalAgentsDir() to filesDir
        SubagentScope.PROJECT -> {
            require(workspaceHostDir != null) { "未指定当前工作区，无法创建项目子代理" }
            projectCodeAgentDir(workspaceHostDir) to workspaceHostDir
        }
        else -> error("不支持写入作用域：$scope")
    }

    private fun scanMarkdownDir(dir: File, scope: SubagentScope, allowedRoot: File): List<SubagentProfile> {
        if (!dir.isDirectory) return emptyList()
        val canonicalDir = (PathConfinement.resolveCanonicalLeftToRight(allowedRoot, dir.toPath(), allowSymlinks = false)
            as? PathConfinement.ResolveResult.Confined)?.canonicalPath?.toFile() ?: return emptyList()
        val files = canonicalDir.listFiles { file ->
            file.isFile && file.name.endsWith(".md", ignoreCase = true) && !file.name.startsWith(".")
        } ?: return emptyList()
        return files.sortedBy { it.name.lowercase() }
            .filter { PathConfinement.isNonSymlinkChild(it, canonicalDir) }
            .mapNotNull { parseFileToProfile(it, scope) }
    }

    private fun parseFileToProfile(file: File, scope: SubagentScope): SubagentProfile? {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        val raw = SafeFileIo.safeRunCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val fallbackName = if (file.name.endsWith(".md", ignoreCase = true)) file.name.dropLast(3) else file.name
        val parsed = SubagentParser.parse(raw, fallbackName = fallbackName)
        val name = parsed.name ?: return null
        return SubagentProfile(
            name = name,
            description = parsed.description ?: "自定义子代理（${file.name}）",
            systemPrompt = parsed.body.ifBlank { defaultTemplatePrompt(name, parsed.readOnly) },
            readOnly = parsed.readOnly,
            allowedTools = parsed.tools,
            maxSteps = parsed.maxSteps,
            scope = scope,
            sourcePath = file.absolutePath,
            toolsExplicitlySpecified = parsed.toolsExplicitlySpecified,
        )
    }

    private fun resolveSafeChildMarkdown(dir: File, allowedRoot: File, slug: String): File {
        val canonicalDir = try {
            PathConfinement.createDirectoriesConfined(allowedRoot, dir.toPath(), allowSymlinks = false)
        } catch (e: IOException) {
            throw SecurityException("拒绝写入符号链接子代理目录：${dir.name}", e)
        }
        val res = PathConfinement.resolveCanonicalLeftToRight(canonicalDir.toFile(), "$slug.md", allowSymlinks = false)
        val targetPath = when (res) {
            is PathConfinement.ResolveResult.Confined -> res.canonicalPath
            is PathConfinement.ResolveResult.Escaped -> throw SecurityException("非法的子代理文件路径：$slug")
        }
        if (targetPath.parent != canonicalDir) throw SecurityException("非法的子代理文件路径：$slug")
        return targetPath.toFile()
    }

    private fun validateEditableSourceFile(profile: SubagentProfile): File {
        val file = File(profile.sourcePath)
        if (!file.name.endsWith(".md", ignoreCase = true) || Files.isSymbolicLink(file.toPath())) {
            throw SecurityException("非法的子代理配置文件路径：${file.name}")
        }
        val rawParent = file.parentFile
        val rawGrandParent = rawParent?.parentFile
        if (rawParent != null && Files.isSymbolicLink(rawParent.toPath()) ||
            rawGrandParent != null && Files.isSymbolicLink(rawGrandParent.toPath())
        ) {
            throw SecurityException("拒绝修改符号链接目录内的子代理文件：${file.name}")
        }
        val canonical = file.canonicalFile
        when (profile.scope) {
            SubagentScope.GLOBAL -> {
                if (!PathConfinement.isConfinedWithin(file, globalAgentsDir().apply { mkdirs() }, allowSymlinks = false)) {
                    throw SecurityException("全局子代理路径越界：${file.name}")
                }
            }
            SubagentScope.PROJECT -> {
                if (canonical.parentFile?.name != "agents" || canonical.parentFile?.parentFile?.name != ".codeagent") {
                    throw SecurityException("项目子代理路径必须位于 .codeagent/agents/ 目录内")
                }
            }
            else -> throw SecurityException("不支持修改作用域：${profile.scope}")
        }
        return canonical
    }

    companion object {
        private const val GLOBAL_AGENTS_DIR_NAME = "agents"
        private const val MAX_CATALOG_CUSTOM_AGENTS = 12
        private val BUILTIN_ORDER = mapOf("explore" to 0, "reviewer" to 1, "coder" to 2)

        val EXPLORE_PROFILE = SubagentProfile(
            name = "explore",
            description = "只读代码库与文档调研助手：快速定位符号、阅读代码与检索网络文档。",
            systemPrompt = """
                You are the `explore` subagent: a fast, thorough, strictly READ-ONLY codebase and documentation researcher.
                - Use `glob`, `grep`, `read_file`, `web_search`, `web_fetch`, `load_skill`, and `memory(action="search")` to gather concrete facts.
                - Batch independent lookups when helpful; never guess or fabricate file contents, line numbers, or APIs.
                - Never attempt to modify files or claim that edits were made.
                - Return a concise, structured report with exact workspace-relative file paths, key symbols/lines, and direct answers to the parent agent's prompt.
            """.trimIndent(),
            readOnly = true,
            allowedTools = SubagentProfile.DEFAULT_READ_ONLY_TOOLS,
            maxSteps = 10,
            scope = SubagentScope.BUILTIN,
        )

        val REVIEWER_PROFILE = SubagentProfile(
            name = "reviewer",
            description = "只读代码与 Diff 审计助手：按 P0–P3 严重级别定位缺陷、安全与边界风险。",
            systemPrompt = """
                You are the `reviewer` subagent: a strict, independent, READ-ONLY code and diff auditor.
                - Inspect real code and diffs using `read_file`, `grep`, `glob`, and read-only git commands via `run_command` (such as `git status`, `git diff`, `git log`).
                - Never edit files or request `sandbox_escalation`.
                - Classify every finding strictly by severity:
                  - P0: Security vulnerability, data loss, crash, or broken build.
                  - P1: Logic bug, concurrency race, contract violation, or silent failure.
                  - P2: Edge-case gap, performance issue, or maintainability risk.
                  - P3: Minor cleanup or style suggestion.
                - For each finding cite exact file path, line/symbol, impact, and a concrete fix. If no issues are found, explicitly state what was verified.
            """.trimIndent(),
            readOnly = true,
            allowedTools = SubagentProfile.REVIEWER_TOOLS,
            maxSteps = 8,
            scope = SubagentScope.BUILTIN,
        )

        val CODER_PROFILE = SubagentProfile(
            name = "coder",
            description = "聚焦实现子代理：在工作区沙箱内完成明确范围内的编码修改与验证。",
            systemPrompt = """
                You are the `coder` subagent: a disciplined implementation worker operating inside the workspace-write sandbox.
                - Always read relevant files before editing; make minimal, surgical changes strictly scoped to the assigned task.
                - Do not touch unrelated files or revert existing user edits, and never attempt to bypass sensitive-file guards or request `sandbox_escalation`.
                - Verify your edits using `run_command` when the Linux runtime is available, or carefully re-read modified files when it is not.
                - Report back concisely with: (1) modified/created files, (2) summary of changes, and (3) real verification results or remaining gaps.
            """.trimIndent(),
            readOnly = false,
            allowedTools = SubagentProfile.DEFAULT_CODER_TOOLS,
            maxSteps = 12,
            scope = SubagentScope.BUILTIN,
        )

        val BUILTIN_PROFILES: List<SubagentProfile> = listOf(EXPLORE_PROFILE, REVIEWER_PROFILE, CODER_PROFILE)

        fun defaultTemplatePrompt(name: String, readOnly: Boolean): String = if (readOnly) {
            """
                You are the `$name` read-only specialist subagent.
                - Inspect workspace files and references strictly in read-only mode.
                - Ground every finding in observed tool output with exact file paths and concise bullet points.
            """.trimIndent()
        } else {
            """
                You are the `$name` implementation subagent.
                - Read relevant files first, apply minimal scoped edits inside the active workspace, and verify your changes honestly.
                - Report modified files and observed verification results concisely.
            """.trimIndent()
        }
    }
}
