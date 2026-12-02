package com.fish.codeagent.agent.tools

import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.workspace.WorkspacePathGuard
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileToolsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun makeContext(): ToolContext {
        val filesDir = tmp.newFolder("app-files")
        val ws = File(filesDir, "ws").apply { mkdirs() }
        return ToolContext(
            conversationId = 1L,
            turnId = "turn_1",
            workspaceId = "demo",
            workspaceHostDir = ws,
            workspaceGuestPath = "/root/workspace/demo",
            pathGuard = WorkspacePathGuard(ws, "/root/workspace/demo"),
            checkpointManager = CheckpointManager(filesDir),
        )
    }

    @Test
    fun `write read edit list glob grep work together`() = runBlocking {
        val ctx = makeContext()
        val writeTool = WriteFileTool()
        val readTool = ReadFileTool()
        val editTool = EditFileTool()
        val listTool = ListDirTool()
        val globTool = GlobTool()
        val grepTool = GrepTool()

        // Ignored dir should not show up in list/glob/grep
        File(ctx.workspaceHostDir, "node_modules/pkg.js").apply {
            parentFile?.mkdirs()
            writeText("def secret(): pass")
        }

        val wRes = writeTool.execute(
            buildJsonObject {
                put("path", "src/math_utils.py")
                put("content", "def add(a, b):\n    return a + b\n\ndef mul(a, b):\n    return a + b\n")
            },
            ctx,
        )
        assertTrue(wRes.success)
        assertTrue(wRes.diff.contains("+def add(a, b):"))

        val rRes = readTool.execute(
            buildJsonObject { put("path", "src/math_utils.py"); put("start_line", 1); put("end_line", 2) },
            ctx,
        )
        assertTrue(rRes.success)
        assertTrue(rRes.output.contains("1: def add(a, b):"))
        assertTrue(rRes.output.contains("3 more lines"))

        // Ambiguous edit should fail cleanly
        val badEdit = editTool.execute(
            buildJsonObject {
                put("path", "src/math_utils.py")
                put("old_text", "return a + b")
                put("new_text", "return a * b")
            },
            ctx,
        )
        assertFalse(badEdit.success)
        assertTrue(badEdit.output.contains("matched 2 times"))

        // Targeted edit succeeds and updates disk
        val goodEdit = editTool.execute(
            buildJsonObject {
                put("path", "src/math_utils.py")
                put("old_text", "def mul(a, b):\n    return a + b")
                put("new_text", "def mul(a, b):\n    return a * b")
            },
            ctx,
        )
        assertTrue(goodEdit.success)
        assertTrue(goodEdit.diff.contains("-    return a + b"))
        assertTrue(goodEdit.diff.contains("+    return a * b"))

        val listRes = listTool.execute(buildJsonObject {}, ctx)
        assertTrue(listRes.success)
        assertTrue(listRes.output.contains("math_utils.py"))
        assertFalse(listRes.output.contains("node_modules"))

        val globRes = globTool.execute(buildJsonObject { put("pattern", "**/*.py") }, ctx)
        assertTrue(globRes.success)
        assertEquals("src/math_utils.py", globRes.output.trim())

        val grepRes = grepTool.execute(buildJsonObject { put("pattern", "def\\s+mul") }, ctx)
        assertTrue(grepRes.success)
        assertTrue(grepRes.output.contains("src/math_utils.py:4:"))
    }

    @Test
    fun `web_fetch cleans html and strips scripts`() = runBlocking {
        val ctx = makeContext()
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Content-Type", "text/html; charset=utf-8")
                    .setBody(
                        """
                        <html>
                        <head><title>Doc Title</title><script>alert('noise')</script></head>
                        <body>
                          <nav>menu noise</nav>
                          <main>
                            <h1>Getting Started</h1>
                            <p>Install via pip.</p>
                            <pre>pip install pytest</pre>
                          </main>
                        </body>
                        </html>
                        """.trimIndent(),
                    ),
            )
            val tool = WebFetchTool(OkHttpClient())
            val res = tool.execute(buildJsonObject { put("url", server.url("/docs").toString()) }, ctx)
            assertTrue(res.success)
            assertTrue(res.output.contains("# Doc Title"))
            assertTrue(res.output.contains("Install via pip."))
            assertTrue(res.output.contains("pip install pytest"))
            assertFalse(res.output.contains("alert('noise')"))
            assertFalse(res.output.contains("menu noise"))
        } finally {
            server.shutdown()
        }
    }
}
