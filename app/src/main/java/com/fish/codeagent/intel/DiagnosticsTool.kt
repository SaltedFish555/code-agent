package com.fish.codeagent.intel

import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.intVal
import com.fish.codeagent.agent.tools.prop
import com.fish.codeagent.agent.tools.str
import com.fish.codeagent.agent.tools.toolDef
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.runtime.LinuxRuntime
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration.Companion.seconds

class DiagnosticsTool(private val runner: ProjectDiagnosticsRunner) : AgentTool {
    override val name: String = NAME
    override val risk: ToolRisk = ToolRisk.READ_ONLY

    override fun definition(): ToolDefinition = toolDef(
        name = name,
        description = "Run structured static diagnostics (compiler/linter check) in a strictly read-only, offline sandbox. Auto-detects Python (ruff / py_compile), TypeScript (tsc), ESLint, Rust (cargo check), Go (go vet), or Kotlin, and returns structured file:line:col errors and warnings.",
    ) {
        prop(
            name = "target_path",
            type = "string",
            description = "Optional workspace-relative file or subdirectory to inspect (default '.').",
        )
        prop(
            name = "runner",
            type = "string",
            description = "Optional runner override: 'auto' (default), 'python', 'typescript', 'eslint', 'rust', 'go', or 'kotlin'.",
        )
        prop(
            name = "timeout_seconds",
            type = "integer",
            description = "Optional timeout in seconds (default 45, max 120).",
        )
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview = ToolPreview(
        "代码诊断（只读）",
        "${args.str("runner")?.trim().orEmpty().ifEmpty { "auto" }} · ${args.str("target_path")?.trim().orEmpty().ifEmpty { "." }}",
    )

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val rawRunner = args.str("runner")
        val requestedRunner = DiagnosticsRunnerKind.fromId(rawRunner)
            ?: return ToolResult(
                success = false,
                output = "Unknown diagnostics runner '$rawRunner'. Allowed values: auto, python, typescript, eslint, rust, go, kotlin.",
                summary = "无效的 runner：$rawRunner",
            )
        val timeoutSec = (args.intVal("timeout_seconds") ?: ProjectDiagnosticsRunner.DEFAULT_TIMEOUT_SEC)
            .coerceIn(5, ProjectDiagnosticsRunner.MAX_TIMEOUT_SEC)
        val report = runner.run(
            ctx.workspaceHostDir, ctx.workspaceGuestPath, ctx.pathGuard,
            ctx.sandboxConfig.protectSensitiveFiles, args.str("target_path"), requestedRunner, timeoutSec.seconds,
        )
        val spillStore = ctx.toolOutputSpillStore
        val output = if (spillStore != null && report.formattedOutput.length > ToolOutputSpillStore.DEFAULT_INLINE_LIMIT_CHARS) {
            spillStore.spillIfNeeded(ctx.conversationId, name, report.formattedOutput).text
        } else report.formattedOutput
        return ToolResult(report.status == DiagnosticsRunStatus.OK, output, report.summary)
    }

    companion object {
        const val NAME = "diagnostics"
        fun forLinuxRuntime(runtime: LinuxRuntime): DiagnosticsTool = DiagnosticsTool(ProjectDiagnosticsRunner.forLinuxRuntime(runtime))
    }
}
