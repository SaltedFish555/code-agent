package com.fish.codeagent.agent

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.RuntimeCleaner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID

@Serializable
data class FileSnapshotEntry(
    val relativePath: String,
    val workspaceId: String,
    val existedBefore: Boolean,
    val backupFileName: String = "",
)

@Serializable
data class TurnCheckpoint(
    val turnId: String,
    val conversationId: Long,
    val createdAt: Long,
    val entries: List<FileSnapshotEntry>,
    val label: String = "",
)

data class RollbackSummary(
    val restoredCount: Int,
    val deletedNewCount: Int,
    val affectedPaths: List<String>,
)

/**
 * Lightweight file-level multi-turn snapshot & rollback manager (git-independent).
 * Captures the original pre-turn content of each modified file once per user turn.
 */
class CheckpointManager(
    filesDir: File,
) {
    private val rootDir = File(filesDir, "checkpoints")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }
    private val mutex = Mutex()
    private val pendingLabelsLock = Any()
    private val pendingTurnLabels = LinkedHashMap<String, String>()

    private val _latestCheckpoints = MutableStateFlow<Map<Long, TurnCheckpoint?>>(emptyMap())
    val latestCheckpoints: StateFlow<Map<Long, TurnCheckpoint?>> = _latestCheckpoints.asStateFlow()

    private val _checkpointsByConversation = MutableStateFlow<Map<Long, List<TurnCheckpoint>>>(emptyMap())
    val checkpointsByConversation: StateFlow<Map<Long, List<TurnCheckpoint>>> = _checkpointsByConversation.asStateFlow()

    fun registerTurnLabel(turnId: String, userPrompt: String) {
        val normalized = normalizeLabel(userPrompt)
        if (normalized.isEmpty() || turnId.isBlank()) return
        synchronized(pendingLabelsLock) {
            pendingTurnLabels[turnId] = normalized
            while (pendingTurnLabels.size > MAX_PENDING_LABELS) {
                pendingTurnLabels.remove(pendingTurnLabels.keys.firstOrNull() ?: break)
            }
        }
    }

    suspend fun snapshotBeforeWrite(
        conversationId: Long,
        turnId: String,
        workspaceId: String,
        relativePath: String,
        hostFile: File,
        label: String = "",
    ) = mutex.withLock {
        withContext(Dispatchers.IO) {
            validatePathSegment(turnId, "turnId")
            val turnDir = File(convDir(conversationId), turnId).apply { mkdirs() }
            val manifestFile = File(turnDir, MANIFEST_NAME)
            val existing = loadManifest(manifestFile)
            val resolvedLabel = normalizeLabel(label)
                .ifEmpty { existing?.label.orEmpty() }
                .ifEmpty { consumeTurnLabel(turnId) }

            val base = if (existing != null) {
                if (existing.label.isEmpty() && resolvedLabel.isNotEmpty()) existing.copy(label = resolvedLabel) else existing
            } else {
                val createdAt = maxOf(System.currentTimeMillis(), (loadAllTurns(conversationId).maxOfOrNull { it.createdAt } ?: 0L) + 1L)
                TurnCheckpoint(turnId, conversationId, createdAt, emptyList(), resolvedLabel)
            }

            // Keep the first pre-turn snapshot if the same file is edited multiple times in one turn.
            if (base.entries.any { it.relativePath == relativePath && it.workspaceId == workspaceId }) {
                if (existing != null && base.label != existing.label) {
                    SafeFileIo.writeTextAtomically(manifestFile, json.encodeToString(base))
                    refreshConversationLocked(conversationId)
                }
                return@withContext
            }

            val existed = hostFile.exists() && hostFile.isFile
            val backupName = if (existed) {
                "bak_${UUID.randomUUID().toString().take(8)}.bin".also {
                    hostFile.copyTo(File(turnDir, it), overwrite = true)
                }
            } else {
                ""
            }

            val updated = base.copy(
                entries = base.entries + FileSnapshotEntry(relativePath, workspaceId, existed, backupName),
            )
            SafeFileIo.writeTextAtomically(manifestFile, json.encodeToString(updated))
            pruneOldTurns(conversationId)
            refreshConversationLocked(conversationId)
        }
    }

    suspend fun listCheckpoints(conversationId: Long): List<TurnCheckpoint> = mutex.withLock {
        withContext(Dispatchers.IO) { loadAllTurns(conversationId) }
    }

    suspend fun refreshConversation(conversationId: Long) = mutex.withLock {
        withContext(Dispatchers.IO) { refreshConversationLocked(conversationId) }
    }

    suspend fun rollbackLastTurn(
        conversationId: Long,
        resolveWorkspaceDir: (workspaceId: String) -> File,
    ): Result<RollbackSummary> = mutex.withLock {
        withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching {
                val latest = loadAllTurns(conversationId).firstOrNull()
                    ?: throw IllegalStateException("当前会话没有可撤销的文件修改")
                rollbackToTurnLocked(conversationId, latest.turnId, resolveWorkspaceDir)
            }
        }
    }

    suspend fun rollbackToTurn(
        conversationId: Long,
        targetTurnId: String,
        resolveWorkspaceDir: (workspaceId: String) -> File,
    ): Result<RollbackSummary> = mutex.withLock {
        withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching { rollbackToTurnLocked(conversationId, targetTurnId, resolveWorkspaceDir) }
        }
    }

    suspend fun rollbackSingleFile(
        conversationId: Long,
        turnId: String,
        relativePath: String,
        resolveWorkspaceDir: (workspaceId: String) -> File,
    ): Result<RollbackSummary> = mutex.withLock {
        withContext(Dispatchers.IO) {
            SafeFileIo.safeRunCatching {
                validatePathSegment(turnId, "turnId")
                val turnDir = File(convDir(conversationId), turnId)
                val manifestFile = File(turnDir, MANIFEST_NAME)
                val checkpoint = loadManifest(manifestFile)
                    ?: throw IllegalStateException("未找到指定的检查点：$turnId")
                val entry = checkpoint.entries.firstOrNull { it.relativePath == relativePath }
                    ?: throw IllegalStateException("该检查点中不包含文件：$relativePath")

                val restoredFlag = applySingleEntry(turnDir, entry, resolveWorkspaceDir)
                if (entry.backupFileName.isNotBlank()) {
                    validatePathSegment(entry.backupFileName, "backupFileName")
                    File(turnDir, entry.backupFileName).delete()
                }
                val remaining = checkpoint.entries.filterNot {
                    it.relativePath == entry.relativePath && it.workspaceId == entry.workspaceId
                }
                if (remaining.isEmpty()) {
                    RuntimeCleaner.deleteTreeNoFollow(turnDir)
                } else {
                    SafeFileIo.writeTextAtomically(manifestFile, json.encodeToString(checkpoint.copy(entries = remaining)))
                }
                refreshConversationLocked(conversationId)

                when (restoredFlag) {
                    true -> RollbackSummary(1, 0, listOf(entry.relativePath))
                    false -> RollbackSummary(0, 1, listOf(entry.relativePath))
                    null -> RollbackSummary(0, 0, emptyList())
                }
            }
        }
    }

    suspend fun clearConversation(conversationId: Long) = mutex.withLock {
        withContext(Dispatchers.IO) {
            RuntimeCleaner.deleteTreeNoFollow(convDir(conversationId))
            _latestCheckpoints.value = _latestCheckpoints.value - conversationId
            _checkpointsByConversation.value = _checkpointsByConversation.value - conversationId
        }
    }

    private fun rollbackToTurnLocked(
        conversationId: Long,
        targetTurnId: String,
        resolveWorkspaceDir: (workspaceId: String) -> File,
    ): RollbackSummary {
        val turnsNewestFirst = loadAllTurns(conversationId)
        val targetIndex = turnsNewestFirst.indexOfFirst { it.turnId == targetTurnId }
        if (targetIndex < 0) throw IllegalStateException("未找到指定的检查点：$targetTurnId")

        // Roll back newest -> target strictly in reverse chronological order.
        val finalFileOutcomes = LinkedHashMap<Pair<String, String>, Boolean>()
        try {
            for (turn in turnsNewestFirst.subList(0, targetIndex + 1)) {
                validatePathSegment(turn.turnId, "turnId")
                val turnDir = File(convDir(conversationId), turn.turnId)
                for (entry in turn.entries.reversed()) {
                    applySingleEntry(turnDir, entry, resolveWorkspaceDir)?.let { flag ->
                        finalFileOutcomes[entry.workspaceId to entry.relativePath] = flag
                    }
                }
                RuntimeCleaner.deleteTreeNoFollow(turnDir)
            }
        } finally {
            refreshConversationLocked(conversationId)
        }
        return RollbackSummary(
            restoredCount = finalFileOutcomes.values.count { it },
            deletedNewCount = finalFileOutcomes.values.count { !it },
            affectedPaths = finalFileOutcomes.keys.map { it.second }.distinct(),
        )
    }

    /** Applies one snapshot entry to disk: `true` restored, `false` deleted newly created file, `null` no-op. */
    private fun applySingleEntry(
        turnDir: File,
        entry: FileSnapshotEntry,
        resolveWorkspaceDir: (workspaceId: String) -> File,
    ): Boolean? {
        val wsRoot = resolveWorkspaceDir(entry.workspaceId)
        val target = resolveSafeTarget(wsRoot, entry.relativePath)
        val targetPath = target.toPath()
        if (Files.isSymbolicLink(targetPath)) {
            throw SecurityException("拒绝通过符号链接执行检查点回滚：${entry.relativePath}")
        }
        return if (entry.existedBefore) {
            validatePathSegment(entry.backupFileName, "backupFileName")
            val backup = File(turnDir, entry.backupFileName)
            if (!PathConfinement.isNonSymlinkChild(backup, turnDir)) {
                throw SecurityException("非法的备份文件路径：${entry.backupFileName}")
            }
            if (!backup.isFile) return null
            if (target.isDirectory) throw IllegalStateException("回滚目标路径已成为目录：${entry.relativePath}")
            target.parentFile?.let { parent ->
                try {
                    PathConfinement.createDirectoriesConfined(wsRoot, parent.toPath(), allowSymlinks = false)
                } catch (e: IOException) {
                    throw SecurityException("检查点回滚路径包含符号链接或越界：${entry.relativePath}", e)
                }
            }
            if (Files.isSymbolicLink(targetPath)) {
                throw SecurityException("拒绝通过符号链接执行检查点回滚：${entry.relativePath}")
            }
            backup.copyTo(target, overwrite = true)
            true
        } else {
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) && !target.isDirectory) {
                target.delete()
                false
            } else {
                null
            }
        }
    }

    private fun resolveSafeTarget(wsRoot: File, relativePath: String): File {
        if (relativePath.isBlank() || relativePath.startsWith("/") || relativePath.contains('\\') || relativePath.contains('\u0000')) {
            throw SecurityException("非法的检查点文件路径：$relativePath")
        }
        wsRoot.mkdirs()
        val resolved = when (
            val res = PathConfinement.resolveCanonicalLeftToRight(wsRoot, relativePath, allowSymlinks = false)
        ) {
            is PathConfinement.ResolveResult.Confined -> res.canonicalPath
            is PathConfinement.ResolveResult.Escaped ->
                throw SecurityException("非法的检查点文件路径：$relativePath（${res.reason}）")
        }
        if (resolved == wsRoot.canonicalFile.toPath()) {
            throw SecurityException("非法的检查点文件路径：$relativePath")
        }
        return resolved.toFile()
    }

    private fun validatePathSegment(segment: String, label: String) {
        if (segment.isBlank() || segment == "." || segment == ".." ||
            segment.contains('/') || segment.contains('\\') || segment.contains('\u0000')
        ) {
            throw SecurityException("非法的检查点 $label：$segment")
        }
    }

    private fun refreshConversationLocked(conversationId: Long) {
        val turns = loadAllTurns(conversationId)
        _checkpointsByConversation.value = _checkpointsByConversation.value + (conversationId to turns)
        _latestCheckpoints.value = _latestCheckpoints.value + (conversationId to turns.firstOrNull())
    }

    private fun convDir(conversationId: Long): File = File(rootDir, conversationId.toString())

    private fun loadAllTurns(conversationId: Long): List<TurnCheckpoint> {
        val dir = convDir(conversationId)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { loadManifest(File(it, MANIFEST_NAME)) }
            ?.filter { it.entries.isNotEmpty() }
            ?.sortedWith(compareByDescending<TurnCheckpoint> { it.createdAt }.thenByDescending { it.turnId })
            ?.take(MAX_TURNS_PER_CONVERSATION)
            .orEmpty()
    }

    private fun pruneOldTurns(conversationId: Long) {
        val dir = convDir(conversationId)
        val turns = dir.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { d -> loadManifest(File(d, MANIFEST_NAME))?.let { d to it } }
            ?.sortedWith(compareByDescending<Pair<File, TurnCheckpoint>> { it.second.createdAt }.thenByDescending { it.second.turnId })
            ?: return
        turns.drop(MAX_TURNS_PER_CONVERSATION).forEach { (oldDir, _) -> RuntimeCleaner.deleteTreeNoFollow(oldDir) }
    }

    private fun loadManifest(file: File): TurnCheckpoint? {
        if (!file.isFile) return null
        return SafeFileIo.safeRunCatching { json.decodeFromString<TurnCheckpoint>(file.readText()) }.getOrNull()
    }

    private fun consumeTurnLabel(turnId: String): String = synchronized(pendingLabelsLock) {
        pendingTurnLabels.remove(turnId).orEmpty()
    }

    companion object {
        private const val MANIFEST_NAME = "manifest.json"
        private const val MAX_TURNS_PER_CONVERSATION = 20
        private const val MAX_LABEL_CHARS = 48
        private const val MAX_PENDING_LABELS = 64

        internal fun normalizeLabel(raw: String): String =
            raw.replace('\r', ' ').replace('\n', ' ').replace(WHITESPACE_REGEX, " ").trim().take(MAX_LABEL_CHARS)

        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}
