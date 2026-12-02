package com.fish.codeagent.commands

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.file.Files

/** Confined filesystem scanning, path validation, and safe Markdown deletion helpers for [CustomCommandStore]. */
internal object CustomCommandFs {
    private const val MAX_COMMAND_FILE_BYTES = 128 * 1024

    fun resolveSafeTargetFile(baseDir: File, allowedRoot: File, validatedCommandName: String): File {
        val candidate = File(baseDir, CustomCommandParser.toRelativeFilePath(validatedCommandName))
        require(PathConfinement.isConfinedWithin(candidate, allowedRoot)) { "命令路径逃逸出受控根目录：$validatedCommandName" }
        val canonicalBase = baseDir.canonicalFile
        val canonicalTarget = candidate.canonicalFile
        require(canonicalTarget.toPath().startsWith(canonicalBase.toPath()) && canonicalTarget != canonicalBase) {
            "命令路径越界：$validatedCommandName"
        }
        require(isValidCommandDepthAndExt(canonicalTarget, canonicalBase)) { "命令文件路径层级不合法：$validatedCommandName" }
        return candidate
    }

    fun resolveExistingCommandSourceOrNull(
        baseDir: File,
        allowedRoot: File,
        sourcePath: String,
        expectedName: String,
    ): File? {
        val candidate = File(sourcePath)
        if (Files.isSymbolicLink(candidate.toPath()) || !PathConfinement.isConfinedWithin(candidate, allowedRoot)) return null
        val canonicalBase = SafeFileIo.safeRunCatching { baseDir.canonicalFile }.getOrNull() ?: return null
        val canonicalTarget = SafeFileIo.safeRunCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val basePath = canonicalBase.toPath()
        val targetPath = canonicalTarget.toPath()
        if (!targetPath.startsWith(basePath) || targetPath == basePath || !isValidCommandDepthAndExt(canonicalTarget, canonicalBase)) {
            return null
        }
        val relPath = basePath.relativize(targetPath).toString().replace('\\', '/')
        val derived = CustomCommandParser.deriveCommandNameFromRelativePath(relPath) ?: return null
        return if (derived.equals(expectedName, ignoreCase = true)) candidate else null
    }

    fun deleteValidatedFile(baseDir: File, targetFile: File) {
        val canonicalBase = baseDir.canonicalFile
        val canonicalTarget = targetFile.canonicalFile
        require(!Files.isSymbolicLink(targetFile.toPath())) { "拒绝删除符号链接文件" }
        require(canonicalTarget.toPath().startsWith(canonicalBase.toPath()) && canonicalTarget != canonicalBase) {
            "拒绝删除作用域目录外的文件"
        }
        if (targetFile.exists() && !targetFile.delete()) error("删除命令文件失败：${targetFile.name}")
        val parent = targetFile.parentFile
        if (parent != null && !Files.isSymbolicLink(parent.toPath()) &&
            parent.canonicalFile != canonicalBase && parent.isDirectory && parent.listFiles().orEmpty().isEmpty()
        ) {
            parent.delete()
        }
    }

    fun scanMarkdownDir(
        baseDir: File,
        allowedRoot: File,
        scope: CommandScope,
        disabled: Set<String>,
        warnings: MutableList<CommandDiscoveryWarning>,
    ): List<CustomCommand> {
        if (!baseDir.isDirectory || !PathConfinement.isConfinedWithin(baseDir, allowedRoot)) return emptyList()
        val canonicalBase = SafeFileIo.safeRunCatching { baseDir.canonicalFile }.getOrNull() ?: return emptyList()
        val children = baseDir.listFiles()
            ?.filter { !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath()) }
            ?.sortedBy { it.name.lowercase() } ?: return emptyList()

        val result = mutableListOf<CustomCommand>()
        for (child in children) {
            val childCanonical = SafeFileIo.safeRunCatching { child.canonicalFile }.getOrNull() ?: continue
            if (childCanonical.parentFile != canonicalBase) continue
            if (child.isFile && child.name.endsWith(".md", ignoreCase = true)) {
                parseFileToCommand(child, child.name, scope, disabled, warnings)?.let { result += it }
            } else if (child.isDirectory) {
                val nestedFiles = child.listFiles()
                    ?.filter { f ->
                        f.isFile && !f.name.startsWith(".") &&
                            !Files.isSymbolicLink(f.toPath()) &&
                            f.name.endsWith(".md", ignoreCase = true)
                    }
                    ?.sortedBy { it.name.lowercase() } ?: continue
                for (nested in nestedFiles) {
                    val nestedCanonical = SafeFileIo.safeRunCatching { nested.canonicalFile }.getOrNull() ?: continue
                    if (nestedCanonical.parentFile != childCanonical) continue
                    parseFileToCommand(nested, "${child.name}/${nested.name}", scope, disabled, warnings)?.let { result += it }
                }
            }
        }
        return result
    }

    fun parseFileToCommand(
        file: File,
        relativePath: String,
        scope: CommandScope,
        disabled: Set<String>,
        warnings: MutableList<CommandDiscoveryWarning>?,
    ): CustomCommand? {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return null
        val name = CustomCommandParser.deriveCommandNameFromRelativePath(relativePath) ?: return null
        if (name in CustomCommandStore.RESERVED_SYSTEM_COMMANDS) {
            warnings?.add(CommandDiscoveryWarning(name, scope, file.absolutePath, "已忽略保留系统指令同名文件：$relativePath（/$name 不可被自定义命令覆盖）"))
            return null
        }
        if (scope.isRepositoryScope && name in CustomCommandStore.BUILTIN_COMMAND_NAMES) {
            warnings?.add(CommandDiscoveryWarning(name, scope, file.absolutePath, "已忽略仓库中与内置指令同名的文件：$relativePath（/$name 不可被仓库命令静默劫持）"))
            return null
        }
        val raw = SafeFileIo.safeRunCatching { SafeFileIo.readTextBounded(file, MAX_COMMAND_FILE_BYTES) }.getOrNull() ?: return null
        val parsed = CustomCommandParser.parse(raw)
        if (parsed.body.isBlank()) return null
        return CustomCommand(
            name = name,
            description = parsed.description ?: CustomCommandParser.fallbackDescription(name, parsed.body),
            argumentHint = parsed.argumentHint.orEmpty(),
            mode = parsed.mode,
            template = parsed.body,
            scope = scope,
            sourcePath = file.absolutePath,
            enabled = name.lowercase() !in disabled,
        )
    }

    private fun isValidCommandDepthAndExt(canonicalTarget: File, canonicalBase: File): Boolean {
        val parent = canonicalTarget.parentFile
        return (parent == canonicalBase || parent?.parentFile == canonicalBase) && canonicalTarget.name.endsWith(".md", ignoreCase = true)
    }
}
