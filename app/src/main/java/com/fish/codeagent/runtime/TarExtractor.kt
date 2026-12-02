package com.fish.codeagent.runtime

import com.fish.codeagent.common.PathConfinement
import kotlinx.coroutines.CancellationException
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission

interface PosixFileOps {
    fun symlink(linkPath: File, target: String)
    fun chmod(path: File, mode: Int)
}

object DefaultPosixFileOps : PosixFileOps {
    private val MODE_PERM_BITS = listOf(
        0b100_000_000 to PosixFilePermission.OWNER_READ,
        0b010_000_000 to PosixFilePermission.OWNER_WRITE,
        0b001_000_000 to PosixFilePermission.OWNER_EXECUTE,
        0b000_100_000 to PosixFilePermission.GROUP_READ,
        0b000_010_000 to PosixFilePermission.GROUP_WRITE,
        0b000_001_000 to PosixFilePermission.GROUP_EXECUTE,
        0b000_000_100 to PosixFilePermission.OTHERS_READ,
        0b000_000_010 to PosixFilePermission.OTHERS_WRITE,
        0b000_000_001 to PosixFilePermission.OTHERS_EXECUTE,
    )

    override fun symlink(linkPath: File, target: String) {
        try {
            android.system.Os.symlink(target, linkPath.path)
        } catch (_: Throwable) {
            Files.createSymbolicLink(linkPath.toPath(), Paths.get(target))
        }
    }

    override fun chmod(path: File, mode: Int) {
        val masked = mode and 0x0FFF
        if (masked == 0) return
        try {
            android.system.Os.chmod(path.path, masked)
        } catch (_: Throwable) {
            runCatching {
                val perms = MODE_PERM_BITS.mapNotNullTo(mutableSetOf()) { (bit, perm) ->
                    perm.takeIf { (masked and bit) != 0 }
                }
                Files.setPosixFilePermissions(path.toPath(), perms)
            }
        }
    }
}

class TarExtractor(
    private val posix: PosixFileOps = DefaultPosixFileOps,
) {
    fun extract(
        rawStream: InputStream,
        destDir: File,
        totalCompressedBytes: Long = -1L,
        maxTotalExtractedBytes: Long = DEFAULT_MAX_EXTRACTED_BYTES,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        isCancelled: () -> Boolean = { Thread.currentThread().isInterrupted },
        onProgress: (entries: Int, bytesRead: Long, totalBytes: Long) -> Unit = { _, _, _ -> },
    ): Int {
        destDir.mkdirs()
        val destCanonicalFile = destDir.canonicalFile
        val destCanonicalPath = destCanonicalFile.toPath()
        val counting = CountingInputStream(rawStream)
        val buffered = BufferedInputStream(counting, 64 * 1024)
        val tarStream = TarArchiveInputStream(wrapDecompressor(buffered))

        var stripFirstComponent: Boolean? = null
        var extractedCount = 0
        var totalExtractedBytes = 0L
        val deferredDirModes = mutableListOf<Pair<File, Int>>()
        val deferredHardLinks = mutableListOf<Triple<File, String, Int>>()
        val buffer = ByteArray(64 * 1024)

        tarStream.use { tar ->
            while (true) {
                checkNotCancelled(isCancelled)
                val entry = tar.nextEntry ?: break
                if (entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO) continue

                val rawName = normalizeRawName(entry.name)
                if (rawName.isEmpty()) continue
                if (stripFirstComponent == null) {
                    val firstSegment = rawName.substringBefore('/')
                    stripFirstComponent = firstSegment.isNotEmpty() && firstSegment !in FHS_ROOT_DIRS
                }
                val relativeName = if (stripFirstComponent == true) {
                    val slashIdx = rawName.indexOf('/')
                    if (slashIdx < 0) continue else rawName.substring(slashIdx + 1)
                } else {
                    rawName
                }
                if (relativeName.isEmpty()) continue
                if (extractedCount >= maxEntries) {
                    throw IOException("Tar archive exceeds maximum entry count ($maxEntries)")
                }

                val outFile = resolveSafeChild(destCanonicalPath, relativeName)
                var handled = false
                when {
                    entry.isDirectory -> {
                        if (Files.isSymbolicLink(outFile.toPath())) {
                            requireConfinedPath(destCanonicalFile, outFile.toPath(), followLeafSymlink = true)
                        } else {
                            PathConfinement.createDirectoriesConfined(
                                rootDir = destCanonicalFile,
                                targetDir = outFile.toPath(),
                                allowSymlinks = true,
                                allowAbsoluteSymlinks = false,
                            )
                            deferredDirModes += outFile to entry.mode
                        }
                        handled = true
                    }
                    entry.isSymbolicLink -> {
                        ensureParentDir(destCanonicalFile, outFile)
                        deleteIfExistsNoFollow(outFile)
                        posix.symlink(outFile, entry.linkName)
                        handled = true
                    }
                    entry.isLink -> {
                        val rawLink = normalizeRawName(entry.linkName)
                        val relTarget = if (stripFirstComponent == true && rawLink.contains('/')) {
                            rawLink.substringAfter('/')
                        } else {
                            rawLink
                        }
                        deferredHardLinks += Triple(outFile, relTarget, entry.mode)
                        handled = true
                    }
                    entry.isFile -> {
                        ensureParentDir(destCanonicalFile, outFile)
                        deleteIfExistsNoFollow(outFile)
                        outFile.outputStream().use { out ->
                            while (true) {
                                checkNotCancelled(isCancelled)
                                val read = tar.read(buffer)
                                if (read <= 0) break
                                totalExtractedBytes += read
                                if (totalExtractedBytes > maxTotalExtractedBytes) {
                                    throw IOException("Tar archive exceeds maximum extracted size ($maxTotalExtractedBytes bytes)")
                                }
                                out.write(buffer, 0, read)
                            }
                        }
                        posix.chmod(outFile, entry.mode)
                        handled = true
                    }
                }

                if (handled) {
                    extractedCount++
                    if (extractedCount % 200 == 0) {
                        onProgress(extractedCount, counting.bytesRead, totalCompressedBytes)
                    }
                }
            }
        }

        // Emulate hard links via file copy since Android SELinux blocks link(2) in app data.
        for ((destFile, relTarget, mode) in deferredHardLinks) {
            checkNotCancelled(isCancelled)
            val targetFile = resolveSafeChild(destCanonicalPath, relTarget)
            requireConfinedPath(destCanonicalFile, targetFile.toPath(), followLeafSymlink = false)
            requireConfinedPath(destCanonicalFile, destFile.toPath(), followLeafSymlink = false)

            val targetPath = targetFile.toPath()
            if (Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isSymbolicLink(targetPath) &&
                Files.isRegularFile(targetPath, LinkOption.NOFOLLOW_LINKS)
            ) {
                verifyRealPathInsideDest(destCanonicalPath, targetPath)
                totalExtractedBytes += Files.size(targetPath)
                if (totalExtractedBytes > maxTotalExtractedBytes) {
                    throw IOException("Tar archive exceeds maximum extracted size ($maxTotalExtractedBytes bytes)")
                }
                ensureParentDir(destCanonicalFile, destFile)
                deleteIfExistsNoFollow(destFile)
                targetFile.copyTo(destFile, overwrite = true)
                posix.chmod(destFile, if (mode != 0) mode else 0b110_100_100)
            }
        }

        // Apply directory modes deepest-first so read-only dirs don't block extraction.
        deferredDirModes.sortedByDescending { it.first.path.length }.forEach { (dir, mode) ->
            checkNotCancelled(isCancelled)
            val dirPath = dir.toPath()
            if (Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(dirPath)) {
                verifyRealPathInsideDest(destCanonicalPath, dirPath)
                posix.chmod(dir, mode or 0b111_000_000) // Keep owner rwx for future updates/cleanup
            }
        }

        onProgress(extractedCount, counting.bytesRead, totalCompressedBytes)
        return extractedCount
    }

    private fun checkNotCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancellationException("Tar extraction cancelled")
    }

    private fun wrapDecompressor(buffered: BufferedInputStream): InputStream {
        buffered.mark(8)
        val header = ByteArray(6)
        val read = buffered.read(header)
        buffered.reset()
        return when {
            read >= 6 &&
                header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() && header[2] == 0x7A.toByte() &&
                header[3] == 0x58.toByte() && header[4] == 0x5A.toByte() && header[5] == 0x00.toByte() ->
                XZCompressorInputStream(buffered)
            read >= 2 && header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte() ->
                GzipCompressorInputStream(buffered)
            else -> buffered
        }
    }

    private fun normalizeRawName(name: String): String {
        var cleaned = name.trim()
        while (cleaned.startsWith("./")) cleaned = cleaned.removePrefix("./")
        while (cleaned.startsWith("/")) cleaned = cleaned.removePrefix("/")
        cleaned = cleaned.trimEnd('/')
        return if (cleaned == ".") "" else cleaned
    }

    private fun resolveSafeChild(destCanonicalPath: Path, relativePath: String): File {
        if (relativePath.indexOf('\u0000') >= 0) throw IOException("Tar entry contains NUL byte: $relativePath")
        if (relativePath.split('/').any { it == ".." }) {
            throw IOException("Tar entry contains path traversal: $relativePath")
        }
        val normalized = try {
            destCanonicalPath.resolve(relativePath).normalize()
        } catch (e: Exception) {
            throw IOException("Invalid tar entry path: $relativePath", e)
        }
        if (!normalized.startsWith(destCanonicalPath)) {
            throw IOException("Tar entry escapes destination directory: $relativePath")
        }
        return normalized.toFile()
    }

    private fun requireConfinedPath(destCanonicalFile: File, path: Path, followLeafSymlink: Boolean): Path =
        when (
            val res = PathConfinement.resolveCanonicalLeftToRight(
                rootDir = destCanonicalFile,
                candidate = path,
                allowSymlinks = true,
                allowAbsoluteSymlinks = false,
                followLeafSymlink = followLeafSymlink,
            )
        ) {
            is PathConfinement.ResolveResult.Confined -> res.canonicalPath
            is PathConfinement.ResolveResult.Escaped ->
                throw IOException("Tar entry traverses symlink escaping destination: $path (${res.reason})")
        }

    private fun verifyRealPathInsideDest(destCanonicalPath: Path, path: Path) {
        val real = path.toRealPath()
        if (!real.startsWith(destCanonicalPath)) {
            throw IOException("Tar entry real path escapes destination: $path -> $real")
        }
    }

    private fun ensureParentDir(destCanonicalFile: File, file: File) {
        val parent = file.parentFile ?: return
        PathConfinement.createDirectoriesConfined(
            rootDir = destCanonicalFile,
            targetDir = parent.toPath(),
            allowSymlinks = true,
            allowAbsoluteSymlinks = false,
        )
    }

    private fun deleteIfExistsNoFollow(file: File) {
        val p = file.toPath()
        if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) RuntimeCleaner.deleteTreeNoFollow(file)
            else Files.delete(p)
        }
    }

    private class CountingInputStream(input: InputStream) : FilterInputStream(input) {
        @Volatile
        var bytesRead: Long = 0L
            private set

        override fun read(): Int = super.read().also { if (it != -1) bytesRead++ }

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) bytesRead += it }
    }

    companion object {
        const val DEFAULT_MAX_EXTRACTED_BYTES: Long = 4L * 1024 * 1024 * 1024 // 4 GiB
        const val DEFAULT_MAX_ENTRIES: Int = 250_000

        private val FHS_ROOT_DIRS = setOf(
            "bin", "boot", "dev", "etc", "home", "lib", "lib64",
            "media", "mnt", "opt", "proc", "root", "run", "sbin",
            "srv", "sys", "tmp", "usr", "var",
        )
    }
}
