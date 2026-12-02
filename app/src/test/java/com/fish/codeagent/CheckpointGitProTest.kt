package com.fish.codeagent

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.ListDirTool
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.chat.ChatRepository
import com.fish.codeagent.chat.SessionExportMeta
import com.fish.codeagent.chat.SessionTransferHelper
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.runtime.ExecResult
import com.fish.codeagent.runtime.LinuxRuntime
import com.fish.codeagent.runtime.RuntimePaths
import com.fish.codeagent.workspace.GitBranchStashManager
import com.fish.codeagent.workspace.GitChangeKind
import com.fish.codeagent.workspace.GitFileChange
import com.fish.codeagent.workspace.WorkspaceManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class CheckpointGitProTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `listCheckpoints orders newest first persists 48-char label and caps at 20 turns`() = runBlocking {
        val filesDir = tmp.newFolder("ckpt_order_files")
        val wsDir = tmp.newFolder("ckpt_order_ws")
        val mgr = CheckpointManager(filesDir)
        val target = File(wsDir, "note.txt").apply { writeText("init") }

        val longPrompt = "重构用户登录认证模块并补充完整的单元测试与异常边界校验逻辑，同时保持向后兼容性与零警告编译通过，确认全部核心用例覆盖到位"
        assertTrue(longPrompt.length > 48)
        for (i in 1..23) {
            val label = if (i == 23) longPrompt else "turn $i\n   summary"
            mgr.snapshotBeforeWrite(
                conversationId = 7L,
                turnId = "turn_%02d".format(i),
                workspaceId = "demo",
                relativePath = "note.txt",
                hostFile = target,
                label = label,
            )
            target.writeText("v$i")
        }

        // Verify legacy manifest.json without "label" field still deserializes cleanly
        val legacyDir = File(filesDir, "checkpoints/8/legacy_turn").apply { mkdirs() }
        File(legacyDir, "manifest.json").writeText(
            """{"turnId":"legacy_turn","conversationId":8,"createdAt":1000,"entries":[{"relativePath":"a.kt","workspaceId":"demo","existedBefore":false}]}""",
        )

        // Reload with a fresh manager instance to verify disk persistence
        val reloaded = CheckpointManager(filesDir)
        val list = reloaded.listCheckpoints(7L)
        assertEquals(20, list.size)
        assertEquals("turn_23", list.first().turnId)
        assertEquals("turn_04", list.last().turnId)
        assertEquals(48, list.first().label.length)
        assertTrue(list.first().label.startsWith("重构用户登录认证模块"))
        assertEquals("turn 22 summary", list[1].label)

        val legacyList = reloaded.listCheckpoints(8L)
        assertEquals(1, legacyList.size)
        assertEquals("", legacyList.single().label)
    }

    @Test
    fun `registerTurnLabel attaches user prompt label automatically on snapshotBeforeWrite`() = runBlocking {
        val filesDir = tmp.newFolder("ckpt_reg_files")
        val wsDir = tmp.newFolder("ckpt_reg_ws")
        val mgr = CheckpointManager(filesDir)
        val fileA = File(wsDir, "a.kt").apply { writeText("a0") }
        val fileB = File(wsDir, "b.kt")

        mgr.registerTurnLabel("turn_auto", "  修复   支付回调重复记账问题\n补充日志 ")
        mgr.snapshotBeforeWrite(1L, "turn_auto", "demo", "a.kt", fileA)
        fileA.writeText("a1")
        mgr.snapshotBeforeWrite(1L, "turn_auto", "demo", "b.kt", fileB)
        fileB.writeText("b1")

        val list = mgr.listCheckpoints(1L)
        assertEquals(1, list.size)
        assertEquals("修复 支付回调重复记账问题 补充日志", list.first().label)
        assertEquals(2, list.first().entries.size)
    }

    @Test
    fun `rollbackToTurn unwinds 3 consecutive turns editing overlapping files in reverse order`() = runBlocking {
        val filesDir = tmp.newFolder("ckpt_multi_files")
        val wsDir = tmp.newFolder("ckpt_multi_ws")
        val mgr = CheckpointManager(filesDir)

        val fileA = File(wsDir, "a.txt").apply { writeText("v0") }
        val fileB = File(wsDir, "b.txt")
        val fileC = File(wsDir, "sub/c.txt")

        // Turn 1: edit a.txt (v0 -> v1), create b.txt (b1)
        mgr.snapshotBeforeWrite(1L, "t1", "demo", "a.txt", fileA, label = "第1轮")
        fileA.writeText("v1")
        mgr.snapshotBeforeWrite(1L, "t1", "demo", "b.txt", fileB, label = "第1轮")
        fileB.writeText("b1")

        // Turn 2: edit a.txt (v1 -> v2), edit b.txt (b1 -> b2), create sub/c.txt (c1)
        mgr.snapshotBeforeWrite(1L, "t2", "demo", "a.txt", fileA, label = "第2轮")
        fileA.writeText("v2")
        mgr.snapshotBeforeWrite(1L, "t2", "demo", "b.txt", fileB, label = "第2轮")
        fileB.writeText("b2")
        mgr.snapshotBeforeWrite(1L, "t2", "demo", "sub/c.txt", fileC, label = "第2轮")
        fileC.parentFile?.mkdirs()
        fileC.writeText("c1")

        // Turn 3: edit a.txt (v2 -> v3), delete b.txt
        mgr.snapshotBeforeWrite(1L, "t3", "demo", "a.txt", fileA, label = "第3轮")
        fileA.writeText("v3")
        mgr.snapshotBeforeWrite(1L, "t3", "demo", "b.txt", fileB, label = "第3轮")
        fileB.delete()

        // Roll back to before Turn 2 (must unwind t3 then t2, leaving t1 intact!)
        val midSummary = mgr.rollbackToTurn(1L, "t2") { wsDir }.getOrThrow()
        assertEquals("v1", fileA.readText())
        assertEquals("b1", fileB.readText())
        assertFalse(fileC.exists())
        assertEquals(2, midSummary.restoredCount)
        assertEquals(1, midSummary.deletedNewCount)
        assertEquals(listOf("t1"), mgr.listCheckpoints(1L).map { it.turnId })

        // Now roll back Turn 1 as well
        val finalSummary = mgr.rollbackToTurn(1L, "t1") { wsDir }.getOrThrow()
        assertEquals("v0", fileA.readText())
        assertFalse(fileB.exists())
        assertEquals(1, finalSummary.restoredCount)
        assertEquals(1, finalSummary.deletedNewCount)
        assertTrue(mgr.listCheckpoints(1L).isEmpty())
    }

    @Test
    fun `rollbackSingleFile restores only targeted file without affecting sibling files`() = runBlocking {
        val filesDir = tmp.newFolder("ckpt_single_files")
        val wsDir = tmp.newFolder("ckpt_single_ws")
        val mgr = CheckpointManager(filesDir)

        val fileA = File(wsDir, "a.kt").apply { writeText("old-a") }
        val fileB = File(wsDir, "b.kt").apply { writeText("old-b") }
        val fileNew = File(wsDir, "new.kt")

        mgr.snapshotBeforeWrite(2L, "t1", "demo", "a.kt", fileA, label = "修改多个文件")
        fileA.writeText("new-a")
        mgr.snapshotBeforeWrite(2L, "t1", "demo", "b.kt", fileB)
        fileB.writeText("new-b")
        mgr.snapshotBeforeWrite(2L, "t1", "demo", "new.kt", fileNew)
        fileNew.writeText("created")

        val resA = mgr.rollbackSingleFile(2L, "t1", "a.kt") { wsDir }.getOrThrow()
        assertEquals(1, resA.restoredCount)
        assertEquals(0, resA.deletedNewCount)
        assertEquals(listOf("a.kt"), resA.affectedPaths)
        assertEquals("old-a", fileA.readText())
        assertEquals("new-b", fileB.readText())
        assertTrue(fileNew.exists())
        assertEquals(listOf("b.kt", "new.kt"), mgr.listCheckpoints(2L).single().entries.map { it.relativePath })

        val resNew = mgr.rollbackSingleFile(2L, "t1", "new.kt") { wsDir }.getOrThrow()
        assertEquals(0, resNew.restoredCount)
        assertEquals(1, resNew.deletedNewCount)
        assertFalse(fileNew.exists())
        assertEquals("new-b", fileB.readText())
    }

    @Test
    fun `parseBranches parses local current worktree and remote refs skipping symbolic HEAD`() {
        val output = """
            * main
              feature/checkpoint-git-pro
            + hotfix/wt
              remotes/origin/HEAD -> origin/main
              remotes/origin/main
              remotes/origin/feature/ui
        """.trimIndent()

        val branches = GitBranchStashManager.parseBranches(output)
        assertEquals(5, branches.size)
        assertEquals("main", branches[0].name)
        assertTrue(branches[0].isCurrent)
        assertFalse(branches[0].isRemote)

        val localNames = branches.filter { !it.isRemote }.map { it.name }
        assertEquals(listOf("main", "feature/checkpoint-git-pro", "hotfix/wt"), localNames)

        val remoteNames = branches.filter { it.isRemote }.map { it.name }
        assertEquals(listOf("origin/feature/ui", "origin/main"), remoteNames)
    }

    @Test
    fun `parseStashes parses WIP and custom messages cleanly`() {
        val output = """
            stash@{0}: On main: save login draft
            stash@{1}: WIP on feature/git: 8093f3a feat: init repo
            stash@{2}: standalone note
        """.trimIndent()

        val stashes = GitBranchStashManager.parseStashes(output)
        assertEquals(3, stashes.size)
        assertEquals("stash@{0}", stashes[0].ref)
        assertEquals("main", stashes[0].branch)
        assertEquals("save login draft", stashes[0].message)

        assertEquals("stash@{1}", stashes[1].ref)
        assertEquals("feature/git", stashes[1].branch)
        assertEquals("8093f3a feat: init repo", stashes[1].message)

        assertEquals("stash@{2}", stashes[2].ref)
        assertEquals("", stashes[2].branch)
        assertEquals("standalone note", stashes[2].message)
    }

    @Test
    fun `parseCommits parses unit separator git log entries with special characters`() {
        val sep = '\u001F'
        val output = listOf(
            "8093f3a${sep}feat: 支持分支 | 暂存 & \"引号\"${sep}2 hours ago${sep}Fish",
            "1a2b3c4${sep}fix(chat): handle edge:case${sep}3 days ago${sep}Alice",
            "malformed line without separators",
        ).joinToString("\n")

        val commits = GitBranchStashManager.parseCommits(output)
        assertEquals(2, commits.size)
        assertEquals("8093f3a", commits[0].shortHash)
        assertEquals("feat: 支持分支 | 暂存 & \"引号\"", commits[0].subject)
        assertEquals("2 hours ago", commits[0].relativeTime)
        assertEquals("Fish", commits[0].author)
        assertEquals("1a2b3c4", commits[1].shortHash)
        assertEquals("Alice", commits[1].author)
    }

    @Test
    fun `branch name validation rejects shell injection and traversal before invoking git`() = runBlocking {
        val validNames = listOf("main", "feature/checkpoint-git-pro", "fix/issue_42.v2", "release-1.0")
        validNames.forEach { assertTrue("Expected valid: $it", GitBranchStashManager.isValidBranchName(it)) }

        val malicious = listOf(
            "",
            "foo; rm -rf /",
            "../bad",
            "feat/../escape",
            "foo$(whoami)",
            "foo`id`",
            "foo | cat /etc/passwd",
            "-D",
            "--orphan",
            "branch with spaces",
            "bad.lock",
            "a//b",
            "/leading",
            "trailing/",
            ".hidden",
            "a/.hidden",
        )
        malicious.forEach { assertFalse("Expected invalid: $it", GitBranchStashManager.isValidBranchName(it)) }

        var executedCount = 0
        val wsDir = tmp.newFolder("git_val_ws")
        val mgr = GitBranchStashManager(
            execCommand = { _, _, _ ->
                executedCount++
                ExecResult(0, "", "", false)
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )

        assertTrue(mgr.checkoutBranch("demo", "foo; rm -rf /").isFailure)
        assertTrue(mgr.createBranch("demo", "../bad").isFailure)
        assertTrue(mgr.stashPop("demo", "stash@{0}; id").isFailure)
        assertEquals(0, executedCount)
    }

    @Test
    fun `stashPush quotes messages safely and recentCommits handles empty repo gracefully`() = runBlocking {
        val recorded = mutableListOf<String>()
        val wsDir = tmp.newFolder("git_stash_ws")
        val mgr = GitBranchStashManager(
            execCommand = { cmd, _, _ ->
                recorded += cmd
                if (cmd.startsWith("git log")) {
                    ExecResult(128, "", "fatal: your current branch 'main' does not have any commits yet", false)
                } else {
                    ExecResult(0, "Saved working directory", "", false)
                }
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )

        val stashRes = mgr.stashPush("demo", "it's $(not_executed)")
        assertTrue(stashRes.isSuccess)
        assertEquals("git stash push -u -m 'it'\\''s \$(not_executed)'", recorded.first())

        val commits = mgr.recentCommits("demo", 20).getOrThrow()
        assertTrue(commits.isEmpty())
    }

    @Test
    fun `discardFile quotes tracked git checkout deletes untracked safely and blocks path escapes`() = runBlocking {
        val wsDir = tmp.newFolder("git_discard_ws")
        val outsideFile = File(tmp.root, "secret_outside.txt").apply { writeText("keep me") }
        val untrackedFile = File(wsDir, "temp file.txt").apply { writeText("remove me") }
        val trackedFile = File(wsDir, "src/it's_file.kt").apply {
            parentFile?.mkdirs()
            writeText("modified")
        }
        val symlinkEscape = File(wsDir, "escape_link.txt")
        Files.createSymbolicLink(symlinkEscape.toPath(), outsideFile.toPath())

        val commands = mutableListOf<String>()
        val mgr = GitBranchStashManager(
            execCommand = { cmd, _, _ ->
                commands += cmd
                ExecResult(0, "", "", false)
            },
            resolveGuestPath = { "/root/workspace/$it" },
            resolveHostDir = { wsDir },
        )

        // 1. Tracked file -> quoted git checkout
        val trackedRes = mgr.discardFile("demo", GitFileChange("src/it's_file.kt", "M", GitChangeKind.MODIFIED))
        assertTrue(trackedRes.isSuccess)
        assertEquals(1, commands.size)
        assertTrue(commands.single().contains("git checkout -- 'src/it'\\''s_file.kt'"))
        assertTrue(trackedFile.exists())

        // 2. Untracked file -> safely deleted directly without shell
        val untrackedRes = mgr.discardFile("demo", GitFileChange("temp file.txt", "??", GitChangeKind.UNTRACKED))
        assertTrue(untrackedRes.isSuccess)
        assertFalse(untrackedFile.exists())
        assertEquals(1, commands.size)

        // 3. Traversal / absolute / symlink escapes -> blocked, outside file untouched!
        assertTrue(mgr.discardFile("demo", GitFileChange("../secret_outside.txt", "??", GitChangeKind.UNTRACKED)).isFailure)
        assertTrue(mgr.discardFile("demo", GitFileChange("/etc/passwd", "??", GitChangeKind.UNTRACKED)).isFailure)
        assertTrue(mgr.discardFile("demo", GitFileChange("escape_link.txt", "??", GitChangeKind.UNTRACKED)).isFailure)
        assertTrue(outsideFile.exists())
        assertEquals("keep me", outsideFile.readText())
        assertEquals(1, commands.size)
    }

    @Test
    fun `SessionTransferHelper JSON bundle round-trip preserves roles tool calls and compaction cursor`() = runBlocking {
        val (dao, repo) = createRepoFixture()
        val origId = repo.createConversation(title = "支付重构会话", workspaceId = "pay_svc", agentMode = true)
        dao.updateConversationPlanMode(origId, true)
        val m1 = dao.insertMessage(
            MessageEntity(
                conversationId = origId,
                role = MessageRole.USER,
                content = "检查订单回调接口",
                createdAt = 1000L,
            ),
        )
        val m2 = dao.insertMessage(
            MessageEntity(
                conversationId = origId,
                role = MessageRole.ASSISTANT,
                content = "",
                reasoning = "先读取路由代码",
                toolCallsJson = """[{"id":"tc_1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"pay.kt\"}"}}]""",
                createdAt = 1001L,
            ),
        )
        dao.insertMessage(
            MessageEntity(
                conversationId = origId,
                role = MessageRole.TOOL,
                content = "fun handleCallback() {}",
                toolCallId = "tc_1",
                toolName = "read_file",
                toolDiff = "@@ -1 +1 @@\n-old\n+new",
                toolSuccess = true,
                createdAt = 1002L,
            ),
        )
        dao.insertMessage(
            MessageEntity(
                conversationId = origId,
                role = MessageRole.COMPACT,
                content = "已压缩早期讨论",
                createdAt = 1003L,
            ),
        )
        dao.updateConversationCompaction(origId, "关键决策：保持幂等性", m2, 1280, 1005L)

        val (title, bundleJson) = repo.exportConversationJson(origId, pinned = true).getOrThrow()
        assertEquals("支付重构会话", title)
        assertTrue(bundleJson.contains("\"schemaVersion\": 1"))

        val importedId = repo.importConversationJson(bundleJson).getOrThrow()
        assertNotEquals(origId, importedId)

        val importedConv = dao.getConversation(importedId)!!
        assertEquals("支付重构会话", importedConv.title)
        assertEquals("pay_svc", importedConv.workspaceId)
        assertTrue(importedConv.agentMode)
        assertTrue(importedConv.planMode)
        assertEquals("关键决策：保持幂等性", importedConv.compactedSummary)

        val importedMsgs = dao.getMessages(importedId)
        assertEquals(4, importedMsgs.size)
        assertEquals(listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.COMPACT), importedMsgs.map { it.role })
        assertEquals("先读取路由代码", importedMsgs[1].reasoning)
        assertTrue(importedMsgs[1].toolCallsJson.contains("tc_1"))
        assertEquals("tc_1", importedMsgs[2].toolCallId)
        assertEquals("read_file", importedMsgs[2].toolName)
        assertEquals("@@ -1 +1 @@\n-old\n+new", importedMsgs[2].toolDiff)
        assertTrue(importedMsgs[2].toolSuccess)
        // Compaction cursor remapped to the newly inserted copy of m2 (index 1)
        assertEquals(importedMsgs[1].id, importedConv.compactedBeforeMessageId)
        assertTrue(m1 > 0L)
    }

    @Test
    fun `SessionTransferHelper rejects malformed JSON bad schema version and invalid roles`() = runBlocking {
        val (_, repo) = createRepoFixture()

        assertTrue(SessionTransferHelper.parseJsonBundle("").isFailure)
        assertTrue(SessionTransferHelper.parseJsonBundle("{not valid json").isFailure)
        assertTrue(
            SessionTransferHelper.parseJsonBundle(
                """{"schemaVersion":99,"conversation":{"title":"future"},"messages":[]}""",
            ).isFailure,
        )
        assertTrue(
            SessionTransferHelper.parseJsonBundle(
                """{"schemaVersion":0,"conversation":{"title":"zero"},"messages":[]}""",
            ).isFailure,
        )
        assertTrue(
            SessionTransferHelper.parseJsonBundle(
                """{"schemaVersion":1,"conversation":{"title":"bad"},"messages":[{"role":"root_exec","content":"hi"}]}""",
            ).isFailure,
        )
        assertTrue(repo.importConversationJson("corrupted").isFailure)

        // Malicious workspaceId & streaming status get safely sanitized on parse
        val sanitized = SessionTransferHelper.parseJsonBundle(
            """{"schemaVersion":1,"conversation":{"title":"ok","workspaceId":"../evil"},"messages":[{"role":"assistant","content":"partial","status":"streaming"}]}""",
        ).getOrThrow()
        assertEquals("default", sanitized.conversation.workspaceId)
        assertEquals(MessageStatus.STOPPED, sanitized.messages.single().status)

        // Export direct helper check with explicit meta
        val raw = SessionTransferHelper.exportJsonBundle(
            conversation = ConversationEntity(id = 9L, title = "direct", createdAt = 1L, updatedAt = 2L),
            messages = emptyList(),
            meta = SessionExportMeta(exportedAt = 123L, appVersion = "0.9", pinned = false, sourceConversationId = 9L),
        )
        assertEquals(1, SessionTransferHelper.parseJsonBundle(raw).getOrThrow().schemaVersion)
    }

    @Test
    fun `ChatDao searchMessages matches across conversations ordered newest first with snippet`() = runBlocking {
        val (dao, repo) = createRepoFixture()
        val c1 = repo.createConversation(title = "前端优化")
        val c2 = repo.createConversation(title = "后端接口")
        val c3 = repo.createConversation(title = "无关会话")

        dao.insertMessage(MessageEntity(conversationId = c1, role = MessageRole.USER, content = "排查 Compose 重组性能问题", createdAt = 100L))
        dao.insertMessage(MessageEntity(conversationId = c2, role = MessageRole.ASSISTANT, content = "这里使用 SQLite LIKE 实现跨会话全文检索（compose 兼容）", createdAt = 300L))
        dao.insertMessage(MessageEntity(conversationId = c1, role = MessageRole.ASSISTANT, content = "优化后的 Compose LazyColumn 帧率稳定", createdAt = 200L))
        dao.insertMessage(MessageEntity(conversationId = c3, role = MessageRole.USER, content = "完全不相关的话题", createdAt = 400L))

        val hits = repo.searchMessages("compose")
        assertEquals(3, hits.size)
        assertEquals(listOf(300L, 200L, 100L), hits.map { it.createdAt })
        assertEquals(setOf(c1, c2), hits.map { it.conversationId }.toSet())
        assertTrue(repo.searchMessages("   ").isEmpty())

        val snippet = SessionTransferHelper.buildSearchSnippet(
            content = "前面有很多背景说明文字用于测试截断效果，关键内容是 SQLite LIKE 跨会话全文检索实现细节，后面还有更多补充描述文字。",
            query = "SQLite LIKE",
            radius = 12,
        )
        assertTrue(snippet.contains("SQLite LIKE"))
        assertTrue(snippet.startsWith("…"))
        assertTrue(snippet.endsWith("…"))
    }

    private fun createRepoFixture(): Pair<FakeSearchDao, ChatRepository> {
        val dao = FakeSearchDao()
        val filesDir = tmp.newFolder("repo_${System.nanoTime()}")
        val paths = RuntimePaths(filesDir, "/tmp")
        val wsMgr = WorkspaceManager(paths, LinuxRuntime(paths))
        val llm = OpenAiCompatClient(OkHttpClient())
        val checkpoints = CheckpointManager(filesDir)
        val loop = AgentLoop(
            dao = dao,
            llmClient = llm,
            toolRegistry = ToolRegistry(listOf(ListDirTool())),
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsMgr.hostDirFor(it) },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { false },
        )
        return dao to ChatRepository(dao, llm, loop, checkpoints, wsMgr)
    }

    private class FakeSearchDao : ChatDao {
        private var nextConvId = 1L
        private var nextMsgId = 1L
        private val convs = MutableStateFlow<List<ConversationEntity>>(emptyList())
        private val msgs = MutableStateFlow<List<MessageEntity>>(emptyList())

        override fun observeConversations(): Flow<List<ConversationEntity>> = convs
        override suspend fun getConversation(id: Long): ConversationEntity? = convs.value.firstOrNull { it.id == id }
        override suspend fun insertConversation(entity: ConversationEntity): Long {
            val id = nextConvId++
            convs.value = convs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(title = title, updatedAt = updatedAt) else it }
        }
        override suspend fun touchConversation(id: Long, updatedAt: Long) {
            convs.value = convs.value.map { if (it.id == id) it.copy(updatedAt = updatedAt) else it }
        }
        override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) {
            convs.value = convs.value.map { if (it.id == id) it.copy(workspaceId = workspaceId) else it }
        }
        override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) {
            convs.value = convs.value.map { if (it.id == id) it.copy(agentMode = agentMode) else it }
        }
        override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) {
            convs.value = convs.value.map { if (it.id == id) it.copy(planMode = planMode) else it }
        }
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) = Unit
        override suspend fun updateConversationCompaction(
            id: Long,
            summary: String,
            beforeMessageId: Long,
            estimatedPromptTokens: Int,
            updatedAt: Long,
        ) {
            convs.value = convs.value.map {
                if (it.id == id) {
                    it.copy(
                        compactedSummary = summary,
                        compactedBeforeMessageId = beforeMessageId,
                        lastPromptTokens = estimatedPromptTokens,
                        updatedAt = updatedAt,
                    )
                } else {
                    it
                }
            }
        }
        override suspend fun deleteConversation(id: Long) {
            convs.value = convs.value.filterNot { it.id == id }
            msgs.value = msgs.value.filterNot { it.conversationId == id }
        }
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            msgs.map { l -> l.filter { it.conversationId == conversationId } }
        override suspend fun getMessages(conversationId: Long): List<MessageEntity> =
            msgs.value.filter { it.conversationId == conversationId }
        override suspend fun searchMessages(query: String): List<MessageEntity> =
            msgs.value
                .filter { it.content.contains(query, ignoreCase = true) }
                .sortedByDescending { it.createdAt }
                .take(50)
        override suspend fun insertMessage(entity: MessageEntity): Long {
            val id = nextMsgId++
            msgs.value = msgs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateMessage(entity: MessageEntity) {
            msgs.value = msgs.value.map { if (it.id == entity.id) entity else it }
        }
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) {
            msgs.value = msgs.value.filterNot { it.conversationId == conversationId && it.id > afterMessageId }
        }
        override suspend fun deleteMessageById(id: Long) {
            msgs.value = msgs.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) {
            msgs.value = msgs.value.map { if (it.status == streamingStatus) it.copy(status = newStatus) else it }
        }
    }
}
