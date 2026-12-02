package com.fish.codeagent.skills

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File

/** Progressive-disclosure skill loader tool (`READ_ONLY`, available in Plan and Execute modes). */
class LoadSkillTool(private val skillManager: SkillManager) : AgentTool {
    override val name: String = TOOL_NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Load the full SKILL.md instructions for an enabled skill by name and list any sibling files in references/ or scripts/. Optionally pass resource_path to read a specific sibling file inside the skill directory.",
        required = listOf("name"),
    ) {
        prop(
            name = "name",
            type = "string",
            description = "Skill name from <available_skills>, e.g. 'code-review'.",
        )
        prop(
            name = "resource_path",
            type = "string",
            description = "Optional relative path to a sibling file inside the skill directory (e.g. 'references/checklist.md' or 'scripts/check.sh').",
        )
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview {
        val rawName = args.str("name")?.trim().orEmpty().removePrefix("/")
        val resourcePath = args.str("resource_path")?.trim().orEmpty()
        return ToolPreview("加载技能", if (resourcePath.isNotEmpty()) "$rawName/$resourcePath" else rawName)
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val requestedName = args.str("name")?.trim().orEmpty().removePrefix("/")
        if (requestedName.isEmpty()) {
            return@withContext ToolResult(
                success = false,
                output = "Missing required argument: name. Enabled skills: ${enabledSkillList(ctx.workspaceHostDir)}",
                summary = "缺少技能名称",
            )
        }
        val skill = skillManager.findSkill(requestedName, ctx.workspaceHostDir)
            ?: return@withContext ToolResult(
                success = false,
                output = "Skill '$requestedName' not found. Available enabled skills: ${enabledSkillList(ctx.workspaceHostDir)}",
                summary = "未找到技能 $requestedName",
            )
        if (!skill.enabled) {
            return@withContext ToolResult(false, "Skill '${skill.name}' is currently disabled by the user.", "技能已禁用 ${skill.name}")
        }
        val resourcePath = args.str("resource_path")?.trim().orEmpty()
        if (resourcePath.isNotEmpty()) return@withContext loadSiblingResource(skill, resourcePath)

        val body = skill.loadBody().trim()
        val clippedBody = if (body.length > MAX_BODY_CHARS) body.take(MAX_BODY_CHARS) + "\n... (truncated at $MAX_BODY_CHARS chars)" else body
        val siblings = skillManager.listSiblingFiles(skill)
        val safeName = SkillCatalogAndAssets.escapeXmlAttr(skill.name)
        val output = buildString {
            appendLine("<skill_content name=\"$safeName\" scope=\"${skill.scope.tag}\">")
            appendLine("<description>${SkillCatalogAndAssets.escapeXmlText(skill.description)}</description>")
            appendLine("<instructions>")
            appendLine(if (clippedBody.isNotEmpty()) SkillCatalogAndAssets.escapeSkillWrapperTags(clippedBody) else "(SKILL.md body is empty)")
            appendLine("</instructions>")
            if (siblings.isNotEmpty()) {
                appendLine("<bundled_resources>")
                siblings.forEach { appendLine("- ${SkillCatalogAndAssets.escapeXmlText(it)}") }
                appendLine("Use load_skill(name=\"$safeName\", resource_path=\"<path>\") to read any sibling file on demand.")
                appendLine("</bundled_resources>")
            }
            append("</skill_content>")
        }
        val hint = if (siblings.isNotEmpty()) "（含 ${siblings.size} 个附带资源）" else ""
        ToolResult(true, output, "已加载技能 ${skill.name}$hint")
    }

    private fun enabledSkillList(workspaceHostDir: File): String =
        skillManager.discoverSkills(workspaceHostDir).filter { it.enabled }.joinToString(", ") { it.name }.ifEmpty { "(none)" }

    private fun loadSiblingResource(skill: SkillDescriptor, resourcePath: String): ToolResult {
        if ('\u0000' in resourcePath) {
            return ToolResult(false, "Access denied: resource_path contains invalid null byte.", "资源路径非法")
        }
        val cleanRel = resourcePath.replace('\\', '/').trimStart('/')
        return SafeFileIo.safeRunCatching {
            val baseDir = skill.skillDir.canonicalFile
            val target = File(baseDir, cleanRel).canonicalFile
            val basePrefix = baseDir.path.trimEnd(File.separatorChar) + File.separatorChar
            when {
                target == baseDir || !target.path.startsWith(basePrefix) ->
                    return@safeRunCatching ToolResult(false, "Access denied: resource_path '$resourcePath' escapes skill directory.", "资源路径越界")
                !target.exists() ->
                    return@safeRunCatching ToolResult(false, "Sibling resource not found in skill '${skill.name}': $cleanRel", "未找到技能资源")
                !target.isFile ->
                    return@safeRunCatching ToolResult(false, "Resource path '$cleanRel' is a directory, not a file.", "路径不是文件")
                SafeFileIo.isLikelyBinary(target) -> return@safeRunCatching ToolResult(
                    success = false,
                    output = "Resource '$cleanRel' appears to be a binary file (${target.length()} bytes).",
                    summary = "跳过二进制资源",
                )
            }
            val rawBytes = SafeFileIo.readFileUpToBytes(target, MAX_RESOURCE_BYTES + 1)
            val truncated = rawBytes.size > MAX_RESOURCE_BYTES
            val text = (if (truncated) rawBytes.copyOf(MAX_RESOURCE_BYTES) else rawBytes).toString(Charsets.UTF_8)
            val output = buildString {
                appendLine("<skill_resource skill=\"${SkillCatalogAndAssets.escapeXmlAttr(skill.name)}\" path=\"${SkillCatalogAndAssets.escapeXmlAttr(cleanRel)}\">")
                appendLine(SkillCatalogAndAssets.escapeSkillWrapperTags(text.trimEnd()))
                if (truncated) appendLine("... (truncated at ${MAX_RESOURCE_BYTES / 1024}KB)")
                append("</skill_resource>")
            }
            ToolResult(true, output, "读取 ${skill.name}/$cleanRel")
        }.getOrElse { ToolResult(false, "Failed to load sibling resource '$cleanRel': ${it.message}", "读取技能资源失败") }
    }

    companion object {
        const val TOOL_NAME = "load_skill"
        private const val MAX_BODY_CHARS = 32 * 1024
        private const val MAX_RESOURCE_BYTES = 32 * 1024
    }
}
