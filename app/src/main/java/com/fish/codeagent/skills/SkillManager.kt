package com.fish.codeagent.skills

import android.content.Context
import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.RuntimeCleaner
import java.io.File
import java.nio.file.Files

/**
 * Discovers, manages, persists enable/disable state, and formats progressive-disclosure catalogs
 * for SKILL.md agent skills across PROJECT > GLOBAL > BUNDLED scopes.
 */
class SkillManager(
    private val skillsRootDir: File,
    private val bundledSkillsDir: File = File(skillsRootDir, BUNDLED_DIR_NAME),
    private val bundledSeeder: ((File) -> Unit)? = null,
) {
    private val disabledLock = Any()
    private val seedLock = Any()
    @Volatile
    private var bundledSeeded = false

    private val disabledFile: File
        get() = File(skillsRootDir, DISABLED_FILE_NAME)

    fun ensureBundledSeeded() {
        if (bundledSeeded) return
        synchronized(seedLock) {
            if (bundledSeeded) return
            val ok = SafeFileIo.safeRunCatching {
                skillsRootDir.mkdirs()
                bundledSkillsDir.mkdirs()
                bundledSeeder?.invoke(bundledSkillsDir)
            }.isSuccess
            if (ok) bundledSeeded = true
        }
    }

    /** Discovers effective skills with precedence: PROJECT > GLOBAL > BUNDLED. */
    fun discoverSkills(workspaceHostDir: File? = null): List<SkillDescriptor> =
        scanAllScopes(workspaceHostDir, deduplicateAcrossScopes = true)

    /** Returns all discovered skills across every scope without deduplicating shadowed entries. */
    fun discoverAllSkills(workspaceHostDir: File? = null): List<SkillDescriptor> =
        scanAllScopes(workspaceHostDir, deduplicateAcrossScopes = false)

    private fun scanAllScopes(workspaceHostDir: File?, deduplicateAcrossScopes: Boolean): List<SkillDescriptor> {
        ensureBundledSeeded()
        val disabled = getDisabledSkillNames()
        val effective = linkedMapOf<String, SkillDescriptor>()
        val all = mutableListOf<SkillDescriptor>()
        fun add(desc: SkillDescriptor) {
            if (deduplicateAcrossScopes) effective.putIfAbsent(desc.name.lowercase(), desc) else all += desc
        }
        if (workspaceHostDir != null) {
            val seenProject = linkedMapOf<String, SkillDescriptor>()
            for (relDir in PROJECT_SKILL_DIRS) {
                scanSkillsDirectory(File(workspaceHostDir, relDir), workspaceHostDir, SkillScope.PROJECT, disabled)
                    .forEach { seenProject.putIfAbsent(it.name.lowercase(), it) }
            }
            seenProject.values.forEach(::add)
        }
        scanSkillsDirectory(skillsRootDir, skillsRootDir, SkillScope.GLOBAL, disabled, ignoreHidden = true).forEach(::add)
        scanSkillsDirectory(bundledSkillsDir, bundledSkillsDir, SkillScope.BUNDLED, disabled).forEach(::add)
        return (if (deduplicateAcrossScopes) effective.values else all).sortedWith(
            compareByDescending<SkillDescriptor> { it.scope.priority }.thenBy { it.name.lowercase() },
        )
    }

    fun findSkill(name: String, workspaceHostDir: File? = null): SkillDescriptor? {
        val target = name.trim().removePrefix("/").lowercase().ifEmpty { return null }
        return discoverSkills(workspaceHostDir).firstOrNull { it.name.lowercase() == target }
    }

    fun findEnabledSkill(name: String, workspaceHostDir: File? = null): SkillDescriptor? =
        findSkill(name, workspaceHostDir)?.takeIf { it.enabled }

    fun getUserInvocableSkills(workspaceHostDir: File? = null): List<SkillDescriptor> =
        discoverSkills(workspaceHostDir).filter { it.enabled && it.userInvocable }

    fun getDisabledSkillNames(): Set<String> = synchronized(disabledLock) {
        SafeFileIo.readDisabledIdSet(disabledFile, allowedRoot = skillsRootDir)
    }

    fun isEnabled(skillName: String): Boolean = skillName.trim().lowercase() !in getDisabledSkillNames()

    fun setEnabled(skillName: String, enabled: Boolean) {
        val key = skillName.trim().lowercase().ifEmpty { return }
        synchronized(disabledLock) {
            skillsRootDir.mkdirs()
            val updated = SafeFileIo.readDisabledIdSet(disabledFile, allowedRoot = skillsRootDir).toMutableSet()
            if (enabled) updated.remove(key) else updated.add(key)
            SafeFileIo.writeDisabledIdSet(disabledFile, updated, allowedRoot = skillsRootDir)
        }
    }

    fun createSkill(
        scope: SkillScope,
        name: String,
        description: String,
        body: String,
        userInvocable: Boolean = true,
        disableModelInvocation: Boolean = false,
        workspaceHostDir: File? = null,
    ): Result<SkillDescriptor> {
        val slug = SkillParser.normalizeSkillName(name)
        if (!SkillParser.isValidSkillName(slug)) {
            return Result.failure(IllegalArgumentException("技能名称仅支持小写字母、数字和连字符（如 my-skill）"))
        }
        val cleanDesc = description.trim()
        if (cleanDesc.isEmpty()) return Result.failure(IllegalArgumentException("请填写简明的触发描述（description）"))
        return saveSkillRaw(
            scope, slug,
            SkillParser.formatSkillMarkdown(slug, cleanDesc, body, userInvocable, disableModelInvocation),
            workspaceHostDir,
        )
    }

    fun saveSkillRaw(
        scope: SkillScope,
        name: String,
        rawMarkdown: String,
        workspaceHostDir: File? = null,
    ): Result<SkillDescriptor> = SafeFileIo.safeRunCatching {
        require(scope != SkillScope.BUNDLED) { "内置技能为只读，请先复制到全局作用域后再编辑" }
        val slug = SkillParser.normalizeSkillName(name)
        require(SkillParser.isValidSkillName(slug)) { "技能名称格式无效：$name" }
        val (targetBase, allowedRoot) = when (scope) {
            SkillScope.GLOBAL -> {
                require(!Files.isSymbolicLink(skillsRootDir.toPath())) { "拒绝写入符号链接全局技能根目录" }
                skillsRootDir.mkdirs()
                skillsRootDir to skillsRootDir
            }
            SkillScope.PROJECT -> {
                val ws = requireNotNull(workspaceHostDir) { "当前未选择工作区，无法创建项目技能" }
                File(ws, PRIMARY_PROJECT_SKILL_DIR) to ws
            }
            SkillScope.BUNDLED -> error("Unreachable")
        }
        require(PathConfinement.isConfinedWithin(targetBase, allowedRoot)) { "技能根目录越界：$scope" }
        targetBase.mkdirs()

        val skillDir = File(targetBase, slug)
        require(!Files.isSymbolicLink(skillDir.toPath())) { "拒绝写入符号链接技能目录：$slug" }
        require(skillDir.canonicalFile.parentFile == targetBase.canonicalFile) { "技能路径越界：$slug" }
        skillDir.mkdirs()

        val parsed = SkillParser.parse(rawMarkdown, fallbackName = slug)
        val contentToWrite = if (parsed.hasFrontmatter) rawMarkdown.trimEnd() + "\n"
        else SkillParser.formatSkillMarkdown(slug, parsed.description ?: "自定义技能 $slug", rawMarkdown)
        val skillFile = File(skillDir, SKILL_FILE_NAME)
        require(!Files.isSymbolicLink(skillFile.toPath())) { "拒绝写入符号链接 SKILL.md：$slug" }
        SafeFileIo.writeTextAtomically(skillFile, contentToWrite)
        buildDescriptor(skillFile, scope, getDisabledSkillNames()) ?: error("技能文件解析失败")
    }

    fun updateSkillRaw(
        descriptor: SkillDescriptor,
        rawMarkdown: String,
        workspaceHostDir: File? = null,
    ): Result<SkillDescriptor> = SafeFileIo.safeRunCatching {
        require(descriptor.scope != SkillScope.BUNDLED) { "内置技能不支持直接覆盖，请复制到全局后修改" }
        val file = descriptor.skillFile
        require(file.name.equals(SKILL_FILE_NAME, ignoreCase = true)) { "非法技能文件路径" }
        require(!Files.isSymbolicLink(file.toPath())) { "拒绝覆盖符号链接 SKILL.md" }
        val dir = descriptor.skillDir
        require(!Files.isSymbolicLink(dir.toPath())) { "拒绝修改符号链接技能目录" }
        SkillCatalogAndAssets.validateEditableSkillDir(dir, descriptor.scope, skillsRootDir, workspaceHostDir)
        file.parentFile?.mkdirs()
        SafeFileIo.writeTextAtomically(file, rawMarkdown.trimEnd() + "\n")
        buildDescriptor(file, descriptor.scope, getDisabledSkillNames()) ?: error("更新后的 SKILL.md 无法解析")
    }

    fun copyToGlobal(descriptor: SkillDescriptor): Result<SkillDescriptor> {
        val raw = readRawSkillContent(descriptor)
        if (raw.isBlank()) return Result.failure(IllegalStateException("无法读取源技能内容"))
        val saved = saveSkillRaw(SkillScope.GLOBAL, descriptor.name, raw).getOrElse { return Result.failure(it) }
        return SafeFileIo.safeRunCatching {
            SkillCatalogAndAssets.copySiblingResources(descriptor.skillDir, saved.skillDir, MAX_SKILL_FILE_BYTES)
            saved
        }
    }

    fun deleteSkill(descriptor: SkillDescriptor, workspaceHostDir: File? = null): Result<Unit> =
        SafeFileIo.safeRunCatching {
            require(descriptor.scope != SkillScope.BUNDLED) { "内置技能不可删除，可通过开关禁用" }
            val rawDir = descriptor.skillDir
            require(!Files.isSymbolicLink(rawDir.toPath())) { "拒绝删除符号链接技能目录" }
            val skillDir = rawDir.canonicalFile
            val skillFile = descriptor.skillFile.canonicalFile
            require(skillFile.parentFile == skillDir && skillFile.name.equals(SKILL_FILE_NAME, ignoreCase = true)) {
                "目标不是有效的技能目录"
            }
            SkillCatalogAndAssets.validateEditableSkillDir(rawDir, descriptor.scope, skillsRootDir, workspaceHostDir)
            RuntimeCleaner.deleteTreeNoFollow(rawDir)
            if (rawDir.exists()) error("删除目录失败：${skillDir.name}")
        }

    fun readRawSkillContent(descriptor: SkillDescriptor): String = SafeFileIo.safeRunCatching {
        val file = descriptor.skillFile
        if (file.isFile && !Files.isSymbolicLink(file.toPath())) SafeFileIo.readTextBounded(file, MAX_SKILL_FILE_BYTES) else ""
    }.getOrDefault("")

    fun listSiblingFiles(descriptor: SkillDescriptor, maxEntries: Int = 50): List<String> =
        SkillCatalogAndAssets.listSiblingFiles(descriptor.skillDir, maxEntries)

    fun buildPromptCatalog(workspaceHostDir: File? = null): String =
        SkillCatalogAndAssets.buildPromptCatalog(discoverSkills(workspaceHostDir))

    fun expandSlashInvocation(input: String, workspaceHostDir: File? = null, agentMode: Boolean = true): String? =
        SkillCatalogAndAssets.expandSlashInvocation(input, { findEnabledSkill(it, workspaceHostDir) }, agentMode)

    private fun scanSkillsDirectory(
        baseDir: File,
        allowedRoot: File,
        scope: SkillScope,
        disabled: Set<String>,
        ignoreHidden: Boolean = false,
    ): List<SkillDescriptor> {
        if (!baseDir.isDirectory || !PathConfinement.isConfinedWithin(baseDir, allowedRoot)) return emptyList()
        val canonicalBase = SafeFileIo.safeRunCatching { baseDir.canonicalFile }.getOrNull() ?: return emptyList()
        val childDirs = baseDir.listFiles()
            ?.filter { it.isDirectory && (!ignoreHidden || !it.name.startsWith(".")) && !Files.isSymbolicLink(it.toPath()) }
            ?.sortedBy { it.name.lowercase() } ?: return emptyList()
        return childDirs.mapNotNull { dir ->
            val dirCanonical = SafeFileIo.safeRunCatching { dir.canonicalFile }.getOrNull() ?: return@mapNotNull null
            if (dirCanonical.parentFile != canonicalBase) return@mapNotNull null
            val skillFile = locateSkillFile(dir, dirCanonical) ?: return@mapNotNull null
            buildDescriptor(skillFile, scope, disabled)
        }
    }

    private fun locateSkillFile(dir: File, dirCanonical: File): File? {
        val canonical = File(dir, SKILL_FILE_NAME)
        if (canonical.isFile && PathConfinement.isNonSymlinkChild(canonical, dirCanonical)) return canonical
        return dir.listFiles()?.firstOrNull {
            it.isFile && it.name.equals(SKILL_FILE_NAME, ignoreCase = true) && PathConfinement.isNonSymlinkChild(it, dirCanonical)
        }
    }

    private fun buildDescriptor(skillFile: File, scope: SkillScope, disabled: Set<String>): SkillDescriptor? {
        val folderName = skillFile.parentFile?.name?.trim().orEmpty()
        val parsed = SafeFileIo.safeRunCatching { SkillParser.parseHeaderOnly(skillFile, folderName) }.getOrNull() ?: return null
        val folderSlug = SkillParser.normalizeSkillName(folderName)
        // Prevent repo-sourced skills from using mismatched frontmatter `name:` to spoof another skill name.
        val normalizedName = if (scope == SkillScope.PROJECT && SkillParser.isValidSkillName(folderSlug)) {
            folderSlug
        } else {
            SkillParser.normalizeSkillName(parsed.name?.trim().orEmpty().ifEmpty { folderName })
        }
        if (normalizedName.isEmpty()) return null
        val canonicalPath = skillFile.absolutePath
        return SkillDescriptor(
            name = normalizedName,
            description = parsed.description?.trim().orEmpty().ifEmpty { "技能 $normalizedName" },
            scope = scope,
            sourcePath = canonicalPath,
            enabled = normalizedName.lowercase() !in disabled,
            userInvocable = parsed.userInvocable,
            disableModelInvocation = parsed.disableModelInvocation,
            bodyLoader = {
                SafeFileIo.safeRunCatching {
                    val file = File(canonicalPath)
                    if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                        SkillParser.parse(SafeFileIo.readTextBounded(file, MAX_SKILL_FILE_BYTES), normalizedName).body
                    } else ""
                }.getOrDefault("")
            },
        )
    }

    companion object {
        const val SKILLS_DIR_NAME = "skills"
        const val BUNDLED_DIR_NAME = ".bundled"
        const val DISABLED_FILE_NAME = "disabled.json"
        const val SKILL_FILE_NAME = "SKILL.md"
        const val PRIMARY_PROJECT_SKILL_DIR = ".agents/skills"
        val PROJECT_SKILL_DIRS = listOf(".agents/skills", ".codeagent/skills", ".claude/skills")
        private const val ASSETS_SKILLS_ROOT = "skills"
        private const val MAX_SKILL_FILE_BYTES = 256 * 1024

        fun forContext(context: Context): SkillManager {
            val appCtx = context.applicationContext
            return SkillManager(File(appCtx.filesDir, SKILLS_DIR_NAME)) { targetDir ->
                SkillCatalogAndAssets.copyBundledAssets(appCtx.assets, ASSETS_SKILLS_ROOT, targetDir)
            }
        }

        fun defaultTemplateBody(name: String): String = SkillCatalogAndAssets.defaultTemplateBody(name)
    }
}
