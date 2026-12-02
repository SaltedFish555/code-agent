package com.fish.codeagent.skills

import android.content.res.AssetManager
import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.RuntimeCleaner
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** Progressive-disclosure prompt catalog, slash expansion, sibling helpers, and atomic bundled seeding. */
internal object SkillCatalogAndAssets {
    private const val MAX_CATALOG_DESC_CHARS = 240
    private const val MAX_CATALOG_CHARS = 6_000
    private const val PURE_CHAT_BODY_LIMIT = 8_000
    private const val MAX_ASSET_FILE_BYTES = 256 * 1024
    private val SKILL_WRAPPER_TAG_REGEX = Regex(
        """</?\s*(?:skill_content|instructions|bundled_resources|skill_resource|system)\b[^>]*>""",
        RegexOption.IGNORE_CASE,
    )

    fun buildPromptCatalog(skills: List<SkillDescriptor>): String {
        val modelSkills = skills.filter { it.enabled && !it.disableModelInvocation }
        if (modelSkills.isEmpty()) return ""
        val sb = StringBuilder()
        sb.appendLine("<available_skills>")
        sb.appendLine(
            "Reusable Agent Skills are available via progressive disclosure (metadata only). " +
                "When a task matches a skill description—or when the user invokes `/<skill-name>`—call " +
                "`load_skill` with the skill `name` to read its full instructions before acting.",
        )
        var truncated = false
        for (skill in modelSkills) {
            val cleanDesc = skill.description.replace(Regex("\\s+"), " ").trim().take(MAX_CATALOG_DESC_CHARS)
            val entry = "<skill name=\"${escapeXmlAttr(skill.name)}\" scope=\"${skill.scope.tag}\">\n" +
                "<description>${escapeXmlText(cleanDesc)}</description>\n</skill>\n"
            if (sb.length + entry.length + 32 > MAX_CATALOG_CHARS) {
                truncated = true
                break
            }
            sb.append(entry)
        }
        if (truncated) sb.appendLine("<!-- additional skills omitted to stay within context budget -->")
        sb.append("</available_skills>")
        return sb.toString()
    }

    fun expandSlashInvocation(
        input: String,
        findEnabledSkill: (String) -> SkillDescriptor?,
        agentMode: Boolean,
    ): String? {
        val trimmed = input.trim()
        if (!trimmed.startsWith("/")) return null
        val firstBreak = trimmed.indexOfFirst { it.isWhitespace() }
        val skillName = (if (firstBreak == -1) trimmed else trimmed.substring(0, firstBreak)).removePrefix("/").trim()
        if (skillName.isEmpty()) return null
        val skill = findEnabledSkill(skillName)?.takeIf { it.userInvocable } ?: return null
        val extraArgs = if (firstBreak == -1) "" else trimmed.substring(firstBreak).trim()
        return if (agentMode) {
            if (extraArgs.isEmpty()) {
                "请使用技能 /${skill.name}：先调用 `load_skill(name=\"${skill.name}\")` 读取完整指令，再严格按步骤完成当前任务。"
            } else {
                "请使用技能 /${skill.name}：先调用 `load_skill(name=\"${skill.name}\")` 读取完整指令，再按其步骤处理以下需求：\n\n$extraArgs"
            }
        } else {
            buildString {
                appendLine("请严格遵循以下技能指令（/${skill.name}）：")
                appendLine()
                appendLine(skill.loadBody().take(PURE_CHAT_BODY_LIMIT))
                if (extraArgs.isNotEmpty()) {
                    appendLine()
                    appendLine("用户请求：$extraArgs")
                }
            }.trim()
        }
    }

    fun defaultTemplateBody(name: String): String = """
        # $name 技能指南

        ## 适用场景
        - 描述触发该技能的典型开发任务与输入条件。

        ## 执行步骤
        1. 先使用只读工具（`list_dir` / `grep` / `read_file`）了解相关代码与上下文。
        2. 制定清晰的改动或分析方案，聚焦最小必要范围。
        3. 按步骤执行并验证结果（构建、测试或静态检查）。

        ## 输出要求
        - 给出简洁结论、涉及文件与验证结果。
    """.trimIndent() + "\n"

    fun listSiblingFiles(skillDir: File, maxEntries: Int = 50): List<String> {
        if (!skillDir.isDirectory || Files.isSymbolicLink(skillDir.toPath())) return emptyList()
        val rootCanonical = SafeFileIo.safeRunCatching { skillDir.canonicalFile.toPath() }.getOrNull() ?: return emptyList()
        val visitedDirs = HashSet<Path>().apply { add(rootCanonical) }
        val files = mutableListOf<String>()

        fun walk(dir: File, prefix: String) {
            val children = dir.listFiles()?.filter { !it.name.startsWith(".") }
                ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() }) ?: return
            for (child in children) {
                if (files.size >= maxEntries) return
                val realChild = SafeFileIo.safeRunCatching { child.toPath().toRealPath() }.getOrNull() ?: continue
                if (!realChild.startsWith(rootCanonical)) continue
                val rel = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (visitedDirs.add(realChild)) walk(child, rel)
                } else if (child.isFile && !rel.equals(SkillManager.SKILL_FILE_NAME, ignoreCase = true)) {
                    files += rel
                }
            }
        }
        walk(skillDir, "")
        return files
    }

    fun copySiblingResources(sourceDir: File, targetDir: File, maxFileBytes: Int = MAX_ASSET_FILE_BYTES) {
        if (!sourceDir.isDirectory || Files.isSymbolicLink(sourceDir.toPath())) return
        for (rel in listSiblingFiles(sourceDir, maxEntries = 100)) {
            val src = File(sourceDir, rel)
            val dst = File(targetDir, rel)
            if (!src.isFile || Files.isSymbolicLink(src.toPath()) || !PathConfinement.isConfinedWithin(src, sourceDir)) continue
            if (Files.isSymbolicLink(dst.toPath()) || !PathConfinement.isConfinedWithin(dst, targetDir)) continue
            SafeFileIo.writeBytesAtomically(dst, SafeFileIo.readFileUpToBytes(src, maxFileBytes))
        }
    }

    fun copyBundledAssets(assets: AssetManager, assetPath: String, targetDir: File) {
        val writtenRelPaths = HashSet<String>()
        copyAssetTree(assets, assetPath, targetDir, "", writtenRelPaths)
        if (writtenRelPaths.isNotEmpty()) pruneStaleBundledEntries(targetDir, "", writtenRelPaths)
    }

    private fun copyAssetTree(
        assets: AssetManager,
        assetPath: String,
        targetDir: File,
        relPrefix: String,
        writtenRelPaths: MutableSet<String>,
    ) {
        val entries = assets.list(assetPath)?.takeIf { it.isNotEmpty() } ?: return
        if (!targetDir.exists() && !targetDir.mkdirs()) throw IOException("Failed to create bundled skills dir: ${targetDir.path}")
        for (entry in entries) {
            if (entry.isBlank() || '/' in entry || '\\' in entry || entry == "..") continue
            val childAssetPath = "$assetPath/$entry"
            val childRel = if (relPrefix.isEmpty()) entry else "$relPrefix/$entry"
            val nested = SafeFileIo.safeRunCatching { assets.list(childAssetPath) }.getOrNull().orEmpty()
            val outTarget = File(targetDir, entry)
            if (nested.isNotEmpty()) {
                copyAssetTree(assets, childAssetPath, outTarget, childRel, writtenRelPaths)
            } else {
                val assetBytes = assets.open(childAssetPath).use { SafeFileIo.readUpToBytes(it, MAX_ASSET_FILE_BYTES) }
                val isSym = Files.isSymbolicLink(outTarget.toPath())
                val needsWrite = !outTarget.isFile || isSym || outTarget.length() != assetBytes.size.toLong() ||
                    !SafeFileIo.readFileUpToBytes(outTarget, MAX_ASSET_FILE_BYTES).contentEquals(assetBytes)
                if (needsWrite) {
                    if (isSym) Files.deleteIfExists(outTarget.toPath())
                    SafeFileIo.writeBytesAtomically(outTarget, assetBytes)
                }
                writtenRelPaths += childRel
            }
        }
    }

    private fun pruneStaleBundledEntries(dir: File, relPrefix: String, keepRelPaths: Set<String>) {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return
        for (child in dir.listFiles() ?: return) {
            val childRel = if (relPrefix.isEmpty()) child.name else "$relPrefix/${child.name}"
            if (Files.isSymbolicLink(child.toPath())) {
                Files.deleteIfExists(child.toPath())
                continue
            }
            if (child.isDirectory) {
                if (keepRelPaths.any { it.startsWith("$childRel/") }) pruneStaleBundledEntries(child, childRel, keepRelPaths)
                else RuntimeCleaner.deleteTreeNoFollow(child)
            } else if (childRel !in keepRelPaths) {
                child.delete()
            }
        }
    }

    fun escapeXmlText(raw: String): String = raw.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun escapeXmlAttr(raw: String): String = escapeXmlText(raw).replace("\"", "&quot;")

    fun escapeSkillWrapperTags(raw: String): String =
        SKILL_WRAPPER_TAG_REGEX.replace(raw) { it.value.replace("<", "&lt;").replace(">", "&gt;") }

    fun validateEditableSkillDir(rawDir: File, scope: SkillScope, skillsRootDir: File, workspaceHostDir: File? = null) {
        require(!Files.isSymbolicLink(rawDir.toPath())) { "拒绝操作符号链接技能目录" }
        val rawParent = rawDir.parentFile
        require(rawParent != null && !Files.isSymbolicLink(rawParent.toPath())) { "拒绝操作符号链接父目录下的技能" }
        val canonicalDir = rawDir.canonicalFile
        val canonicalGlobalRoot = skillsRootDir.canonicalFile
        require(canonicalDir != canonicalGlobalRoot) { "拒绝操作技能根目录" }
        when (scope) {
            SkillScope.GLOBAL -> require(canonicalDir.parentFile == canonicalGlobalRoot) { "全局技能目录路径越界：${canonicalDir.name}" }
            SkillScope.PROJECT -> {
                val rawGrandParent = rawParent.parentFile
                require(rawGrandParent != null && !Files.isSymbolicLink(rawGrandParent.toPath())) {
                    "拒绝操作符号链接项目目录（.agents/.codeagent/.claude）下的技能"
                }
                if (workspaceHostDir != null) {
                    require(PathConfinement.isConfinedWithin(rawDir, workspaceHostDir)) { "项目技能目录逃逸出当前工作区：${canonicalDir.path}" }
                    val canonicalWs = workspaceHostDir.canonicalFile
                    val allowedParents = SkillManager.PROJECT_SKILL_DIRS.map { File(canonicalWs, it).canonicalFile }
                    val canonicalParent = canonicalDir.parentFile
                    require(canonicalParent != null && canonicalParent in allowedParents) { "项目技能目录不在当前工作区技能路径内：${canonicalDir.path}" }
                } else {
                    val parentPath = canonicalDir.parentFile?.path?.replace('\\', '/').orEmpty()
                    require(SkillManager.PROJECT_SKILL_DIRS.any { parentPath.endsWith("/$it") }) { "项目技能目录路径不合法：${canonicalDir.path}" }
                }
            }
            SkillScope.BUNDLED -> error("内置技能不可修改")
        }
    }
}
