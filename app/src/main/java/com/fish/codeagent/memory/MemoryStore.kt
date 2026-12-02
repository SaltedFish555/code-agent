package com.fish.codeagent.memory

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.file.Files

class MemoryStore(private val appFilesDir: File) {
    private val ioLock = Any()

    fun globalDir(): File = File(appFilesDir, GLOBAL_REL_DIR)

    fun projectDir(workspaceHostDir: File): File = File(workspaceHostDir, PROJECT_REL_DIR)

    fun indexFile(scope: MemoryScope, workspaceHostDir: File? = null): File? = when (scope) {
        MemoryScope.GLOBAL -> File(globalDir(), INDEX_FILE_NAME)
        MemoryScope.PROJECT -> workspaceHostDir?.let { File(projectDir(it), INDEX_FILE_NAME) }
    }

    fun readIndex(scope: MemoryScope, workspaceHostDir: File? = null): String = synchronized(ioLock) {
        val dir = resolveConfinedScopeDir(scope, workspaceHostDir, createIfMissing = false) ?: return@synchronized ""
        val file = File(dir, INDEX_FILE_NAME)
        if (!file.isFile || !PathConfinement.isNonSymlinkChild(file, dir.canonicalFile)) return@synchronized ""
        SafeFileIo.safeRunCatching { SafeFileIo.readTextBounded(file, MAX_MEMORY_FILE_BYTES) }.getOrDefault("")
    }

    fun save(
        name: String,
        description: String,
        type: MemoryType,
        scope: MemoryScope,
        content: String,
        workspaceHostDir: File? = null,
        existingId: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): MemoryEntry = synchronized(ioLock) {
        val cleanName = MemoryFrontmatterCodec.collapseSingleLine(name)
        require(cleanName.isNotEmpty()) { "Memory name must not be blank." }
        val cleanContent = content.replace("\r\n", "\n").trim()
        require(cleanContent.isNotEmpty()) { "Memory content must not be blank." }
        val cleanDesc = MemoryFrontmatterCodec.collapseSingleLine(description)
            .ifEmpty { MemoryFrontmatterCodec.deriveDescription(cleanContent) }

        val targetDir = resolveConfinedScopeDir(scope, workspaceHostDir, createIfMissing = true)
            ?: throw IllegalArgumentException(
                if (scope == MemoryScope.PROJECT && workspaceHostDir == null) "Project memory requires an active workspace directory."
                else "Memory directory escapes allowed root.",
            )

        val existing = existingId?.takeIf { it.isNotBlank() }?.let { findEntryLocked(it, workspaceHostDir, scope = null) }
        val baseSlug = MemoryFrontmatterCodec.toSafeSlug(cleanName, type)
        val fileName = resolveNonCollidingFileName(targetDir, baseSlug, cleanName, scope, existing)
        val targetFile = resolveSafeMemoryFile(targetDir, fileName)
        if (Files.isSymbolicLink(targetFile.toPath())) throw SecurityException("Refusing to write through symbolic link: $fileName")

        val entry = MemoryEntry(
            id = MemoryFrontmatterCodec.buildId(scope, fileName),
            name = cleanName,
            description = cleanDesc,
            type = type,
            scope = scope,
            content = cleanContent,
            updatedAt = nowMs,
            fileName = fileName,
        )
        SafeFileIo.writeTextAtomically(targetFile, MemoryFrontmatterCodec.formatMarkdown(entry))
        targetFile.setLastModified(nowMs)

        if (existing != null && (existing.scope != scope || !existing.fileName.equals(fileName, ignoreCase = true))) {
            val oldDir = resolveConfinedScopeDir(existing.scope, workspaceHostDir, createIfMissing = false)
            if (oldDir != null && oldDir.isDirectory) {
                val oldFile = SafeFileIo.safeRunCatching { resolveSafeMemoryFile(oldDir, existing.fileName) }.getOrNull()
                if (oldFile != null && oldFile.isFile && !Files.isSymbolicLink(oldFile.toPath())) oldFile.delete()
                if (existing.scope != scope) syncIndexLocked(oldDir, existing.scope)
            }
        }
        syncIndexLocked(targetDir, scope)
        entry
    }

    fun list(workspaceHostDir: File? = null, scope: MemoryScope? = null, type: MemoryType? = null): List<MemoryEntry> =
        synchronized(ioLock) {
            loadEntriesLocked(workspaceHostDir, scope, type)
                .sortedWith(compareByDescending<MemoryEntry> { it.updatedAt }.thenBy { it.name.lowercase() })
        }

    fun get(idOrName: String, workspaceHostDir: File? = null, scope: MemoryScope? = null): MemoryEntry? =
        synchronized(ioLock) { findEntryLocked(idOrName, workspaceHostDir, scope) }

    fun search(
        query: String,
        workspaceHostDir: File? = null,
        scope: MemoryScope? = null,
        type: MemoryType? = null,
        limit: Int = 10,
    ): List<MemoryEntry> = synchronized(ioLock) {
        val boundedLimit = limit.coerceIn(1, 50)
        val candidates = loadEntriesLocked(workspaceHostDir, scope, type)
        if (candidates.isEmpty()) return@synchronized emptyList()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@synchronized candidates.sortedWith(MemoryPromptAndSearch.promptPriorityComparator()).take(boundedLimit)
        }
        val normalizedQuery = trimmed.lowercase()
        val tokens = MemoryPromptAndSearch.tokenizeQuery(normalizedQuery)
        val hasWorkspace = workspaceHostDir != null
        candidates.mapNotNull { entry ->
            val kwScore = MemoryPromptAndSearch.computeKeywordScore(entry, normalizedQuery, tokens)
            if (kwScore <= 0) return@mapNotNull null
            val typeBoost = when (entry.type) {
                MemoryType.FEEDBACK -> 8
                MemoryType.USER -> 6
                MemoryType.PROJECT -> 5
                MemoryType.REFERENCE -> 2
            }
            entry to (kwScore + typeBoost + if (hasWorkspace && entry.scope == MemoryScope.PROJECT) 4 else 0)
        }.sortedWith(
            compareByDescending<Pair<MemoryEntry, Int>> { it.second }
                .thenByDescending { it.first.updatedAt }
                .thenBy { it.first.name.lowercase() },
        ).take(boundedLimit).map { it.first }
    }

    fun delete(idOrFileName: String, workspaceHostDir: File? = null, scope: MemoryScope? = null): Boolean =
        synchronized(ioLock) {
            val target = findEntryLocked(idOrFileName, workspaceHostDir, scope) ?: return@synchronized false
            val dir = resolveConfinedScopeDir(target.scope, workspaceHostDir, createIfMissing = false) ?: return@synchronized false
            if (!dir.isDirectory) return@synchronized false
            val file = SafeFileIo.safeRunCatching { resolveSafeMemoryFile(dir, target.fileName) }.getOrNull() ?: return@synchronized false
            if (!file.isFile || Files.isSymbolicLink(file.toPath())) return@synchronized false
            file.delete().also { if (it) syncIndexLocked(dir, target.scope) }
        }

    fun buildPromptBlock(workspaceHostDir: File? = null, maxBytes: Int = DEFAULT_PROMPT_MAX_BYTES): String =
        synchronized(ioLock) { MemoryPromptAndSearch.buildPromptBlock(loadEntriesLocked(workspaceHostDir, null, null), maxBytes) }

    private fun resolveNonCollidingFileName(
        targetDir: File,
        baseSlug: String,
        cleanName: String,
        scope: MemoryScope,
        existing: MemoryEntry?,
    ): String {
        val primary = "$baseSlug.md"
        val primaryFile = File(targetDir, primary)
        if (!primaryFile.exists() || Files.isSymbolicLink(primaryFile.toPath())) return primary
        if (existing != null && existing.scope == scope && existing.fileName.equals(primary, ignoreCase = true)) return primary
        val occupant = SafeFileIo.safeRunCatching {
            MemoryFrontmatterCodec.parseMarkdown(
                SafeFileIo.readTextBounded(primaryFile, MAX_MEMORY_FILE_BYTES),
                primaryFile.name, scope, primaryFile.lastModified(),
            )
        }.getOrNull()
        if (occupant == null || occupant.name.equals(cleanName, ignoreCase = true)) return primary
        return "${baseSlug.take(47).trimEnd('-', '_')}-${MemoryFrontmatterCodec.shortHash(cleanName.lowercase())}.md"
    }

    private fun resolveConfinedScopeDir(scope: MemoryScope, workspaceHostDir: File?, createIfMissing: Boolean): File? {
        val (dir, root) = when (scope) {
            MemoryScope.GLOBAL -> {
                if (createIfMissing) {
                    if (Files.isSymbolicLink(appFilesDir.toPath())) return null
                    appFilesDir.mkdirs()
                }
                globalDir() to appFilesDir
            }
            MemoryScope.PROJECT -> {
                val ws = workspaceHostDir ?: return null
                projectDir(ws) to ws
            }
        }
        if (!PathConfinement.isConfinedWithin(dir, root)) return null
        if (createIfMissing) {
            dir.mkdirs()
            if (!PathConfinement.isConfinedWithin(dir, root)) return null
        }
        return dir
    }

    private fun loadEntriesLocked(workspaceHostDir: File?, scope: MemoryScope?, type: MemoryType?): List<MemoryEntry> {
        val result = mutableListOf<MemoryEntry>()
        if (scope == null || scope == MemoryScope.GLOBAL) {
            resolveConfinedScopeDir(MemoryScope.GLOBAL, workspaceHostDir, false)?.let { result += readDirEntries(it, MemoryScope.GLOBAL) }
        }
        if (workspaceHostDir != null && (scope == null || scope == MemoryScope.PROJECT)) {
            resolveConfinedScopeDir(MemoryScope.PROJECT, workspaceHostDir, false)?.let { result += readDirEntries(it, MemoryScope.PROJECT) }
        }
        return if (type == null) result else result.filter { it.type == type }
    }

    private fun readDirEntries(dir: File, scope: MemoryScope): List<MemoryEntry> {
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return emptyList()
        val canonicalDir = SafeFileIo.safeRunCatching { dir.canonicalFile }.getOrNull() ?: return emptyList()
        return dir.listFiles().orEmpty().mapNotNull { file ->
            if (!file.isFile || !file.name.endsWith(".md", ignoreCase = true) ||
                file.name.equals(INDEX_FILE_NAME, ignoreCase = true) ||
                !PathConfinement.isNonSymlinkChild(file, canonicalDir)
            ) return@mapNotNull null
            val raw = SafeFileIo.safeRunCatching { SafeFileIo.readTextBounded(file, MAX_MEMORY_FILE_BYTES) }.getOrNull()
                ?: return@mapNotNull null
            MemoryFrontmatterCodec.parseMarkdown(raw, file.name, scope, file.lastModified())
        }
    }

    private fun findEntryLocked(idOrName: String, workspaceHostDir: File?, scope: MemoryScope?): MemoryEntry? {
        val trimmed = idOrName.trim().ifEmpty { return null }
        val prefixScope = MemoryScope.fromId(trimmed.substringBefore(':', ""))
        val effectiveScope = scope ?: prefixScope
        val bareKey = if (prefixScope != null) trimmed.substringAfter(':').trim() else trimmed
        val bareSlug = MemoryFrontmatterCodec.stripMdExtension(bareKey)
        val entries = loadEntriesLocked(workspaceHostDir, effectiveScope, type = null)
        return entries.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
            ?: entries.firstOrNull { it.fileName.equals(bareKey, ignoreCase = true) }
            ?: entries.firstOrNull { MemoryFrontmatterCodec.stripMdExtension(it.fileName).equals(bareSlug, ignoreCase = true) }
            ?: entries.firstOrNull { it.name.equals(bareKey, ignoreCase = true) }
    }

    private fun syncIndexLocked(dir: File, scope: MemoryScope) {
        dir.mkdirs()
        val indexTarget = File(dir, INDEX_FILE_NAME)
        if (Files.isSymbolicLink(indexTarget.toPath())) throw SecurityException("Refusing to write MEMORY.md through symbolic link.")
        val entries = readDirEntries(dir, scope).sortedWith(MemoryPromptAndSearch.promptPriorityComparator())
        val indexText = buildString {
            appendLine("# Persistent Memory Index")
            appendLine()
            if (entries.isEmpty()) {
                appendLine("_No memories stored yet._")
            } else {
                entries.take(MAX_INDEX_ENTRIES).forEach {
                    appendLine("- [${it.name}](${it.fileName}) — (${it.type.id}) ${it.description}")
                }
                if (entries.size > MAX_INDEX_ENTRIES) {
                    appendLine()
                    appendLine("<!-- Truncated at $MAX_INDEX_ENTRIES entries; ${entries.size - MAX_INDEX_ENTRIES} more stored on disk -->")
                }
            }
        }
        SafeFileIo.writeTextAtomically(indexTarget, indexText)
    }

    private fun resolveSafeMemoryFile(dir: File, fileName: String): File {
        require(fileName.endsWith(".md", ignoreCase = true)) { "Memory file must end with .md" }
        require(!fileName.equals(INDEX_FILE_NAME, ignoreCase = true)) { "MEMORY.md is managed automatically." }
        require('/' !in fileName && '\\' !in fileName && ".." !in fileName && '\u0000' !in fileName) { "Invalid memory filename: $fileName" }
        val target = File(dir, fileName)
        require(target.canonicalFile.parentFile == dir.canonicalFile) { "Memory path escapes isolated memory directory." }
        return target
    }

    companion object {
        const val INDEX_FILE_NAME = "MEMORY.md"
        const val GLOBAL_REL_DIR = "memories/global"
        const val PROJECT_REL_DIR = ".codeagent/memory"
        const val DEFAULT_PROMPT_MAX_BYTES = 4 * 1024
        private const val MAX_MEMORY_FILE_BYTES = 128 * 1024
        private const val MAX_INDEX_ENTRIES = 200
    }
}
