package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.AgentPromptSections
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ApplyPatchAndFileOpsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private data class TestEnv(
        val filesDir: File,
        val wsDir: File,
        val checkpoints: CheckpointManager,
        val spillStore: ToolOutputSpillStore,
        val ctx: ToolContext,
    )

    private fun makeEnv(
        conversationId: Long = 1L,
        turnId: String = "turn_1",
        protectSensitiveFiles: Boolean = false,
        maxSpillFiles: Int = ToolOutputSpillStore.DEFAULT_MAX_FILES,
        maxSpillBytes: Long = ToolOutputSpillStore.DEFAULT_MAX_TOTAL_BYTES,
    ): TestEnv {
        val filesDir = tmp.newFolder("files_${System.nanoTime()}")
        val wsDir = File(filesDir, "ws").apply { mkdirs() }
        val checkpoints = CheckpointManager(filesDir)
        val spillStore = ToolOutputSpillStore(filesDir, maxSpillFiles, maxSpillBytes)
        val ctx = ToolContext(
            conversationId = conversationId,
            turnId = turnId,
            workspaceId = "demo",
            workspaceHostDir = wsDir,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(wsDir, "/root/workspace/demo", protectSensitiveFiles = protectSensitiveFiles),
            checkpointManager = checkpoints,
            toolOutputSpillStore = spillStore,
        )
        return TestEnv(filesDir, wsDir, checkpoints, spillStore, ctx)
    }

    @Test
    fun `codex apply_patch handles Add Update Move and Delete atomically with rich preview`() = runBlocking {
        val env = makeEnv()
        File(env.wsDir, "src/App.kt").apply {
            parentFile?.mkdirs()
            writeText("fun greet() {\n    println(\"old\")\n}\n")
        }
        File(env.wsDir, "src/OldUtil.kt").apply {
            writeText("object OldUtil {\n    val version = 1\n}\n")
        }
        File(env.wsDir, "src/Deprecated.kt").apply {
            writeText("// delete me\n")
        }

        val patch = """
            *** Begin Patch
            *** Add File: src/Added.kt
            +package demo
            +
            +fun added(): Int = 42
            *** Update File: src/App.kt
            @@ fun greet() {
            -    println("old")
            +    println("new")
            *** Update File: src/OldUtil.kt
            *** Move to: src/NewUtil.kt
            @@
            -object OldUtil {
            -    val version = 1
            +object NewUtil {
            +    val version = 2
             }
            *** Delete File: src/Deprecated.kt
            *** End Patch
        """.trimIndent()

        val tool = ApplyPatchTool()
        val args = buildJsonObject { put("patch", patch) }
        val preview = tool.preview(args, env.ctx)
        assertTrue(preview.title.contains("修改 2 文件"))
        assertTrue(preview.title.contains("新增 1 文件"))
        assertTrue(preview.title.contains("删除 1 文件"))
        assertTrue(preview.diff.contains("+++ b/src/Added.kt"))
        assertTrue(preview.diff.contains("+++ /dev/null"))
        assertTrue(preview.diff.contains("--- a/src/OldUtil.kt"))
        assertTrue(preview.diff.contains("+++ b/src/NewUtil.kt"))

        val res = tool.execute(args, env.ctx)
        assertTrue(res.output, res.success)
        assertEquals("package demo\n\nfun added(): Int = 42\n", File(env.wsDir, "src/Added.kt").readText())
        assertEquals("fun greet() {\n    println(\"new\")\n}\n", File(env.wsDir, "src/App.kt").readText())
        assertFalse(File(env.wsDir, "src/OldUtil.kt").exists())
        assertEquals("object NewUtil {\n    val version = 2\n}\n", File(env.wsDir, "src/NewUtil.kt").readText())
        assertFalse(File(env.wsDir, "src/Deprecated.kt").exists())
    }

    @Test
    fun `apply_patch writes zero files on hunk mismatch and reports closest match`() = runBlocking {
        val env = makeEnv()
        val fileA = File(env.wsDir, "a.kt").apply { writeText("val a = 1\n") }
        val fileB = File(env.wsDir, "b.kt").apply { writeText("fun compute() {\n    val total = 10\n    return total\n}\n") }

        val badPatch = """
            *** Begin Patch
            *** Add File: created_never.kt
            +should never be written
            *** Update File: a.kt
            @@
            -val a = 1
            +val a = 2
            *** Update File: b.kt
            @@
            -    val total = 999
            +    val total = 1000
            *** End Patch
        """.trimIndent()

        val res = ApplyPatchTool().execute(buildJsonObject { put("patch", badPatch) }, env.ctx)
        assertFalse(res.success)
        assertTrue(res.output.contains("0 files modified"))
        assertTrue(res.output.contains("b.kt"))
        assertTrue(res.output.contains("Closest match"))
        // Verify strict all-or-nothing atomicity: zero mutations on disk!
        assertFalse(File(env.wsDir, "created_never.kt").exists())
        assertEquals("val a = 1\n", fileA.readText())
        assertTrue(fileB.readText().contains("val total = 10"))
    }

    @Test
    fun `apply_patch gracefully parses standard unified diff fallback`() = runBlocking {
        val env = makeEnv()
        File(env.wsDir, "calc.py").writeText("def add(a, b):\n    return a + b\n")
        File(env.wsDir, "unused.py").writeText("x = 1\n")

        val unifiedDiff = """
            diff --git a/calc.py b/calc.py
            --- a/calc.py
            +++ b/calc.py
            @@ -1,2 +1,3 @@
             def add(a, b):
            -    return a + b
            +    # sum two numbers
            +    return a + b
            --- /dev/null
            +++ b/notes.txt
            @@ -0,0 +1,2 @@
            +hello
            +world
            --- a/unused.py
            +++ /dev/null
            @@ -1 +0,0 @@
            -x = 1
        """.trimIndent()

        val res = ApplyPatchTool().execute(buildJsonObject { put("patch", unifiedDiff) }, env.ctx)
        assertTrue(res.output, res.success)
        assertEquals("def add(a, b):\n    # sum two numbers\n    return a + b\n", File(env.wsDir, "calc.py").readText())
        assertEquals("hello\nworld\n", File(env.wsDir, "notes.txt").readText())
        assertFalse(File(env.wsDir, "unused.py").exists())
    }

    @Test
    fun `apply_patch supports trimmed whitespace fallback and rejects ambiguous hunks`() = runBlocking {
        val env = makeEnv()
        val indented = File(env.wsDir, "Service.kt").apply {
            writeText(
                "class Service {\n" +
                    "        fun run() {\n" +
                    "            println(\"start\")\n" +
                    "        }\n" +
                    "}\n",
            )
        }

        // Hunk has 4-space indentation instead of 8-space; trimmed fallback preserves 8-space alignment.
        val trimmedPatch = """
            *** Begin Patch
            *** Update File: Service.kt
            @@
                fun run() {
            -        println("start")
            +        println("done")
                }
            *** End Patch
        """.trimIndent()

        val ok = ApplyPatchTool().execute(buildJsonObject { put("patch", trimmedPatch) }, env.ctx)
        assertTrue(ok.output, ok.success)
        assertEquals(
            "class Service {\n" +
                "        fun run() {\n" +
                "            println(\"done\")\n" +
                "        }\n" +
                "}\n",
            indented.readText(),
        )

        // Duplicate matching blocks without disambiguating context must be rejected.
        val dupFile = File(env.wsDir, "Dup.kt").apply {
            writeText("fun a() {\n    return 1\n}\nfun b() {\n    return 1\n}\n")
        }
        val ambiguousPatch = """
            *** Begin Patch
            *** Update File: Dup.kt
            @@
            -    return 1
            +    return 2
            *** End Patch
        """.trimIndent()
        val ambRes = ApplyPatchTool().execute(buildJsonObject { put("patch", ambiguousPatch) }, env.ctx)
        assertFalse(ambRes.success)
        assertTrue(ambRes.output.contains("matched 2 locations"))
        assertEquals("fun a() {\n    return 1\n}\nfun b() {\n    return 1\n}\n", dupFile.readText())
    }

    @Test
    fun `Checkpoint undo cleanly reverts multi-file apply_patch including deleted and moved files`() = runBlocking {
        val env = makeEnv()
        val existing = File(env.wsDir, "existing.txt").apply { writeText("before\n") }
        val movedSrc = File(env.wsDir, "old_loc.txt").apply { writeText("move_me\n") }
        val deleted = File(env.wsDir, "gone.txt").apply { writeText("restore_me\n") }

        val patch = """
            *** Begin Patch
            *** Add File: brand_new.txt
            +created
            *** Update File: existing.txt
            @@
            -before
            +after
            *** Update File: old_loc.txt
            *** Move to: nested/new_loc.txt
            @@
            -move_me
            +moved_and_edited
            *** Delete File: gone.txt
            *** End Patch
        """.trimIndent()

        val res = ApplyPatchTool().execute(buildJsonObject { put("patch", patch) }, env.ctx)
        assertTrue(res.output, res.success)
        assertTrue(File(env.wsDir, "brand_new.txt").exists())
        assertTrue(File(env.wsDir, "nested/new_loc.txt").exists())
        assertFalse(movedSrc.exists())
        assertFalse(deleted.exists())

        val rollback = env.checkpoints.rollbackLastTurn(env.ctx.conversationId) { env.wsDir }
        assertTrue(rollback.isSuccess)
        assertFalse("Added file must be removed on undo", File(env.wsDir, "brand_new.txt").exists())
        assertEquals("before\n", existing.readText())
        assertTrue("Moved source must be restored on undo", movedSrc.exists())
        assertEquals("move_me\n", movedSrc.readText())
        assertFalse("Moved destination must be removed on undo", File(env.wsDir, "nested/new_loc.txt").exists())
        assertTrue("Deleted file must be restored on undo", deleted.exists())
        assertEquals("restore_me\n", deleted.readText())
    }

    @Test
    fun `SensitiveFileGuard and WorkspacePathGuard block apply_patch and write_file on dot-env and escapes`() = runBlocking {
        val env = makeEnv(protectSensitiveFiles = true)
        val secretEnv = File(env.wsDir, ".env").apply { writeText("API_KEY=secret123\n") }
        val safeFile = File(env.wsDir, "safe.txt").apply { writeText("ok\n") }

        val patchEnv = """
            *** Begin Patch
            *** Update File: .env
            @@
            -API_KEY=secret123
            +API_KEY=hacked
            *** End Patch
        """.trimIndent()
        val patchRes = ApplyPatchTool().execute(buildJsonObject { put("patch", patchEnv) }, env.ctx)
        assertFalse(patchRes.success)
        assertEquals("API_KEY=secret123\n", secretEnv.readText())

        val escapePatch = """
            *** Begin Patch
            *** Add File: ../outside.txt
            +escaped
            *** End Patch
        """.trimIndent()
        val escapeRes = ApplyPatchTool().execute(buildJsonObject { put("patch", escapePatch) }, env.ctx)
        assertFalse(escapeRes.success)
        assertFalse(File(env.wsDir.parentFile, "outside.txt").exists())

        val deleteEnvPatch = """
            *** Begin Patch
            *** Delete File: .env
            *** End Patch
        """.trimIndent()
        val deleteRes = ApplyPatchTool().execute(buildJsonObject { put("patch", deleteEnvPatch) }, env.ctx)
        assertFalse("apply_patch delete must block .env", deleteRes.success)
        assertTrue(secretEnv.exists())

        var writeBlocked = false
        try {
            WriteFileTool().execute(
                buildJsonObject {
                    put("path", ".env")
                    put("content", "HACKED=1\n")
                },
                env.ctx,
            )
        } catch (_: SecurityException) {
            writeBlocked = true
        }
        assertTrue("WriteFileTool must block overwriting .env", writeBlocked)
        assertTrue(safeFile.exists())
        assertEquals("API_KEY=secret123\n", secretEnv.readText())
    }

    @Test
    fun `ApplyPatchTool rejects deleting directories and Checkpoint restores deleted and overwritten files`() = runBlocking {
        val env = makeEnv()
        val dir = File(env.wsDir, "folder").apply { mkdirs() }
        val inner = File(dir, "keep.txt").apply { writeText("important\n") }
        val dst = File(env.wsDir, "dst.txt").apply { writeText("original destination\n") }
        val patchTool = ApplyPatchTool()

        val dirDeletePatch = """
            *** Begin Patch
            *** Delete File: folder
            *** End Patch
        """.trimIndent()
        val dirRes = patchTool.execute(buildJsonObject { put("patch", dirDeletePatch) }, env.ctx)
        assertFalse(dirRes.success)
        assertTrue(dirRes.output.contains("directory", ignoreCase = true))
        assertTrue(inner.exists())

        val deletePatch = """
            *** Begin Patch
            *** Delete File: folder/keep.txt
            *** End Patch
        """.trimIndent()
        val fileRes = patchTool.execute(buildJsonObject { put("patch", deletePatch) }, env.ctx)
        assertTrue(fileRes.output, fileRes.success)
        assertFalse(inner.exists())
        assertTrue(fileRes.diff.contains("-important"))

        val writeRes = WriteFileTool().execute(
            buildJsonObject {
                put("path", "dst.txt")
                put("content", "overwritten destination\n")
            },
            env.ctx,
        )
        assertTrue(writeRes.output, writeRes.success)
        assertEquals("overwritten destination\n", dst.readText())

        val rollback = env.checkpoints.rollbackLastTurn(env.ctx.conversationId) { env.wsDir }
        assertTrue(rollback.isSuccess)
        assertTrue(inner.exists())
        assertEquals("important\n", inner.readText())
        assertEquals("original destination\n", dst.readText())
    }

    @Test
    fun `EditFileTool supports CRLF normalization and line-trimmed fallback while preserving uniqueness`() = runBlocking {
        val env = makeEnv()
        val editTool = EditFileTool()

        // Tier 2: CRLF file matched with LF old_text preserves CRLF endings
        val crlfFile = File(env.wsDir, "win.txt").apply {
            writeText("line1\r\nline2\r\nline3\r\n")
        }
        val crlfRes = editTool.execute(
            buildJsonObject {
                put("path", "win.txt")
                put("old_text", "line1\nline2")
                put("new_text", "line1\nline2_updated")
            },
            env.ctx,
        )
        assertTrue(crlfRes.output, crlfRes.success)
        assertEquals("line1\r\nline2_updated\r\nline3\r\n", crlfFile.readText())

        // Tier 3: Line-trimmed match preserves original 8-space indentation alignment
        val indentFile = File(env.wsDir, "Indent.kt").apply {
            writeText(
                "class Demo {\n" +
                    "        fun calc(x: Int): Int {\n" +
                    "            return x + 1\n" +
                    "        }\n" +
                    "}\n",
            )
        }
        val trimRes = editTool.execute(
            buildJsonObject {
                put("path", "Indent.kt")
                put("old_text", "    fun calc(x: Int): Int {\n        return x + 1\n    }")
                put("new_text", "    fun calc(x: Int): Int {\n        val doubled = x * 2\n        return doubled\n    }")
            },
            env.ctx,
        )
        assertTrue(trimRes.output, trimRes.success)
        assertEquals(
            "class Demo {\n" +
                "        fun calc(x: Int): Int {\n" +
                "            val doubled = x * 2\n" +
                "            return doubled\n" +
                "        }\n" +
                "}\n",
            indentFile.readText(),
        )

        // Uniqueness still strictly enforced in Tier 3 unless replace_all=true
        val dupTrim = File(env.wsDir, "DupTrim.kt").apply {
            writeText("    val k = 1\n        val k = 1\n")
        }
        val amb = editTool.execute(
            buildJsonObject {
                put("path", "DupTrim.kt")
                put("old_text", "val k = 1")
                put("new_text", "val k = 2")
            },
            env.ctx,
        )
        assertFalse(amb.success)
        assertTrue(amb.output.contains("matched 2 times"))

        val repAll = editTool.execute(
            buildJsonObject {
                put("path", "DupTrim.kt")
                put("old_text", "val k = 1")
                put("new_text", "val k = 2")
                put("replace_all", true)
            },
            env.ctx,
        )
        assertTrue(repAll.output, repAll.success)
        assertEquals("    val k = 2\n        val k = 2\n", dupTrim.readText())
    }

    @Test
    fun `EditFileTool reports closest matching line snippet when old_text is not found`() = runBlocking {
        val env = makeEnv()
        File(env.wsDir, "Config.kt").writeText(
            "object Config {\n" +
                "    const val TIMEOUT_MS = 30_000L\n" +
                "    const val RETRY_LIMIT = 3\n" +
                "}\n",
        )

        val res = EditFileTool().execute(
            buildJsonObject {
                put("path", "Config.kt")
                put("old_text", "const val TIMEOUT_MS = 60_000L")
                put("new_text", "const val TIMEOUT_MS = 90_000L")
            },
            env.ctx,
        )
        assertFalse(res.success)
        assertTrue(res.output.contains("Closest match around lines"))
        assertTrue(res.output.contains("2:     const val TIMEOUT_MS = 30_000L"))
    }

    @Test
    fun `ToolOutputSpillStore spills large output and ReadToolOutputTool supports range cap regex and traversal guard`() = runBlocking {
        val env = makeEnv(conversationId = 42L)
        val rawOutput = (1..600).joinToString("\n") { i ->
            val tag = if (i == 320 || i == 450) "ERROR_MARKER_$i" else "info_payload_line"
            "Line $i: $tag " + "x".repeat(40)
        }
        assertTrue(rawOutput.length > ToolOutputSpillStore.DEFAULT_INLINE_LIMIT_CHARS)

        val spill = env.spillStore.spillIfNeeded(42L, "run_command", rawOutput)
        assertTrue(spill.spilled)
        val outputId = spill.outputId
        assertNotNull(outputId)
        assertTrue(spill.text.contains("Output truncated: full 600 lines"))
        assertTrue(spill.text.contains("output://$outputId"))
        assertTrue(spill.text.contains("Call read_file(path=\"output://$outputId\""))

        val persistedFile = File(env.filesDir, "tool_outputs/42/$outputId.log")
        assertTrue("Spilled log must be stored under filesDir/tool_outputs/<convId>/", persistedFile.isFile)

        val reader = ReadToolOutputTool()
        // Range read of omitted middle section
        val rangeRes = reader.execute(
            buildJsonObject {
                put("output_id", outputId!!)
                put("start_line", 319)
                put("end_line", 322)
            },
            env.ctx,
        )
        assertTrue(rangeRes.output, rangeRes.success)
        assertTrue(rangeRes.output.contains("320: Line 320: ERROR_MARKER_320"))
        assertTrue(rangeRes.output.contains("lines 319-322 of 600"))

        // Enforces 250-line per-call cap
        val cappedRes = reader.execute(
            buildJsonObject {
                put("output_id", outputId!!)
                put("start_line", 1)
                put("end_line", 500)
            },
            env.ctx,
        )
        assertTrue(cappedRes.success)
        assertTrue(cappedRes.output.contains("lines 1-250 of 600"))
        assertTrue(cappedRes.output.contains("pass start_line=251"))

        // Regex filter mode
        val regexRes = reader.execute(
            buildJsonObject {
                put("output_id", outputId!!)
                put("pattern", "error_marker_\\d+")
                put("case_sensitive", false)
            },
            env.ctx,
        )
        assertTrue(regexRes.output, regexRes.success)
        assertTrue(regexRes.output.contains("320: Line 320: ERROR_MARKER_320"))
        assertTrue(regexRes.output.contains("450: Line 450: ERROR_MARKER_450"))
        assertTrue(regexRes.output.contains("matched 2 of 600"))

        // Path traversal & cross-conversation isolation must fail safely
        val traversal = reader.execute(
            buildJsonObject { put("output_id", "../42/$outputId") },
            env.ctx,
        )
        assertFalse(traversal.success)
        assertTrue(traversal.output.contains("Invalid output_id"))

        val wrongConvCtx = env.ctx.copy(conversationId = 99L)
        val crossConv = reader.execute(
            buildJsonObject { put("output_id", outputId!!) },
            wrongConvCtx,
        )
        assertFalse(crossConv.success)
        assertTrue(crossConv.output.contains("not found"))
    }

    @Test
    fun `ToolOutputSpillStore prunes oldest files beyond file count and byte caps`() {
        // File count cap pruning
        val countDir = tmp.newFolder("spill_count")
        val countStore = ToolOutputSpillStore(countDir, maxFiles = 4, maxTotalBytes = 1024 * 1024L)
        val savedIds = (1..7).map { idx ->
            countStore.saveOutput(1L, "run_command", "log #$idx content\n").outputId
        }
        assertEquals(4, countStore.listSpilledFiles().size)
        // Oldest 3 pruned, newest 4 kept
        for (i in 0..2) {
            assertTrue("Old output ${savedIds[i]} should be pruned", countStore.resolveOutputFile(1L, savedIds[i]).isFailure)
        }
        for (i in 3..6) {
            assertTrue("Recent output ${savedIds[i]} should remain", countStore.resolveOutputFile(1L, savedIds[i]).isSuccess)
        }

        // Byte cap pruning
        val byteDir = tmp.newFolder("spill_bytes")
        val byteStore = ToolOutputSpillStore(byteDir, maxFiles = 40, maxTotalBytes = 5_000L)
        val first = byteStore.saveOutput(1L, "grep", "A".repeat(2_200)).outputId
        val second = byteStore.saveOutput(1L, "grep", "B".repeat(2_200)).outputId
        val third = byteStore.saveOutput(1L, "grep", "C".repeat(2_200)).outputId
        assertTrue(byteStore.resolveOutputFile(1L, first).isFailure)
        assertTrue(byteStore.resolveOutputFile(1L, second).isSuccess)
        assertTrue(byteStore.resolveOutputFile(1L, third).isSuccess)
        assertTrue(byteStore.listSpilledFiles().sumOf { it.length() } <= 5_000L)
    }

    @Test
    fun `GrepTool and WebFetchTool spill oversized outputs and ToolRegistry registers new tools with proper risks`() = runBlocking {
        val env = makeEnv()
        // Create a workspace file producing >16KB of grep hits
        File(env.wsDir, "big.log").writeText(
            (1..300).joinToString("\n") { i -> "MATCH_TARGET entry=$i " + "payload".repeat(12) },
        )
        val grepRes = GrepTool().execute(buildJsonObject { put("pattern", "MATCH_TARGET") }, env.ctx)
        assertTrue(grepRes.success)
        assertTrue(grepRes.output.contains("Call read_file(path=\"output://"))

        // WebFetchTool spills oversized response body
        val server = MockWebServer()
        server.start()
        try {
            val largeBody = (1..400).joinToString("\n") { i -> "Doc line $i: " + "content".repeat(10) }
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/plain; charset=utf-8")
                    .setBody(largeBody),
            )
            val fetchRes = WebFetchTool(OkHttpClient()).execute(
                buildJsonObject { put("url", server.url("/big.txt").toString()) },
                env.ctx,
            )
            assertTrue(fetchRes.success)
            assertTrue(fetchRes.output.contains("Call read_file(path=\"output://"))
        } finally {
            server.shutdown()
        }

        // Verify ToolRegistry & AgentPromptSections wiring
        val rtPaths = RuntimePaths(env.filesDir, File(env.filesDir, "lib").absolutePath)
        val registry = ToolRegistry.createDefault(
            runtime = LinuxRuntime(rtPaths),
            httpClient = OkHttpClient(),
            toolOutputSpillStore = env.spillStore,
        )
        assertEquals(ToolRisk.FILE_WRITE, registry.find(ApplyPatchTool.NAME)?.risk)
        assertEquals(ToolRisk.READ_ONLY, registry.find("read_file")?.risk)
        assertEquals(null, registry.find("delete_file"))
        assertEquals(null, registry.find("move_file"))
        assertEquals(null, registry.find(ReadToolOutputTool.NAME))

        val readOnlyNames = registry.readOnlyDefinitions().map { it.function.name }.toSet()
        assertTrue("read_file" in readOnlyNames)
        assertFalse(ApplyPatchTool.NAME in readOnlyNames)

        val patchDiscipline = AgentPromptSections.engineeringDisciplineSection(
            linuxReady = true,
            exposedTools = setOf("apply_patch", "read_file", "glob", "grep", "run_command"),
        )
        assertTrue(patchDiscipline.contains("apply_patch"))
        assertTrue(patchDiscipline.contains("output://<id>"))

        val plan = AgentPromptSections.planModeSection()
        assertTrue(plan.contains("`read_file`"))
        assertFalse(plan.contains("`apply_patch`"))
    }

    @Test
    fun `apply_patch tracks cumulative lineDelta across multi-hunk unified diffs for deletions insertions and pure adds`() = runBlocking {
        val env = makeEnv()
        val tool = ApplyPatchTool()

        // Scenario A: Earlier deletion shifts two identical blocks upward; Hunk 2 must patch block A (not block B).
        val delLines = buildList {
            for (i in 1..15) add("header_$i")
            add("fun first() {")
            add("    val marker = 1")
            add("    return marker")
            add("}")
            for (i in 1..14) add("filler_$i")
            add("fun second() {")
            add("    val marker = 1")
            add("    return marker")
            add("}")
        }
        val delFile = File(env.wsDir, "DeleteShift.kt").apply { writeText(delLines.joinToString("\n") + "\n") }
        val delPatch = """
            --- a/DeleteShift.kt
            +++ b/DeleteShift.kt
            @@ -1,14 +1,2 @@
             header_1
            -header_2
            -header_3
            -header_4
            -header_5
            -header_6
            -header_7
            -header_8
            -header_9
            -header_10
            -header_11
            -header_12
            -header_13
             header_14
            @@ -17,3 +5,3 @@
                 val marker = 1
            -    return marker
            +    return marker + 100
             }
        """.trimIndent()
        val delRes = tool.execute(buildJsonObject { put("patch", delPatch) }, env.ctx)
        assertTrue(delRes.output, delRes.success)
        val afterDel = delFile.readText()
        assertTrue(
            "First block must be patched after deletion shift",
            afterDel.contains("fun first() {\n    val marker = 1\n    return marker + 100\n}"),
        )
        assertTrue(
            "Second identical block must remain untouched",
            afterDel.contains("fun second() {\n    val marker = 1\n    return marker\n}"),
        )

        // Scenario B: Earlier insertion shifts two identical blocks 6 lines apart; Hunk 2 must still disambiguate block A.
        val insLines = listOf(
            "h1", "h2", "h3", "h4",
            "fun alpha() {",
            "    val x = 1",
            "    return x",
            "}",
            "m1", "m2",
            "fun beta() {",
            "    val x = 1",
            "    return x",
            "}",
        )
        val insFile = File(env.wsDir, "InsertShift.kt").apply { writeText(insLines.joinToString("\n") + "\n") }
        val insPatch = """
            --- a/InsertShift.kt
            +++ b/InsertShift.kt
            @@ -1,2 +1,8 @@
             h1
            +added_1
            +added_2
            +added_3
            +added_4
            +added_5
            +added_6
             h2
            @@ -6,3 +12,3 @@
                 val x = 1
            -    return x
            +    return x * 2
             }
        """.trimIndent()
        val insRes = tool.execute(buildJsonObject { put("patch", insPatch) }, env.ctx)
        assertTrue(insRes.output, insRes.success)
        val afterIns = insFile.readText()
        assertTrue(
            "Alpha block must be patched after insertion shift",
            afterIns.contains("fun alpha() {\n    val x = 1\n    return x * 2\n}"),
        )
        assertTrue(
            "Beta block must remain untouched",
            afterIns.contains("fun beta() {\n    val x = 1\n    return x\n}"),
        )

        // Scenario C: Pure-add hunk after earlier deletion must insert at adjusted line index (oldStart + lineDelta).
        val pureAddFile = File(env.wsDir, "PureAddShift.txt").apply {
            writeText((1..12).joinToString("\n") { "L$it" } + "\n")
        }
        val pureAddPatch = """
            --- a/PureAddShift.txt
            +++ b/PureAddShift.txt
            @@ -1,6 +1,2 @@
             L1
            -L2
            -L3
            -L4
            -L5
             L6
            @@ -10,0 +7,2 @@
            +INSERTED_A
            +INSERTED_B
        """.trimIndent()
        val pureAddRes = tool.execute(buildJsonObject { put("patch", pureAddPatch) }, env.ctx)
        assertTrue(pureAddRes.output, pureAddRes.success)
        assertEquals(
            "L1\nL6\nL7\nL8\nL9\nL10\nINSERTED_A\nINSERTED_B\nL11\nL12\n",
            pureAddFile.readText(),
        )
    }
}
