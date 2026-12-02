package com.fish.codeagent.workspace

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.file.Files

data class ProjectRules(val fileName: String, val content: String, val truncated: Boolean)

object ProjectRulesLoader {
    private const val MAX_BYTES = 16 * 1024
    private const val MAX_EDITOR_BYTES = 256 * 1024
    private val CANDIDATE_FILES = listOf("AGENTS.md", "CLAUDE.md", ".codeagent/rules.md")

    fun loadRules(workspaceHostDir: File): ProjectRules? {
        for (rel in CANDIDATE_FILES) {
            val file = File(workspaceHostDir, rel)
            if (!isSafeWorkspaceFile(workspaceHostDir, file)) continue
            val rawBytes = SafeFileIo.readFileUpToBytes(file, MAX_BYTES + 1)
            if (rawBytes.isEmpty()) continue
            val truncated = rawBytes.size > MAX_BYTES
            val text = (if (truncated) rawBytes.copyOf(MAX_BYTES) else rawBytes).toString(Charsets.UTF_8).trim()
            if (text.isNotEmpty()) return ProjectRules(rel, text, truncated)
        }
        return null
    }

    fun readAgentsMdRaw(workspaceHostDir: File): String {
        val file = File(workspaceHostDir, "AGENTS.md")
        return if (isSafeWorkspaceFile(workspaceHostDir, file)) SafeFileIo.readTextBounded(file, MAX_EDITOR_BYTES) else ""
    }

    fun saveAgentsMd(workspaceHostDir: File, content: String) {
        workspaceHostDir.mkdirs()
        val file = File(workspaceHostDir, "AGENTS.md")
        if (Files.isSymbolicLink(file.toPath()) || !PathConfinement.isConfinedWithin(file, workspaceHostDir)) {
            throw SecurityException("拒绝读写指向工作区外部的符号链接 AGENTS.md")
        }
        if (content.isBlank()) {
            if (file.exists()) file.delete()
        } else {
            SafeFileIo.writeTextAtomically(file, content.trimEnd() + "\n")
        }
    }

    private fun isSafeWorkspaceFile(workspaceHostDir: File, file: File): Boolean =
        file.isFile && !Files.isSymbolicLink(file.toPath()) && PathConfinement.isConfinedWithin(file, workspaceHostDir)

    fun defaultTemplate(workspaceId: String): String = """
        # $workspaceId 项目规范（AGENTS.md）

        ## 项目简介
        - 简要说明该项目做什么、主要语言与框架。

        ## 常用命令
        - 运行测试：`pytest` / `python3 -m unittest`
        - 启动项目：`python3 main.py`

        ## 编码约定
        - 修改代码前先阅读相关文件，保持改动简洁聚焦。
        - 新增逻辑尽量配套单元测试并验证通过。
    """.trimIndent() + "\n"
}
