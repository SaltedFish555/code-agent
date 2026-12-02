package com.fish.codeagent.sandbox

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

data class SensitiveScanResult(
    val files: List<File>,
    val directories: List<File>,
)

/**
 * Identifies credential / secret files (`.env`, private keys, tokens) that should be hidden
 * from native tools and PRoot sandboxed commands when sensitive-file protection is enabled.
 */
object SensitiveFileGuard {
    private val SKIP_DIRS = setOf(
        ".git", "node_modules", "__pycache__", ".venv", "venv",
        "build", ".gradle", ".idea", "dist", "target", ".next",
    )
    private val SAFE_ENV_TEMPLATES = setOf(
        ".env.example", ".env.sample", ".env.template", ".env.dist", ".env.schema",
    )
    private val EXACT_NAMES = setOf(
        ".env", ".envrc", ".npmrc", ".pypirc", ".netrc", ".git-credentials",
        "id_rsa", "id_ed25519", "id_ecdsa", "id_dsa",
        "credentials.json", "secrets.json", "secrets.yaml", "secrets.yml", "secrets.toml",
        "local.properties",
    )
    private val SSH_KEY_PREFIXES = listOf("id_rsa.", "id_ed25519.", "id_ecdsa.", "id_dsa.")
    private val SENSITIVE_EXTENSIONS = setOf("pem", "key", "p12", "pfx", "jks", "keystore", "kdbx")
    private val SENSITIVE_DIRS = setOf(".ssh", ".aws", ".gnupg", ".kube")
    private val PROTECTED_AGENT_CONFIG_DIRS = setOf(".codeagent", ".claude")

    fun isSensitiveRelativePath(relativePath: String): Boolean {
        val segments = normalizeSegments(relativePath)
        if (segments.isEmpty()) return false
        if (segments.any { it.lowercase() in SENSITIVE_DIRS }) return true

        val fileName = segments.last().lowercase()
        if (fileName in SAFE_ENV_TEMPLATES) return false
        if (fileName in EXACT_NAMES || fileName.startsWith(".env.")) return true
        if (SSH_KEY_PREFIXES.any(fileName::startsWith)) return !fileName.endsWith(".pub")
        if (fileName.startsWith("service-account") && fileName.endsWith(".json")) return true

        val ext = fileName.substringAfterLast('.', "")
        return ext.isNotEmpty() && ext != fileName && ext in SENSITIVE_EXTENSIONS
    }

    /** Identifies project-local agent config paths (`.codeagent/`, `.claude/`) that must never be auto-approved for mutation. */
    fun isProtectedAgentConfigPath(relativePath: String): Boolean =
        normalizeSegments(relativePath).any { it.lowercase() in PROTECTED_AGENT_CONFIG_DIRS }

    fun findSensitiveTargets(
        workspaceRoot: File,
        maxFileMatches: Int = 256,
        maxDirMatches: Int = 64,
        maxDepth: Int = 10,
    ): SensitiveScanResult = scanWorkspace(workspaceRoot, maxFileMatches, maxDirMatches, maxDepth, collapseSensitiveDirs = true)

    fun findSensitiveFiles(workspaceRoot: File, maxMatches: Int = 64): List<File> =
        scanWorkspace(workspaceRoot, maxMatches, maxDirMatches = 0, maxDepth = 10, collapseSensitiveDirs = false).files

    private fun scanWorkspace(
        workspaceRoot: File,
        maxFileMatches: Int,
        maxDirMatches: Int,
        maxDepth: Int,
        collapseSensitiveDirs: Boolean,
    ): SensitiveScanResult {
        if (!workspaceRoot.isDirectory) return SensitiveScanResult(emptyList(), emptyList())
        val canonicalRoot = workspaceRoot.canonicalFile
        val rootPath = canonicalRoot.toPath()
        val foundFiles = mutableListOf<File>()
        val foundDirs = mutableListOf<File>()

        fun atCapacity(): Boolean =
            foundFiles.size >= maxFileMatches && (!collapseSensitiveDirs || foundDirs.size >= maxDirMatches)

        fun relPathOf(child: File, childPath: Path): String =
            runCatching { rootPath.relativize(childPath).toString().replace('\\', '/') }.getOrDefault(child.name)

        fun walk(dir: File, depth: Int) {
            if (depth > maxDepth || atCapacity()) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (atCapacity()) return
                val childPath = child.toPath()
                val attrs = runCatching {
                    Files.readAttributes(childPath, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                }.getOrNull() ?: continue

                when {
                    attrs.isSymbolicLink -> {
                        // Never recurse into symlinks, but DO mask symlinks whose own name is sensitive.
                        if (collapseSensitiveDirs && child.name.lowercase() in SENSITIVE_DIRS) {
                            if (foundDirs.size < maxDirMatches) foundDirs += child
                        } else if (foundFiles.size < maxFileMatches && isSensitiveRelativePath(relPathOf(child, childPath))) {
                            foundFiles += child
                        }
                    }
                    attrs.isDirectory -> {
                        if (child.name in SKIP_DIRS) continue
                        if (collapseSensitiveDirs && child.name.lowercase() in SENSITIVE_DIRS) {
                            if (foundDirs.size < maxDirMatches) foundDirs += child
                        } else {
                            walk(child, depth + 1)
                        }
                    }
                    attrs.isRegularFile -> {
                        if (foundFiles.size < maxFileMatches && isSensitiveRelativePath(relPathOf(child, childPath))) {
                            foundFiles += child
                        }
                    }
                }
            }
        }

        walk(canonicalRoot, 0)
        return SensitiveScanResult(foundFiles, foundDirs)
    }

    private fun normalizeSegments(relativePath: String): List<String> {
        val cleaned = relativePath.replace('\\', '/').trim()
        if (cleaned.isEmpty() || cleaned == ".") return emptyList()
        val stack = ArrayDeque<String>()
        for (rawSeg in cleaned.split('/')) {
            val seg = rawSeg.trim()
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(seg)
            }
        }
        return stack.toList()
    }
}
