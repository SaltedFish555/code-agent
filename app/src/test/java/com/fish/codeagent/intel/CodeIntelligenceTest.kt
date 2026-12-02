package com.fish.codeagent.intel

import com.fish.codeagent.agent.AgentPromptSections
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolOutputSpillStore
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.runtime.ExecResult
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.runtime.SandboxExecOptions
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration

class CodeIntelligenceTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeContext(
        protectSensitiveFiles: Boolean = true,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        networkMode: SandboxNetworkMode = SandboxNetworkMode.ALLOWLIST_PROXY,
    ): Pair<File, ToolContext> {
        val filesDir = tmp.newFolder("files_${System.nanoTime()}")
        val ws = File(filesDir, "ws").apply { mkdirs() }
        val spillStore = ToolOutputSpillStore(filesDir)
        val ctx = ToolContext(
            conversationId = 42L,
            turnId = "turn_intel",
            workspaceId = "demo",
            workspaceHostDir = ws,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo", protectSensitiveFiles = protectSensitiveFiles),
            checkpointManager = CheckpointManager(filesDir),
            sandboxMode = sandboxMode,
            sandboxConfig = SandboxConfig(
                mode = sandboxMode,
                networkMode = networkMode,
                protectSensitiveFiles = protectSensitiveFiles,
            ),
            toolOutputSpillStore = spillStore,
        )
        return ws to ctx
    }

    private fun writeWorkspaceFile(ws: File, relPath: String, content: String): File =
        File(ws, relPath).apply {
            parentFile?.mkdirs()
            writeText(content)
        }

    @Test
    fun `SymbolOutlineExtractor extracts Kotlin constructs and ignores comments`() {
        val kt = """
            package com.example.auth

            // fun ignoredCommentedOut() {}
            /*
             * class IgnoredBlockComment
             */
            typealias TokenCallback = (String) -> Unit

            enum class AuthRole { ADMIN, USER }

            sealed class AuthState {
                data class Authenticated(val userId: String) : AuthState()
                object SignedOut : AuthState()
            }

            interface TokenStore {
                suspend fun load(id: String): String?
            }

            class TokenService(private val store: TokenStore) {
                suspend fun refresh(
                    token: String,
                    force: Boolean = false,
                ): Result<String> {
                    return Result.success(token)
                }

                companion object Factory {
                    fun create(store: TokenStore) = TokenService(store)
                }
            }
        """.trimIndent()

        val symbols = SymbolOutlineExtractor.extract(kt, SourceLanguage.KOTLIN)
        val names = symbols.map { it.name }.toSet()

        assertTrue("package expected", symbols.any { it.kind == SymbolKind.PACKAGE && it.name == "com.example.auth" })
        assertTrue("typealias expected", symbols.any { it.kind == SymbolKind.TYPE_ALIAS && it.name == "TokenCallback" })
        assertTrue("enum expected", symbols.any { it.kind == SymbolKind.ENUM && it.name == "AuthRole" })
        assertTrue("sealed class expected", symbols.any { it.kind == SymbolKind.CLASS && it.name == "AuthState" })
        assertTrue("data class expected", symbols.any { it.kind == SymbolKind.CLASS && it.name == "Authenticated" })
        assertTrue("object expected", symbols.any { it.kind == SymbolKind.OBJECT && it.name == "SignedOut" })
        assertTrue("interface expected", symbols.any { it.kind == SymbolKind.INTERFACE && it.name == "TokenStore" })
        assertTrue("class expected", symbols.any { it.kind == SymbolKind.CLASS && it.name == "TokenService" })
        assertTrue("companion expected", symbols.any { it.kind == SymbolKind.OBJECT && it.name == "Factory" })

        val refresh = symbols.firstOrNull { it.name == "refresh" }
        assertNotNull(refresh)
        assertEquals(21, refresh!!.line)
        assertTrue(refresh.signature.contains("suspend fun refresh(token: String, force: Boolean = false): Result<String>"))

        assertFalse("line comments must be ignored", "ignoredCommentedOut" in names)
        assertFalse("block comments must be ignored", "IgnoredBlockComment" in names)
    }

    @Test
    fun `SymbolOutlineExtractor extracts Python TypeScript Go Rust Java and Cpp symbols`() {
        val py = """
            ""${'"'}
            def ignored_in_docstring():
                pass
            ""${'"'}
            class AuthClient:
                def __init__(self, endpoint: str) -> None:
                    self.endpoint = endpoint

                async def fetch_token(self, user: str) -> str:
                    return user

            def top_helper(x: int) -> int:
                return x + 1
        """.trimIndent()
        val pySyms = SymbolOutlineExtractor.extract(py, SourceLanguage.PYTHON)
        assertEquals(listOf("AuthClient", "__init__", "fetch_token", "top_helper"), pySyms.map { it.name })
        assertEquals(SymbolKind.CLASS, pySyms[0].kind)
        assertEquals(SymbolKind.METHOD, pySyms[2].kind)
        assertEquals(SymbolKind.FUNCTION, pySyms[3].kind)

        val ts = """
            export interface Session { id: string; }
            export type UserId = string;
            export enum Status { Ready, Failed }
            export class ApiClient {
                async getSession(id: UserId): Promise<Session> {
                    return { id };
                }
            }
            export function formatSession(s: Session): string { return s.id; }
            export const buildHeaders = async (token: string): Promise<Record<string, string>> => {
                return { Authorization: token };
            };
        """.trimIndent()
        val tsSyms = SymbolOutlineExtractor.extract(ts, SourceLanguage.TYPESCRIPT)
        val tsNames = tsSyms.map { it.name }
        assertTrue(tsNames.containsAll(listOf("Session", "UserId", "Status", "ApiClient", "getSession", "formatSession", "buildHeaders")))

        val go = """
            package auth

            type TokenStore interface {
                Get(id string) (string, error)
            }

            type TokenService struct {
                store TokenStore
            }

            func NewTokenService(store TokenStore) *TokenService {
                return &TokenService{store: store}
            }

            func (s *TokenService) Refresh(token string) (string, error) {
                return token, nil
            }
        """.trimIndent()
        val goSyms = SymbolOutlineExtractor.extract(go, SourceLanguage.GO)
        assertTrue(goSyms.any { it.kind == SymbolKind.INTERFACE && it.name == "TokenStore" })
        assertTrue(goSyms.any { it.kind == SymbolKind.STRUCT && it.name == "TokenService" })
        assertTrue(goSyms.any { it.kind == SymbolKind.FUNCTION && it.name == "NewTokenService" })
        assertTrue(goSyms.any { it.kind == SymbolKind.METHOD && it.name == "Refresh" })

        val rust = """
            pub mod auth;
            pub struct Config { pub timeout: u64 }
            pub enum AuthError { Expired, Invalid }
            pub trait Verifier {
                fn verify(&self, token: &str) -> bool;
            }
            impl Verifier for Config {
                fn verify(&self, token: &str) -> bool { !token.is_empty() }
            }
            pub async fn run_check(cfg: &Config) -> Result<(), AuthError> { Ok(()) }
        """.trimIndent()
        val rustSyms = SymbolOutlineExtractor.extract(rust, SourceLanguage.RUST)
        assertTrue(rustSyms.any { it.kind == SymbolKind.MODULE && it.name == "auth" })
        assertTrue(rustSyms.any { it.kind == SymbolKind.STRUCT && it.name == "Config" })
        assertTrue(rustSyms.any { it.kind == SymbolKind.ENUM && it.name == "AuthError" })
        assertTrue(rustSyms.any { it.kind == SymbolKind.TRAIT && it.name == "Verifier" })
        assertTrue(rustSyms.any { it.kind == SymbolKind.IMPL && it.name.contains("Verifier for Config") })
        assertTrue(rustSyms.any { it.kind == SymbolKind.FUNCTION && it.name == "run_check" })

        val java = """
            package com.example;
            public record Token(String raw) {}
            public class Gateway {
                public Token issue(String user) {
                    if (user.isEmpty()) { return new Token(""); }
                    return new Token(user);
                }
            }
        """.trimIndent()
        val javaSyms = SymbolOutlineExtractor.extract(java, SourceLanguage.JAVA)
        assertTrue(javaSyms.any { it.kind == SymbolKind.RECORD && it.name == "Token" })
        assertTrue(javaSyms.any { it.kind == SymbolKind.CLASS && it.name == "Gateway" })
        assertTrue(javaSyms.any { it.kind == SymbolKind.METHOD && it.name == "issue" })
        assertFalse(javaSyms.any { it.name == "if" })

        val cpp = """
            struct PacketHeader { int len; };
            class Parser { int mode; };
            enum class ParseError { None, BadHeader };
            static inline int parse_packet(const char *buf, int len) {
                return len;
            }
        """.trimIndent()
        val cppSyms = SymbolOutlineExtractor.extract(cpp, SourceLanguage.C_CPP)
        assertTrue(cppSyms.any { it.kind == SymbolKind.STRUCT && it.name == "PacketHeader" })
        assertTrue(cppSyms.any { it.kind == SymbolKind.CLASS && it.name == "Parser" })
        assertTrue(cppSyms.any { it.kind == SymbolKind.ENUM && it.name == "ParseError" })
        assertTrue(cppSyms.any { it.kind == SymbolKind.FUNCTION && it.name == "parse_packet" })
    }

    @Test
    fun `RepoMapGenerator skips ignored dirs binary files and sensitive files`() {
        val (ws, ctx) = makeContext(protectSensitiveFiles = true)
        writeWorkspaceFile(ws, "src/app.py", "class App:\n    def run(self):\n        pass\n")
        writeWorkspaceFile(ws, ".git/hooks/pre.py", "def git_hidden(): pass\n")
        writeWorkspaceFile(ws, "node_modules/lib/index.js", "function nodeHidden() {}\n")
        writeWorkspaceFile(ws, "build/Generated.kt", "class BuildHidden\n")
        writeWorkspaceFile(ws, "dist/bundle.js", "function distHidden() {}\n")
        writeWorkspaceFile(ws, "__pycache__/cached.py", "def pycacheHidden(): pass\n")
        writeWorkspaceFile(ws, ".venv/site.py", "def venvHidden(): pass\n")
        writeWorkspaceFile(ws, "target/debug.rs", "fn target_hidden() {}\n")
        writeWorkspaceFile(ws, ".env", "API_KEY=super-secret\n")
        writeWorkspaceFile(ws, ".ssh/helper.py", "def ssh_secret(): pass\n")
        File(ws, "src/binary.kt").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        }

        val result = RepoMapGenerator().generate(ctx.pathGuard, RepoMapRequest())
        assertEquals(1, result.includedFiles)
        assertTrue(result.rendered.contains("src/app.py:"))
        assertTrue(result.rendered.contains("L1: class App"))
        assertFalse(result.rendered.contains("git_hidden"))
        assertFalse(result.rendered.contains("nodeHidden"))
        assertFalse(result.rendered.contains("BuildHidden"))
        assertFalse(result.rendered.contains("distHidden"))
        assertFalse(result.rendered.contains("pycacheHidden"))
        assertFalse(result.rendered.contains("venvHidden"))
        assertFalse(result.rendered.contains("target_hidden"))
        assertFalse(result.rendered.contains(".env"))
        assertFalse(result.rendered.contains("ssh_secret"))
        assertFalse(result.rendered.contains("binary.kt"))
    }

    @Test
    fun `RepoMapGenerator ranks query matches first and enforces maxChars and maxFiles`() {
        val (ws, ctx) = makeContext()
        writeWorkspaceFile(ws, "aaa/AlphaService.kt", "class AlphaService {\n    fun alphaWork() {}\n}\n")
        writeWorkspaceFile(ws, "bbb/BetaService.kt", "class BetaService {\n    fun betaWork() {}\n}\n")
        writeWorkspaceFile(
            ws,
            "zzz/auth/TokenService.kt",
            "class TokenService {\n    fun refresh(token: String): String = token\n}\n",
        )

        val gen = RepoMapGenerator()
        val ranked = gen.generate(ctx.pathGuard, RepoMapRequest(query = "TokenService refresh"))
        assertEquals(1, ranked.matchedQueryFiles)
        val tokenIdx = ranked.rendered.indexOf("zzz/auth/TokenService.kt:")
        val alphaIdx = ranked.rendered.indexOf("aaa/AlphaService.kt:")
        assertTrue("TokenService must rank before AlphaService", tokenIdx in 0 until alphaIdx)

        val cappedChars = gen.generate(ctx.pathGuard, RepoMapRequest(maxChars = 240))
        assertTrue("Output length ${cappedChars.rendered.length} must not exceed 240", cappedChars.rendered.length <= 240)
        assertTrue(cappedChars.truncated)

        val cappedFiles = gen.generate(ctx.pathGuard, RepoMapRequest(query = "TokenService", maxFiles = 1))
        assertEquals(1, cappedFiles.includedFiles)
        assertTrue(cappedFiles.truncated)
        assertTrue(cappedFiles.rendered.contains("zzz/auth/TokenService.kt:"))
        assertFalse(cappedFiles.rendered.contains("AlphaService"))
    }

    @Test
    fun `RepoMapTool rejects path traversal and works in READ_ONLY mode`() = runBlocking {
        val (ws, ctx) = makeContext(protectSensitiveFiles = true, sandboxMode = SandboxMode.READ_ONLY)
        writeWorkspaceFile(ws, "src/core.kt", "class CoreEngine {\n    fun start() {}\n}\n")
        writeWorkspaceFile(ws, ".env", "SECRET=123\n")

        val tool = RepoMapTool()
        assertEquals(ToolRisk.READ_ONLY, tool.risk)

        val ok = tool.execute(buildJsonObject { put("path", "src") }, ctx)
        assertTrue(ok.success)
        assertTrue(ok.output.contains("src/core.kt:"))
        assertTrue(ok.output.contains("L1: class CoreEngine"))

        var traversalBlocked = false
        try {
            tool.execute(buildJsonObject { put("path", "../outside") }, ctx)
        } catch (_: SecurityException) {
            traversalBlocked = true
        }
        assertTrue("Expected ../ traversal to throw SecurityException", traversalBlocked)

        var sensitiveDirectBlocked = false
        try {
            tool.execute(buildJsonObject { put("path", ".env") }, ctx)
        } catch (_: SecurityException) {
            sensitiveDirectBlocked = true
        }
        assertTrue("Expected direct .env target to throw SecurityException", sensitiveDirectBlocked)
    }

    @Test
    fun `ProjectDiagnosticsRunner auto-detects stacks from markers and single target files`() {
        val fakeRunner = ProjectDiagnosticsRunner(FakeDiagnosticsCommandRunner(ready = true))

        val tsDir = tmp.newFolder("stack_ts")
        writeWorkspaceFile(tsDir, "tsconfig.json", "{}")
        assertEquals(DiagnosticsRunnerKind.TYPESCRIPT, fakeRunner.detectStack(tsDir))

        val rustDir = tmp.newFolder("stack_rust")
        writeWorkspaceFile(rustDir, "Cargo.toml", "[package]\nname = \"demo\"\n")
        assertEquals(DiagnosticsRunnerKind.RUST, fakeRunner.detectStack(rustDir))

        val goDir = tmp.newFolder("stack_go")
        writeWorkspaceFile(goDir, "go.mod", "module example.com/demo\n")
        assertEquals(DiagnosticsRunnerKind.GO, fakeRunner.detectStack(goDir))

        val pyDir = tmp.newFolder("stack_py")
        writeWorkspaceFile(pyDir, "pyproject.toml", "[project]\nname = \"demo\"\n")
        assertEquals(DiagnosticsRunnerKind.PYTHON, fakeRunner.detectStack(pyDir))

        val ktDir = tmp.newFolder("stack_kt")
        writeWorkspaceFile(ktDir, "build.gradle.kts", "plugins {}\n")
        assertEquals(DiagnosticsRunnerKind.KOTLIN, fakeRunner.detectStack(ktDir))

        val eslintDir = tmp.newFolder("stack_eslint")
        writeWorkspaceFile(eslintDir, "eslint.config.mjs", "export default [];\n")
        assertEquals(DiagnosticsRunnerKind.ESLINT, fakeRunner.detectStack(eslintDir))

        // Single-file override inside a TS workspace
        val pyScript = writeWorkspaceFile(tsDir, "scripts/check.py", "x = 1\n")
        assertEquals(DiagnosticsRunnerKind.PYTHON, fakeRunner.detectStack(tsDir, pyScript))

        val emptyDir = tmp.newFolder("stack_empty")
        assertNull(fakeRunner.detectStack(emptyDir))
    }

    @Test
    fun `DiagnosticParser parses TypeScript and ESLint diagnostics with severity sorting`() {
        val raw = """
            src/ui.tsx(24,12): warning TS6133: 'unused' is declared but its value is never read.
            file.ts(10,5): error TS2322: Type 'string' is not assignable to type 'number'.
            src/api.ts:18:3: Unexpected console statement. [Error/no-console]
        """.trimIndent()

        val entries = DiagnosticParser.parse(raw)
        assertEquals(3, entries.size)
        // Errors sorted before warnings
        assertEquals(DiagnosticSeverity.ERROR, entries[0].severity)
        assertEquals("file.ts", entries[0].file)
        assertEquals(10, entries[0].line)
        assertEquals(5, entries[0].column)
        assertEquals("TS2322", entries[0].code)
        assertEquals("Type 'string' is not assignable to type 'number'.", entries[0].message)

        assertEquals(DiagnosticSeverity.ERROR, entries[1].severity)
        assertEquals("src/api.ts", entries[1].file)
        assertEquals("no-console", entries[1].code)

        assertEquals(DiagnosticSeverity.WARNING, entries[2].severity)
        assertEquals("src/ui.tsx", entries[2].file)
        assertEquals("TS6133", entries[2].code)

        assertEquals("Found 2 errors, 1 warning", DiagnosticParser.formatSummary(entries))
    }

    @Test
    fun `DiagnosticParser parses Python Ruff concise and py_compile SyntaxError outputs`() {
        val ruffRaw = """
            app.py:12:4: F401 [*] `os` imported but unused
            app.py:20:1: W291 Trailing whitespace
        """.trimIndent()
        val ruffEntries = DiagnosticParser.parse(ruffRaw)
        assertEquals(2, ruffEntries.size)
        assertEquals("app.py", ruffEntries[0].file)
        assertEquals(12, ruffEntries[0].line)
        assertEquals(4, ruffEntries[0].column)
        assertEquals("F401", ruffEntries[0].code)
        assertEquals(DiagnosticSeverity.ERROR, ruffEntries[0].severity)
        assertEquals(DiagnosticSeverity.WARNING, ruffEntries[1].severity)
        assertEquals("W291", ruffEntries[1].code)

        val pyCompileSorry = "Sorry: IndentationError: unexpected indent (src/worker.py, line 14)"
        val sorryEntries = DiagnosticParser.parse(pyCompileSorry)
        assertEquals(1, sorryEntries.size)
        assertEquals("src/worker.py", sorryEntries[0].file)
        assertEquals(14, sorryEntries[0].line)
        assertEquals("IndentationError", sorryEntries[0].code)
        assertEquals("unexpected indent", sorryEntries[0].message)

        val pyCompileTraceback = """
              File "/root/workspace/demo/src/broken.py", line 7
                def foo(:
                        ^
            SyntaxError: invalid syntax
        """.trimIndent()
        val tbEntries = DiagnosticParser.parse(pyCompileTraceback, workspaceGuestPath = "/root/workspace/demo")
        assertEquals(1, tbEntries.size)
        assertEquals("src/broken.py", tbEntries[0].file)
        assertEquals(7, tbEntries[0].line)
        assertEquals("SyntaxError", tbEntries[0].code)
        assertEquals("invalid syntax", tbEntries[0].message)
    }

    @Test
    fun `DiagnosticParser parses Rust Cargo Go vet Kotlin and GCC Clang diagnostics`() {
        val raw = """
            src/main.rs:8:5: error[E0308]: mismatched types
            src/lib.rs:14:9: warning: unused variable: `x`
            # example.com/demo
            ./main.go:15:2: fmt.Printf format %d has arg s of wrong type string
            e: file:///root/workspace/demo/src/Main.kt:12:5 Unresolved reference: bar
            native.c:9:3: warning: unused variable 'k' [-Wunused-variable]
        """.trimIndent()

        val entries = DiagnosticParser.parse(raw, workspaceGuestPath = "/root/workspace/demo")
        assertEquals(5, entries.size)

        val rustErr = entries.first { it.file == "src/main.rs" }
        assertEquals(8, rustErr.line)
        assertEquals(5, rustErr.column)
        assertEquals("E0308", rustErr.code)
        assertEquals(DiagnosticSeverity.ERROR, rustErr.severity)

        val goErr = entries.first { it.file == "main.go" }
        assertEquals(15, goErr.line)
        assertEquals(2, goErr.column)
        assertTrue(goErr.message.contains("fmt.Printf"))

        val ktErr = entries.first { it.file == "src/Main.kt" }
        assertEquals(12, ktErr.line)
        assertEquals(5, ktErr.column)
        assertEquals("Unresolved reference: bar", ktErr.message)

        val clangWarn = entries.first { it.file == "native.c" }
        assertEquals(DiagnosticSeverity.WARNING, clangWarn.severity)
        assertEquals("-Wunused-variable", clangWarn.code)
    }

    @Test
    fun `DiagnosticsTool enforces READ_ONLY OFFLINE sandbox and masks sensitive files`() = runBlocking {
        val (ws, ctx) = makeContext(
            protectSensitiveFiles = true,
            sandboxMode = SandboxMode.FULL_ACCESS,
            networkMode = SandboxNetworkMode.UNRESTRICTED,
        )
        writeWorkspaceFile(ws, "tsconfig.json", "{}")
        writeWorkspaceFile(ws, ".env", "API_TOKEN=secret\n")
        writeWorkspaceFile(ws, ".ssh/id_rsa", "PRIVATE_KEY\n")

        val fake = FakeDiagnosticsCommandRunner(
            ready = true,
            result = ExecResult(
                exitCode = 2,
                stdout = "src/index.ts(10,5): error TS2322: Type 'string' is not assignable to type 'number'.\n",
                stderr = "",
                timedOut = false,
            ),
        )
        val tool = DiagnosticsTool(ProjectDiagnosticsRunner(fake))
        assertEquals(ToolRisk.READ_ONLY, tool.risk)

        val res = tool.execute(buildJsonObject {}, ctx)
        assertTrue(res.success)
        assertTrue(res.output.contains("Found 1 error"))
        assertTrue(res.output.contains("[ERROR] src/index.ts:10:5 (TS2322)"))

        val capturedSandbox = fake.lastSandbox
        assertNotNull(capturedSandbox)
        assertEquals(SandboxMode.READ_ONLY, capturedSandbox!!.mode)
        assertEquals(SandboxNetworkMode.OFFLINE, capturedSandbox.networkMode)
        assertTrue(
            "Expected .env to be masked in READ_ONLY diagnostics sandbox",
            "/root/workspace/demo/.env" in capturedSandbox.maskedSensitiveGuestPaths,
        )
        assertTrue(
            "Expected .ssh directory to be masked via SandboxExecOptions.forWorkspace",
            "/root/workspace/demo/.ssh" in capturedSandbox.maskedSensitiveGuestDirs,
        )
        assertTrue(fake.lastCommand.orEmpty().contains("npx --no-install tsc --noEmit --pretty false"))
    }

    @Test
    fun `DiagnosticsTool gracefully handles missing Debian runtime missing linter and unknown stack`() = runBlocking {
        val (ws, ctx) = makeContext()
        writeWorkspaceFile(ws, "Cargo.toml", "[package]\nname = \"demo\"\n")

        // 1. Debian runtime not installed
        val notReadyTool = DiagnosticsTool(ProjectDiagnosticsRunner(FakeDiagnosticsCommandRunner(ready = false)))
        val notReadyRes = notReadyTool.execute(buildJsonObject {}, ctx)
        assertFalse(notReadyRes.success)
        assertTrue(notReadyRes.output.contains("Debian Linux environment is not installed"))
        assertTrue(notReadyRes.output.contains("repo_map"))

        // 2. Missing linter binary
        val missingCargo = FakeDiagnosticsCommandRunner(
            ready = true,
            result = ExecResult(exitCode = 127, stdout = "__DIAG_TOOL_MISSING__:cargo\n", stderr = "", timedOut = false),
        )
        val missingTool = DiagnosticsTool(ProjectDiagnosticsRunner(missingCargo))
        val missingRes = missingTool.execute(buildJsonObject {}, ctx)
        assertFalse(missingRes.success)
        assertTrue(missingRes.output.contains("cargo"))
        assertTrue(missingRes.output.contains("Install suggestion"))

        // 3. Unrecognized stack
        val (emptyWs, emptyCtx) = makeContext()
        writeWorkspaceFile(emptyWs, "README.md", "# Empty\n")
        val emptyRes = DiagnosticsTool(ProjectDiagnosticsRunner(FakeDiagnosticsCommandRunner(ready = true)))
            .execute(buildJsonObject {}, emptyCtx)
        assertFalse(emptyRes.success)
        assertTrue(emptyRes.output.contains("Could not auto-detect"))
    }

    @Test
    fun `DiagnosticsTool builds stack commands rejects traversal and spills huge outputs`() = runBlocking {
        val (ws, ctx) = makeContext()
        writeWorkspaceFile(ws, "pyproject.toml", "[project]\nname = \"demo\"\n")

        val hugeStdout = (1..300).joinToString("\n") { i ->
            "src/module_$i.py:$i:1: F401 unused import symbol_name_padding_${"x".repeat(40)}"
        }
        val fake = FakeDiagnosticsCommandRunner(
            ready = true,
            result = ExecResult(exitCode = 1, stdout = hugeStdout, stderr = "", timedOut = false),
        )
        val runner = ProjectDiagnosticsRunner(fake)

        // Verify command templates
        val pyCmd = runner.buildCommand(DiagnosticsRunnerKind.PYTHON, ".", targetIsFile = false, workspaceHostDir = ws)
        assertTrue(pyCmd.contains("ruff check"))
        assertTrue(pyCmd.contains("py_compile"))
        val rustCmd = runner.buildCommand(DiagnosticsRunnerKind.RUST, ".", targetIsFile = false, workspaceHostDir = ws)
        assertTrue(rustCmd.contains("cargo check --message-format=short"))
        val goCmd = runner.buildCommand(DiagnosticsRunnerKind.GO, ".", targetIsFile = false, workspaceHostDir = ws)
        assertTrue(goCmd.contains("go vet ./..."))

        val tool = DiagnosticsTool(runner)
        val spilled = tool.execute(buildJsonObject {}, ctx)
        assertTrue(spilled.success)
        assertTrue("Oversized diagnostics should spill to ToolOutputSpillStore", spilled.output.contains("Call read_file(path=\"output://"))

        var traversalBlocked = false
        try {
            tool.execute(buildJsonObject { put("target_path", "../escape") }, ctx)
        } catch (_: SecurityException) {
            traversalBlocked = true
        }
        assertTrue("DiagnosticsTool must block ../ traversal", traversalBlocked)
    }

    @Test
    fun `ToolRegistry and AgentPromptSections wire repo_map and diagnostics cleanly`() {
        val filesDir = tmp.newFolder("reg_files")
        val rtPaths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val registry = ToolRegistry.createDefault(
            runtime = LinuxRuntime(rtPaths),
            httpClient = OkHttpClient(),
        )

        assertEquals(ToolRisk.READ_ONLY, registry.find(RepoMapTool.NAME)?.risk)
        assertEquals(ToolRisk.READ_ONLY, registry.find(DiagnosticsTool.NAME)?.risk)

        val readOnlyNames = registry.readOnlyDefinitions().map { it.function.name }.toSet()
        assertTrue(RepoMapTool.NAME in readOnlyNames)
        assertTrue(DiagnosticsTool.NAME in readOnlyNames)

        val defaultDiscipline = AgentPromptSections.engineeringDisciplineSection(linuxReady = true)
        assertFalse(defaultDiscipline.contains("repo_map"))
        assertFalse(defaultDiscipline.contains("diagnostics"))

        val intelSet = setOf("repo_map", "diagnostics", "read_file", "run_command")
        val discipline = AgentPromptSections.engineeringDisciplineSection(linuxReady = true, exposedTools = intelSet)
        assertTrue(discipline.contains("repo_map"))
        assertTrue(discipline.contains("diagnostics"))

        val plan = AgentPromptSections.planModeSection(exposedTools = intelSet)
        assertTrue(plan.contains("repo_map"))
        assertTrue(plan.contains("diagnostics"))
    }

    @Test
    fun `RepoMapGenerator survives internal symlink loops and enforces single-file size limit`() {
        val (ws, ctx) = makeContext(protectSensitiveFiles = true)
        writeWorkspaceFile(ws, "src/App.kt", "class App { fun run() {} }\n")
        val envFile = writeWorkspaceFile(ws, ".env", "SECRET=1\n")
        Files.createSymbolicLink(File(ws, "aaa_loop").toPath(), ws.toPath())
        Files.createSymbolicLink(File(ws, "src/env_alias.kt").toPath(), envFile.toPath())

        val result = RepoMapGenerator().generate(ctx.pathGuard, RepoMapRequest())
        assertEquals(1, result.includedFiles)
        assertTrue(result.rendered.contains("src/App.kt:"))
        assertFalse(result.rendered.contains("env_alias.kt"))

        // Single file > 512KB is safely skipped rather than OOMing
        val hugeFile = writeWorkspaceFile(ws, "src/Huge.kt", "class Huge {}\n" + " ".repeat(600 * 1024))
        assertTrue(hugeFile.length() > 512 * 1024)
        val hugeRes = RepoMapGenerator().generate(ctx.pathGuard, RepoMapRequest(path = "src/Huge.kt"))
        assertEquals(0, hugeRes.includedFiles)
    }

    @Test
    fun `SymbolOutlineExtractor handles Rust lifetimes Python inline triple quotes and minified lines`() {
        val rustWithLifetimes = """
            pub struct Reader<'a> {
                buf: &'a str, // comment after lifetime
            }
            impl<'a> Reader<'a> {
                pub fn peek(&self) -> char {
                    '{'
                }
            }
            pub fn top_after() {}
        """.trimIndent()
        val rustSyms = SymbolOutlineExtractor.extract(rustWithLifetimes, SourceLanguage.RUST)
        val peek = rustSyms.firstOrNull { it.name == "peek" }
        val topAfter = rustSyms.firstOrNull { it.name == "top_after" }
        assertNotNull(peek)
        assertNotNull(topAfter)
        assertEquals(SymbolKind.METHOD, peek!!.kind)
        assertEquals(SymbolKind.FUNCTION, topAfter!!.kind)

        val pyInlineTriple = """
            DOC = ""${'"'}
            def fake_inside_assigned_multiline():
                pass
            ""${'"'}
            def real_function(x: int) -> int:
                return x
        """.trimIndent()
        val pySyms = SymbolOutlineExtractor.extract(pyInlineTriple, SourceLanguage.PYTHON)
        assertEquals(listOf("real_function"), pySyms.map { it.name })

        // Oversized single minified line does not hang
        val minifiedJs = "function a(){}" + "x".repeat(20_000) + "\nexport function realFn() {}\n"
        val jsSyms = SymbolOutlineExtractor.extract(minifiedJs, SourceLanguage.JAVASCRIPT)
        assertEquals(listOf("realFn"), jsSyms.map { it.name })
    }

    @Test
    fun `DiagnosticParser survives integer overflow strips OSC-8 hyperlinks and parses long Python tracebacks`() {
        val esc = "\u001B"
        val bel = "\u0007"
        val overflowAndOsc = listOf(
            "app.py:99999999999999999999:1: F401 huge line number must not throw",
            "${esc}]8;;file:///root/workspace/demo/src/a.ts${bel}src/a.ts(12,3): error TS2322: bad type${esc}]8;;${bel}",
            "${esc}[?25hsrc/b.rs:5:2: error[E0308]: mismatch",
        ).joinToString("\n")
        val parsed = DiagnosticParser.parse(overflowAndOsc)
        assertEquals(2, parsed.size)
        assertTrue(parsed.any { it.file == "src/a.ts" && it.code == "TS2322" })
        assertTrue(parsed.any { it.file == "src/b.rs" && it.code == "E0308" })

        val longPyTb = """
              File "/root/workspace/demo/app.py", line 42
                result = (
                    foo +
                    bar +
                    baz
                )
                    ^^^
                    ~~~
            TypeError: unsupported operand
        """.trimIndent()
        val pyEntries = DiagnosticParser.parse(longPyTb, workspaceGuestPath = "/root/workspace/demo")
        assertEquals(1, pyEntries.size)
        assertEquals("app.py", pyEntries[0].file)
        assertEquals(42, pyEntries[0].line)
        assertEquals("TypeError", pyEntries[0].code)
    }

    @Test
    fun `ProjectDiagnosticsRunner neutralizes leading-dash filenames uses print0 and preserves hidden Go dirs`() {
        val ws = tmp.newFolder("diag_cmd_ws")
        val runner = ProjectDiagnosticsRunner(FakeDiagnosticsCommandRunner(ready = true))

        val pyFlagFileCmd = runner.buildCommand(DiagnosticsRunnerKind.PYTHON, "--fix", targetIsFile = true, workspaceHostDir = ws)
        assertTrue("Expected -- and ./ prefix before target", pyFlagFileCmd.contains("-- './--fix'"))

        val pyDirCmd = runner.buildCommand(DiagnosticsRunnerKind.PYTHON, "my dir", targetIsFile = false, workspaceHostDir = ws)
        assertTrue("Expected NUL-safe print0/xargs", pyDirCmd.contains("-print0") && pyDirCmd.contains("xargs -0 -r"))
        assertFalse("Must not expand unquoted \$files", pyDirCmd.contains("py_compile \$files"))

        val ktDirCmd = runner.buildCommand(DiagnosticsRunnerKind.KOTLIN, ".", targetIsFile = false, workspaceHostDir = ws)
        assertTrue("Expected NUL-safe kotlinc xargs", ktDirCmd.contains("-print0") && ktDirCmd.contains("xargs -0 -r"))

        val eslintCmd = runner.buildCommand(DiagnosticsRunnerKind.ESLINT, "--fix", targetIsFile = true, workspaceHostDir = ws)
        assertTrue(eslintCmd.contains("-- './--fix'"))

        val hiddenGoCmd = runner.buildCommand(DiagnosticsRunnerKind.GO, ".hidden/pkg", targetIsFile = false, workspaceHostDir = ws)
        assertTrue("Hidden dir leading dot must be preserved: $hiddenGoCmd", hiddenGoCmd.contains("'./.hidden/pkg/...'"))
    }

    @Test
    fun `detectMissingTool ignores TS2307 real diagnostics and exitCode 0 Python handles oversized triple quotes and RepoMap skips symlinked ignored dirs`() = runBlocking {
        // 1. Real tsc TS2307 error mentioning "Cannot find module 'typescript'" must NOT be misclassified as TOOL_MISSING
        val (ws, ctx) = makeContext()
        writeWorkspaceFile(ws, "tsconfig.json", "{}")
        val fakeTsc = FakeDiagnosticsCommandRunner(
            ready = true,
            result = ExecResult(
                exitCode = 2,
                stdout = "src/a.ts(1,1): error TS2307: Cannot find module 'typescript' or its corresponding type declarations.\n",
                stderr = "",
                timedOut = false,
            ),
        )
        val diagRes = DiagnosticsTool(ProjectDiagnosticsRunner(fakeTsc)).execute(buildJsonObject {}, ctx)
        assertTrue("Real TS2307 diagnostics should succeed as OK report, not TOOL_MISSING", diagRes.success)
        assertTrue(diagRes.output.contains("TS2307"))

        // exitCode == 0 with "command not found" in warning output must not trigger TOOL_MISSING
        assertNull(
            DiagnosticsCommandBuilder.detectMissingTool(
                rawOutput = "warning: string 'command not found' checked",
                exitCode = 0,
                runner = DiagnosticsRunnerKind.PYTHON,
                parsedEntriesEmpty = true,
            ),
        )

        // 2. Python oversized single-line triple-quoted literal (>4096 chars) does not leave activeQuote open
        val pyOversized = "DATA = \"\"\"" + "x".repeat(5000) + "\"\"\"\ndef after_big_literal(x: int) -> int:\n    return x\n"
        val pySyms = SymbolOutlineExtractor.extract(pyOversized, SourceLanguage.PYTHON)
        assertEquals(listOf("after_big_literal"), pySyms.map { it.name })

        // 3. RepoMapGenerator skips in-workspace symlink pointing to an ignored dir like node_modules
        val (wsMap, ctxMap) = makeContext()
        writeWorkspaceFile(wsMap, "src/Main.kt", "class Main\n")
        writeWorkspaceFile(wsMap, "node_modules/pkg/index.js", "function depHidden() {}\n")
        val nmDir = File(wsMap, "node_modules")
        Files.createSymbolicLink(File(wsMap, "deps_alias").toPath(), nmDir.toPath())
        val mapRes = RepoMapGenerator().generate(ctxMap.pathGuard, RepoMapRequest())
        assertEquals(1, mapRes.includedFiles)
        assertFalse("Symlinked node_modules must be skipped", mapRes.rendered.contains("depHidden"))
    }

    private class FakeDiagnosticsCommandRunner(
        private val ready: Boolean,
        private val result: ExecResult = ExecResult(0, "", "", timedOut = false),
    ) : DiagnosticsCommandRunner {
        var lastCommand: String? = null
        var lastCwd: String? = null
        var lastSandbox: SandboxExecOptions? = null

        override fun isReady(): Boolean = ready

        override suspend fun exec(
            command: String,
            cwd: String,
            timeout: Duration,
            sandbox: SandboxExecOptions,
        ): ExecResult {
            lastCommand = command
            lastCwd = cwd
            lastSandbox = sandbox
            return result
        }
    }
}
