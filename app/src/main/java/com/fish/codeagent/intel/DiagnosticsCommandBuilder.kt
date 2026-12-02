package com.fish.codeagent.intel

import com.fish.codeagent.common.SafeFileIo
import java.io.File
import java.nio.file.Files
import java.util.Locale

/** Stack detection, hardened shell command construction, missing-tool recognition, and install hints. */
internal object DiagnosticsCommandBuilder {
    internal const val MISSING_SENTINEL = "__DIAG_TOOL_MISSING__:"

    private val PYTHON_MARKERS = setOf("pyproject.toml", "setup.py", "setup.cfg", "requirements.txt", "ruff.toml", ".ruff.toml")
    private val KOTLIN_MARKERS = setOf("build.gradle.kts", "settings.gradle.kts", "build.gradle", "settings.gradle")
    private val ESLINT_MARKERS = setOf(
        "eslint.config.js", "eslint.config.mjs", "eslint.config.cjs",
        ".eslintrc", ".eslintrc.js", ".eslintrc.cjs", ".eslintrc.json", ".eslintrc.yml", ".eslintrc.yaml",
    )
    private val SHALLOW_EXT_MAP = mapOf(
        "py" to DiagnosticsRunnerKind.PYTHON, "ts" to DiagnosticsRunnerKind.TYPESCRIPT, "tsx" to DiagnosticsRunnerKind.TYPESCRIPT,
        "rs" to DiagnosticsRunnerKind.RUST, "go" to DiagnosticsRunnerKind.GO, "kt" to DiagnosticsRunnerKind.KOTLIN,
        "js" to DiagnosticsRunnerKind.ESLINT, "jsx" to DiagnosticsRunnerKind.ESLINT, "mjs" to DiagnosticsRunnerKind.ESLINT,
    )
    private val MISSING_TEXT_HINTS = listOf(
        "command not found", "could not determine executable to run", "not found in path",
        "cannot find module 'typescript'", "cannot find module 'eslint'",
    )

    fun detectStack(workspaceHostDir: File, targetFile: File? = null): DiagnosticsRunnerKind? {
        if (targetFile != null && targetFile.isFile) detectFromSingleFile(workspaceHostDir, targetFile)?.let { return it }
        val searchDirs = buildList {
            if (targetFile != null && targetFile.isDirectory) add(targetFile)
            if (targetFile == null || targetFile.canonicalFile != workspaceHostDir.canonicalFile) add(workspaceHostDir)
        }
        searchDirs.firstNotNullOfOrNull(::detectFromMarkers)?.let { return it }
        return detectFromShallowFileScan(if (targetFile != null && targetFile.isDirectory) targetFile else workspaceHostDir)
    }

    fun buildCommand(
        runner: DiagnosticsRunnerKind,
        targetRel: String,
        targetIsFile: Boolean,
        workspaceHostDir: File,
    ): String {
        val safeTarget = SafeFileIo.shellQuote(toSafePosixTarget(targetRel))
        return when (runner) {
            DiagnosticsRunnerKind.PYTHON -> buildPythonCommand(targetIsFile, safeTarget)
            DiagnosticsRunnerKind.TYPESCRIPT -> buildTypeScriptCommand(targetRel, targetIsFile, workspaceHostDir)
            DiagnosticsRunnerKind.ESLINT -> npxOrDirect("eslint", "eslint --no-cache --format=unix -- $safeTarget")
            DiagnosticsRunnerKind.RUST -> ifToolAvailable(
                "cargo",
                withTempDir("ca_cargo", "CARGO_TARGET_DIR=\"\$tmp_dir\" cargo check --message-format=short --offline"),
            )
            DiagnosticsRunnerKind.GO -> {
                val goTarget = when {
                    targetRel == "." -> "./..."
                    targetIsFile -> safeTarget
                    else -> SafeFileIo.shellQuote("./${targetRel.removePrefix("./").trimEnd('/')}/...")
                }
                ifToolAvailable("go", withTempDir("ca_go", "GOCACHE=\"\$tmp_dir\" go vet $goTarget"))
            }
            DiagnosticsRunnerKind.KOTLIN -> {
                val body = if (targetIsFile) {
                    "kotlinc -d \"\$tmp_dir/out.jar\" $safeTarget"
                } else {
                    "find $safeTarget -maxdepth 4 \\( -name .git -o -name build -o -name .gradle \\) -prune " +
                        "-o -type f -name '*.kt' -print0 | head -z -n 40 | xargs -0 -r kotlinc -d \"\$tmp_dir/out.jar\""
                }
                ifToolAvailable("kotlinc", withTempDir("ca_kt", body))
            }
            DiagnosticsRunnerKind.AUTO -> missingToolStmt("auto")
        }
    }

    fun detectMissingTool(
        rawOutput: String,
        exitCode: Int,
        runner: DiagnosticsRunnerKind,
        parsedEntriesEmpty: Boolean = true,
    ): String? {
        val sentinelIdx = rawOutput.indexOf(MISSING_SENTINEL)
        if (sentinelIdx >= 0) {
            return rawOutput.substring(sentinelIdx + MISSING_SENTINEL.length)
                .lineSequence().firstOrNull()?.trim()?.ifEmpty { runner.id } ?: runner.id
        }
        // Only apply heuristics when command failed AND produced zero structured diagnostics.
        if (exitCode == 0 || !parsedEntriesEmpty) return null
        val lower = rawOutput.lowercase(Locale.US)
        if (exitCode != 127 && MISSING_TEXT_HINTS.none { lower.contains(it) }) return null
        return when (runner) {
            DiagnosticsRunnerKind.PYTHON -> "ruff/python3"
            DiagnosticsRunnerKind.TYPESCRIPT -> "tsc"
            DiagnosticsRunnerKind.ESLINT -> "eslint"
            DiagnosticsRunnerKind.RUST -> "cargo"
            DiagnosticsRunnerKind.GO -> "go"
            DiagnosticsRunnerKind.KOTLIN -> "kotlinc"
            DiagnosticsRunnerKind.AUTO -> "linter"
        }
    }

    fun installHintFor(runner: DiagnosticsRunnerKind): String = when (runner) {
        DiagnosticsRunnerKind.PYTHON -> "Install Python/Ruff via `apt-get install -y python3` or `pip install ruff`."
        DiagnosticsRunnerKind.TYPESCRIPT -> "Install TypeScript locally via `npm install -D typescript` (or `npm install -g typescript`)."
        DiagnosticsRunnerKind.ESLINT -> "Install ESLint locally via `npm install -D eslint`."
        DiagnosticsRunnerKind.RUST -> "Install Rust toolchain via `apt-get install -y cargo rustc` or rustup."
        DiagnosticsRunnerKind.GO -> "Install Go via `apt-get install -y golang-go`."
        DiagnosticsRunnerKind.KOTLIN -> "Install Kotlin compiler (`kotlinc`) or run Gradle compilation via `run_command`."
        DiagnosticsRunnerKind.AUTO -> "Install a supported language toolchain in the Debian environment."
    }

    private fun missingToolStmt(tool: String): String = "echo '${MISSING_SENTINEL}$tool'; exit 127"

    private fun withTempDir(prefix: String, body: String): String =
        "tmp_dir=\$(mktemp -d /tmp/$prefix.XXXXXX) && trap 'rm -rf \"\$tmp_dir\"' EXIT && $body"

    private fun ifToolAvailable(tool: String, body: String): String =
        "if command -v $tool >/dev/null 2>&1; then $body; else ${missingToolStmt(tool)}; fi"

    private fun npxOrDirect(bin: String, cmd: String): String =
        "if command -v npx >/dev/null 2>&1; then npx --no-install $cmd; " +
            "elif command -v $bin >/dev/null 2>&1; then $cmd; else ${missingToolStmt(bin)}; fi"

    private fun toSafePosixTarget(targetRel: String): String {
        val cleaned = targetRel.removePrefix("./")
        return if (targetRel == "." || cleaned.isEmpty()) "." else "./$cleaned"
    }

    private fun buildPythonCommand(targetIsFile: Boolean, safeTarget: String): String {
        val pyBody = if (targetIsFile) {
            "PYTHONPYCACHEPREFIX=\"\$tmp_dir\" python3 -m py_compile $safeTarget"
        } else {
            "find $safeTarget -maxdepth 4 \\( -name .git -o -name .venv -o -name venv -o -name __pycache__ " +
                "-o -name node_modules -o -name build -o -name dist \\) -prune " +
                "-o -type f -name '*.py' -print0 | head -z -n 50 | PYTHONPYCACHEPREFIX=\"\$tmp_dir\" xargs -0 -r python3 -m py_compile"
        }
        return "if command -v ruff >/dev/null 2>&1; then ruff check --no-cache --output-format=concise -- $safeTarget; " +
            "elif command -v python3 >/dev/null 2>&1; then ${withTempDir("ca_py", pyBody)}; " +
            "else ${missingToolStmt("ruff/python3")}; fi"
    }

    private fun buildTypeScriptCommand(targetRel: String, targetIsFile: Boolean, workspaceHostDir: File): String {
        val projectFlag = if (!targetIsFile && targetRel != "." && File(File(workspaceHostDir, targetRel), "tsconfig.json").isFile) {
            " -p ${SafeFileIo.shellQuote("./${targetRel.removePrefix("./")}/tsconfig.json")}"
        } else ""
        return npxOrDirect("tsc", "tsc --noEmit --pretty false$projectFlag")
    }

    private fun detectFromSingleFile(workspaceHostDir: File, file: File): DiagnosticsRunnerKind? =
        when (file.extension.lowercase(Locale.US)) {
            "py", "pyi" -> DiagnosticsRunnerKind.PYTHON
            "ts", "tsx", "mts", "cts" ->
                if (File(workspaceHostDir, "tsconfig.json").isFile || !hasEslintConfig(workspaceHostDir)) DiagnosticsRunnerKind.TYPESCRIPT
                else DiagnosticsRunnerKind.ESLINT
            "js", "jsx", "mjs", "cjs" ->
                if (hasEslintConfig(workspaceHostDir) || !File(workspaceHostDir, "tsconfig.json").isFile) DiagnosticsRunnerKind.ESLINT
                else DiagnosticsRunnerKind.TYPESCRIPT
            "rs" -> DiagnosticsRunnerKind.RUST
            "go" -> DiagnosticsRunnerKind.GO
            "kt", "kts" -> DiagnosticsRunnerKind.KOTLIN
            else -> null
        }

    private fun detectFromMarkers(dir: File): DiagnosticsRunnerKind? = when {
        File(dir, "tsconfig.json").isFile -> DiagnosticsRunnerKind.TYPESCRIPT
        File(dir, "Cargo.toml").isFile -> DiagnosticsRunnerKind.RUST
        File(dir, "go.mod").isFile -> DiagnosticsRunnerKind.GO
        PYTHON_MARKERS.any { File(dir, it).isFile } -> DiagnosticsRunnerKind.PYTHON
        KOTLIN_MARKERS.any { File(dir, it).isFile } -> DiagnosticsRunnerKind.KOTLIN
        hasEslintConfig(dir) -> DiagnosticsRunnerKind.ESLINT
        else -> null
    }

    private fun hasEslintConfig(dir: File): Boolean = ESLINT_MARKERS.any { File(dir, it).isFile }

    private fun detectFromShallowFileScan(baseDir: File): DiagnosticsRunnerKind? {
        val counts = mutableMapOf<DiagnosticsRunnerKind, Int>()
        fun walk(dir: File, depth: Int) {
            if (depth > 3) return
            for (child in dir.listFiles() ?: return) {
                if (Files.isSymbolicLink(child.toPath())) continue
                if (child.isDirectory) {
                    if (child.name !in RepoMapGenerator.IGNORED_DIRS) walk(child, depth + 1)
                } else if (child.isFile) {
                    SHALLOW_EXT_MAP[child.extension.lowercase(Locale.US)]?.let { counts[it] = (counts[it] ?: 0) + 1 }
                }
            }
        }
        walk(baseDir, 0)
        return counts.maxByOrNull { it.value }?.key
    }
}
