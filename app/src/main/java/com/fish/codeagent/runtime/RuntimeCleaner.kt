package com.fish.codeagent.runtime

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.util.EnumSet

/**
 * Deletes and measures rootfs directories strictly without following symlinks,
 * preventing accidental traversal into host paths like /usr or /proc.
 */
object RuntimeCleaner {
    private val OWNER_RWX = setOf(
        PosixFilePermission.OWNER_READ,
        PosixFilePermission.OWNER_WRITE,
        PosixFilePermission.OWNER_EXECUTE,
    )

    fun deleteTreeNoFollow(target: File) {
        if (!existsNoFollow(target)) return
        val rootPath = target.toPath()
        // Pass 1 repairs unreadable/read-only dirs via visitFileFailed; pass 2 cleans up remaining entries.
        repeat(2) {
            if (!existsNoFollow(target)) return
            walkAndDeletePass(rootPath)
        }
    }

    private fun walkAndDeletePass(rootPath: Path) {
        Files.walkFileTree(rootPath, EnumSet.noneOf(FileVisitOption::class.java), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                makeWritableIfPossible(dir)
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                runCatching { Files.deleteIfExists(file) }.onFailure {
                    file.parent?.let(::makeWritableIfPossible)
                    runCatching { Files.deleteIfExists(file) }
                }
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                file.parent?.let(::makeWritableIfPossible)
                makeWritableIfPossible(file)
                runCatching { Files.deleteIfExists(file) }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                if (exc != null) makeWritableIfPossible(dir)
                runCatching { Files.deleteIfExists(dir) }
                return FileVisitResult.CONTINUE
            }
        })
    }

    fun computeDirectorySizeNoFollow(target: File): Long {
        if (!existsNoFollow(target)) return 0L
        var total = 0L
        Files.walkFileTree(target.toPath(), EnumSet.noneOf(FileVisitOption::class.java), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile) total += attrs.size()
                return FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
        })
        return total
    }

    private fun existsNoFollow(file: File): Boolean = Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun makeWritableIfPossible(dir: Path) {
        runCatching {
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return
            val perms = Files.getPosixFilePermissions(dir, LinkOption.NOFOLLOW_LINKS).toMutableSet()
            perms.addAll(OWNER_RWX)
            if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) Files.setPosixFilePermissions(dir, perms)
        }
    }
}
