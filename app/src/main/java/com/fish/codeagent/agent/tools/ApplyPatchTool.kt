package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.RuntimeCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

internal fun deleteFileDiff(relPath: String, oldText: String): DiffOutput {
    val base = DiffGenerator.unifiedDiff(relPath, oldText, "")
    return if (base.unifiedDiff.isEmpty()) DiffOutput("--- a/$relPath\n+++ /dev/null", 0, 0)
    else base.copy(unifiedDiff = base.unifiedDiff.replaceFirst("\n+++ b/$relPath", "\n+++ /dev/null"))
}

internal fun moveFileDiff(fromRel: String, toRel: String, oldText: String, newText: String): DiffOutput {
    val base = DiffGenerator.unifiedDiff(toRel, oldText, newText)
    return if (base.unifiedDiff.isEmpty()) DiffOutput("--- a/$fromRel\n+++ b/$toRel\n@@ -0,0 +0,0 @@ rename $fromRel -> $toRel", 0, 0)
    else base.copy(unifiedDiff = base.unifiedDiff.replaceFirst("--- a/$toRel\n", "--- a/$fromRel\n"))
}

/**
 * Atomic Codex-style multi-file `apply_patch` tool supporting Add / Update / Move / Delete
 * operations (plus standard unified diff fallback), full in-memory validation before touching disk,
 * `WorkspacePathGuard` + `SensitiveFileGuard` enforcement, and `CheckpointManager` undo snapshots.
 */
class ApplyPatchTool : AgentTool {
    override val name = NAME
    override val risk = ToolRisk.FILE_WRITE

    override fun definition() = toolDef(
        name = name,
        description = "Apply an atomic multi-file patch (Add, Update, Move, Delete) using Codex `*** Begin Patch` / `*** End Patch` format or standard unified diff. All paths and hunks are validated in memory before any file is modified.",
        required = listOf("patch"),
    ) {
        prop(
            "patch",
            "string",
            "Patch content using '*** Begin Patch' ... '*** End Patch' with '*** Add File:', '*** Update File:', '*** Move to:', '*** Delete File:', and '@@' hunks (standard unified diff is also accepted).",
        )
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview = withContext(Dispatchers.IO) {
        val rawPatch = args.str("patch") ?: args.str("input").orEmpty()
        SafeFileIo.safeRunCatching {
            val prepared = preparePatch(rawPatch, ctx)
            val summary = prepared.summaryLabel()
            val detail = buildString {
                appendLine("将执行原子补丁（$summary）：")
                prepared.actions.forEach { action ->
                    when (action) {
                        is PlannedAction.Add -> appendLine("+ 新增 ${action.relPath}")
                        is PlannedAction.Delete -> appendLine("- 删除 ${action.relPath}")
                        is PlannedAction.Update -> appendLine("~ 修改 ${action.relPath} (${action.diff.statsLabel})")
                        is PlannedAction.MoveAndUpdate -> appendLine("> 移动 ${action.fromRel} -> ${action.toRel} (${action.diff.statsLabel})")
                    }
                }
            }.trimEnd()
            ToolPreview("应用补丁：$summary", detail, prepared.combinedDiff)
        }.getOrElse { ToolPreview("应用补丁", it.message ?: "补丁解析或校验失败") }
    }

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val rawPatch = args.str("patch") ?: args.str("input")
            ?: return@withContext ToolResult(false, "Missing required argument: patch", "缺少 patch")

        val prepared = SafeFileIo.safeRunCatching { preparePatch(rawPatch, ctx) }.getOrElse {
            return@withContext ToolResult(false, "Patch rejected (0 files modified): ${it.message}", "补丁校验失败")
        }

        // Snapshot ALL touched files to CheckpointManager before mutating disk so one-tap Undo reverts the entire patch.
        val touchedEntries = linkedMapOf<String, File>()
        for (action in prepared.actions) {
            when (action) {
                is PlannedAction.Add -> touchedEntries.putIfAbsent(action.relPath, action.file)
                is PlannedAction.Delete -> touchedEntries.putIfAbsent(action.relPath, action.file)
                is PlannedAction.Update -> touchedEntries.putIfAbsent(action.relPath, action.file)
                is PlannedAction.MoveAndUpdate -> {
                    touchedEntries.putIfAbsent(action.fromRel, action.fromFile)
                    touchedEntries.putIfAbsent(action.toRel, action.toFile)
                }
            }
        }

        val rollbackCache = linkedMapOf<File, RollbackSnapshot>()
        var cachedTotalBytes = 0L
        var tempBackupDir: File? = null
        try {
            var diskBackupIdx = 0
            for ((rel, file) in touchedEntries) {
                if (file.isFile) {
                    val perms = SafeFileIo.safeRunCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()
                    if (cachedTotalBytes + file.length() <= MAX_IN_MEMORY_ROLLBACK_BYTES) {
                        val bytes = file.readBytes()
                        rollbackCache[file] = RollbackSnapshot.MemoryBytes(bytes, perms)
                        cachedTotalBytes += bytes.size.toLong()
                    } else {
                        val dir = tempBackupDir ?: Files.createTempDirectory("codeagent_patch_rb_").toFile().also { tempBackupDir = it }
                        val backup = File(dir, "bak_${diskBackupIdx++}.bin")
                        file.copyTo(backup, overwrite = true)
                        rollbackCache[file] = RollbackSnapshot.TempFileBackup(backup, perms)
                    }
                } else if (!file.exists()) {
                    rollbackCache[file] = RollbackSnapshot.DeleteOnRollback
                }
                ctx.checkpointManager.snapshotBeforeWrite(ctx.conversationId, ctx.turnId, ctx.workspaceId, rel, file)
            }

            SafeFileIo.safeRunCatching { applyPreparedToDisk(prepared) }.onFailure { err ->
                val failedRestores = restoreFromRollback(rollbackCache)
                val statusMsg = if (failedRestores.isEmpty()) {
                    "Failed applying patch (all changes rolled back): ${err.message}"
                } else {
                    "Failed applying patch (rollback incomplete for ${failedRestores.joinToString(", ")}; use Checkpoint Undo): ${err.message}"
                }
                return@withContext ToolResult(
                    success = false,
                    output = statusMsg,
                    summary = if (failedRestores.isEmpty()) "补丁写入失败已回滚" else "补丁回滚部分失败",
                )
            }
        } finally {
            tempBackupDir?.let { RuntimeCleaner.deleteTreeNoFollow(it) }
        }

        val summary = prepared.summaryLabel()
        val detailLines = prepared.actions.joinToString("\n") { action ->
            when (action) {
                is PlannedAction.Add -> "A ${action.relPath}"
                is PlannedAction.Delete -> "D ${action.relPath}"
                is PlannedAction.Update -> "M ${action.relPath}"
                is PlannedAction.MoveAndUpdate -> "R ${action.fromRel} -> ${action.toRel}"
            }
        }
        ToolResult(true, "Applied patch ($summary):\n$detailLines", summary, prepared.combinedDiff)
    }

    internal fun applyHunks(relPath: String, original: String, hunks: List<PatchHunk>): String =
        PatchHunkApplier.applyHunks(relPath, original, hunks)

    private fun applyPreparedToDisk(prepared: PreparedPatch) {
        val writtenRelPaths = prepared.actions.mapNotNull { action ->
            when (action) {
                is PlannedAction.Add -> action.relPath
                is PlannedAction.Update -> action.relPath
                is PlannedAction.MoveAndUpdate -> action.toRel
                is PlannedAction.Delete -> null
            }
        }.toSet()

        // First remove deleted files and move sources that won't be overwritten as another destination.
        for (action in prepared.actions) {
            when (action) {
                is PlannedAction.Delete ->
                    if (action.file.exists() && !action.file.delete()) error("Unable to delete ${action.relPath}")
                is PlannedAction.MoveAndUpdate ->
                    if (action.fromRel !in writtenRelPaths && action.fromFile.exists() && !action.fromFile.delete()) {
                        error("Unable to remove source file during move: ${action.fromRel}")
                    }
                is PlannedAction.Add, is PlannedAction.Update -> Unit
            }
        }

        // Write all added, updated, and moved destinations atomically.
        for (action in prepared.actions) {
            when (action) {
                is PlannedAction.Add -> SafeFileIo.writeTextAtomically(action.file, action.newContent)
                is PlannedAction.Update -> SafeFileIo.writeTextAtomically(action.file, action.newContent)
                is PlannedAction.MoveAndUpdate -> SafeFileIo.writeTextAtomically(action.toFile, action.newContent)
                is PlannedAction.Delete -> Unit
            }
        }
    }

    private sealed interface RollbackSnapshot {
        data object DeleteOnRollback : RollbackSnapshot
        data class MemoryBytes(val bytes: ByteArray, val perms: Set<PosixFilePermission>?) : RollbackSnapshot
        data class TempFileBackup(val backupFile: File, val perms: Set<PosixFilePermission>?) : RollbackSnapshot
    }

    private fun restoreFromRollback(cache: Map<File, RollbackSnapshot>): List<String> {
        val failed = mutableListOf<String>()
        for ((file, snapshot) in cache) {
            SafeFileIo.safeRunCatching {
                when (snapshot) {
                    RollbackSnapshot.DeleteOnRollback -> if (file.exists() && !file.delete()) failed += file.name
                    is RollbackSnapshot.MemoryBytes -> {
                        file.parentFile?.mkdirs()
                        file.writeBytes(snapshot.bytes)
                        snapshot.perms?.let { SafeFileIo.safeRunCatching { Files.setPosixFilePermissions(file.toPath(), it) } }
                    }
                    is RollbackSnapshot.TempFileBackup -> {
                        file.parentFile?.mkdirs()
                        snapshot.backupFile.copyTo(file, overwrite = true)
                        snapshot.perms?.let { SafeFileIo.safeRunCatching { Files.setPosixFilePermissions(file.toPath(), it) } }
                    }
                }
            }.onFailure { failed += file.name }
        }
        return failed
    }

    private fun preparePatch(rawPatch: String, ctx: ToolContext): PreparedPatch {
        val ops = ApplyPatchParser.parse(rawPatch)
        val actions = mutableListOf<PlannedAction>()
        val deletedOrMovedAway = mutableSetOf<String>()
        val writtenOrCreated = mutableSetOf<String>()

        for (op in ops) {
            val sourceFile = ctx.pathGuard.resolve(op.path)
            val sourceRel = ctx.pathGuard.relativeDisplayPath(sourceFile)
            require(sourceRel != ".") { "Refusing to patch workspace root directory '.'" }

            when (op) {
                is PatchOperation.AddFile -> {
                    require(sourceRel !in writtenOrCreated) { "Duplicate target path in patch: $sourceRel" }
                    require(!sourceFile.isDirectory) { "Cannot add file '$sourceRel': path is an existing directory." }
                    require(!sourceFile.exists() || sourceRel in deletedOrMovedAway) { "Cannot add file '$sourceRel': file already exists." }
                    writtenOrCreated += sourceRel
                    actions += PlannedAction.Add(sourceRel, sourceFile, op.content, DiffGenerator.unifiedDiff(sourceRel, null, op.content))
                }

                is PatchOperation.DeleteFile -> {
                    require(sourceRel !in deletedOrMovedAway && sourceRel !in writtenOrCreated) {
                        "Conflicting operations on '$sourceRel' in patch."
                    }
                    require(sourceFile.exists()) { "Cannot delete '$sourceRel': file not found." }
                    require(!sourceFile.isDirectory) { "Cannot delete '$sourceRel': path is a directory." }
                    deletedOrMovedAway += sourceRel
                    val diff = if (sourceFile.length() > MAX_TEXT_EDIT_FILE_BYTES || SafeFileIo.isLikelyBinary(sourceFile)) {
                        DiffOutput("--- a/$sourceRel\n+++ /dev/null", 0, 0)
                    } else {
                        deleteFileDiff(sourceRel, sourceFile.readText(Charsets.UTF_8))
                    }
                    actions += PlannedAction.Delete(sourceRel, sourceFile, diff)
                }

                is PatchOperation.UpdateFile -> {
                    require(sourceRel !in deletedOrMovedAway && sourceRel !in writtenOrCreated) {
                        "Conflicting operations on '$sourceRel' in patch."
                    }
                    require(sourceFile.exists()) { "Cannot update '$sourceRel': file not found." }
                    require(!sourceFile.isDirectory) { "Cannot update '$sourceRel': path is a directory." }
                    require(sourceFile.length() <= MAX_TEXT_EDIT_FILE_BYTES) {
                        "Cannot patch oversized file '$sourceRel' (${sourceFile.length()} bytes)."
                    }
                    require(!SafeFileIo.isLikelyBinary(sourceFile)) { "Cannot patch binary file '$sourceRel'." }

                    val original = sourceFile.readText(Charsets.UTF_8)
                    val updated = if (op.hunks.isEmpty()) original else PatchHunkApplier.applyHunks(sourceRel, original, op.hunks)

                    val moveTarget = op.moveTo
                    if (moveTarget != null) {
                        val destFile = ctx.pathGuard.resolve(moveTarget)
                        val destRel = ctx.pathGuard.relativeDisplayPath(destFile)
                        require(destRel != ".") { "Refusing to move file to workspace root '.'" }
                        require(!destFile.isDirectory) { "Cannot move '$sourceRel' to '$destRel': destination is a directory." }
                        require(destRel == sourceRel || destRel !in writtenOrCreated) {
                            "Multiple files target the same destination '$destRel'."
                        }
                        require(destRel == sourceRel || !destFile.exists() || destRel in deletedOrMovedAway) {
                            "Cannot move '$sourceRel' to '$destRel': destination already exists."
                        }
                        deletedOrMovedAway += sourceRel
                        writtenOrCreated += destRel
                        actions += PlannedAction.MoveAndUpdate(
                            sourceRel, sourceFile, destRel, destFile, updated, moveFileDiff(sourceRel, destRel, original, updated),
                        )
                    } else {
                        writtenOrCreated += sourceRel
                        actions += PlannedAction.Update(sourceRel, sourceFile, updated, DiffGenerator.unifiedDiff(sourceRel, original, updated))
                    }
                }
            }
        }
        val combinedDiff = actions.mapNotNull { it.diff.unifiedDiff.takeIf(String::isNotBlank) }.joinToString("\n")
        return PreparedPatch(actions, combinedDiff)
    }

    private sealed interface PlannedAction {
        val diff: DiffOutput
        data class Add(val relPath: String, val file: File, val newContent: String, override val diff: DiffOutput) : PlannedAction
        data class Delete(val relPath: String, val file: File, override val diff: DiffOutput) : PlannedAction
        data class Update(val relPath: String, val file: File, val newContent: String, override val diff: DiffOutput) : PlannedAction
        data class MoveAndUpdate(
            val fromRel: String, val fromFile: File, val toRel: String, val toFile: File, val newContent: String, override val diff: DiffOutput,
        ) : PlannedAction
    }

    private data class PreparedPatch(val actions: List<PlannedAction>, val combinedDiff: String) {
        fun summaryLabel(): String {
            val updatedCount = actions.count { it is PlannedAction.Update || it is PlannedAction.MoveAndUpdate }
            val addedCount = actions.count { it is PlannedAction.Add }
            val deletedCount = actions.count { it is PlannedAction.Delete }
            val movedCount = actions.count { it is PlannedAction.MoveAndUpdate }
            val parts = buildList {
                if (updatedCount > 0) add("修改 $updatedCount 文件${if (movedCount > 0) "（含移动 $movedCount）" else ""}")
                if (addedCount > 0) add("新增 $addedCount 文件")
                if (deletedCount > 0) add("删除 $deletedCount 文件")
            }
            return "${parts.joinToString(" / ")}, +${actions.sumOf { it.diff.addedLines }} -${actions.sumOf { it.diff.removedLines }}"
        }
    }

    companion object {
        const val NAME = "apply_patch"
        private const val MAX_IN_MEMORY_ROLLBACK_BYTES = 16L * 1024L * 1024L
    }
}
