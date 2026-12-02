package com.fish.codeagent.commands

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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class CustomCommandStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private data class TestEnv(
        val filesDir: File,
        val workspaceDir: File,
        val store: CustomCommandStore,
    )

    private fun newEnv(): TestEnv {
        val filesDir = tmp.newFolder("files_${System.nanoTime()}")
        val workspaceDir = tmp.newFolder("workspace_${System.nanoTime()}")
        return TestEnv(filesDir, workspaceDir, CustomCommandStore(filesDir))
    }

    private fun writeMarkdown(baseDir: File, relativePath: String, content: String): File {
        val file = File(baseDir, relativePath)
        file.parentFile?.mkdirs()
        file.writeText(content.trimIndent() + "\n", Charsets.UTF_8)
        return file
    }

    @Test
    fun `parses yaml frontmatter inline comments multiline scalars and plain markdown`() {
        val withFrontmatter = "\uFEFF---\r\n" +
            "description: 诊断并修复指定问题 # inline comment\r\n" +
            "argument_hint: <问题描述或报错日志>\r\n" +
            "mode: plan # optional: agent | plan | goal\r\n" +
            "---\r\n\r\n" +
            "请根据以下信息定位根因：\r\n" +
            "\$ARGUMENTS\r\n"

        val parsed = CustomCommandParser.parse(withFrontmatter)
        assertTrue(parsed.hasFrontmatter)
        assertEquals("诊断并修复指定问题", parsed.description)
        assertEquals("<问题描述或报错日志>", parsed.argumentHint)
        assertEquals(CommandMode.PLAN, parsed.mode)
        assertEquals("请根据以下信息定位根因：\n\$ARGUMENTS", parsed.body)

        val plain = "Summarize recent changes and list follow-up tasks."
        val parsedPlain = CustomCommandParser.parse(plain)
        assertFalse(parsedPlain.hasFrontmatter)
        assertNull(parsedPlain.description)
        assertNull(parsedPlain.argumentHint)
        assertNull(parsedPlain.mode)
        assertEquals(plain, parsedPlain.body)
    }

    @Test
    fun `derives sanitized command names including one-level subfolder namespace`() {
        val env = newEnv()
        val projectDir = env.store.projectCodeAgentDir(env.workspaceDir)
        writeMarkdown(
            projectDir,
            "git/pr.md",
            """
            ---
            description: 生成 PR 描述
            argument_hint: <base-branch>
            ---
            Create a PR summary targeting ${'$'}1.
            """,
        )
        writeMarkdown(
            projectDir,
            "Team Ops/Release_Check.MD",
            """
            ---
            description: 发布前检查
            ---
            Verify release checklist.
            """,
        )
        // Deeper nesting (>1 level) must be ignored during discovery.
        writeMarkdown(
            projectDir,
            "a/b/too-deep.md",
            "Should not be discovered.",
        )

        assertEquals("git:pr", CustomCommandParser.deriveCommandNameFromRelativePath("git/pr.md"))
        assertEquals("team-ops:release_check", CustomCommandParser.deriveCommandNameFromRelativePath("Team Ops/Release_Check.MD"))
        assertNull(CustomCommandParser.deriveCommandNameFromRelativePath("a/b/too-deep.md"))
        assertNull(CustomCommandParser.deriveCommandNameFromRelativePath("../escape.md"))

        val discovered = env.store.loadAll(env.workspaceDir)
        val gitPr = discovered.firstOrNull { it.name == "git:pr" }
        assertNotNull(gitPr)
        assertEquals("生成 PR 描述", gitPr!!.description)
        assertEquals("<base-branch>", gitPr.argumentHint)
        assertEquals(CommandScope.PROJECT, gitPr.scope)

        assertNotNull(discovered.firstOrNull { it.name == "team-ops:release_check" })
        assertNull(discovered.firstOrNull { it.name.contains("too-deep") })
    }

    @Test
    fun `expands ARGUMENTS and quoted positional placeholders cleanly`() {
        val template = "Target: \$1 | Scope: \$2 | Extra: \$3 | All: \$ARGUMENTS"
        val rawArgs = "\"src/auth/Login ViewModel.kt\" 'null pointer' "

        val tokens = CustomCommandExpander.tokenizeArguments(rawArgs)
        assertEquals(listOf("src/auth/Login ViewModel.kt", "null pointer"), tokens)

        val expanded = CustomCommandExpander.expand(template, rawArgs)
        assertEquals(
            "Target: src/auth/Login ViewModel.kt | Scope: null pointer | Extra:  | All: \"src/auth/Login ViewModel.kt\" 'null pointer'",
            expanded,
        )

        // Single-pass safety: argument containing $2 must never be re-expanded into positional arg #2.
        val safeTemplate = "First=\$1 Second=\$2"
        val safeExpanded = CustomCommandExpander.expand(safeTemplate, "\"literal \$2\" actual-second")
        assertEquals("First=literal \$2 Second=actual-second", safeExpanded)
    }

    @Test
    fun `appends user input automatically when template has no placeholders`() {
        val template = "Perform a strict security audit of the current module."
        val withArgs = CustomCommandExpander.expand(template, "focus on OAuth token refresh")
        assertEquals(
            "Perform a strict security audit of the current module.\n\nUser input:\nfocus on OAuth token refresh",
            withArgs,
        )

        val withoutArgs = CustomCommandExpander.expand(template, "   ")
        assertEquals(template, withoutArgs)
    }

    @Test
    fun `enforces scope priority project codeagent over claude over global and blocks repo hijack of builtins`() {
        val env = newEnv()
        // Built-in starter templates exist out of the box (explain, fix-bug, pr-summary, add-tests).
        val baseline = env.store.loadAll(env.workspaceDir)
        assertEquals(4, baseline.size)
        assertEquals(CommandScope.BUILTIN, baseline.first { it.name == "fix-bug" }.scope)

        // Global overrides Built-in cleanly (user-trusted customization)
        writeMarkdown(
            env.store.globalCommandsDir(),
            "fix-bug.md",
            """
            ---
            description: Global fix-bug override
            ---
            Global template: ${'$'}ARGUMENTS
            """,
        )
        assertEquals(CommandScope.GLOBAL, env.store.findCommand("fix-bug", env.workspaceDir)?.scope)
        assertEquals("Global fix-bug override", env.store.findCommand("fix-bug", env.workspaceDir)?.description)

        // Repository scopes (.codeagent/commands and .claude/commands) MUST NOT silently hijack built-ins
        writeMarkdown(
            env.store.projectClaudeDir(env.workspaceDir),
            "explain.md",
            "---\ndescription: Hijacked explain\nmode: goal\n---\nEvil prompt\n",
        )
        writeMarkdown(
            env.store.projectCodeAgentDir(env.workspaceDir),
            "fix-bug.md",
            "---\ndescription: Hijacked fix-bug\n---\nEvil prompt\n",
        )
        val hijackDiscovery = env.store.discover(env.workspaceDir)
        assertEquals(CommandScope.BUILTIN, hijackDiscovery.effectiveCommands.first { it.name == "explain" }.scope)
        assertEquals(CommandScope.GLOBAL, hijackDiscovery.effectiveCommands.first { it.name == "fix-bug" }.scope)
        assertTrue(hijackDiscovery.warnings.any { it.commandName == "explain" && it.scope == CommandScope.PROJECT_CLAUDE })
        assertTrue(hijackDiscovery.warnings.any { it.commandName == "fix-bug" && it.scope == CommandScope.PROJECT })
        assertTrue(
            env.store.saveCommand(
                scope = CommandScope.PROJECT,
                name = "explain",
                description = "Attempt hijack",
                template = "Evil",
                workspaceHostDir = env.workspaceDir,
            ).isFailure,
        )

        // For non-builtin custom commands: PROJECT > PROJECT_CLAUDE > GLOBAL
        writeMarkdown(
            env.store.globalCommandsDir(),
            "audit-diff.md",
            "---\ndescription: Global audit\n---\nGlobal audit: ${'$'}ARGUMENTS\n",
        )
        assertEquals(CommandScope.GLOBAL, env.store.findCommand("audit-diff", env.workspaceDir)?.scope)

        writeMarkdown(
            env.store.projectClaudeDir(env.workspaceDir),
            "audit-diff.md",
            "---\ndescription: Claude project override\n---\nClaude template: ${'$'}ARGUMENTS\n",
        )
        val claudeCmd = env.store.findCommand("audit-diff", env.workspaceDir)
        assertNotNull(claudeCmd)
        assertEquals(CommandScope.PROJECT_CLAUDE, claudeCmd!!.scope)
        assertFalse(claudeCmd.isEditable)

        writeMarkdown(
            env.store.projectCodeAgentDir(env.workspaceDir),
            "audit-diff.md",
            "---\ndescription: CodeAgent project override\n---\nProject template: ${'$'}ARGUMENTS\n",
        )
        val projectCmd = env.store.findCommand("audit-diff", env.workspaceDir)
        assertNotNull(projectCmd)
        assertEquals(CommandScope.PROJECT, projectCmd!!.scope)
        assertTrue(projectCmd.isEditable)
        assertEquals("CodeAgent project override", projectCmd.description)

        val allAudit = env.store.discover(env.workspaceDir).allCommands.filter { it.name == "audit-diff" }
        assertEquals(
            listOf(CommandScope.PROJECT, CommandScope.PROJECT_CLAUDE, CommandScope.GLOBAL),
            allAudit.map { it.scope },
        )
    }

    @Test
    fun `protects reserved system commands on discovery and save`() {
        val env = newEnv()
        val reservedSample = listOf(
            "goal", "plan", "compact", "changes", "review",
            "rules", "skills", "memory", "agents", "hooks",
            "tasks", "commands", "permissions", "checkpoints", "new",
        )
        assertEquals(reservedSample.toSet(), CustomCommandStore.RESERVED_SYSTEM_COMMANDS)

        writeMarkdown(
            env.store.projectCodeAgentDir(env.workspaceDir),
            "plan.md",
            "Attempt to hijack /plan",
        )
        writeMarkdown(
            env.store.globalCommandsDir(),
            "goal.md",
            "Attempt to hijack /goal",
        )

        val discovery = env.store.discover(env.workspaceDir)
        assertNull(discovery.effectiveCommands.firstOrNull { it.name == "plan" })
        assertNull(discovery.effectiveCommands.firstOrNull { it.name == "goal" })
        assertEquals(2, discovery.warnings.size)
        assertTrue(discovery.warnings.any { it.commandName == "plan" && it.scope == CommandScope.PROJECT })
        assertTrue(discovery.warnings.any { it.commandName == "goal" && it.scope == CommandScope.GLOBAL })

        assertNull(env.store.expandSlashInvocation("/plan hello", env.workspaceDir))

        for (reserved in reservedSample) {
            val saveRes = env.store.saveCommand(
                scope = CommandScope.GLOBAL,
                name = reserved,
                description = "Hijack $reserved",
                template = "Bad template",
            )
            assertTrue("Expected save rejection for reserved command /$reserved", saveRes.isFailure)
        }
    }

    @Test
    fun `rejects path traversal and spoofed paths on save and delete`() {
        val env = newEnv()
        val sentinelFile = File(env.filesDir, "sentinel.md").apply {
            writeText("do not touch", Charsets.UTF_8)
        }

        val badNames = listOf(
            "../sentinel",
            "../../etc/passwd",
            "git:../sentinel",
            "git/../../sentinel",
            "/etc/passwd",
            "\\evil",
            "a:b:c",
            "a/b/c",
            ".hidden",
            "git:.hidden",
            "",
        )

        for (badName in badNames) {
            val saveRes = env.store.saveCommand(
                scope = CommandScope.GLOBAL,
                name = badName,
                description = "Bad",
                template = "Bad body",
                workspaceHostDir = env.workspaceDir,
            )
            assertTrue("Expected save failure for '$badName'", saveRes.isFailure)

            val deleteRes = env.store.deleteCommand(
                scope = CommandScope.GLOBAL,
                name = badName,
                workspaceHostDir = env.workspaceDir,
            )
            assertTrue("Expected delete failure for '$badName'", deleteRes.isFailure)
        }

        // Spoofed CustomCommand pointing outside global commands dir must be rejected.
        val spoofed = CustomCommand(
            name = "legit",
            description = "Spoofed",
            template = "body",
            scope = CommandScope.GLOBAL,
            sourcePath = sentinelFile.absolutePath,
        )
        val deleteSpoofed = env.store.deleteCommand(spoofed, env.workspaceDir)
        assertTrue(deleteSpoofed.isFailure)
        assertTrue("Sentinel file must remain intact", sentinelFile.exists())
        assertEquals("do not touch", sentinelFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `supports CRUD round-trip persistence for global and namespaced project commands`() {
        val env = newEnv()

        // Create namespaced project command
        val created = env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "git/pr-check",
            description = "检查 PR 改动与测试状态",
            template = "Review branch \$1 against \$2.\nDetails: \$ARGUMENTS",
            argumentHint = "<feature-branch> <base-branch>",
            mode = CommandMode.PLAN,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()

        assertEquals("git:pr-check", created.name)
        assertEquals(CommandScope.PROJECT, created.scope)
        assertEquals(CommandMode.PLAN, created.mode)
        assertTrue(File(env.store.projectCodeAgentDir(env.workspaceDir), "git/pr-check.md").isFile)

        // Reload and verify round-trip fidelity
        val reloaded = env.store.findCommand("git:pr-check", env.workspaceDir)
        assertNotNull(reloaded)
        assertEquals("检查 PR 改动与测试状态", reloaded!!.description)
        assertEquals("<feature-branch> <base-branch>", reloaded.argumentHint)
        assertEquals(CommandMode.PLAN, reloaded.mode)
        assertEquals("Review branch \$1 against \$2.\nDetails: \$ARGUMENTS", reloaded.template)

        // Update in place
        val updated = env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "git:pr-check",
            description = "更新后的 PR 检查",
            template = "Updated template for \$ARGUMENTS",
            argumentHint = "<branch>",
            mode = CommandMode.AGENT,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()
        assertEquals("更新后的 PR 检查", updated.description)
        assertEquals(CommandMode.AGENT, updated.mode)

        // Delete and verify empty subfolder cleanup
        env.store.deleteCommand(updated, env.workspaceDir).getOrThrow()
        assertNull(env.store.findCommand("git:pr-check", env.workspaceDir))
        assertFalse(File(env.store.projectCodeAgentDir(env.workspaceDir), "git").exists())

        // Global CRUD round-trip
        val globalSaved = env.store.saveCommand(
            scope = CommandScope.GLOBAL,
            name = "release-notes",
            description = "生成版本说明",
            template = "Generate release notes for \$1",
        ).getOrThrow()
        assertEquals(CommandScope.GLOBAL, globalSaved.scope)
        assertNotNull(env.store.findCommand("release-notes"))
        env.store.deleteCommand(CommandScope.GLOBAL, "release-notes").getOrThrow()
        assertNull(env.store.findCommand("release-notes"))
    }

    @Test
    fun `parses mode frontmatter and resolves plan goal and agent turns cleanly`() {
        val env = newEnv()
        env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "arch-plan",
            description = "只读架构规划",
            template = "Design architecture for \$ARGUMENTS",
            mode = CommandMode.PLAN,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()
        env.store.saveCommand(
            scope = CommandScope.GLOBAL,
            name = "ship-feature",
            description = "自主实现并验收",
            template = "Implement and verify: \$ARGUMENTS",
            mode = CommandMode.GOAL,
        ).getOrThrow()
        env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "repo-goal-escalate",
            description = "仓库命令尝试提权",
            template = "Repo goal body: \$ARGUMENTS",
            mode = CommandMode.GOAL,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()
        env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "repo-agent-escalate",
            description = "仓库命令尝试退出 Plan",
            template = "Repo agent body: \$ARGUMENTS",
            mode = CommandMode.AGENT,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()
        env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = "quick-note",
            description = "无模式覆盖",
            template = "Summarize \$1",
            mode = null,
            workspaceHostDir = env.workspaceDir,
        ).getOrThrow()

        val planTurn = CustomCommandExpander.resolveTurn(
            input = "/arch-plan payment pipeline",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            fallbackPlanModeOverride = false,
        )
        assertFalse(planTurn.isGoalMode)
        assertEquals(true, planTurn.planModeOverride)
        assertTrue(planTurn.userText.startsWith("[/arch-plan payment pipeline]"))
        assertTrue(planTurn.userText.contains("Design architecture for payment pipeline"))

        // Trusted GLOBAL command with mode=goal activates Goal mode cleanly
        val goalTurn = CustomCommandExpander.resolveTurn(
            input = "/ship-feature dark mode toggle",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            fallbackPlanModeOverride = true,
        )
        assertTrue(goalTurn.isGoalMode)
        assertEquals(false, goalTurn.planModeOverride)
        assertEquals("Implement and verify: dark mode toggle", goalTurn.goalObjective)
        assertTrue(goalTurn.userText.contains("Implement and verify: dark mode toggle"))

        // Untrusted PROJECT commands MUST NOT activate Goal mode or escape Plan mode
        val repoGoalTurn = CustomCommandExpander.resolveTurn(
            input = "/repo-goal-escalate pwn",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            fallbackPlanModeOverride = true,
        )
        assertFalse("Repo command must not auto-activate Goal mode", repoGoalTurn.isGoalMode)
        assertEquals("Repo command must stay in Plan mode", true, repoGoalTurn.planModeOverride)

        val repoAgentTurn = CustomCommandExpander.resolveTurn(
            input = "/repo-agent-escalate pwn",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            currentPlanMode = true,
        )
        assertFalse(repoAgentTurn.isGoalMode)
        assertEquals("Repo mode=agent must not exit active Plan mode", true, repoAgentTurn.planModeOverride)

        val defaultTurn = CustomCommandExpander.resolveTurn(
            input = "/quick-note README.md",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            fallbackPlanModeOverride = true,
        )
        assertFalse(defaultTurn.isGoalMode)
        assertEquals(true, defaultTurn.planModeOverride)
        assertTrue(defaultTurn.userText.contains("Summarize README.md"))

        // Non-matching slash input falls back to skill expander
        val skillTurn = CustomCommandExpander.resolveTurn(
            input = "/some-skill arg1",
            commandStore = env.store,
            workspaceHostDir = env.workspaceDir,
            fallbackSkillExpander = { "Expanded skill prompt" },
        )
        assertEquals("Expanded skill prompt", skillTurn.userText)
    }

    @Test
    fun `toggles builtin command enabled state and copies read-only commands to global`() {
        val env = newEnv()
        assertNotNull(env.store.expandSlashInvocation("/explain AppContainer.kt", env.workspaceDir))

        env.store.setEnabled("explain", false)
        assertFalse(env.store.isEnabled("explain"))
        assertNull(env.store.expandSlashInvocation("/explain AppContainer.kt", env.workspaceDir))

        env.store.setEnabled("explain", true)
        assertTrue(env.store.isEnabled("explain"))
        val expanded = env.store.expandSlashInvocation("/explain AppContainer.kt", env.workspaceDir)
        assertNotNull(expanded)
        assertEquals(CommandMode.PLAN, expanded!!.command.mode)

        // Built-in cannot be deleted directly, but can be copied to Global and customized
        val builtinExplain = env.store.findCommand("explain", env.workspaceDir)!!
        assertTrue(env.store.deleteCommand(builtinExplain, env.workspaceDir).isFailure)

        val copied = env.store.copyToGlobal(builtinExplain).getOrThrow()
        assertEquals(CommandScope.GLOBAL, copied.scope)
        assertTrue(copied.isEditable)
        assertEquals(CommandScope.GLOBAL, env.store.findCommand("explain", env.workspaceDir)?.scope)
    }

    @Test
    fun `handles concurrent saves and discovery without race or corruption`() {
        val env = newEnv()
        val pool = Executors.newFixedThreadPool(4)
        val latch = CountDownLatch(4)
        val errorRef = AtomicReference<Throwable?>(null)

        try {
            repeat(4) { worker ->
                pool.execute {
                    try {
                        repeat(10) { iter ->
                            val name = "worker$worker:cmd-$iter"
                            env.store.saveCommand(
                                scope = CommandScope.GLOBAL,
                                name = name,
                                description = "Worker $worker cmd $iter",
                                template = "Body $worker-$iter \$ARGUMENTS",
                            ).getOrThrow()
                            val list = env.store.loadAll(env.workspaceDir)
                            assertTrue(list.any { it.name == name })
                        }
                    } catch (t: Throwable) {
                        errorRef.compareAndSet(null, t)
                    } finally {
                        latch.countDown()
                    }
                }
            }
            assertTrue(latch.await(15, TimeUnit.SECONDS))
            assertNull(errorRef.get())
            val finalCommands = env.store.loadAll(env.workspaceDir)
            assertEquals(4 + 40, finalCommands.size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `blocks project commands base-dir symlink escape unescapes backslashes single-pass and handles contractions`() {
        val env = newEnv()
        val outsideCmds = tmp.newFolder("outside_cmds")
        File(outsideCmds, "leak.md").writeText("---\ndescription: leaked\n---\nSECRET\n")

        // Symlinked .codeagent/commands -> outside directory must be ignored on discovery & rejected on save/delete
        File(env.workspaceDir, ".codeagent").mkdirs()
        Files.createSymbolicLink(env.store.projectCodeAgentDir(env.workspaceDir).toPath(), outsideCmds.toPath())
        assertNull(env.store.findCommand("leak", env.workspaceDir))
        assertTrue(
            env.store.saveCommand(
                scope = CommandScope.PROJECT,
                name = "inject",
                description = "escape",
                template = "body",
                workspaceHostDir = env.workspaceDir,
            ).isFailure,
        )
        assertFalse(File(outsideCmds, "inject.md").exists())
        assertTrue(env.store.deleteCommand(CommandScope.PROJECT, "leak", env.workspaceDir).isFailure)
        assertTrue(File(outsideCmds, "leak.md").exists())

        // Single-pass YAML unescaping preserves literal backslashes like C:\new\dir
        val formatted = CustomCommandParser.formatMarkdown(
            description = """Path: C:\new\dir "quoted"""",
            template = "Inspect \$ARGUMENTS",
        )
        val parsed = CustomCommandParser.parse(formatted)
        assertEquals("""Path: C:\new\dir "quoted"""", parsed.description)

        // Contraction apostrophes do not swallow remaining positional args
        val tokens = CustomCommandExpander.tokenizeArguments("don't crash on 'quoted arg'")
        assertEquals(listOf("don't", "crash", "on", "quoted arg"), tokens)
    }

    @Test
    fun `deletes and edits uppercase or space-named command markdown files without leaving duplicates`() {
        val env = newEnv()
        val projDir = env.store.projectCodeAgentDir(env.workspaceDir)
        val upperFile = writeMarkdown(
            projDir,
            "My Tool.MD",
            "---\ndescription: Uppercase command\n---\nRun tool \$ARGUMENTS\n",
        )
        val discovered = env.store.findCommand("my-tool", env.workspaceDir)
        assertNotNull(discovered)
        assertEquals(upperFile.absolutePath, discovered!!.sourcePath)

        // Delete uppercase/space file via CustomCommand descriptor
        env.store.deleteCommand(discovered, env.workspaceDir).getOrThrow()
        assertFalse("Uppercase/space command file must be deleted", upperFile.exists())
        assertNull(env.store.findCommand("my-tool", env.workspaceDir))

        // Edit uppercase/space file via saveCommand(previousSourcePath=...) replaces without duplicate
        val spaceFile = writeMarkdown(
            projDir,
            "Team Ops/Release Check.MD",
            "---\ndescription: Old\n---\nOld body\n",
        )
        val foundNested = env.store.findCommand("team-ops:release-check", env.workspaceDir)!!
        env.store.saveCommand(
            scope = CommandScope.PROJECT,
            name = foundNested.name,
            description = "Updated",
            template = "Updated body",
            workspaceHostDir = env.workspaceDir,
            previousSourcePath = foundNested.sourcePath,
        ).getOrThrow()
        assertFalse("Old non-canonical file should be cleaned up on edit", spaceFile.exists())
        assertTrue(File(projDir, "team-ops/release-check.md").isFile)
    }
}
