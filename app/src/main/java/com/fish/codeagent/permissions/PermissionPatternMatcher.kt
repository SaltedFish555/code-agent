package com.fish.codeagent.permissions

import com.fish.codeagent.agent.tools.ApplyPatchParser
import com.fish.codeagent.agent.tools.PatchOperation
import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.sandbox.SandboxNetworkProxy
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

// Pure glob, path, URL domain, and tool target extraction helpers for PermissionRuleEngine.
internal object PermissionPatternMatcher {
    val FILE_TOOLS: Set<String> = setOf(
        "read_file", "edit_file", "write_file", "apply_patch", "delete_file",
        "move_file", "list_dir", "glob", "grep", "repo_map", "diagnostics",
    )

    fun matchesToolName(ruleToolPattern: String, actualToolName: String): Boolean {
        val cleanPattern = ruleToolPattern.trim().ifEmpty { "*" }
        if (cleanPattern == "*") return true
        val actual = PermissionSpecCodec.canonicalizeToolName(actualToolName)
        val alternatives = cleanPattern.split('|').map { it.trim() }.filter { it.isNotEmpty() }
        return alternatives.any { alt ->
            val canonicalAlt = PermissionSpecCodec.canonicalizeToolName(alt)
            canonicalAlt == "*" || matchesStringGlob(canonicalAlt, actual, ignoreCase = true)
        }
    }

    fun matchesCommandPattern(pattern: String, command: String): Boolean {
        val cleanPattern = pattern.trim()
        val cleanCmd = command.trim()
        if (cleanPattern.isEmpty() || cleanPattern == "*" || cleanPattern == "**") return true
        if (cleanCmd.isEmpty()) return false
        if (matchesStringGlob(cleanPattern, cleanCmd, ignoreCase = false)) return true
        // Convenience: `pytest *` also matches bare `pytest` without requiring a trailing space.
        if (cleanPattern.endsWith(" *")) {
            val base = cleanPattern.removeSuffix(" *").trimEnd()
            if (base.isNotEmpty() && matchesStringGlob(base, cleanCmd, ignoreCase = false)) {
                return true
            }
        }
        return false
    }

    fun matchesWebFetchPattern(pattern: String, url: String): Boolean {
        val cleanPattern = pattern.trim()
        if (cleanPattern.isEmpty() || cleanPattern == "*" || cleanPattern == "**") return true
        if (cleanPattern.startsWith("domain:", ignoreCase = true)) {
            val domainGlob = cleanPattern.substringAfter(':').trim().trimEnd('.')
            if (domainGlob.isEmpty() || domainGlob == "*") return true
            val host = extractHost(url) ?: return false
            if (matchesStringGlob(domainGlob, host, ignoreCase = true)) return true
            val hasWildcard = domainGlob.contains('*') || domainGlob.contains('?')
            return !hasWildcard && host.endsWith(".$domainGlob", ignoreCase = true)
        }
        return matchesStringGlob(cleanPattern, url.trim(), ignoreCase = true)
    }

    fun matchesPathGlob(pattern: String, relativePath: String): Boolean {
        var pat = pattern.replace('\\', '/').trim()
        if (pat.isEmpty() || pat == "*" || pat == "**") return true
        while (pat.startsWith("./")) pat = pat.removePrefix("./")
        pat = pat.trimStart('/')

        val target = normalizeRelPath(relativePath, null)
        if (target.isEmpty()) return false
        return pathGlobToRegex(pat).matches(target)
    }

    fun matchesStringGlob(pattern: String, text: String, ignoreCase: Boolean = false): Boolean {
        val pat = pattern.trim()
        if (pat.isEmpty() || pat == "*" || pat == "**") return true
        return stringGlobToRegex(pat, ignoreCase).matches(text)
    }

    fun extractTargets(
        toolName: String,
        args: JsonObject,
        pathGuard: WorkspacePathGuard? = null,
    ): List<String> {
        val canonical = PermissionSpecCodec.canonicalizeToolName(toolName)
        return when (canonical) {
            "run_command" -> listOfNotNull(args.str("command")?.trim()?.takeIf { it.isNotEmpty() })
            "read_file", "edit_file", "write_file", "delete_file" ->
                expandFileTargets(listOfNotNull(args.str("path")), pathGuard)
            "list_dir", "glob", "grep", "repo_map" -> {
                val expanded = expandFileTargets(listOf(args.str("path").orEmpty()), pathGuard)
                expanded.ifEmpty { listOf(".") }
            }
            "diagnostics" -> {
                val expanded = expandFileTargets(listOf(args.str("target_path").orEmpty()), pathGuard)
                expanded.ifEmpty { listOf(".") }
            }
            "move_file" -> expandFileTargets(
                listOfNotNull(args.str("from_path"), args.str("to_path")),
                pathGuard,
            )
            "apply_patch" -> expandFileTargets(
                extractRawPatchTargets(args.str("patch") ?: args.str("input").orEmpty()),
                pathGuard,
            )
            "web_fetch" -> listOfNotNull(args.str("url")?.trim()?.takeIf { it.isNotEmpty() })
            "web_search" -> listOfNotNull(args.str("query")?.trim()?.takeIf { it.isNotEmpty() })
            "task_manage" -> listOfNotNull(args.str("action")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() })
            "spawn_subagent" -> listOfNotNull(args.str("agent_type")?.trim()?.takeIf { it.isNotEmpty() })
            "load_skill" -> listOfNotNull(args.str("name")?.trim()?.takeIf { it.isNotEmpty() })
            "memory" -> listOfNotNull(args.str("action")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() })
            else -> {
                val primary = args.str("path")
                    ?: args.str("url")
                    ?: args.str("command")
                    ?: args.str("query")
                    ?: args.str("action")
                    ?: args.toString()
                listOf(primary.trim())
            }
        }
    }

    fun normalizeRelPath(rawPath: String, pathGuard: WorkspacePathGuard?): String {
        var p = rawPath.replace('\\', '/').trim()
        if (p.isEmpty()) return ""
        var isForeignAbsolute = false
        val guestRoot = pathGuard?.workspaceGuestPath?.trimEnd('/')
        if (p.startsWith("/")) {
            when {
                !guestRoot.isNullOrEmpty() && (p == guestRoot || p == "$guestRoot/") -> return "."
                !guestRoot.isNullOrEmpty() && p.startsWith("$guestRoot/") -> p = p.removePrefix("$guestRoot/")
                else -> isForeignAbsolute = true
            }
        }
        while (p.startsWith("./")) {
            p = p.removePrefix("./")
        }
        p = p.trimStart('/')
        val normalizedSegments = ArrayDeque<String>()
        for (seg in p.split('/')) {
            when {
                seg.isEmpty() || seg == "." -> Unit
                seg == ".." -> {
                    if (normalizedSegments.isNotEmpty() && normalizedSegments.last() != "..") {
                        normalizedSegments.removeLast()
                    } else if (!isForeignAbsolute) {
                        normalizedSegments.addLast("..")
                    }
                }
                else -> normalizedSegments.addLast(seg)
            }
        }
        val joined = normalizedSegments.joinToString("/")
        if (isForeignAbsolute) {
            return if (joined.isEmpty()) ".." else "../$joined"
        }
        return joined
    }

    fun extractHost(url: String): String? {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return null
        val parsedHost = try {
            URI(trimmed).host
        } catch (_: Exception) {
            null
        }
        if (!parsedHost.isNullOrBlank()) {
            return parsedHost.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase()
        }
        val authMatch = Regex("""^https?://([^/?#]+)""", RegexOption.IGNORE_CASE).find(trimmed) ?: return null
        val hostPort = authMatch.groupValues[1].substringAfterLast('@')
        val parsed = SandboxNetworkProxy.parseHostPort(hostPort, defaultPort = 80) ?: return null
        return parsed.first.removePrefix("[").removeSuffix("]").trimEnd('.').lowercase().takeIf { it.isNotEmpty() }
    }

    private fun expandFileTargets(rawPaths: List<String>, pathGuard: WorkspacePathGuard?): List<String> {
        val out = linkedSetOf<String>()
        for (raw in rawPaths) {
            val logical = normalizeRelPath(raw, pathGuard)
            if (logical.isNotEmpty()) {
                out += logical
                resolveCanonicalRelPath(logical, pathGuard)?.let { canonical ->
                    if (canonical.isNotEmpty()) out += canonical
                }
            }
        }
        return out.toList()
    }

    private fun resolveCanonicalRelPath(logicalRel: String, pathGuard: WorkspacePathGuard?): String? {
        if (pathGuard == null || logicalRel == "." || logicalRel == ".." || logicalRel.startsWith("../")) {
            return null
        }
        return SafeFileIo.safeRunCatching {
            val rootDir = pathGuard.rootDir().canonicalFile
            val rootPath = rootDir.toPath()
            when (
                val res = PathConfinement.resolveCanonicalLeftToRight(
                    rootDir = rootDir,
                    relativePath = logicalRel,
                    allowSymlinks = true,
                    allowAbsoluteSymlinks = true,
                    followLeafSymlink = true,
                )
            ) {
                is PathConfinement.ResolveResult.Confined ->
                    rootPath.relativize(res.canonicalPath).toString().replace('\\', '/').ifEmpty { "." }
                is PathConfinement.ResolveResult.Escaped ->
                    "../${res.leafHint ?: "escape"}"
            }
        }.getOrNull()
    }

    private fun extractRawPatchTargets(rawPatch: String): List<String> {
        if (rawPatch.isBlank()) return emptyList()
        val parsed = try {
            ApplyPatchParser.parse(rawPatch)
        } catch (_: Exception) {
            null
        }
        if (parsed != null) {
            return parsed.flatMap { op ->
                when (op) {
                    is PatchOperation.AddFile -> listOf(op.path)
                    is PatchOperation.DeleteFile -> listOf(op.path)
                    is PatchOperation.UpdateFile -> listOfNotNull(op.path, op.moveTo)
                }
            }.filter { it.isNotBlank() }.distinct()
        }
        val paths = mutableListOf<String>()
        for (line in rawPatch.lineSequence()) {
            val trimmed = line.trim()
            val raw = when {
                trimmed.startsWith("*** Add File:") -> trimmed.removePrefix("*** Add File:").trim()
                trimmed.startsWith("*** Update File:") -> trimmed.removePrefix("*** Update File:").trim()
                trimmed.startsWith("*** Delete File:") -> trimmed.removePrefix("*** Delete File:").trim()
                trimmed.startsWith("*** Move to:") -> trimmed.removePrefix("*** Move to:").trim()
                trimmed.startsWith("+++ ") -> unquoteDiffHeaderPath(trimmed.removePrefix("+++ ").trim(), "b/")
                trimmed.startsWith("--- ") -> unquoteDiffHeaderPath(trimmed.removePrefix("--- ").trim(), "a/")
                else -> null
            }
            if (!raw.isNullOrEmpty() && raw != "/dev/null") {
                paths += raw
            }
        }
        return paths.distinct()
    }

    private fun unquoteDiffHeaderPath(raw: String, prefix: String): String {
        val cleaned = if (raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) {
            raw.substring(1, raw.length - 1)
        } else {
            raw.substringBefore('\t')
        }
        return cleaned.removePrefix(prefix).trim()
    }

    private fun pathGlobToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("/**/", i) -> {
                    sb.append("(?:/|/.+/)")
                    i += 4
                }
                glob.startsWith("**/", i) -> {
                    sb.append("(?:.+/)?")
                    i += 3
                }
                glob.startsWith("/**", i) && i + 3 == glob.length -> {
                    sb.append("(?:/.*)?")
                    i += 3
                }
                glob.startsWith("**", i) -> {
                    sb.append(".*")
                    i += 2
                }
                glob[i] == '*' -> {
                    sb.append("[^/]*")
                    i++
                }
                glob[i] == '?' -> {
                    sb.append("[^/]")
                    i++
                }
                else -> {
                    appendEscapedRegexChar(sb, glob[i])
                    i++
                }
            }
        }
        sb.append('$')
        return Regex(sb.toString())
    }

    private fun stringGlobToRegex(glob: String, ignoreCase: Boolean): Regex {
        val sb = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when (val ch = glob[i]) {
                '*' -> {
                    sb.append(".*")
                    while (i + 1 < glob.length && glob[i + 1] == '*') i++
                }
                '?' -> sb.append('.')
                else -> appendEscapedRegexChar(sb, ch)
            }
            i++
        }
        sb.append('$')
        val options = buildSet {
            add(RegexOption.DOT_MATCHES_ALL)
            if (ignoreCase) add(RegexOption.IGNORE_CASE)
        }
        return Regex(sb.toString(), options)
    }

    private fun appendEscapedRegexChar(sb: StringBuilder, ch: Char) {
        if (ch in "\\^$.|+()[]{}") {
            sb.append('\\')
        }
        sb.append(ch)
    }

    fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}
