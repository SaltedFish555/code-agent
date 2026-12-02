package com.fish.codeagent.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.util.UUID

/**
 * Shared Android API-26-safe bounded I/O, atomic file writes, shell quoting,
 * cancellation-safe execution, corrupt-file backup, and disabled-ID persistence helpers.
 */
object SafeFileIo {
    private const val READ_CHUNK_SIZE = 8 * 1024
    private const val DEFAULT_BINARY_PROBE_BYTES = 4096
    const val DEFAULT_MAX_BACKUP_BYTES = 1024 * 1024 // 1 MiB
    const val DEFAULT_MAX_DISABLED_JSON_BYTES = 128 * 1024 // 128 KiB

    private val DEFAULT_JSON = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val OWNER_ONLY_POSIX_PERMS: Set<PosixFilePermission> = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
    )

    data class BoundedLine(val text: String, val truncated: Boolean)

    /** API-26-safe bounded stream reader replacing API 33 `InputStream.readNBytes`. */
    fun readUpToBytes(input: InputStream, maxBytes: Int): ByteArray {
        if (maxBytes <= 0) return ByteArray(0)
        val cap = minOf(maxBytes, READ_CHUNK_SIZE)
        val out = ByteArrayOutputStream(cap)
        val buf = ByteArray(cap)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    fun readFileUpToBytes(file: File, maxBytes: Int): ByteArray =
        file.inputStream().use { readUpToBytes(it, maxBytes) }

    fun readTextBounded(file: File, maxBytes: Int): String =
        readFileUpToBytes(file, maxBytes).toString(Charsets.UTF_8)

    /**
     * Reads a non-symlink regular file confined within [allowedRoot] (when provided).
     * Returns `null` if missing, symlink, out of bounds, larger than [maxBytes], or unreadable.
     */
    fun readTextBoundedStrict(file: File, maxBytes: Int, allowedRoot: File? = null): String? {
        if (maxBytes <= 0) return null
        if (allowedRoot != null && !PathConfinement.isConfinedWithin(file, allowedRoot, allowSymlinks = false)) {
            return null
        }
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            return null
        }
        return safeRunCatching {
            val limit = if (maxBytes == Int.MAX_VALUE) Int.MAX_VALUE else maxBytes + 1
            val bytes = readFileUpToBytes(file, limit)
            if (maxBytes < Int.MAX_VALUE && bytes.size > maxBytes) null else bytes.toString(Charsets.UTF_8)
        }.getOrNull()
    }

    /**
     * Reads one line up to [maxChars] chars (handling LF and CRLF without blocking lookahead on
     * live streams). Returns `null` on EOF and throws [IOException] if the line exceeds [maxChars].
     */
    fun readLineBounded(
        reader: BufferedReader,
        maxChars: Int,
        overflowMessage: String = "Line exceeds maximum length ($maxChars chars)",
    ): String? {
        require(maxChars >= 0) { "maxChars must be >= 0" }
        val sb = StringBuilder(minOf(maxChars, 256))
        var sawAny = false
        var pendingCr = false
        while (true) {
            val code = reader.read()
            if (code == -1) {
                if (!sawAny) return null
                if (pendingCr) {
                    if (sb.length >= maxChars) throw IOException(overflowMessage)
                    sb.append('\r')
                }
                return sb.toString()
            }
            sawAny = true
            val ch = code.toChar()
            if (ch == '\n') return sb.toString()
            if (pendingCr) {
                if (sb.length >= maxChars) throw IOException(overflowMessage)
                sb.append('\r')
                pendingCr = false
            }
            if (ch == '\r') {
                pendingCr = true
            } else {
                if (sb.length >= maxChars) throw IOException(overflowMessage)
                sb.append(ch)
            }
        }
    }

    /** Reads one line keeping at most [maxChars] chars and discarding the tail cooperatively. */
    suspend fun readLineTruncated(reader: BufferedReader, maxChars: Int): BoundedLine? {
        require(maxChars >= 0) { "maxChars must be >= 0" }
        val sb = StringBuilder(minOf(maxChars, 256))
        var truncated = false
        var skipped = 0
        var readAny = false
        while (true) {
            val ch = reader.read()
            if (ch == -1) return if (readAny) BoundedLine(sb.toString(), truncated) else null
            readAny = true
            if (ch == '\n'.code) return BoundedLine(sb.toString(), truncated)
            if (ch == '\r'.code) {
                consumeOptionalLf(reader)
                return BoundedLine(sb.toString(), truncated)
            }
            if (sb.length < maxChars) {
                sb.append(ch.toChar())
            } else {
                truncated = true
                if ((++skipped and 0xFFFF) == 0) currentCoroutineContext().ensureActive()
            }
        }
    }

    fun isLikelyBinary(file: File, probeBytes: Int = DEFAULT_BINARY_PROBE_BYTES): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        return try {
            readFileUpToBytes(file, probeBytes).any { it == 0.toByte() }
        } catch (_: Exception) {
            true
        }
    }

    /**
     * Atomically writes [bytes] to [target] via UUID sibling temp file, `fd.sync()`, and
     * `ATOMIC_MOVE` with fallback. Rejects symlink targets; optionally preserves POSIX perms / `+x`
     * or enforces owner-only (`0600`).
     */
    fun writeBytesAtomically(
        target: File,
        bytes: ByteArray,
        ownerOnly: Boolean = false,
        preservePermissions: Boolean = true,
    ) {
        val absTarget = target.absoluteFile
        val targetPath = absTarget.toPath()
        require(!Files.isSymbolicLink(targetPath)) { "拒绝覆写符号链接：${absTarget.name}" }
        val parent = absTarget.parentFile ?: error("目标文件缺少父目录：${absTarget.path}")
        parent.mkdirs()

        val existsRegular = Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)
        val existingPosix = if (!ownerOnly && preservePermissions && existsRegular) {
            safeRunCatching { Files.getPosixFilePermissions(targetPath) }.getOrNull()
        } else {
            null
        }
        val wasExecutable = !ownerOnly && preservePermissions && existingPosix == null &&
            existsRegular && absTarget.canExecute()

        val suffix = UUID.randomUUID().toString().replace("-", "").take(12)
        val tmp = File(parent, ".${absTarget.name}.$suffix.tmp")
        val tmpPath = tmp.toPath()
        try {
            if (ownerOnly) {
                if (!tmp.createNewFile()) error("无法创建临时文件：${tmp.name}")
                applyOwnerOnlyPermissions(tmp)
            }
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                safeRunCatching { fos.fd.sync() }
            }
            when {
                ownerOnly -> applyOwnerOnlyPermissions(tmp)
                existingPosix != null -> safeRunCatching { Files.setPosixFilePermissions(tmpPath, existingPosix) }
                wasExecutable -> safeRunCatching { tmp.setExecutable(true, false) }
            }
            require(!Files.isSymbolicLink(targetPath)) { "拒绝覆写符号链接：${absTarget.name}" }
            try {
                Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: UnsupportedOperationException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (Files.exists(tmpPath, LinkOption.NOFOLLOW_LINKS)) {
                safeRunCatching { Files.deleteIfExists(tmpPath) }
            }
        }
    }

    fun writeTextAtomically(
        target: File,
        content: String,
        ownerOnly: Boolean = false,
        preservePermissions: Boolean = true,
    ) = writeBytesAtomically(target, content.toByteArray(Charsets.UTF_8), ownerOnly, preservePermissions)

    fun writeOwnerOnlyText(target: File, content: String) =
        writeBytesAtomically(target, content.toByteArray(Charsets.UTF_8), ownerOnly = true, preservePermissions = false)

    /** Cancellation-safe equivalent of `runCatching`: rethrows [CancellationException] and fatal [Error]s. */
    inline fun <T> safeRunCatching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    fun shellQuote(raw: String): String {
        require(!raw.contains('\u0000')) { "参数包含非法空字符" }
        return "'${raw.replace("'", "'\\''")}'"
    }

    /** Atomically backs up a non-empty, non-symlink regular file to `<name>.bak` before overwrite. */
    fun backupCorruptFile(
        file: File,
        allowedRoot: File? = null,
        maxBytes: Int = DEFAULT_MAX_BACKUP_BYTES,
    ): File? {
        val absFile = file.absoluteFile
        val parent = absFile.parentFile ?: return null
        val backup = File(parent, "${absFile.name}.bak")
        if (Files.isSymbolicLink(backup.toPath())) return null
        if (allowedRoot != null && !PathConfinement.isConfinedWithin(backup, allowedRoot, allowSymlinks = false)) {
            return null
        }
        val raw = readTextBoundedStrict(absFile, maxBytes, allowedRoot)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return safeRunCatching {
            writeTextAtomically(backup, raw, ownerOnly = false, preservePermissions = false)
            backup
        }.getOrNull()
    }

    fun readDisabledIdSet(
        file: File,
        json: Json = DEFAULT_JSON,
        stripLeadingSlash: Boolean = false,
        lowercase: Boolean = true,
        allowedRoot: File? = null,
    ): Set<String> {
        val raw = readTextBoundedStrict(file, DEFAULT_MAX_DISABLED_JSON_BYTES, allowedRoot) ?: return emptySet()
        return safeRunCatching {
            json.decodeFromString(DisabledIdSetPayload.serializer(), raw).disabled
                .map { rawId ->
                    val cleaned = rawId.trim().let { if (stripLeadingSlash) it.removePrefix("/") else it }
                    if (lowercase) cleaned.lowercase() else cleaned
                }
                .filter { it.isNotEmpty() }
                .toSet()
        }.getOrDefault(emptySet())
    }

    fun writeDisabledIdSet(file: File, ids: Set<String>, json: Json = DEFAULT_JSON, allowedRoot: File? = null) {
        if (allowedRoot != null) {
            require(PathConfinement.isConfinedWithin(file, allowedRoot, allowSymlinks = false)) {
                "拒绝写入越界或符号链接状态文件：${file.name}"
            }
        }
        val encoded = json.encodeToString(DisabledIdSetPayload.serializer(), DisabledIdSetPayload(ids.sorted())) + "\n"
        writeTextAtomically(file, encoded, ownerOnly = false, preservePermissions = false)
    }

    fun readWorkspaceDisabledIdMap(
        file: File,
        allowedRoot: File? = null,
        json: Json = DEFAULT_JSON,
    ): Map<String, Set<String>> {
        val raw = readTextBoundedStrict(file, DEFAULT_MAX_DISABLED_JSON_BYTES, allowedRoot)?.trim().orEmpty()
        if (raw.isEmpty()) return emptyMap()
        return safeRunCatching {
            json.decodeFromString(WorkspaceDisabledIdsPayload.serializer(), raw)
                .disabledByWorkspace
                .mapValues { (_, list) -> list.map { it.trim() }.filter { it.isNotEmpty() }.toSet() }
        }.getOrDefault(emptyMap())
    }

    fun writeWorkspaceDisabledIdMap(
        file: File,
        disabledByWorkspace: Map<String, Set<String>>,
        allowedRoot: File? = null,
        json: Json = DEFAULT_JSON,
    ) {
        if (allowedRoot != null) {
            require(PathConfinement.isConfinedWithin(file, allowedRoot, allowSymlinks = false)) {
                "拒绝写入越界或符号链接状态文件：${file.name}"
            }
        }
        val normalized = disabledByWorkspace.filterValues { it.isNotEmpty() }.mapValues { (_, s) -> s.sorted() }
        val payload = json.encodeToString(WorkspaceDisabledIdsPayload(version = 1, disabledByWorkspace = normalized))
        writeTextAtomically(file, payload, ownerOnly = false, preservePermissions = false)
    }

    fun canonicalWorkspaceKey(workspaceHostDir: File): String =
        safeRunCatching { workspaceHostDir.canonicalPath }.getOrDefault(workspaceHostDir.absolutePath)

    private fun consumeOptionalLf(reader: BufferedReader) {
        reader.mark(1)
        val next = reader.read()
        if (next != -1 && next != '\n'.code) reader.reset()
    }

    private fun applyOwnerOnlyPermissions(file: File) {
        val posixApplied = safeRunCatching { Files.setPosixFilePermissions(file.toPath(), OWNER_ONLY_POSIX_PERMS); true }.getOrDefault(false)
        if (!posixApplied) {
            file.setReadable(false, false); file.setWritable(false, false); file.setExecutable(false, false)
            file.setReadable(true, true); file.setWritable(true, true)
        }
    }

    @Serializable
    private data class DisabledIdSetPayload(val disabled: List<String> = emptyList())

    @Serializable
    private data class WorkspaceDisabledIdsPayload(val version: Int = 1, val disabledByWorkspace: Map<String, List<String>> = emptyMap())
}
