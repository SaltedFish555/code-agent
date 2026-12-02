package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

internal const val MAX_TEXT_EDIT_FILE_BYTES: Long = 4L * 1024L * 1024L

class EditFileTool : AgentTool {
    override val name = "edit_file"
    override val risk = ToolRisk.FILE_WRITE

    override fun definition() = toolDef(
        name = name,
        description = "Replace an exact substring in an existing file inside the workspace. Always read the file first to ensure exact whitespace.",
        required = listOf("path", "old_text", "new_text"),
    ) {
        prop("path", "string", "Workspace-relative file path.")
        prop("old_text", "string", "Exact existing text to replace.")
        prop("new_text", "string", "Replacement text.")
        prop("replace_all", "boolean", "Replace all occurrences instead of requiring a unique match (default false).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview = withContext(Dispatchers.IO) {
        val rawPath = args.str("path").orEmpty()
        SafeFileIo.safeRunCatching {
            val file = ctx.pathGuard.resolve(rawPath)
            val rel = ctx.pathGuard.relativeDisplayPath(file)
            if (!file.isFile) return@safeRunCatching ToolPreview("编辑文件：$rel", "目标文件不存在：$rel")
            if (file.length() > MAX_TEXT_EDIT_FILE_BYTES) {
                return@safeRunCatching ToolPreview("编辑文件：$rel", "文件过大（${file.length()} B），超出编辑限制")
            }
            val current = file.readText(Charsets.UTF_8)
            val updated = EditFileMatcher.replace(
                current, args.str("old_text").orEmpty(), args.str("new_text").orEmpty(), args.boolVal("replace_all") ?: false,
            ).getOrElse { return@safeRunCatching ToolPreview("编辑文件：$rel", it.message ?: "无法替换") }
            val diff = DiffGenerator.unifiedDiff(rel, current, updated)
            ToolPreview("编辑文件：$rel (${diff.statsLabel})", "将修改 $rel（${diff.statsLabel}）", diff.unifiedDiff)
        }.getOrElse { ToolPreview("编辑文件：$rawPath", it.message ?: "路径校验失败") }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.str("path") ?: return@withContext ToolResult(false, "Missing required argument: path", "缺少 path")
        val oldText = args.str("old_text") ?: return@withContext ToolResult(false, "Missing required argument: old_text", "缺少 old_text")
        val newText = args.str("new_text") ?: return@withContext ToolResult(false, "Missing required argument: new_text", "缺少 new_text")
        val replaceAll = args.boolVal("replace_all") ?: false

        val file = ctx.pathGuard.resolve(rawPath)
        val rel = ctx.pathGuard.relativeDisplayPath(file)
        if (!file.isFile) return@withContext ToolResult(false, "File not found: $rel", "未找到 $rel")
        if (file.length() > MAX_TEXT_EDIT_FILE_BYTES) {
            return@withContext ToolResult(false, "File too large to edit ($rel: ${file.length()} bytes).", "文件过大")
        }
        if (SafeFileIo.isLikelyBinary(file)) return@withContext ToolResult(false, "Cannot edit binary file: $rel", "无法编辑二进制文件")

        val current = file.readText(Charsets.UTF_8)
        val updated = EditFileMatcher.replace(current, oldText, newText, replaceAll).getOrElse {
            return@withContext ToolResult(false, it.message ?: "Edit failed", "编辑失败：$rel")
        }
        val diff = DiffGenerator.unifiedDiff(rel, current, updated)
        ctx.checkpointManager.snapshotBeforeWrite(ctx.conversationId, ctx.turnId, ctx.workspaceId, rel, file)
        SafeFileIo.writeTextAtomically(file, updated)

        ToolResult(true, "Successfully edited $rel (${diff.statsLabel}).\n${diff.unifiedDiff}", "$rel (${diff.statsLabel})", diff.unifiedDiff)
    }
}

class WriteFileTool : AgentTool {
    override val name = "write_file"
    override val risk = ToolRisk.FILE_WRITE

    override fun definition() = toolDef(
        name = name,
        description = "Create a new file or overwrite an existing file inside the workspace. Parent directories are created automatically.",
        required = listOf("path", "content"),
    ) {
        prop("path", "string", "Workspace-relative file path.")
        prop("content", "string", "Full text content to write.")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview = withContext(Dispatchers.IO) {
        val rawPath = args.str("path").orEmpty()
        val content = args.str("content").orEmpty()
        SafeFileIo.safeRunCatching {
            val file = ctx.pathGuard.resolve(rawPath)
            val rel = ctx.pathGuard.relativeDisplayPath(file)
            if (file.isDirectory) return@safeRunCatching ToolPreview("写入文件：$rel", "目标路径是已存在的目录：$rel")
            val existed = file.isFile
            val oldText = if (existed && file.length() <= MAX_TEXT_EDIT_FILE_BYTES && !SafeFileIo.isLikelyBinary(file)) {
                file.readText(Charsets.UTF_8)
            } else {
                null
            }
            val diff = DiffGenerator.unifiedDiff(rel, oldText, content)
            val action = if (existed) "覆写文件" else "新建文件"
            ToolPreview("$action：$rel (${diff.statsLabel})", "将$action $rel（${content.lines().size} 行）", diff.unifiedDiff)
        }.getOrElse { ToolPreview("写入文件：$rawPath", it.message ?: "路径校验失败") }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPath = args.str("path") ?: return@withContext ToolResult(false, "Missing required argument: path", "缺少 path")
        val content = args.str("content") ?: return@withContext ToolResult(false, "Missing required argument: content", "缺少 content")

        val file = ctx.pathGuard.resolve(rawPath)
        val rel = ctx.pathGuard.relativeDisplayPath(file)
        if (file.isDirectory) return@withContext ToolResult(false, "$rel is an existing directory.", "$rel 是目录")

        val existed = file.isFile
        val oldText = if (existed && file.length() <= MAX_TEXT_EDIT_FILE_BYTES && !SafeFileIo.isLikelyBinary(file)) {
            file.readText(Charsets.UTF_8)
        } else {
            null
        }
        val diff = DiffGenerator.unifiedDiff(rel, oldText, content)
        ctx.checkpointManager.snapshotBeforeWrite(ctx.conversationId, ctx.turnId, ctx.workspaceId, rel, file)
        SafeFileIo.writeTextAtomically(file, content)

        val label = if (existed) "Updated" else "Created"
        ToolResult(true, "$label $rel (${diff.statsLabel}).", "$rel (${diff.statsLabel})", diff.unifiedDiff)
    }
}
