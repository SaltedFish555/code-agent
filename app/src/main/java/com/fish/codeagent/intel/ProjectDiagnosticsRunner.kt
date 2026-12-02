package com.fish.codeagent.intel

import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.ExecResult
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class DiagnosticsRunnerKind(val id: String, val displayName: String) {
    AUTO("auto", "Auto"),
    PYTHON("python", "Python"),
    TYPESCRIPT("typescript", "TypeScript"),
    ESLINT("eslint", "ESLint"),
    RUST("rust", "Rust"),
    GO("go", "Go"),
    KOTLIN("kotlin", "Kotlin");

    companion object {
        fun fromId(raw: String?): DiagnosticsRunnerKind? {
            val key = raw?.trim()?.lowercase(Locale.US).orEmpty()
            return if (key.isEmpty()) AUTO else entries.firstOrNull { it.id == key }
        }
    }
}

interface DiagnosticsCommandRunner {
    fun isReady(): Boolean
    suspend fun exec(command: String, cwd: String, timeout: Duration, sandbox: SandboxExecOptions): ExecResult
}

class LinuxDiagnosticsCommandRunner(private val runtime: LinuxRuntime) : DiagnosticsCommandRunner {
    override fun isReady(): Boolean = runtime.isReady()

    override suspend fun exec(
        command: String,
        cwd: String,
        timeout: Duration,
        sandbox: SandboxExecOptions,
    ): ExecResult = runtime.exec(command, cwd = cwd, timeout = timeout, sandbox = sandbox, isDomainAllowed = { false })
}

enum class DiagnosticsRunStatus { OK, RUNTIME_NOT_READY, NO_STACK_DETECTED, TOOL_MISSING, TIMED_OUT, EXECUTION_ERROR }

data class DiagnosticsReport(
    val status: DiagnosticsRunStatus,
    val runner: DiagnosticsRunnerKind?,
    val entries: List<DiagnosticEntry>,
    val summary: String,
    val formattedOutput: String,
    val commandUsed: String? = null,
    val rawOutput: String = "",
)

/**
 * Auto-detects project language/toolchain inside a workspace and executes strictly READ_ONLY + OFFLINE
 * compiler/linter checks, returning structured [DiagnosticEntry] diagnostics.
 */
class ProjectDiagnosticsRunner(private val commandRunner: DiagnosticsCommandRunner) {
    fun detectStack(workspaceHostDir: File, targetFile: File? = null): DiagnosticsRunnerKind? =
        DiagnosticsCommandBuilder.detectStack(workspaceHostDir, targetFile)

    suspend fun run(
        workspaceHostDir: File,
        workspaceGuestPath: String,
        pathGuard: WorkspacePathGuard,
        protectSensitiveFiles: Boolean,
        targetPath: String? = null,
        requestedRunner: DiagnosticsRunnerKind = DiagnosticsRunnerKind.AUTO,
        timeout: Duration = DEFAULT_TIMEOUT_SEC.seconds,
    ): DiagnosticsReport {
        val ready = when (
            val prep = withContext(Dispatchers.IO) {
                prepareRun(workspaceHostDir, workspaceGuestPath, pathGuard, protectSensitiveFiles, targetPath, requestedRunner)
            }
        ) {
            is PreparationResult.EarlyReport -> return prep.report
            is PreparationResult.Ready -> prep
        }

        val execResult = SafeFileIo.safeRunCatching {
            commandRunner.exec(ready.command, ready.guestRoot, timeout, ready.sandbox)
        }.getOrElse { e ->
            return errorReport(
                DiagnosticsRunStatus.EXECUTION_ERROR,
                "${ready.runner.displayName} 诊断执行异常",
                "Diagnostics runner failed (${e.javaClass.simpleName}): ${e.message}",
                ready.runner, ready.command,
            )
        }

        val combinedRaw = listOf(execResult.stdout, execResult.stderr).filter { it.isNotEmpty() }.joinToString("\n").trim()
        if (execResult.timedOut) {
            return errorReport(
                DiagnosticsRunStatus.TIMED_OUT,
                "${ready.runner.displayName} 诊断超时",
                "Diagnostics (${ready.runner.displayName}) timed out after ${timeout.inWholeSeconds}s.",
                ready.runner, ready.command, combinedRaw,
            )
        }

        val entries = DiagnosticParser.parse(combinedRaw, workspaceGuestPath = ready.guestRoot)
        DiagnosticsCommandBuilder.detectMissingTool(combinedRaw, execResult.exitCode, ready.runner, entries.isEmpty())?.let { missing ->
            return errorReport(
                DiagnosticsRunStatus.TOOL_MISSING,
                "缺少诊断工具：$missing",
                "Required ${ready.runner.displayName} linter/compiler ($missing) is not installed in the Debian environment.\n" +
                    "Install suggestion: ${DiagnosticsCommandBuilder.installHintFor(ready.runner)}",
                ready.runner, ready.command, combinedRaw,
            )
        }

        val summaryLine = DiagnosticParser.formatSummary(entries)
        val formatted = buildString {
            appendLine("Diagnostics (${ready.runner.displayName}): $summaryLine")
            if (entries.isNotEmpty()) {
                entries.forEach { appendLine(DiagnosticParser.formatEntry(it)) }
            } else if (!execResult.isSuccess && combinedRaw.isNotEmpty()) {
                appendLine("Runner exited with code ${execResult.exitCode} (unstructured output):")
                appendLine(combinedRaw.take(UNSTRUCTURED_RAW_LIMIT))
            }
        }.trimEnd()

        return DiagnosticsReport(
            status = if (execResult.isSuccess || entries.isNotEmpty()) DiagnosticsRunStatus.OK else DiagnosticsRunStatus.EXECUTION_ERROR,
            runner = ready.runner,
            entries = entries,
            summary = "${ready.runner.displayName}: $summaryLine",
            formattedOutput = formatted,
            commandUsed = ready.command,
            rawOutput = combinedRaw,
        )
    }

    internal fun buildCommand(
        runner: DiagnosticsRunnerKind,
        targetRel: String,
        targetIsFile: Boolean,
        workspaceHostDir: File,
    ): String = DiagnosticsCommandBuilder.buildCommand(runner, targetRel, targetIsFile, workspaceHostDir)

    private sealed interface PreparationResult {
        data class EarlyReport(val report: DiagnosticsReport) : PreparationResult
        data class Ready(
            val runner: DiagnosticsRunnerKind,
            val guestRoot: String,
            val command: String,
            val sandbox: SandboxExecOptions,
        ) : PreparationResult
    }

    private fun prepareRun(
        workspaceHostDir: File,
        workspaceGuestPath: String,
        pathGuard: WorkspacePathGuard,
        protectSensitiveFiles: Boolean,
        targetPath: String?,
        requestedRunner: DiagnosticsRunnerKind,
    ): PreparationResult {
        val targetFile = pathGuard.resolve(targetPath)
        val targetRel = pathGuard.relativeDisplayPath(targetFile)
        if (!targetFile.exists()) {
            return PreparationResult.EarlyReport(
                errorReport(DiagnosticsRunStatus.EXECUTION_ERROR, "目标路径不存在：$targetRel", "Target path not found: $targetRel"),
            )
        }
        if (!commandRunner.isReady()) {
            return PreparationResult.EarlyReport(
                errorReport(
                    DiagnosticsRunStatus.RUNTIME_NOT_READY,
                    "Debian 环境未安装",
                    "Built-in Debian Linux environment is not installed yet, so compiler/linter diagnostics cannot execute.\n" +
                        "Ask the user to install the Debian Linux environment from the Terminal or Settings tab.\n" +
                        "Note: pure Kotlin tools (`repo_map`, `read_file`, `grep`, `glob`) remain available without Linux.",
                ),
            )
        }
        val resolvedRunner = if (requestedRunner == DiagnosticsRunnerKind.AUTO) detectStack(workspaceHostDir, targetFile) else requestedRunner
        if (resolvedRunner == null) {
            return PreparationResult.EarlyReport(
                errorReport(
                    DiagnosticsRunStatus.NO_STACK_DETECTED,
                    "未识别到项目语言/工具链",
                    "Could not auto-detect a supported linter/compiler stack in '$targetRel'.\n" +
                        "Supported runners: python (ruff / py_compile), typescript (tsc), eslint, rust (cargo check), go (go vet), kotlin (kotlinc).\n" +
                        "Pass `runner` explicitly or ensure project config files (tsconfig.json, Cargo.toml, go.mod, pyproject.toml) exist.",
                ),
            )
        }
        val guestRoot = workspaceGuestPath.trimEnd('/').ifEmpty { "/root" }
        val sandbox = SandboxExecOptions.forWorkspace(
            mode = SandboxMode.READ_ONLY,
            sandboxConfig = SandboxConfig(
                mode = SandboxMode.READ_ONLY,
                networkMode = SandboxNetworkMode.OFFLINE,
                protectSensitiveFiles = protectSensitiveFiles,
            ),
            workspaceHostDir = workspaceHostDir,
            workspaceGuestPath = guestRoot,
        )
        return PreparationResult.Ready(
            runner = resolvedRunner,
            guestRoot = guestRoot,
            command = buildCommand(resolvedRunner, targetRel, targetFile.isFile, workspaceHostDir),
            sandbox = sandbox,
        )
    }

    private fun errorReport(
        status: DiagnosticsRunStatus,
        summary: String,
        formattedOutput: String,
        runner: DiagnosticsRunnerKind? = null,
        commandUsed: String? = null,
        rawOutput: String = "",
    ): DiagnosticsReport = DiagnosticsReport(status, runner, emptyList(), summary, formattedOutput, commandUsed, rawOutput)

    companion object {
        const val DEFAULT_TIMEOUT_SEC = 45
        const val MAX_TIMEOUT_SEC = 120
        private const val UNSTRUCTURED_RAW_LIMIT = 4000

        fun forLinuxRuntime(runtime: LinuxRuntime): ProjectDiagnosticsRunner =
            ProjectDiagnosticsRunner(LinuxDiagnosticsCommandRunner(runtime))
    }
}
