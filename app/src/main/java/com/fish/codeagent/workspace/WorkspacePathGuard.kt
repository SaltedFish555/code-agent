package com.fish.codeagent.workspace

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.sandbox.SensitiveFileGuard
import java.io.File
import java.nio.file.Path

/**
 * Enforces that all native file tools stay strictly inside the active workspace directory,
 * blocking `..` traversal, out-of-workspace absolute paths, symlink escapes, and optionally sensitive files.
 */
class WorkspacePathGuard(
    workspaceHostDir: File,
    val workspaceGuestPath: String,
    val protectSensitiveFiles: Boolean = false,
) {
    private val rootCanonicalFile: File = workspaceHostDir.apply { mkdirs() }.canonicalFile
    private val rootCanonicalPath: Path = rootCanonicalFile.toPath()
    private val rootRawPath: Path = workspaceHostDir.toPath().toAbsolutePath().normalize()
    private val normalizedGuestRoot: String = workspaceGuestPath.trimEnd('/')

    fun rootDir(): File = rootCanonicalFile

    fun resolve(rawPath: String?): File {
        val (relative, normalized) = parseWorkspaceTarget(rawPath) ?: return rootCanonicalFile
        val resolvedReal = resolveConfinedOrThrow(relative, followLeafSymlink = true)
        val file = normalized.toFile()
        if (protectSensitiveFiles) {
            val blockedPath = listOf(relativeDisplayPath(file), relativeDisplayPath(resolvedReal.toFile()))
                .firstOrNull { SensitiveFileGuard.isSensitiveRelativePath(it) }
            if (blockedPath != null) {
                throw SecurityException(
                    "敏感文件受沙箱保护（$blockedPath），拒绝读写。如需访问请在设置中关闭敏感文件保护或切换至「完全访问」模式。",
                )
            }
        }
        return file
    }

    fun isSensitiveProtected(hostFile: File): Boolean {
        if (!protectSensitiveFiles) return false
        if (SensitiveFileGuard.isSensitiveRelativePath(relativeDisplayPath(hostFile))) return true
        val rawPath = hostFile.toPath().toAbsolutePath()
        val candidate = if (!rawPath.startsWith(rootCanonicalPath) && rawPath.startsWith(rootRawPath)) {
            rootCanonicalPath.resolve(rootRawPath.relativize(rawPath))
        } else {
            rawPath
        }
        val resolvedReal = when (val res = PathConfinement.resolveCanonicalLeftToRight(rootCanonicalFile, candidate)) {
            is PathConfinement.ResolveResult.Confined -> res.canonicalPath
            is PathConfinement.ResolveResult.Escaped -> return true
        }
        return SensitiveFileGuard.isSensitiveRelativePath(relativeDisplayPath(resolvedReal.toFile()))
    }

    /**
     * Resolves a workspace-relative or guest path confining the path and every parent directory
     * strictly inside the workspace, WITHOUT dereferencing a symlink at the final leaf segment.
     */
    internal fun resolveLogicalPathWithoutLeafFollow(rawPath: String?): File {
        val (relative, normalized) = parseWorkspaceTarget(rawPath) ?: return rootCanonicalFile
        resolveConfinedOrThrow(relative, followLeafSymlink = false)
        return normalized.toFile()
    }

    fun relativeDisplayPath(hostFile: File): String {
        val normalized = hostFile.toPath().toAbsolutePath().normalize()
        if (normalized == rootCanonicalPath || normalized == rootRawPath) return "."
        if (normalized.startsWith(rootCanonicalPath)) {
            return rootCanonicalPath.relativize(normalized).toString().replace('\\', '/')
        }
        if (normalized.startsWith(rootRawPath)) {
            return rootRawPath.relativize(normalized).toString().replace('\\', '/')
        }
        val canonicalized = try { hostFile.canonicalFile.toPath() } catch (_: Exception) { null }
        if (canonicalized != null) {
            if (canonicalized == rootCanonicalPath) return "."
            if (canonicalized.startsWith(rootCanonicalPath)) {
                return rootCanonicalPath.relativize(canonicalized).toString().replace('\\', '/')
            }
        }
        return hostFile.name
    }

    fun resolveGuestCwd(rawCwd: String?): String {
        val rel = relativeDisplayPath(resolve(rawCwd))
        return if (rel == ".") normalizedGuestRoot else "$normalizedGuestRoot/$rel"
    }

    private fun parseWorkspaceTarget(rawPath: String?): Pair<String, Path>? {
        val cleaned = rawPath?.trim().orEmpty()
        if (cleaned.contains('\u0000')) throw SecurityException("路径非法：包含空字符")
        if (cleaned.isEmpty() || cleaned == ".") return null
        val relative = when {
            normalizedGuestRoot.isNotEmpty() &&
                (cleaned == normalizedGuestRoot || cleaned == "$normalizedGuestRoot/") -> ""
            normalizedGuestRoot.isNotEmpty() && cleaned.startsWith("$normalizedGuestRoot/") ->
                cleaned.removePrefix("$normalizedGuestRoot/").trimStart('/')
            cleaned.startsWith("/") ->
                throw SecurityException("路径越界：仅允许访问当前工作区（$normalizedGuestRoot）内的文件，拒绝访问 $cleaned")
            else -> cleaned
        }
        if (relative.isEmpty()) return null
        val normalized = try {
            rootCanonicalPath.resolve(relative).normalize()
        } catch (_: Exception) {
            throw SecurityException("路径格式非法：$cleaned")
        }
        if (!normalized.startsWith(rootCanonicalPath)) {
            throw SecurityException("路径越界：不允许使用 .. 逃逸出工作区（$cleaned）")
        }
        return relative to normalized
    }

    private fun resolveConfinedOrThrow(relative: String, followLeafSymlink: Boolean): Path =
        when (
            val res = PathConfinement.resolveCanonicalLeftToRight(
                rootDir = rootCanonicalFile,
                relativePath = relative,
                followLeafSymlink = followLeafSymlink,
            )
        ) {
            is PathConfinement.ResolveResult.Confined -> res.canonicalPath
            is PathConfinement.ResolveResult.Escaped -> throw SecurityException("路径越界：${res.reason}")
        }
}
