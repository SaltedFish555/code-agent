package com.fish.codeagent.workspace

import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.common.SafeFileIo
import com.fish.codeagent.runtime.ExecResult
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files

class WorkspaceAndGitHardeningTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `SafeFileIo readUpToBytes enforces exact byte cap without API 33 readNBytes`() {
        val data = "Hello世界1234567890".toByteArray(Charsets.UTF_8)
        assertEquals(0, SafeFileIo.readUpToBytes(ByteArrayInputStream(data), 0).size)
        assertEquals("Hello", SafeFileIo.readUpToBytes(ByteArrayInputStream(data), 5).toString(Charsets.UTF_8))
        assertEquals(data.size, SafeFileIo.readUpToBytes(ByteArrayInputStream(data), 1024).size)
    }

    @Test
    fun `WorkspaceManager listAllRelativeFiles survives symlink loops and blocks external symlinks`() {
        val filesDir = tmp.newFolder("ws_mgr_files")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val mgr = WorkspaceManager(paths, LinuxRuntime(paths))
        val ws = mgr.hostDirFor("looptest")
        // Repeat lookup hits cached ensured ID cleanly
        assertEquals(ws.path, mgr.hostDirFor("looptest").path)

        File(ws, "src").mkdirs()
        File(ws, "src/Main.kt").writeText("fun main() {}\n")
        val outside = tmp.newFolder("ws_outside")
        File(outside, "leak.txt").writeText("TOP_SECRET")

        // Create both an internal self-loop and an external escape symlink
        Files.createSymbolicLink(File(ws, "aaa_loop").toPath(), ws.toPath())
        Files.createSymbolicLink(File(ws, "ext_link").toPath(), outside.toPath())

        val listed = mgr.listAllRelativeFiles("looptest", maxFiles = 100)
        assertTrue("Expected src/Main.kt in listing", "src/Main.kt" in listed)
        assertFalse("External symlink file must not leak", listed.any { it.contains("leak.txt") })

        val entries = mgr.listEntries("looptest")
        assertFalse("External symlink dir must not appear in listEntries", entries.any { it.name == "ext_link" })
    }

    @Test
    fun `WorkspaceManager editor read and atomic write round-trip text and detect binary`() {
        val filesDir = tmp.newFolder("ws_editor_files")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val mgr = WorkspaceManager(paths, LinuxRuntime(paths))
        val ws = mgr.hostDirFor("ed")

        mgr.writeFileAtomically("ed", "notes/hello.kt", "val x = 42\n").getOrThrow()
        val snap = mgr.readFileForEditor("ed", "notes/hello.kt")
        assertFalse(snap.isBinary)
        assertFalse(snap.isTruncated)
        assertEquals("val x = 42\n", snap.content)
        assertEquals("notes/hello.kt", mgr.readFilePreview("ed", "notes/hello.kt").let { if (it.contains("42")) "notes/hello.kt" else "" })

        File(ws, "bin.dat").writeBytes(byteArrayOf(0x00, 0x01, 0x02))
        assertTrue(mgr.readFileForEditor("ed", "bin.dat").isBinary)
        assertTrue(mgr.readFilePreview("ed", "bin.dat").contains("二进制文件"))
    }

    @Test
    fun `GitWorkspaceManager parses z-delimited CJK renames octal quotes conflicts and fenced commit msg`() {
        // 1. NUL-delimited (-z) status with CJK filename, rename (XY NEW\0OLD\0), and conflict
        val zOut = "## main...origin/main\u0000" +
            " M src/中文文件.kt\u0000" +
            "R  new name.kt\u0000old name.kt\u0000" +
            "UU conflict.kt\u0000" +
            "?? untracked.txt\u0000"
        val (branchZ, changesZ) = GitWorkspaceManager.parsePorcelainStatus(zOut)
        assertEquals("main", branchZ)
        assertEquals(4, changesZ.size)
        assertEquals("src/中文文件.kt", changesZ[0].path)
        assertEquals(GitChangeKind.RENAMED, changesZ[1].kind)
        assertEquals("new name.kt", changesZ[1].path)
        assertEquals("old name.kt", changesZ[1].oldPath)
        assertEquals(GitChangeKind.CONFLICT, changesZ[2].kind)
        assertEquals(GitChangeKind.UNTRACKED, changesZ[3].kind)

        // 2. Line-delimited status with quoted rename & octal-escaped UTF-8 ("中文.kt")
        val quotedOut = "## dev\n" +
            "R  \"old dir/a b.kt\" -> \"new dir/c d.kt\"\n" +
            "?? \"\\344\\270\\255\\346\\226\\207.kt\"\n" +
            "UU merge.kt\n"
        val (branchQ, changesQ) = GitWorkspaceManager.parsePorcelainStatus(quotedOut)
        assertEquals("dev", branchQ)
        assertEquals(3, changesQ.size)
        assertEquals("new dir/c d.kt", changesQ[0].path)
        assertEquals("old dir/a b.kt", changesQ[0].oldPath)
        assertEquals("中文.kt", changesQ[1].path)
        assertEquals(GitChangeKind.CONFLICT, changesQ[2].kind)

        // 3. Fenced markdown commit message stripping
        val fenced = "```text\nfeat(git): support CJK filenames\n```"
        assertEquals("feat(git): support CJK filenames", GitWorkspaceManager.extractCommitMessage(fenced))
    }

    @Test
    fun `GitWorkspaceManager loadFileDiff blocks path traversal on untracked files`() = runBlocking {
        val filesDir = tmp.newFolder("git_diff_files")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val runtime = LinuxRuntime(paths)
        val wsMgr = WorkspaceManager(paths, runtime)
        val gitMgr = GitWorkspaceManager(runtime, wsMgr, OpenAiCompatClient(OkHttpClient()))

        val outside = File(filesDir, "secret.txt").apply { writeText("SECRET") }
        assertTrue(outside.isFile)
        var blocked = false
        try {
            gitMgr.loadFileDiff("default", GitFileChange("../../secret.txt", "??", GitChangeKind.UNTRACKED))
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue("Untracked loadFileDiff must enforce WorkspacePathGuard", blocked)
    }

    @Test
    fun `GitBranchStashManager protects ADDED file on unstage failure restores RENAMED and filters detached HEAD`() = runBlocking {
        val wsDir = tmp.newFolder("git_pro_edge")
        val addedFile = File(wsDir, "new.kt").apply { writeText("precious") }

        // 1. ADDED unstage fails -> must NOT delete host file!
        val failUnstageMgr = GitBranchStashManager(
            execCommand = { _, _, _ -> ExecResult(1, "", "index.lock exists", false) },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )
        val failAdded = failUnstageMgr.discardFile("demo", GitFileChange("new.kt", "A", GitChangeKind.ADDED))
        assertTrue(failAdded.isFailure)
        assertTrue("Host file must NOT be deleted when git unstage fails", addedFile.exists())

        // 2. RENAMED discard restores oldPath and removes newPath not in HEAD
        val newFile = File(wsDir, "after.kt").apply { writeText("moved") }
        val cmds = mutableListOf<String>()
        val renameMgr = GitBranchStashManager(
            execCommand = { cmd, _, _ ->
                cmds += cmd
                if (cmd == "git checkout HEAD -- 'after.kt'") {
                    ExecResult(1, "", "pathspec 'after.kt' did not match", false)
                } else {
                    ExecResult(0, "", "", false)
                }
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )
        val renameRes = renameMgr.discardFile(
            "demo",
            GitFileChange(path = "after.kt", statusCode = "R", kind = GitChangeKind.RENAMED, oldPath = "before.kt"),
        )
        assertTrue(renameRes.isSuccess)
        assertFalse("New renamed path not in HEAD should be deleted", newFile.exists())
        assertTrue("Old path should be restored from HEAD", cmds.any { it.contains("git checkout HEAD -- 'before.kt'") })

        // 3. Remote checkout checks show-ref and surfaces dirty-worktree error instead of swallowing it
        val dirtyCheckoutMgr = GitBranchStashManager(
            execCommand = { cmd, _, _ ->
                if (cmd.startsWith("git show-ref")) {
                    ExecResult(1, "", "", false)
                } else {
                    ExecResult(1, "", "error: Your local changes would be overwritten by checkout", false)
                }
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )
        val checkoutRes = dirtyCheckoutMgr.checkoutBranch("demo", "origin/feat", isRemote = true)
        assertTrue(checkoutRes.isFailure)
        assertTrue(checkoutRes.exceptionOrNull()?.message.orEmpty().contains("local changes"))

        // 4. Detached HEAD filtered out from parseBranches
        val branches = GitBranchStashManager.parseBranches(
            "* (HEAD detached at 1234567)\n  main\n  remotes/origin/main\n",
        )
        assertEquals(listOf("main", "origin/main"), branches.map { it.name })
    }

    @Test
    fun `ProjectRulesLoader blocks symlink escapes on read and save`() {
        val outside = File(tmp.root, "outside_rules.md").apply { writeText("SECRET_HOST_DATA") }
        val ws = tmp.newFolder("rules_sym_ws")
        Files.createSymbolicLink(File(ws, "AGENTS.md").toPath(), outside.toPath())

        assertNull(ProjectRulesLoader.loadRules(ws))
        assertEquals("", ProjectRulesLoader.readAgentsMdRaw(ws))

        var blocked = false
        try {
            ProjectRulesLoader.saveAgentsMd(ws, "overwrite attempt")
        } catch (_: SecurityException) {
            blocked = true
        }
        assertTrue(blocked)
        assertEquals("SECRET_HOST_DATA", outside.readText())
    }

    @Test
    fun `CodeSyntaxHighlighter handles pathological YAML dashes in linear time and respects Kotlin vs Python quotes`() {
        val pathologicalYaml = "-".repeat(4000) + "\n" + " ".repeat(2000) + "no_colon_here\nkey: value\n"
        val startNs = System.nanoTime()
        val spans = CodeSyntaxHighlighter.tokenize(pathologicalYaml, CodeLanguage.YAML)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("YAML highlighter took too long (${elapsedMs}ms)", elapsedMs < 500)
        assertTrue(spans.any { it.kind == TokenKind.KEY })

        // Python triple string with escaped quotes does not close prematurely
        val py = "s = \"\"\"hello \\\"\\\"\\\" world\"\"\"\nx = 1\n"
        val pySpans = CodeSyntaxHighlighter.tokenize(py, CodeLanguage.PYTHON)
        assertTrue(pySpans.any { it.kind == TokenKind.NUMBER })
    }

    @Test
    fun `GitBranchStashManager handles symlinks safely on discard and resets unmerged CONFLICT entries`() = runBlocking {
        val wsDir = tmp.newFolder("git_symlink_discard_ws")
        val outside = File(tmp.root, "outside_keep_${System.nanoTime()}.txt").apply { writeText("KEEP_ME") }
        val evilLink = File(wsDir, "evil_link")
        Files.createSymbolicLink(evilLink.toPath(), outside.toPath())

        val internalTarget = File(wsDir, "inside.txt").apply { writeText("INSIDE_KEEP") }
        val internalLink = File(wsDir, "inside_link")
        Files.createSymbolicLink(internalLink.toPath(), internalTarget.toPath())

        val recorded = mutableListOf<String>()
        val mgr = GitBranchStashManager(
            execCommand = { cmd, _, _ ->
                recorded += cmd
                ExecResult(0, "", "", false)
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )

        // Untracked escaping symlink is blocked; tracked escaping symlink is safely restored via git
        assertTrue(mgr.discardFile("demo", GitFileChange("evil_link", "??", GitChangeKind.UNTRACKED)).isFailure)
        assertTrue("External symlink target must stay untouched", outside.exists())
        val trackedLinkRes = mgr.discardFile("demo", GitFileChange("evil_link", "M", GitChangeKind.MODIFIED))
        assertTrue("Tracked escaping symlink should restore via git without dereferencing target", trackedLinkRes.isSuccess)
        assertTrue(recorded.any { it.contains("git checkout HEAD -- 'evil_link'") })
        assertEquals("KEEP_ME", outside.readText())

        // Untracked in-workspace symlink unlinks only the symlink, preserving its target
        val internalRes = mgr.discardFile("demo", GitFileChange("inside_link", "??", GitChangeKind.UNTRACKED))
        assertTrue(internalRes.isSuccess)
        assertFalse(Files.exists(internalLink.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("INSIDE_KEEP", internalTarget.readText())

        // CONFLICT discard clears unmerged index stages via git reset -q HEAD -- first
        val conflictRes = mgr.discardFile("demo", GitFileChange("src/merge.kt", "UU", GitChangeKind.CONFLICT))
        assertTrue(conflictRes.isSuccess)
        assertTrue(recorded.any { it.contains("git reset -q HEAD -- 'src/merge.kt'") })
    }

    @Test
    fun `GitAuthHelper scopes origin redacts URL credentials and WorkspaceManager rejects symlink write`() {
        assertEquals("https://github.com", GitAuthHelper.extractHttpsOrigin("https://user:pass@github.com/org/repo.git"))
        assertEquals("https://git.corp.local:8443", GitAuthHelper.extractHttpsOrigin("https://git.corp.local:8443/a/b.git"))
        assertNull(GitAuthHelper.extractHttpsOrigin("http://insecure.example.com/repo.git"))

        val redacted = GitAuthHelper.redactSecrets(
            text = "fatal: unable to access 'https://alice:s3cr3t@github.com/org/repo.git/' token=pat_xyz",
            token = "pat_xyz",
            basicAuth = "b2F1dGgyOnBhdF94eXo=",
        )
        assertFalse(redacted.contains("s3cr3t"))
        assertFalse(redacted.contains("pat_xyz"))
        assertTrue(redacted.contains("https://***@github.com/org/repo.git/"))

        val rootfs = tmp.newFolder("fake_rootfs")
        val (envFile, prefix) = GitAuthHelper.createScopedAuthEnv(rootfs, "https://github.com", "b2F1dGgyOnRva2Vu")
        try {
            assertTrue(envFile.isFile)
            val script = envFile.readText()
            assertTrue(script.contains("GIT_CONFIG_COUNT=1"))
            assertTrue(script.contains("http.https://github.com.extraheader"))
            assertFalse("Prefix must not carry secret value in argv", prefix.contains("b2F1dGgyOnRva2Vu"))
        } finally {
            envFile.delete()
        }

        // WorkspaceManager.writeFileAtomically rejects overwriting an in-workspace symlink
        val filesDir = tmp.newFolder("ws_sym_write")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val wsMgr = WorkspaceManager(paths, LinuxRuntime(paths))
        val ws = wsMgr.hostDirFor("symwrite")
        val realTarget = File(ws, "real.txt").apply { writeText("original") }
        Files.createSymbolicLink(File(ws, "alias.txt").toPath(), realTarget.toPath())
        val writeRes = wsMgr.writeFileAtomically("symwrite", "alias.txt", "overwritten")
        assertTrue("Refusing to overwrite symlink in writeFileAtomically", writeRes.isFailure)
        assertEquals("original", realTarget.readText())
    }

    @Test
    fun `WorkspaceManager preserves selection across concurrent refresh, prevents delete resurrection, and preserves POSIX executable bit`() = runBlocking {
        val filesDir = tmp.newFolder("ws_r3_files")
        val paths = RuntimePaths(filesDir, File(filesDir, "lib").absolutePath)
        val wsMgr = WorkspaceManager(paths, LinuxRuntime(paths), eagerRefresh = false)

        // 1. selectWorkspace for not-yet-created dir must not be clobbered to default by concurrent refreshWorkspaces()
        wsMgr.selectWorkspace("fresh-proj")
        wsMgr.refreshWorkspaces()
        assertEquals("fresh-proj", wsMgr.activeWorkspaceId.value)
        var waited = 0
        while (!File(paths.workspaceDir, "fresh-proj").isDirectory && waited < 40) {
            kotlinx.coroutines.delay(25)
            waited++
        }
        assertTrue(File(paths.workspaceDir, "fresh-proj").isDirectory)
        assertEquals("fresh-proj", wsMgr.activeWorkspaceId.value)

        // 2. selectWorkspace immediately followed by deleteProject must abort queued mkdirs and never resurrect dir
        wsMgr.createProject("temp-del").getOrThrow()
        repeat(5) {
            wsMgr.selectWorkspace("temp-del")
            wsMgr.deleteProject("temp-del").getOrThrow()
        }
        kotlinx.coroutines.delay(150)
        assertFalse(
            "Stale queued selectWorkspace coroutine must not resurrect deleted workspace",
            File(paths.workspaceDir, "temp-del").exists(),
        )
        assertEquals(WorkspaceManager.DEFAULT_ID, wsMgr.activeWorkspaceId.value)

        // 3. writeFileAtomically preserves POSIX executable (+x) bit on edited scripts
        val scriptWs = wsMgr.hostDirFor("fresh-proj")
        val script = File(scriptWs, "deploy.sh").apply {
            writeText("#!/bin/sh\necho old\n")
            setExecutable(true, false)
        }
        assertTrue(script.canExecute())
        wsMgr.writeFileAtomically("fresh-proj", "deploy.sh", "#!/bin/sh\necho updated\n").getOrThrow()
        assertEquals("#!/bin/sh\necho updated\n", script.readText())
        assertTrue("writeFileAtomically must preserve POSIX +x executable bit", script.canExecute())
    }

    @Test
    fun `GitWorkspaceManager omits diff for renamed or copied sensitive oldPath such as git mv env to config txt`() {
        val porcelainZ = "## main\u0000" +
            "R  config.txt\u0000.env\u0000" +
            "C  notes.txt\u0000keys/id_rsa\u0000" +
            "R  .env.local\u0000template.txt\u0000" +
            "R  src/NewName.kt\u0000src/OldName.kt\u0000" +
            " M src/App.kt\u0000"
        val (_, changes) = GitWorkspaceManager.parsePorcelainStatus(porcelainZ)
        assertEquals(5, changes.size)

        val renamedFromEnv = changes[0]
        assertEquals(GitChangeKind.RENAMED, renamedFromEnv.kind)
        assertEquals("config.txt", renamedFromEnv.path)
        assertEquals(".env", renamedFromEnv.oldPath)
        assertTrue("git mv .env config.txt must be treated as sensitive", GitWorkspaceManager.isSensitiveChange(renamedFromEnv))
        assertTrue("copy from keys/id_rsa must be treated as sensitive", GitWorkspaceManager.isSensitiveChange(changes[1]))
        assertTrue("rename into .env.local must be treated as sensitive", GitWorkspaceManager.isSensitiveChange(changes[2]))
        assertFalse("normal Kotlin rename must stay non-sensitive", GitWorkspaceManager.isSensitiveChange(changes[3]))
        assertFalse("normal Kotlin edit must stay non-sensitive", GitWorkspaceManager.isSensitiveChange(changes[4]))

        val (summaryLines, safeDiffPaths) = GitWorkspaceManager.buildCommitDiffPlan(changes)
        assertEquals(listOf("src/NewName.kt", "src/App.kt"), safeDiffPaths)
        assertTrue(summaryLines.contains("R config.txt [sensitive diff omitted]"))
        assertTrue(summaryLines.contains("C notes.txt [sensitive diff omitted]"))
        assertTrue(summaryLines.contains("R .env.local [sensitive diff omitted]"))
        assertTrue(summaryLines.contains("R src/NewName.kt"))
        assertFalse(summaryLines.contains("src/NewName.kt [sensitive diff omitted]"))
        assertTrue(summaryLines.contains("M src/App.kt"))

        // When only a renamed sensitive file exists, safeDiffPaths must be empty so git diff is skipped completely.
        val (_, onlySensitivePaths) = GitWorkspaceManager.buildCommitDiffPlan(listOf(renamedFromEnv))
        assertTrue("Renamed sensitive file alone must yield empty diff path list", onlySensitivePaths.isEmpty())
    }
}
