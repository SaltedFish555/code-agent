package com.fish.codeagent.common

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Unified POSIX left-to-right symlink-aware path resolver and confinement guard.
 * Expands intermediate symlinks strictly before evaluating `..` without premature lexical
 * `.normalize()` or `Path.relativize()`, covering existing paths, dangling symlink chains,
 * non-existent roots with symlink-ancestor checks, and confined directory creation.
 */
object PathConfinement {
    const val MAX_SYMLINK_HOPS = 40

    sealed class ResolveResult {
        data class Confined(val canonicalPath: Path) : ResolveResult()
        data class Escaped(val reason: String, val leafHint: String? = null) : ResolveResult()
    }

    fun resolveCanonicalLeftToRight(
        rootDir: File,
        relativePath: String,
        allowSymlinks: Boolean = true,
        allowAbsoluteSymlinks: Boolean = true,
        followLeafSymlink: Boolean = true,
        maxSymlinkHops: Int = MAX_SYMLINK_HOPS,
    ): ResolveResult {
        if (relativePath.contains('\u0000')) return ResolveResult.Escaped("路径包含非法空字符")
        val candidate = try {
            Paths.get(relativePath)
        } catch (_: Exception) {
            return ResolveResult.Escaped("路径格式非法：$relativePath")
        }
        return resolveCanonicalLeftToRight(
            rootDir, candidate, allowSymlinks, allowAbsoluteSymlinks, followLeafSymlink, maxSymlinkHops,
        )
    }

    fun resolveCanonicalLeftToRight(
        rootDir: File,
        candidate: Path,
        allowSymlinks: Boolean = true,
        allowAbsoluteSymlinks: Boolean = true,
        followLeafSymlink: Boolean = true,
        maxSymlinkHops: Int = MAX_SYMLINK_HOPS,
    ): ResolveResult {
        val rawRoot = rootDir.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(rawRoot)) return ResolveResult.Escaped("根目录本身为符号链接：$rawRoot")
        if (!Files.exists(rawRoot, LinkOption.NOFOLLOW_LINKS)) {
            return resolveWithinNonExistentRoot(rawRoot, candidate)
        }
        val rootCanonical = realPathOrNull(rawRoot)
            ?: return ResolveResult.Escaped("无法解析根目录真实路径：$rawRoot")
        if (hasDisallowedSymlinkAncestor(rawRoot.parent)) {
            return ResolveResult.Escaped("根目录祖先路径包含非系统符号链接：$rawRoot")
        }
        val relSegments = extractRelativeSegments(candidate, rootCanonical, rawRoot)
            ?: return ResolveResult.Escaped("目标路径未锚定在根目录内：$candidate", candidate.fileName?.toString())
        return walkSegmentsLeftToRight(
            rootCanonical, rawRoot, relSegments, allowSymlinks, allowAbsoluteSymlinks, followLeafSymlink, maxSymlinkHops,
        )
    }

    fun isConfinedWithin(
        candidate: File,
        allowedRoot: File,
        allowSymlinks: Boolean = true,
        allowAbsoluteSymlinks: Boolean = true,
    ): Boolean = resolveCanonicalLeftToRight(
        allowedRoot, candidate.toPath(), allowSymlinks, allowAbsoluteSymlinks, followLeafSymlink = true,
    ) is ResolveResult.Confined

    /** Creates [targetDir] strictly inside [rootDir], verifying every ancestor/symlink left-to-right. */
    fun createDirectoriesConfined(
        rootDir: File,
        targetDir: Path,
        allowSymlinks: Boolean = true,
        allowAbsoluteSymlinks: Boolean = false,
        maxSymlinkHops: Int = MAX_SYMLINK_HOPS,
    ): Path {
        val rawRoot = rootDir.toPath().toAbsolutePath().normalize()
        if (Files.isSymbolicLink(rawRoot) || hasDisallowedSymlinkAncestor(rawRoot.parent)) {
            throw IOException("Refusing to create directories under symlinked root: $rawRoot")
        }
        if (!Files.exists(rawRoot, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(rawRoot)
        return createDirectoriesInternal(
            rawRoot.toRealPath(), rawRoot, targetDir, allowSymlinks, allowAbsoluteSymlinks, maxSymlinkHops, depth = 0,
        )
    }

    fun isNonSymlinkChild(file: File, expectedParentCanonical: File): Boolean {
        val path = file.toPath()
        if (Files.isSymbolicLink(path)) return false
        val expected = try { expectedParentCanonical.canonicalFile } catch (_: Exception) { return false }
        val actualParent = try {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) path.toRealPath().parent?.toFile()
            else file.canonicalFile.parentFile
        } catch (_: Exception) {
            return false
        }
        return actualParent == expected
    }

    private fun resolveWithinNonExistentRoot(rawRoot: Path, candidate: Path): ResolveResult {
        val existingRoot = findNearestExisting(rawRoot)
            ?: return ResolveResult.Escaped("找不到存在的根目录祖先：$rawRoot")
        if (hasDisallowedSymlinkAncestor(existingRoot)) {
            return ResolveResult.Escaped("未创建根目录的祖先路径包含符号链接：$rawRoot")
        }
        val existingRootReal = realPathOrNull(existingRoot)
            ?: return ResolveResult.Escaped("无法解析根目录祖先真实路径：$existingRoot")
        val missingTail = matchPrefix(splitPathSegments(rawRoot), splitPathSegments(existingRoot))
            ?: return ResolveResult.Escaped("无法计算根目录相对路径：$rawRoot")
        var expectedRootReal = existingRootReal
        for (seg in missingTail) expectedRootReal = expectedRootReal.resolve(seg)
        expectedRootReal = expectedRootReal.normalize()

        val relSegments = extractRelativeSegments(candidate, expectedRootReal, rawRoot)
            ?: return ResolveResult.Escaped("目标路径未锚定在根目录内：$candidate", candidate.fileName?.toString())
        var cursor = expectedRootReal
        for (seg in relSegments) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                val parent = cursor.parent
                if (parent == null || cursor == expectedRootReal || !parent.startsWith(expectedRootReal)) {
                    return ResolveResult.Escaped("路径通过 .. 逃逸出根目录：$candidate", relSegments.lastOrNull())
                }
                cursor = parent
            } else {
                cursor = cursor.resolve(seg)
            }
        }
        if (!cursor.startsWith(expectedRootReal)) return ResolveResult.Escaped("目标路径逃逸出根目录：$candidate")
        val existingCand = findNearestExisting(cursor) ?: return ResolveResult.Escaped("无法验证目标祖先路径：$cursor")
        val realExistingCand = realPathOrNull(existingCand) ?: return ResolveResult.Escaped("无法解析目标祖先真实路径：$existingCand")
        if (realExistingCand != existingRootReal) return ResolveResult.Escaped("目标祖先路径与预期根目录不一致：$realExistingCand")
        return ResolveResult.Confined(cursor)
    }

    private fun walkSegmentsLeftToRight(
        rootCanonical: Path,
        rootRaw: Path,
        initialSegments: List<String>,
        allowSymlinks: Boolean,
        allowAbsoluteSymlinks: Boolean,
        followLeafSymlink: Boolean,
        maxSymlinkHops: Int,
    ): ResolveResult {
        val queue = ArrayDeque<String>(initialSegments.size)
        initialSegments.filterTo(queue) { it.isNotEmpty() }
        var cursor = rootCanonical
        var hops = 0
        while (queue.isNotEmpty()) {
            val seg = queue.removeFirst()
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                val parent = cursor.parent
                if (parent == null || cursor == rootCanonical || !parent.startsWith(rootCanonical)) {
                    return ResolveResult.Escaped("路径通过 .. 逃逸出根目录", queue.lastOrNull() ?: "escape")
                }
                cursor = parent
                continue
            }
            val next = cursor.resolve(seg)
            if (Files.isSymbolicLink(next)) {
                if (!allowSymlinks) return ResolveResult.Escaped("路径包含禁止的符号链接：$next", seg)
                if (queue.isEmpty() && !followLeafSymlink) { cursor = next; continue }
                if (++hops > maxSymlinkHops) {
                    return ResolveResult.Escaped("检测到符号链接循环（超过 $maxSymlinkHops 跳）", "symlink-loop")
                }
                val linkTarget = try { Files.readSymbolicLink(next) } catch (_: Exception) {
                    return ResolveResult.Escaped("无法读取符号链接：$next", "symlink-error")
                }
                if (linkTarget.isAbsolute) {
                    if (!allowAbsoluteSymlinks) {
                        return ResolveResult.Escaped("禁止遍历绝对路径符号链接：$next -> $linkTarget", linkTarget.fileName?.toString())
                    }
                    val absSegs = extractRelativeSegments(linkTarget, rootCanonical, rootRaw)
                        ?: return ResolveResult.Escaped("绝对路径符号链接指向根目录外部：$next -> $linkTarget", linkTarget.fileName?.toString())
                    cursor = rootCanonical
                    prependSegments(queue, absSegs)
                } else {
                    prependSegments(queue, splitPathSegments(linkTarget))
                }
            } else if (Files.exists(next, LinkOption.NOFOLLOW_LINKS)) {
                val real = realPathOrNull(next) ?: return ResolveResult.Escaped("无法解析真实路径：$next", "symlink-error")
                if (!real.startsWith(rootCanonical)) {
                    return ResolveResult.Escaped("真实路径逃逸出根目录：$next -> $real", real.fileName?.toString())
                }
                cursor = real
            } else {
                cursor = next
            }
        }
        return if (cursor.startsWith(rootCanonical)) ResolveResult.Confined(cursor)
        else ResolveResult.Escaped("解析后的路径逃逸出根目录：$cursor", cursor.fileName?.toString())
    }

    private fun createDirectoriesInternal(
        rootCanonical: Path,
        rootRaw: Path,
        targetDir: Path,
        allowSymlinks: Boolean,
        allowAbsoluteSymlinks: Boolean,
        maxSymlinkHops: Int,
        depth: Int,
    ): Path {
        val segments = extractRelativeSegments(targetDir, rootCanonical, rootRaw)
            ?: throw IOException("Path escapes root directory: $targetDir")
        var cursor = rootCanonical
        for (seg in segments) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                val parent = cursor.parent
                if (parent == null || cursor == rootCanonical || !parent.startsWith(rootCanonical)) {
                    throw IOException("Directory path escapes root: $targetDir")
                }
                cursor = parent
                continue
            }
            val next = cursor.resolve(seg)
            cursor = when {
                Files.isSymbolicLink(next) -> {
                    if (!allowSymlinks) throw IOException("Refusing to traverse symlink directory: $next")
                    val relNext = extractRelativeSegments(next, rootCanonical, rootRaw)
                        ?: throw IOException("Symlink outside root: $next")
                    val res = walkSegmentsLeftToRight(
                        rootCanonical, rootRaw, relNext,
                        allowSymlinks = true, allowAbsoluteSymlinks = allowAbsoluteSymlinks,
                        followLeafSymlink = true, maxSymlinkHops = maxSymlinkHops,
                    )
                    val resolved = when (res) {
                        is ResolveResult.Confined -> res.canonicalPath
                        is ResolveResult.Escaped -> throw IOException("Refusing escaping symlink dir: $next (${res.reason})")
                    }
                    if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
                        if (depth >= maxSymlinkHops) throw IOException("Symlink directory creation depth exceeded: $next")
                        createDirectoriesInternal(
                            rootCanonical, rootRaw, resolved, allowSymlinks, allowAbsoluteSymlinks, maxSymlinkHops, depth + 1,
                        )
                    } else if (!Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Symlink ancestor is not a directory: $next -> $resolved")
                    }
                    requireRealInside(resolved, rootCanonical)
                }
                Files.exists(next, LinkOption.NOFOLLOW_LINKS) -> {
                    if (!Files.isDirectory(next, LinkOption.NOFOLLOW_LINKS)) {
                        throw IOException("Ancestor is not a directory: $next")
                    }
                    requireRealInside(next, rootCanonical)
                }
                else -> {
                    Files.createDirectory(next)
                    requireRealInside(next, rootCanonical)
                }
            }
        }
        return cursor
    }

    private fun requireRealInside(path: Path, rootCanonical: Path): Path {
        val real = path.toRealPath()
        if (!real.startsWith(rootCanonical)) throw IOException("Real path escapes root: $path -> $real")
        return real
    }

    /** Slices raw segments after matching [rootCanonical] or [rootRaw] WITHOUT calling `.normalize()` or `.relativize()`. */
    private fun extractRelativeSegments(candidate: Path, rootCanonical: Path, rootRaw: Path): List<String>? {
        val candParts = splitPathSegments(candidate)
        if (!candidate.isAbsolute) return candParts
        val canonParts = splitPathSegments(rootCanonical)
        val rawParts = splitPathSegments(rootRaw)
        matchPrefix(candParts, canonParts)?.let { return it }
        matchPrefix(candParts, rawParts)?.let { return it }
        val expanded = expandLeadingOsAlias(candidate, candParts) ?: return null
        return matchPrefix(expanded, canonParts) ?: matchPrefix(expanded, rawParts)
    }

    private fun matchPrefix(parts: List<String>, prefix: List<String>): List<String>? {
        if (parts.size < prefix.size) return null
        for (i in prefix.indices) if (parts[i] != prefix[i]) return null
        return parts.subList(prefix.size, parts.size)
    }

    private fun expandLeadingOsAlias(candidate: Path, candParts: List<String>): List<String>? {
        val root = candidate.root ?: return null
        if (candParts.isEmpty()) return null
        val isAndroidDataAlias = candParts.size >= 2 && candParts[0] == "data" && candParts[1] == "data"
        val prefixLen = if (isAndroidDataAlias) 2 else 1
        val aliasPrefix = if (isAndroidDataAlias) root.resolve("data").resolve("data") else root.resolve(candParts[0])
        if (!Files.isSymbolicLink(aliasPrefix)) return null
        val realPrefix = realPathOrNull(aliasPrefix) ?: return null
        return splitPathSegments(realPrefix) + candParts.subList(prefixLen, candParts.size)
    }

    private fun splitPathSegments(path: Path): List<String> {
        val count = path.nameCount
        if (count == 0) return emptyList()
        val out = ArrayList<String>(count)
        for (i in 0 until count) {
            val seg = path.getName(i).toString()
            if (seg.isNotEmpty()) out += seg
        }
        return out
    }

    private fun prependSegments(queue: ArrayDeque<String>, parts: List<String>) {
        for (idx in parts.lastIndex downTo 0) queue.addFirst(parts[idx])
    }

    private fun findNearestExisting(start: Path): Path? {
        var cursor: Path? = start
        while (cursor != null && !Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) cursor = cursor.parent
        return cursor
    }

    private fun hasDisallowedSymlinkAncestor(start: Path?): Boolean {
        var cursor = start
        while (cursor != null && cursor.nameCount > 0) {
            if (Files.isSymbolicLink(cursor)) {
                val isOsAlias = cursor.nameCount == 1 || cursor.toString() == "/data/data"
                if (!isOsAlias) return true
            }
            cursor = cursor.parent
        }
        return false
    }

    private fun realPathOrNull(path: Path): Path? = try { path.toRealPath() } catch (_: Exception) { null }
}
