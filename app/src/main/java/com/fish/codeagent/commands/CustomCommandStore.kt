package com.fish.codeagent.commands

import com.fish.codeagent.common.PathConfinement
import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.file.Files
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe discovery and Markdown CRUD store for custom slash command templates.
 * Priority: PROJECT (`.codeagent/commands`) > PROJECT_CLAUDE (`.claude/commands`) > GLOBAL > BUILTIN.
 */
class CustomCommandStore(private val filesDir: File) {
    private val lock = ReentrantReadWriteLock()

    fun globalCommandsDir(): File = File(filesDir, GLOBAL_COMMANDS_DIR_NAME)

    fun projectCodeAgentDir(workspaceHostDir: File): File = File(File(workspaceHostDir, ".codeagent"), GLOBAL_COMMANDS_DIR_NAME)

    fun projectClaudeDir(workspaceHostDir: File): File = File(File(workspaceHostDir, ".claude"), GLOBAL_COMMANDS_DIR_NAME)

    private val disabledFile: File get() = File(globalCommandsDir(), DISABLED_FILE_NAME)

    fun discover(workspaceHostDir: File? = null): CommandDiscoveryResult = lock.read {
        val disabled = readDisabledNamesUnlocked()
        val warnings = mutableListOf<CommandDiscoveryWarning>()
        val all = mutableListOf<CustomCommand>()

        if (workspaceHostDir != null && workspaceHostDir.isDirectory) {
            all += CustomCommandFs.scanMarkdownDir(
                baseDir = projectCodeAgentDir(workspaceHostDir),
                allowedRoot = workspaceHostDir,
                scope = CommandScope.PROJECT,
                disabled = disabled,
                warnings = warnings,
            )
            all += CustomCommandFs.scanMarkdownDir(
                baseDir = projectClaudeDir(workspaceHostDir),
                allowedRoot = workspaceHostDir,
                scope = CommandScope.PROJECT_CLAUDE,
                disabled = disabled,
                warnings = warnings,
            )
        }
        all += CustomCommandFs.scanMarkdownDir(globalCommandsDir(), filesDir, CommandScope.GLOBAL, disabled, warnings)
        all += BUILTIN_COMMANDS.map { it.copy(enabled = it.name.lowercase() !in disabled) }

        val sortedAll = all.sortedWith(COMMAND_COMPARATOR)
        val effectiveByName = linkedMapOf<String, CustomCommand>()
        sortedAll.forEach { effectiveByName.putIfAbsent(it.name.lowercase(), it) }
        CommandDiscoveryResult(effectiveByName.values.toList(), sortedAll, warnings)
    }

    fun loadAll(workspaceHostDir: File? = null): List<CustomCommand> = discover(workspaceHostDir).effectiveCommands

    fun findCommand(name: String, workspaceHostDir: File? = null): CustomCommand? {
        val target = name.trim().removePrefix("/").lowercase()
        if (target.isEmpty() || target in RESERVED_SYSTEM_COMMANDS) return null
        return loadAll(workspaceHostDir).firstOrNull { it.name.equals(target, ignoreCase = true) }
    }

    fun findEnabledCommand(name: String, workspaceHostDir: File? = null): CustomCommand? =
        findCommand(name, workspaceHostDir)?.takeIf { it.enabled }

    fun expandSlashInvocation(input: String, workspaceHostDir: File? = null): ExpandedCommandInvocation? {
        val (commandName, rawArgs) = CustomCommandExpander.parseSlashInput(input) ?: return null
        if (commandName in RESERVED_SYSTEM_COMMANDS) return null
        val command = findEnabledCommand(commandName, workspaceHostDir) ?: return null
        return CustomCommandExpander.expandCommand(command, rawArgs)
    }

    fun getDisabledCommandNames(): Set<String> = lock.read { readDisabledNamesUnlocked() }

    fun isEnabled(commandName: String): Boolean = commandName.trim().removePrefix("/").lowercase() !in getDisabledCommandNames()

    fun setEnabled(commandName: String, enabled: Boolean) {
        val key = commandName.trim().removePrefix("/").lowercase().ifEmpty { return }
        lock.write {
            val updated = readDisabledNamesUnlocked().toMutableSet()
            if (enabled) updated.remove(key) else updated.add(key)
            SafeFileIo.writeDisabledIdSet(disabledFile, updated, allowedRoot = filesDir)
        }
    }

    fun saveCommand(
        scope: CommandScope,
        name: String,
        description: String,
        template: String,
        argumentHint: String = "",
        mode: CommandMode? = null,
        workspaceHostDir: File? = null,
        previousSourcePath: String? = null,
    ): Result<CustomCommand> = SafeFileIo.safeRunCatching {
        val cleanTemplate = template.trim()
        require(cleanTemplate.isNotEmpty()) { "命令模板正文不能为空" }
        val cleanDesc = description.trim()
        require(cleanDesc.isNotEmpty()) { "命令描述不能为空" }
        saveCommandRaw(
            scope = scope,
            name = name,
            rawMarkdown = CustomCommandParser.formatMarkdown(cleanDesc, cleanTemplate, argumentHint, mode),
            workspaceHostDir = workspaceHostDir,
            previousSourcePath = previousSourcePath,
        ).getOrThrow()
    }

    fun saveCommandRaw(
        scope: CommandScope,
        name: String,
        rawMarkdown: String,
        workspaceHostDir: File? = null,
        previousSourcePath: String? = null,
    ): Result<CustomCommand> = SafeFileIo.safeRunCatching {
        require(scope.isEditable) { "仅支持写入全局或项目（.codeagent/commands）命令" }
        val validatedName = CustomCommandParser.validateCommandNameForStorage(name).getOrThrow()
        require(validatedName !in RESERVED_SYSTEM_COMMANDS) { "命令名 /$validatedName 为系统保留指令，不可覆盖" }
        if (scope.isRepositoryScope) {
            require(validatedName !in BUILTIN_COMMAND_NAMES) { "项目级命令不可劫持内置指令 /$validatedName，请复制到全局后自定义" }
        }
        val contentToWrite = rawMarkdown.trimEnd()
        require(contentToWrite.isNotBlank()) { "命令文件内容不能为空" }
        require(CustomCommandParser.parse(contentToWrite).body.isNotBlank()) { "命令模板正文不能为空" }

        lock.write {
            val (baseDir, allowedRoot) = resolveConfinedEditableBaseDir(scope, workspaceHostDir)
            val targetFile = CustomCommandFs.resolveSafeTargetFile(baseDir, allowedRoot, validatedName)
            require(!Files.isSymbolicLink(targetFile.toPath())) { "拒绝覆盖符号链接命令文件：$validatedName" }
            SafeFileIo.writeTextAtomically(targetFile, contentToWrite + "\n")
            if (!previousSourcePath.isNullOrBlank()) {
                val prevFile = CustomCommandFs.resolveExistingCommandSourceOrNull(baseDir, allowedRoot, previousSourcePath, validatedName)
                if (prevFile != null && prevFile.canonicalFile != targetFile.canonicalFile) {
                    CustomCommandFs.deleteValidatedFile(baseDir, prevFile)
                }
            }
            CustomCommandFs.parseFileToCommand(
                targetFile, CustomCommandParser.toRelativeFilePath(validatedName), scope, readDisabledNamesUnlocked(), null,
            ) ?: error("写入后解析命令模板失败")
        }
    }

    fun deleteCommand(scope: CommandScope, name: String, workspaceHostDir: File? = null): Result<Unit> =
        deleteCommandInternal(scope, name, sourcePath = null, workspaceHostDir = workspaceHostDir)

    fun deleteCommand(command: CustomCommand, workspaceHostDir: File? = null): Result<Unit> =
        deleteCommandInternal(
            command.scope, command.name, command.sourcePath.takeIf { it.isNotBlank() }, workspaceHostDir,
            nonEditableMsg = "内置或 .claude 发现的命令为只读，不可删除",
        )

    private fun deleteCommandInternal(
        scope: CommandScope,
        name: String,
        sourcePath: String?,
        workspaceHostDir: File?,
        nonEditableMsg: String = "仅可删除全局或项目（.codeagent/commands）自定义命令",
    ): Result<Unit> = SafeFileIo.safeRunCatching {
        require(scope.isEditable) { nonEditableMsg }
        val validatedName = CustomCommandParser.validateCommandNameForStorage(name).getOrThrow()
        lock.write {
            val (baseDir, allowedRoot) = resolveConfinedEditableBaseDir(scope, workspaceHostDir)
            val targetFile = if (sourcePath != null) {
                CustomCommandFs.resolveExistingCommandSourceOrNull(baseDir, allowedRoot, sourcePath, validatedName)
                    ?: throw IllegalArgumentException("命令文件路径与作用域不匹配，已拒绝删除")
            } else {
                CustomCommandFs.resolveSafeTargetFile(baseDir, allowedRoot, validatedName)
            }
            CustomCommandFs.deleteValidatedFile(baseDir, targetFile)
        }
    }

    fun copyToGlobal(command: CustomCommand): Result<CustomCommand> = SafeFileIo.safeRunCatching {
        val raw = readRawContent(command)
        require(raw.isNotBlank()) { "无法读取源命令模板内容" }
        saveCommandRaw(CommandScope.GLOBAL, command.name, raw).getOrThrow()
    }

    fun readRawContent(command: CustomCommand): String = lock.read {
        if (command.sourcePath.isNotBlank()) {
            val file = File(command.sourcePath)
            if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
                return@read SafeFileIo.safeRunCatching { SafeFileIo.readTextBounded(file, MAX_COMMAND_FILE_BYTES) }.getOrDefault("")
            }
        }
        CustomCommandParser.formatMarkdown(command.description, command.template, command.argumentHint, command.mode)
    }

    private fun readDisabledNamesUnlocked(): Set<String> =
        SafeFileIo.readDisabledIdSet(disabledFile, stripLeadingSlash = true, allowedRoot = filesDir)

    private fun resolveConfinedEditableBaseDir(scope: CommandScope, workspaceHostDir: File?): Pair<File, File> {
        val pair = when (scope) {
            CommandScope.GLOBAL -> {
                require(!Files.isSymbolicLink(filesDir.toPath())) { "拒绝写入符号链接全局目录" }
                filesDir.mkdirs()
                globalCommandsDir() to filesDir
            }
            CommandScope.PROJECT -> {
                require(workspaceHostDir != null) { "当前未选择工作区，无法操作项目命令" }
                projectCodeAgentDir(workspaceHostDir) to workspaceHostDir
            }
            else -> error("不支持写入作用域：$scope")
        }
        require(PathConfinement.isConfinedWithin(pair.first, pair.second)) { "命令目录越界：$scope" }
        return pair
    }

    companion object {
        const val GLOBAL_COMMANDS_DIR_NAME = "commands"
        const val DISABLED_FILE_NAME = "disabled.json"
        private const val MAX_COMMAND_FILE_BYTES = 128 * 1024
        private val COMMAND_COMPARATOR = compareByDescending<CustomCommand> { it.scope.priority }
            .thenBy { BuiltinCustomCommands.BUILTIN_ORDER[it.name.lowercase()] ?: 100 }
            .thenBy { it.name.lowercase() }

        val RESERVED_SYSTEM_COMMANDS: Set<String> = BuiltinCustomCommands.RESERVED_SYSTEM_COMMANDS
        val BUILTIN_COMMANDS: List<CustomCommand> = BuiltinCustomCommands.BUILTIN_COMMANDS
        val BUILTIN_COMMAND_NAMES: Set<String> = BUILTIN_COMMANDS.mapTo(HashSet()) { it.name.lowercase() }

        fun isReservedCommand(name: String): Boolean = name.trim().removePrefix("/").lowercase() in RESERVED_SYSTEM_COMMANDS
    }
}
