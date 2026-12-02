package com.fish.codeagent.skills

import java.io.File

enum class SkillScope(
    val displayName: String,
    val tag: String,
    val priority: Int,
) {
    BUNDLED(displayName = "内置", tag = "bundled", priority = 1),
    GLOBAL(displayName = "全局", tag = "global", priority = 2),
    PROJECT(displayName = "项目", tag = "project", priority = 3),
}

data class SkillDescriptor(
    val name: String,
    val description: String,
    val scope: SkillScope,
    val sourcePath: String,
    val enabled: Boolean = true,
    val userInvocable: Boolean = true,
    val disableModelInvocation: Boolean = false,
    val bodyLoader: () -> String,
) {
    val skillFile: File
        get() = File(sourcePath)

    val skillDir: File
        get() = skillFile.parentFile ?: skillFile

    val isEditable: Boolean
        get() = scope != SkillScope.BUNDLED

    fun loadBody(): String = bodyLoader()
}

data class ParsedSkillDocument(
    val name: String? = null,
    val description: String? = null,
    val userInvocable: Boolean = true,
    val disableModelInvocation: Boolean = false,
    val extraMetadata: Map<String, String> = emptyMap(),
    val body: String = "",
    val hasFrontmatter: Boolean = false,
)
