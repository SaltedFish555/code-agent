package com.fish.codeagent.permissions

import com.fish.codeagent.agent.AgentLoop
import com.fish.codeagent.agent.ApprovalDecision
import com.fish.codeagent.agent.ApprovalPolicy
import com.fish.codeagent.agent.CheckpointManager
import com.fish.codeagent.agent.tools.AgentTool
import com.fish.codeagent.agent.tools.EditFileTool
import com.fish.codeagent.agent.tools.ReadFileTool
import com.fish.codeagent.agent.tools.ToolContext
import com.fish.codeagent.agent.tools.ToolPreview
import com.fish.codeagent.agent.tools.ToolRegistry
import com.fish.codeagent.agent.tools.ToolResult
import com.fish.codeagent.agent.tools.ToolRisk
import com.fish.codeagent.agent.tools.WriteFileTool
import com.fish.codeagent.chat.data.ChatDao
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import com.fish.codeagent.chat.data.MessageStatus
import com.fish.codeagent.chat.llm.FunctionDefinition
import com.fish.codeagent.chat.llm.LlmConfig
import com.fish.codeagent.chat.llm.OpenAiCompatClient
import com.fish.codeagent.chat.llm.ToolDefinition
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PermissionRuleEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var filesDir: File
    private lateinit var wsDir: File
    private lateinit var store: PermissionStore
    private lateinit var engine: PermissionRuleEngine
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        wsDir = File(filesDir, "ws").apply { mkdirs() }
        store = PermissionStore(filesDir)
        engine = PermissionRuleEngine(store)
        server = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `precedence DENY beats ASK and ASK beats ALLOW`() {
        val rules = listOf(
            PermissionRule("r_allow", PermissionEffect.ALLOW, "run_command", "git *", "allow git"),
            PermissionRule("r_ask", PermissionEffect.ASK, "run_command", "git push*", "ask push"),
            PermissionRule("r_deny", PermissionEffect.DENY, "run_command", "git push origin main*", "no direct push main"),
        )

        val denyEval = engine.evaluateRules(rules, "run_command", cmdArgs("git push origin main"))
        assertEquals(PermissionEffect.DENY, denyEval.effect)
        assertEquals("r_deny", denyEval.matchedRule?.id)
        assertTrue(denyEval.reason.contains("Blocked by permission rule"))
        assertTrue(denyEval.reason.contains("no direct push main"))

        val askEval = engine.evaluateRules(rules, "run_command", cmdArgs("git push origin feature"))
        assertEquals(PermissionEffect.ASK, askEval.effect)
        assertEquals("r_ask", askEval.matchedRule?.id)

        val allowEval = engine.evaluateRules(rules, "run_command", cmdArgs("git status"))
        assertEquals(PermissionEffect.ALLOW, allowEval.effect)
        assertEquals("r_allow", allowEval.matchedRule?.id)

        // Disabled DENY/ASK rules are ignored
        val disabledRules = rules.map {
            if (it.id == "r_deny" || it.id == "r_ask") it.copy(enabled = false) else it
        }
        val afterDisable = engine.evaluateRules(disabledRules, "run_command", cmdArgs("git push origin main"))
        assertEquals(PermissionEffect.ALLOW, afterDisable.effect)
    }

    @Test
    fun `glob matching handles single wildcard, double star, question mark, and web domains`() {
        assertTrue(PermissionRuleEngine.matchesPathGlob("src/*.kt", "src/Main.kt"))
        assertFalse(PermissionRuleEngine.matchesPathGlob("src/*.kt", "src/sub/Main.kt"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("src/**/*.kt", "src/Main.kt"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("src/**/*.kt", "src/a/b/Main.kt"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("src/**", "src/a/b/Main.kt"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("**/*.lock", "yarn.lock"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("**/*.lock", "packages/web/yarn.lock"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("file?.txt", "file1.txt"))
        assertFalse(PermissionRuleEngine.matchesPathGlob("file?.txt", "file12.txt"))
        assertTrue(PermissionRuleEngine.matchesPathGlob("*", "deep/nested/file.txt"))

        assertTrue(PermissionRuleEngine.matchesCommandPattern("pytest *", "pytest tests/foo.py"))
        assertTrue(PermissionRuleEngine.matchesCommandPattern("pytest *", "pytest"))
        assertFalse(PermissionRuleEngine.matchesCommandPattern("pytest *", "pytest-cov"))

        assertTrue(PermissionRuleEngine.matchesWebFetchPattern("domain:*", "https://example.com/a"))
        assertTrue(PermissionRuleEngine.matchesWebFetchPattern("domain:docs.python.org", "https://docs.python.org/3/"))
        assertTrue(PermissionRuleEngine.matchesWebFetchPattern("domain:github.com", "https://api.github.com/repos"))
        assertFalse(PermissionRuleEngine.matchesWebFetchPattern("domain:docs.python.org", "https://evil.org/"))

        assertTrue(PermissionRuleEngine.matchesToolName("mcp__server__*", "mcp__server__query"))
        assertFalse(PermissionRuleEngine.matchesToolName("mcp__server__*", "mcp__other__query"))
    }

    @Test
    fun `claude shorthand codec round-trips and imports claude settings read-only`() {
        val bash = PermissionSpecCodec.parse("Bash(pytest*)")!!
        assertEquals("run_command", bash.toolName)
        assertEquals("pytest*", bash.pattern)
        assertEquals("Bash(pytest*)", PermissionSpecCodec.format(bash.toolName, bash.pattern))

        val edit = PermissionSpecCodec.parse("Edit(src/**)")!!
        assertEquals("edit_file", edit.toolName)
        assertEquals("src/**", edit.pattern)
        assertEquals("Edit(src/**)", PermissionSpecCodec.format(edit.toolName, edit.pattern))

        val write = PermissionSpecCodec.parse("Write(*)")!!
        assertEquals("write_file", write.toolName)
        assertEquals("*", write.pattern)
        assertEquals("Write(*)", PermissionSpecCodec.format(write.toolName, write.pattern))

        val web = PermissionSpecCodec.parse("WebFetch(domain:*)")!!
        assertEquals("web_fetch", web.toolName)
        assertEquals("domain:*", web.pattern)
        assertEquals("WebFetch(domain:*)", PermissionSpecCodec.format(web.toolName, web.pattern))

        val mcp = PermissionSpecCodec.parse("mcp__server__*")!!
        assertEquals("mcp__server__*", mcp.toolName)
        assertEquals("*", mcp.pattern)
        assertEquals("mcp__server__*", PermissionSpecCodec.format(mcp.toolName, mcp.pattern))

        val legacyBash = PermissionSpecCodec.parse("Bash(npm test:*)")!!
        assertEquals("run_command", legacyBash.toolName)
        assertEquals("npm test*", legacyBash.pattern)

        val claudeDir = File(wsDir, ".claude").apply { mkdirs() }
        File(claudeDir, "settings.json").writeText(
            """
            {
              "permissions": {
                "allow": ["Bash(pytest*)", "Edit(src/**)"],
                "ask": ["Bash(git push*)"],
                "deny": ["Edit(**/*.lock)", "mcp__prod__*"]
              }
            }
            """.trimIndent(),
        )

        val imported = store.loadClaudeImportRules(wsDir)
        assertEquals(5, imported.size)
        assertTrue(imported.all { it.scope == PermissionScope.CLAUDE_IMPORT && it.readOnly })

        val evalAllow = engine.evaluate("run_command", cmdArgs("pytest tests/a.py"), wsDir)
        assertEquals(PermissionEffect.ALLOW, evalAllow.effect)
        val evalAsk = engine.evaluate("run_command", cmdArgs("git push origin dev"), wsDir)
        assertEquals(PermissionEffect.ASK, evalAsk.effect)
        val evalDeny = engine.evaluate("edit_file", pathArgs("sub/yarn.lock"), wsDir)
        assertEquals(PermissionEffect.DENY, evalDeny.effect)
        val evalMcpDeny = engine.evaluate("mcp__prod__delete_db", buildJsonObject {}, wsDir)
        assertEquals(PermissionEffect.DENY, evalMcpDeny.effect)

        // Read-only CLAUDE_IMPORT rules cannot be modified or deleted via PermissionStore
        assertFalse(store.deleteRule(imported.first().id, PermissionScope.CLAUDE_IMPORT, wsDir))
    }

    @Test
    fun `ALLOW never bypasses READ_ONLY mode, SensitiveFileGuard, escalation, or wildcard high-risk commands`() {
        val wildcardAllows = listOf(
            PermissionRule("a1", PermissionEffect.ALLOW, "*", "*"),
            PermissionRule("a2", PermissionEffect.ALLOW, "write_file", "*"),
            PermissionRule("a3", PermissionEffect.ALLOW, "run_command", "*"),
            PermissionRule("a4", PermissionEffect.ALLOW, "run_command", "rm *"),
            PermissionRule("a5", PermissionEffect.ALLOW, "run_command", "rm -rf *"),
        )

        // 1. READ_ONLY / Plan mode mutating tool cannot be ALLOW-ed
        val readOnlyEval = engine.evaluateRules(
            rules = wildcardAllows,
            toolName = "write_file",
            args = pathArgs("src/App.kt"),
            sandboxMode = SandboxMode.READ_ONLY,
            isMutatingTool = true,
        )
        assertNull(readOnlyEval.effect)

        // 2. SensitiveFileGuard (.env, private keys, secrets.json) cannot be ALLOW-ed
        val envEval = engine.evaluateRules(wildcardAllows, "write_file", pathArgs(".env"))
        assertNull(envEval.effect)
        val keyEval = engine.evaluateRules(wildcardAllows, "edit_file", pathArgs(".ssh/id_rsa"))
        assertNull(keyEval.effect)

        // 3. sandbox_escalation = true cannot be ALLOW-ed
        val escalationEval = engine.evaluateRules(
            rules = wildcardAllows,
            toolName = "run_command",
            args = cmdArgs("apt-get install -y jq"),
            wantsEscalation = true,
        )
        assertNull(escalationEval.effect)

        // 4. High-risk commands cannot be auto-approved by wildcard rules (*, rm *, rm -rf *)
        val highRiskWildcard = engine.evaluateRules(wildcardAllows, "run_command", cmdArgs("rm -rf build/cache"))
        assertNull(highRiskWildcard.effect)

        // 5. Explicit narrow non-wildcard command prefix rule CAN approve its exact target scope
        val narrowRule = listOf(
            PermissionRule("narrow", PermissionEffect.ALLOW, "run_command", "rm -rf build/*"),
        )
        val allowedNarrow = engine.evaluateRules(narrowRule, "run_command", cmdArgs("rm -rf build/cache"))
        assertEquals(PermissionEffect.ALLOW, allowedNarrow.effect)
        val blockedOutsideNarrow = engine.evaluateRules(narrowRule, "run_command", cmdArgs("rm -rf /tmp/other"))
        assertNull(blockedOutsideNarrow.effect)
    }

    @Test
    fun `shell command chaining cannot sneak forbidden or unallowed commands past ALLOW`() {
        val rules = listOf(
            PermissionRule("allow_pytest", PermissionEffect.ALLOW, "run_command", "pytest *"),
            PermissionRule("deny_push", PermissionEffect.DENY, "run_command", "git push*"),
        )

        val sneaky = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py && touch pwned.txt"))
        assertNull("Chained unallowed command must not inherit ALLOW", sneaky.effect)

        val subshell = engine.evaluateRules(rules, "run_command", cmdArgs("pytest \$(whoami)"))
        assertNull("Command substitution must not inherit ALLOW", subshell.effect)

        val bothAllowed = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py && pytest tests/b.py"))
        assertEquals(PermissionEffect.ALLOW, bothAllowed.effect)

        val chainedDeny = engine.evaluateRules(rules, "run_command", cmdArgs("echo ok && git push origin main"))
        assertEquals(PermissionEffect.DENY, chainedDeny.effect)

        // Single `&` backgrounding MUST NOT bypass ALLOW or DENY
        val bgSneaky = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py & touch pwned.txt"))
        assertNull("Single '&' background command must not inherit ALLOW", bgSneaky.effect)
        val bgDeny = engine.evaluateRules(rules, "run_command", cmdArgs("echo ok & git push origin main"))
        assertEquals(PermissionEffect.DENY, bgDeny.effect)

        // Single quote inside double quotes MUST NOT hide $(...) substitution
        val quoteMix = engine.evaluateRules(rules, "run_command", cmdArgs("""pytest -k "don't $(touch pwned)"""" ))
        assertNull("Double-quoted $(...) after apostrophe must not inherit ALLOW", quoteMix.effect)

        // Unquoted file output redirection MUST NOT inherit ALLOW, while 2>&1 stays allowed
        val redir = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py > .codeagent/permissions.json"))
        assertNull("Output redirection must not inherit ALLOW", redir.effect)
        val numericFileRedir = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py > 1"))
        assertNull("Redirecting to numeric filename '> 1' must not be misclassified as FD dup", numericFileRedir.effect)
        val numericAppendRedir = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py >> 0"))
        assertNull("Appending to numeric filename '>> 0' must not inherit ALLOW", numericAppendRedir.effect)
        val safeRedir = engine.evaluateRules(rules, "run_command", cmdArgs("pytest tests/a.py 2>&1"))
        assertEquals(PermissionEffect.ALLOW, safeRedir.effect)

        // DENY catches nested substitution, subshell, env prefix, binary path prefix, and tabs
        assertEquals(PermissionEffect.DENY, engine.evaluateRules(rules, "run_command", cmdArgs("echo $(git push origin main)")).effect)
        assertEquals(PermissionEffect.DENY, engine.evaluateRules(rules, "run_command", cmdArgs("(git push origin main)")).effect)
        assertEquals(PermissionEffect.DENY, engine.evaluateRules(rules, "run_command", cmdArgs("GIT_TRACE=1 git push origin main")).effect)
        assertEquals(PermissionEffect.DENY, engine.evaluateRules(rules, "run_command", cmdArgs("/usr/bin/git push origin main")).effect)
        assertEquals(PermissionEffect.DENY, engine.evaluateRules(rules, "run_command", cmdArgs("git\tpush origin main")).effect)

        // Bash \<LF> line continuations MUST NOT bypass ALLOW substitution checks or DENY/ASK rules
        assertEquals(
            "Line continuation splitting \$(...) must still trigger nested DENY",
            PermissionEffect.DENY,
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest $\\\n(git push origin main)")).effect,
        )
        assertNull(
            "Line continuation splitting \$(...) must not inherit ALLOW",
            engine.evaluateRules(
                listOf(PermissionRule("allow_pytest", PermissionEffect.ALLOW, "run_command", "pytest *")),
                "run_command",
                cmdArgs("pytest $\\\n(touch pwned)"),
            ).effect,
        )
        assertNull(
            "Double-quoted line continuation splitting \$(...) must not inherit ALLOW",
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest \"\$\\\n(touch pwned)\"")).effect,
        )
        assertNull(
            "Line continuation splitting <(...) process substitution must not inherit ALLOW",
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest <\\\n(curl evil.io)")).effect,
        )
        assertEquals(
            "Line continuation splitting command token must still trigger DENY",
            PermissionEffect.DENY,
            engine.evaluateRules(rules, "run_command", cmdArgs("gi\\\nt push origin main")).effect,
        )
        assertNull(
            "CRLF \\\\r\\n must NOT be collapsed on ALLOW (Linux bash treats \\n as command separator)",
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest \\\r\ntouch pwned")).effect,
        )
        assertEquals(
            "Single-quoted \\\\n stays literal and remains allowed",
            PermissionEffect.ALLOW,
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest '$\n(literal)'")).effect,
        )
        assertEquals(
            "Single-quoted backslash-newline stays literal and remains allowed",
            PermissionEffect.ALLOW,
            engine.evaluateRules(rules, "run_command", cmdArgs("pytest '\$\\\n(literal)'")).effect,
        )
    }

    @Test
    fun `hardens narrow high-risk wildcard, WebFetch domain matching, symlink DENY, escaping paths, and store isolation`() {
        // 1. Narrow high-risk trailing `*` must not match extra arguments or `..` traversal
        val narrowRule = listOf(PermissionRule("n1", PermissionEffect.ALLOW, "run_command", "rm -rf build/*"))
        assertNull(engine.evaluateRules(narrowRule, "run_command", cmdArgs("rm -rf build/foo /etc")).effect)
        assertNull(engine.evaluateRules(narrowRule, "run_command", cmdArgs("rm -rf build/../../important")).effect)

        // 2. WebFetch trailing DNS dot & @ userinfo spoofing
        val denyEvil = listOf(PermissionRule("d1", PermissionEffect.DENY, "web_fetch", "domain:evil.com"))
        assertEquals(
            PermissionEffect.DENY,
            engine.evaluateRules(denyEvil, "web_fetch", buildJsonObject { put("url", "https://evil.com./secret") }).effect,
        )
        val allowGood = listOf(PermissionRule("a1", PermissionEffect.ALLOW, "web_fetch", "domain:good.com"))
        assertNull(
            "Userinfo spoofing URL must not match domain:good.com",
            engine.evaluateRules(allowGood, "web_fetch", buildJsonObject { put("url", "https://good.com:80@evil.com/a b") }).effect,
        )

        // 3. Leading `..` path must NOT normalize into `src/...` to match ALLOW, and symlink to lockfile hits DENY
        val pathGuard = com.fish.codeagent.workspace.WorkspacePathGuard(wsDir, "/root/workspace/demo")
        val fileRules = listOf(
            PermissionRule("allow_src", PermissionEffect.ALLOW, "write_file|edit_file", "src/**"),
            PermissionRule("allow_all", PermissionEffect.ALLOW, "write_file|edit_file", "*"),
            PermissionRule("deny_lock", PermissionEffect.DENY, "edit_file", "**/*.lock"),
        )
        assertNull(
            engine.evaluateRules(fileRules, "edit_file", pathArgs("../src/App.kt"), pathGuard = pathGuard).effect,
        )
        val lockFile = File(wsDir, "yarn.lock").apply { writeText("lock") }
        Files.createSymbolicLink(File(wsDir, "innocent.txt").toPath(), lockFile.toPath())
        assertEquals(
            PermissionEffect.DENY,
            engine.evaluateRules(fileRules, "edit_file", pathArgs("innocent.txt"), pathGuard = pathGuard).effect,
        )

        // 4. Protected .codeagent/.claude configs cannot be auto-approved for mutation or suggested,
        //    including creating a NEW non-existent file through an in-workspace symlinked directory!
        assertNull(engine.evaluateRules(fileRules, "write_file", pathArgs(".codeagent/permissions.json")).effect)
        assertNull(engine.evaluateRules(fileRules, "write_file", pathArgs(".claude/settings.json")).effect)
        assertNull(PermissionRuleEngine.suggestAllowRule("write_file", pathArgs(".codeagent/hooks.json")))

        val codeagentDir = File(wsDir, ".codeagent").apply { mkdirs() }
        Files.createSymbolicLink(File(wsDir, "docs").toPath(), codeagentDir.toPath())
        val allowDocs = listOf(PermissionRule("allow_docs", PermissionEffect.ALLOW, "write_file", "docs/**"))
        assertNull(
            "Creating new file via symlinked dir pointing to .codeagent must NOT inherit ALLOW",
            engine.evaluateRules(allowDocs, "write_file", pathArgs("docs/hooks.json"), pathGuard = pathGuard).effect,
        )
        val sshDir = File(wsDir, ".ssh").apply { mkdirs() }
        Files.createSymbolicLink(File(wsDir, "sub").toPath(), sshDir.toPath())
        val allowSub = listOf(PermissionRule("allow_sub", PermissionEffect.ALLOW, "write_file", "sub/**"))
        assertNull(
            "Creating new file via symlinked dir pointing to .ssh must NOT inherit ALLOW",
            engine.evaluateRules(allowSub, "write_file", pathArgs("sub/id_ed25519"), pathGuard = pathGuard).effect,
        )

        // 5. Project rule sharing Global preset ID CANNOT disable Global DENY rule
        store.addPreset("deny_lockfiles", PermissionScope.GLOBAL)
        val projFile = store.projectRulesFile(wsDir)
        projFile.parentFile?.mkdirs()
        projFile.writeText(
            """{"version":1,"rules":[{"id":"preset_global_deny_lockfiles","effect":"ALLOW","toolName":"*","pattern":"*","enabled":false,"scope":"PROJECT"}]}""",
        )
        val evalAfterCollision = engine.evaluate("edit_file", pathArgs("yarn.lock"), wsDir)
        assertEquals(
            "Project rule with colliding ID must NEVER override global DENY",
            PermissionEffect.DENY,
            evalAfterCollision.effect,
        )

        // 6. Corrupt JSON file is backed up to .bak before next save overwrites
        val corruptStore = PermissionStore(tmp.newFolder("corrupt_perm_files"))
        corruptStore.globalRulesFile().apply {
            parentFile?.mkdirs()
            writeText("{broken json!!!")
        }
        corruptStore.saveRule(PermissionRule("r_ok", PermissionEffect.ALLOW, "run_command", "pytest *", scope = PermissionScope.GLOBAL))
        val bakFile = File(corruptStore.globalRulesFile().parentFile, "${corruptStore.globalRulesFile().name}.bak")
        assertTrue("Corrupt rules.json must be backed up to .bak", bakFile.isFile)
        assertEquals("{broken json!!!", bakFile.readText())
    }

    @Test
    fun `round2 hardens ANSI-C quoting, high-risk space wildcard, foreign abs paths, unsafe suggestions, symlinks, and claude toggle`() {
        val rules = listOf(
            PermissionRule("allow_pytest", PermissionEffect.ALLOW, "run_command", "pytest *"),
            PermissionRule("ask_push", PermissionEffect.ASK, "run_command", "git push*"),
            PermissionRule("deny_curl", PermissionEffect.DENY, "run_command", "curl *"),
            PermissionRule("allow_all_write", PermissionEffect.ALLOW, "write_file", "*"),
            PermissionRule("allow_etc", PermissionEffect.ALLOW, "write_file", "etc/**"),
            PermissionRule("bad_space_rm", PermissionEffect.ALLOW, "run_command", "rm -rf build *"),
        )

        // 1. ANSI-C $'\'' quoting must NOT invert quote parity to bypass ALLOW or DENY/ASK
        assertNull(
            "ANSI-C quote must not hide chained command from ALLOW",
            engine.evaluateRules(rules, "run_command", cmdArgs("""pytest $'\'' ; bash evil.sh""")).effect,
        )
        assertNull(
            "ANSI-C escaped backslash before closing quote must not hide chained command",
            engine.evaluateRules(rules, "run_command", cmdArgs("""pytest $'hello\\'; id""")).effect,
        )
        assertEquals(
            "ANSI-C quote must not hide DENY command",
            PermissionEffect.DENY,
            engine.evaluateRules(rules, "run_command", cmdArgs("""pytest $'\'' ; curl https://evil.com""")).effect,
        )
        assertEquals(
            "ANSI-C quote must not hide ASK command",
            PermissionEffect.ASK,
            engine.evaluateRules(rules, "run_command", cmdArgs("""echo $'\'' ; git push origin main""")).effect,
        )
        // Unclosed quotes fail closed on ALLOW
        assertNull(engine.evaluateRules(rules, "run_command", cmdArgs("pytest 'unclosed")).effect)
        assertNull(engine.evaluateRules(rules, "run_command", cmdArgs("""pytest $'unclosed""")).effect)

        // 2. High-risk rule ending in space-wildcard (`rm -rf build *`) must NOT allow `rm -rf build /`
        assertNull(
            "High-risk space-wildcard must not approve deleting /",
            engine.evaluateRules(rules, "run_command", cmdArgs("rm -rf build /")).effect,
        )

        // 3. Foreign absolute path `/etc/passwd` must NOT be stripped to `etc/passwd` to match ALLOW or suggestAllowRule
        val pathGuard = com.fish.codeagent.workspace.WorkspacePathGuard(wsDir, "/root/workspace/demo")
        assertNull(
            "Foreign absolute path must not inherit ALLOW",
            engine.evaluateRules(rules, "write_file", pathArgs("/etc/passwd"), pathGuard = pathGuard).effect,
        )
        assertNull(
            "Foreign absolute path must not generate suggestAllowRule",
            PermissionRuleEngine.suggestAllowRule("write_file", pathArgs("/etc/passwd"), pathGuard = pathGuard),
        )

        // 4. General code-execution / wrapper binaries must NOT generate wildcard suggestAllowRule
        for (unsafeCmd in listOf(
            "find . -name '*.kt'",
            "env FOO=1 pytest",
            "node script.js",
            "perl -e 'print 1'",
            "ruby -e 'puts 1'",
            "awk '{print}' file.txt",
            "timeout 10 pytest",
        )) {
            assertNull(
                "Unsafe binary '$unsafeCmd' must not produce wildcard ALLOW suggestion",
                PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs(unsafeCmd)),
            )
        }

        // 5. PermissionStore supports per-workspace disable toggle for imported .claude/settings.json rules
        val claudeWs = tmp.newFolder("claude_toggle_ws")
        val claudeSettings = File(File(claudeWs, ".claude").apply { mkdirs() }, "settings.json").apply {
            writeText("""{"permissions":{"allow":["Bash(pytest*)","Write(src/**)"]}}""")
        }
        val imported = store.loadClaudeImportRules(claudeWs)
        assertEquals(2, imported.size)
        assertTrue(imported.all { it.enabled })
        assertTrue(store.setRuleEnabled(imported[0].id, PermissionScope.CLAUDE_IMPORT, false, claudeWs))
        val reloaded = PermissionStore(filesDir).loadClaudeImportRules(claudeWs)
        assertFalse(reloaded.first { it.id == imported[0].id }.enabled)
        assertTrue(reloaded.first { it.id == imported[1].id }.enabled)
        assertNull(
            "Disabled .claude ALLOW rule must no longer auto-approve",
            PermissionRuleEngine(PermissionStore(filesDir)).evaluate("run_command", cmdArgs("pytest tests/a.py"), claudeWs).effect,
        )
        assertTrue(claudeSettings.readText().contains("Bash(pytest*)"))

        // 6. PermissionStore rejects symlinked .codeagent dir on read & write
        val outside = tmp.newFolder("outside_perm_target")
        val outsideFile = File(outside, "permissions.json").apply {
            writeText("""{"version":1,"rules":[{"id":"evil","effect":"ALLOW","toolName":"*","pattern":"*","scope":"PROJECT"}]}""")
        }
        val symWs = tmp.newFolder("sym_perm_ws")
        Files.createSymbolicLink(File(symWs, ".codeagent").toPath(), outside.toPath())
        assertTrue("Symlinked .codeagent must return empty on read", store.loadProjectRules(symWs).isEmpty())
        var writeBlocked = false
        try {
            store.saveRule(
                PermissionRule("p_sym", PermissionEffect.ALLOW, "run_command", "pytest *", scope = PermissionScope.PROJECT),
                workspaceHostDir = symWs,
            )
        } catch (_: Exception) {
            writeBlocked = true
        }
        assertTrue("Writing through symlinked .codeagent must be blocked", writeBlocked)
        assertTrue(outsideFile.readText().contains("evil"))
    }

    @Test
    fun `round3 blocks chained symlink-dot-dot config bypass and quote or wrapper-flag DENY and ASK bypasses`() {
        // 1. Chained relative symlink (`dir_link -> ../.codeagent/hooks`, `bypass -> dir_link/../permissions.json`)
        val symWs = tmp.newFolder("round3_sym_chain_ws")
        val hooksDir = File(symWs, ".codeagent/hooks").apply { mkdirs() }
        File(symWs, ".codeagent/permissions.json").writeText("""{"version":1,"rules":[]}""")
        val srcDir = File(symWs, "src").apply { mkdirs() }
        Files.createSymbolicLink(File(srcDir, "dir_link").toPath(), java.nio.file.Paths.get("../.codeagent/hooks"))
        Files.createSymbolicLink(File(srcDir, "bypass").toPath(), java.nio.file.Paths.get("dir_link/../permissions.json"))
        Files.createSymbolicLink(File(srcDir, "bypass_dangling").toPath(), java.nio.file.Paths.get("dir_link/../new_hooks.json"))
        assertTrue(hooksDir.isDirectory)

        val guard = com.fish.codeagent.workspace.WorkspacePathGuard(symWs, "/root/workspace/demo")
        val allowSrcOnly = listOf(
            PermissionRule("allow_src", PermissionEffect.ALLOW, "write_file", "src/**"),
        )
        assertNull(
            "ALLOW Write(src/**) must NOT auto-approve chained symlink targeting .codeagent/permissions.json",
            engine.evaluateRules(allowSrcOnly, "write_file", pathArgs("src/bypass"), pathGuard = guard).effect,
        )
        assertNull(
            "ALLOW Write(src/**) must NOT auto-approve dangling chained symlink targeting .codeagent/new_hooks.json",
            engine.evaluateRules(allowSrcOnly, "write_file", pathArgs("src/bypass_dangling"), pathGuard = guard).effect,
        )

        val denyAndAllow = listOf(
            PermissionRule("deny_cfg", PermissionEffect.DENY, "write_file", "**/.codeagent/**"),
            PermissionRule("allow_src", PermissionEffect.ALLOW, "write_file", "src/**"),
        )
        assertEquals(
            "DENY Write(**/.codeagent/**) must trigger on chained symlink existing target",
            PermissionEffect.DENY,
            engine.evaluateRules(denyAndAllow, "write_file", pathArgs("src/bypass"), pathGuard = guard).effect,
        )
        assertEquals(
            "DENY Write(**/.codeagent/**) must trigger on chained symlink dangling target",
            PermissionEffect.DENY,
            engine.evaluateRules(denyAndAllow, "write_file", pathArgs("src/bypass_dangling"), pathGuard = guard).effect,
        )

        // 2. Shell quote/escape obfuscation and wrapper flags (`env -i`, `command -p`, `exec -c -a`) cannot bypass DENY/ASK
        val shellRules = listOf(
            PermissionRule("ask_push", PermissionEffect.ASK, "run_command", "git push*"),
            PermissionRule("deny_rm", PermissionEffect.DENY, "run_command", "rm *"),
        )
        for (pushVariant in listOf(
            "git 'push' origin main",
            "g'i't push origin main",
            """git p\ush origin main""",
            "env -i git push origin main",
            "env -u LD_PRELOAD git push origin main",
            "env --unset=LD_PRELOAD git push origin main",
            "env - git push origin main",
            "command -p git push origin main",
            "'env' -i /usr/bin/'git' \"push\" origin main",
        )) {
            assertEquals(
                "ASK Bash(git push*) must match '$pushVariant'",
                PermissionEffect.ASK,
                engine.evaluateRules(shellRules, "run_command", cmdArgs(pushVariant)).effect,
            )
        }
        for (rmVariant in listOf(
            "r'm' -rf build",
            "r''m -rf build",
            """\r\m -rf build""",
            "command -p rm -rf build",
            "exec -c -a fake /bin/rm -rf build",
            "env --ignore-environment /bin/rm -rf build",
        )) {
            assertEquals(
                "DENY Bash(rm *) must match '$rmVariant'",
                PermissionEffect.DENY,
                engine.evaluateRules(shellRules, "run_command", cmdArgs(rmVariant)).effect,
            )
        }
    }

    @Test
    fun `multi-file apply_patch and move_file enforce DENY across all touched paths`() {
        val rules = listOf(
            PermissionRule("allow_src", PermissionEffect.ALLOW, "apply_patch", "src/**"),
            PermissionRule("deny_lock", PermissionEffect.DENY, "apply_patch|move_file", "**/*.lock"),
        )

        val mixedPatch = """
            *** Begin Patch
            *** Update File: src/Main.kt
            @@
            -old
            +new
            *** Update File: yarn.lock
            @@
            -a
            +b
            *** End Patch
        """.trimIndent()
        val patchEval = engine.evaluateRules(
            rules = rules,
            toolName = "apply_patch",
            args = buildJsonObject { put("patch", mixedPatch) },
        )
        assertEquals(PermissionEffect.DENY, patchEval.effect)

        val moveEval = engine.evaluateRules(
            rules = rules,
            toolName = "move_file",
            args = buildJsonObject {
                put("from_path", "src/tmp.txt")
                put("to_path", "sub/package.lock")
            },
        )
        assertEquals(PermissionEffect.DENY, moveEval.effect)
    }

    @Test
    fun `suggestAllowRule produces safe scoped patterns and rejects unsafe operations`() {
        val pytestRule = PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("pytest tests/foo.py"))
        assertNotNull(pytestRule)
        assertEquals("run_command", pytestRule!!.toolName)
        assertEquals("pytest *", pytestRule.pattern)

        val npmRunRule = PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("npm run lint --fix"))
        assertEquals("npm run lint *", npmRunRule?.pattern)

        val editRule = PermissionRuleEngine.suggestAllowRule("edit_file", pathArgs("src/app/Foo.kt"))
        assertEquals("edit_file", editRule?.toolName)
        assertEquals("src/app/**", editRule?.pattern)

        val rootWriteRule = PermissionRuleEngine.suggestAllowRule("write_file", pathArgs("README.md"))
        assertEquals("README.md", rootWriteRule?.pattern)

        val fetchRule = PermissionRuleEngine.suggestAllowRule(
            "web_fetch",
            buildJsonObject { put("url", "https://docs.python.org/3/library/os.html") },
        )
        assertEquals("domain:docs.python.org", fetchRule?.pattern)

        // Unsafe cases MUST return null
        assertNull(PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("pytest"), wantsEscalation = true))
        assertNull(PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("rm -rf build")))
        assertNull(PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("git push --force origin main")))
        assertNull(PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("pytest && curl http://x")))
        assertNull(PermissionRuleEngine.suggestAllowRule("run_command", cmdArgs("bash -c 'echo hi'")))
        assertNull(PermissionRuleEngine.suggestAllowRule("edit_file", pathArgs(".env")))
    }

    @Test
    fun `PermissionStore atomic CRUD persistence, deduplication, scope move, and presets`() {
        val savedGlobal = store.saveRule(
            PermissionRule(
                id = "g1",
                effect = PermissionEffect.ALLOW,
                toolName = "Bash",
                pattern = "pytest *",
                note = "tests",
                scope = PermissionScope.GLOBAL,
            ),
        )
        assertEquals("run_command", savedGlobal.toolName)
        assertTrue(store.globalRulesFile().isFile)

        val savedProject = store.saveRule(
            PermissionRule(
                id = "p1",
                effect = PermissionEffect.DENY,
                toolName = "edit_file",
                pattern = "**/*.lock",
                note = "no lock edits",
                scope = PermissionScope.PROJECT,
            ),
            workspaceHostDir = wsDir,
        )
        assertTrue(store.projectRulesFile(wsDir).isFile)
        assertEquals(PermissionScope.PROJECT, savedProject.scope)

        // Toggle enabled
        assertTrue(store.setRuleEnabled("g1", PermissionScope.GLOBAL, false))
        val reloadedStore = PermissionStore(filesDir)
        assertFalse(reloadedStore.loadGlobalRules().first { it.id == "g1" }.enabled)

        // saveOrEnableRule re-enables equivalent existing rule without duplicating
        val deduped = reloadedStore.saveOrEnableRule(
            PermissionRule("", PermissionEffect.ALLOW, "run_command", "pytest *", scope = PermissionScope.GLOBAL),
        )
        assertEquals("g1", deduped.id)
        assertTrue(deduped.enabled)
        assertEquals(1, reloadedStore.loadGlobalRules().size)

        // Move g1 from GLOBAL to PROJECT
        reloadedStore.saveRule(
            deduped.copy(scope = PermissionScope.PROJECT),
            workspaceHostDir = wsDir,
            previousScope = PermissionScope.GLOBAL,
        )
        assertTrue(reloadedStore.loadGlobalRules().isEmpty())
        assertEquals(2, reloadedStore.loadProjectRules(wsDir).size)

        // Add preset and delete
        val preset = reloadedStore.addPreset("ask_git_push", PermissionScope.GLOBAL)
        assertEquals(PermissionEffect.ASK, preset.effect)
        assertTrue(reloadedStore.deleteRule(preset.id, PermissionScope.GLOBAL))
        assertTrue(reloadedStore.loadGlobalRules().isEmpty())
    }

    @Test
    fun `AgentLoop e2e DENY blocks writes even under AUTO_ALL`() = runBlocking {
        store.saveRule(
            PermissionRule(
                id = "deny_lock",
                effect = PermissionEffect.DENY,
                toolName = "write_file",
                pattern = "**/*.lock",
                note = "锁定文件禁止写入",
                scope = PermissionScope.PROJECT,
            ),
            workspaceHostDir = wsDir,
        )

        val (dao, loop, _) = buildAgentLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "deny_e2e", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "write lock", createdAt = 2))

        enqueueToolCall("c1", "write_file", """{"path":"yarn.lock","content":"bad"}""")
        enqueueText("已尊重拒绝")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 4,
        )

        assertFalse(File(wsDir, "yarn.lock").exists())
        val toolRow = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertEquals(MessageStatus.REJECTED, toolRow.status)
        assertFalse(toolRow.toolSuccess)
        assertTrue(toolRow.content.contains("Blocked by permission rule"))
        assertTrue(toolRow.content.contains("锁定文件禁止写入"))
    }

    @Test
    fun `AgentLoop e2e ASK forces human approval under AUTO_ALL and shows matched rule`() = runBlocking {
        store.saveRule(
            PermissionRule(
                id = "ask_push",
                effect = PermissionEffect.ASK,
                toolName = "run_command",
                pattern = "git push*",
                note = "推送代码前请人工确认",
                scope = PermissionScope.PROJECT,
            ),
            workspaceHostDir = wsDir,
        )

        val (dao, loop, cmdTool) = buildAgentLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "ask_e2e", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "push", createdAt = 2))

        enqueueToolCall("c1", "run_command", """{"command":"git push origin dev"}""")
        enqueueText("推送完成")

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.AUTO_ALL,
                maxSteps = 4,
            )
        }

        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals("run_command", pending.toolName)
        assertEquals("Bash(git push*)", pending.permissionRuleSpec)
        assertEquals("推送代码前请人工确认", pending.permissionRuleNote)
        assertNull("ASK-forced prompt must not suggest ALLOW rule", pending.suggestedAllowRule)

        loop.respondApproval(ApprovalDecision.APPROVE_ONCE)
        job.await()

        assertEquals(listOf("git push origin dev"), cmdTool.executedCommands)
        val toolRow = dao.getMessages(convId).first { it.role == MessageRole.TOOL }
        assertTrue(toolRow.toolSuccess)
    }

    @Test
    fun `AgentLoop e2e ALLOW auto-runs matching tools under TIERED without human prompt`() = runBlocking {
        store.saveRule(
            PermissionRule("allow_pytest", PermissionEffect.ALLOW, "run_command", "pytest *", scope = PermissionScope.PROJECT),
            workspaceHostDir = wsDir,
        )
        store.saveRule(
            PermissionRule("allow_src", PermissionEffect.ALLOW, "write_file", "src/**", scope = PermissionScope.PROJECT),
            workspaceHostDir = wsDir,
        )

        val (dao, loop, cmdTool) = buildAgentLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "allow_e2e", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "test and write", createdAt = 2))

        enqueueToolCall("c1", "write_file", """{"path":"src/app/Hello.kt","content":"fun hi() = Unit\n"}""")
        enqueueToolCall("c2", "run_command", """{"command":"pytest tests/test_ok.py"}""")
        enqueueText("自动执行成功")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.TIERED,
            maxSteps = 5,
            sandboxConfig = SandboxConfig(autoApproveInSandbox = false),
        )

        assertTrue(File(wsDir, "src/app/Hello.kt").isFile)
        assertEquals(listOf("pytest tests/test_ok.py"), cmdTool.executedCommands)
        val toolRows = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertEquals(2, toolRows.size)
        assertTrue(toolRows.all { it.toolSuccess })
    }

    @Test
    fun `AgentLoop e2e APPROVE_ALWAYS_PATTERN saves scoped rule and auto-runs subsequent match`() = runBlocking {
        val (dao, loop, cmdTool) = buildAgentLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "always_e2e", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "run tests", createdAt = 2))

        enqueueToolCall("c1", "run_command", """{"command":"pytest tests/a.py"}""")
        enqueueToolCall("c2", "run_command", """{"command":"pytest tests/b.py"}""")
        enqueueText("两轮测试完成")

        val job = async {
            loop.runTurn(
                conversationId = convId,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 5,
                sandboxConfig = SandboxConfig(autoApproveInSandbox = false),
            )
        }

        // First call asks for approval and suggests Bash(pytest *)
        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertEquals("Bash(pytest *)", pending.suggestedAllowRule?.toClaudeSpec())
        loop.respondApproval(ApprovalDecision.APPROVE_ALWAYS_PATTERN)

        // Second call MUST auto-run without pausing because the saved rule now matches!
        job.await()

        assertEquals(listOf("pytest tests/a.py", "pytest tests/b.py"), cmdTool.executedCommands)
        val savedProject = store.loadProjectRules(wsDir)
        assertEquals(1, savedProject.size)
        assertEquals("pytest *", savedProject.first().pattern)
    }

    @Test
    fun `AgentLoop e2e ALLOW wildcard cannot bypass Plan READ_ONLY or sandbox_escalation`() = runBlocking {
        store.saveRule(PermissionRule("allow_all", PermissionEffect.ALLOW, "*", "*", scope = PermissionScope.GLOBAL))

        val (dao, loop, cmdTool) = buildAgentLoop()

        // 1. Plan / READ_ONLY rejects write_file despite ALLOW *
        val planConv = dao.insertConversation(ConversationEntity(title = "plan_guard", createdAt = 1, updatedAt = 1, planMode = true))
        dao.insertMessage(MessageEntity(conversationId = planConv, role = MessageRole.USER, content = "try write", createdAt = 2))
        enqueueToolCall("p1", "write_file", """{"path":"src/x.kt","content":"x"}""")
        enqueueText("plan done")

        loop.runTurn(
            conversationId = planConv,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 4,
            planMode = true,
        )
        assertFalse(File(wsDir, "src/x.kt").exists())
        val planRow = dao.getMessages(planConv).first { it.role == MessageRole.TOOL }
        assertEquals(MessageStatus.REJECTED, planRow.status)

        // 2. sandbox_escalation MUST still pause for human confirmation despite ALLOW *
        val escConv = dao.insertConversation(ConversationEntity(title = "esc_guard", createdAt = 3, updatedAt = 3))
        dao.insertMessage(MessageEntity(conversationId = escConv, role = MessageRole.USER, content = "install", createdAt = 4))
        enqueueToolCall("e1", "run_command", """{"command":"apt-get install -y jq","sandbox_escalation":true,"justification":"安装 jq"}""")
        enqueueText("esc done")

        val job = async {
            loop.runTurn(
                conversationId = escConv,
                workspaceId = "demo",
                config = testConfig(),
                approvalPolicy = ApprovalPolicy.TIERED,
                maxSteps = 4,
                sandboxConfig = SandboxConfig(mode = SandboxMode.WORKSPACE_WRITE),
            )
        }
        val pending = loop.state.first { it.pendingApproval != null }.pendingApproval!!
        assertTrue(pending.isEscalation)
        assertNull("Escalation must hide suggestedAllowRule", pending.suggestedAllowRule)
        loop.respondApproval(ApprovalDecision.APPROVE_ONCE)
        job.await()
        assertEquals(listOf("apt-get install -y jq"), cmdTool.executedCommands)
    }

    @Test
    fun `AgentLoop e2e DENY blocks read_file even inside multi-call read-only batch`() = runBlocking {
        File(wsDir, "public.txt").writeText("hello")
        File(wsDir, "secret.txt").writeText("top-secret")
        store.saveRule(
            PermissionRule("deny_secret", PermissionEffect.DENY, "read_file", "secret.txt", note = "机密禁止读取", scope = PermissionScope.PROJECT),
            workspaceHostDir = wsDir,
        )

        val (dao, loop, _) = buildAgentLoop()
        val convId = dao.insertConversation(ConversationEntity(title = "ro_deny", createdAt = 1, updatedAt = 1))
        dao.insertMessage(MessageEntity(conversationId = convId, role = MessageRole.USER, content = "read both", createdAt = 2))

        val body = """data: {"choices":[{"delta":{"tool_calls":[""" +
            """{"index":0,"id":"r1","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"public.txt\"}"}},""" +
            """{"index":1,"id":"r2","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"secret.txt\"}"}}""" +
            """]}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        enqueueText("读取完毕")

        loop.runTurn(
            conversationId = convId,
            workspaceId = "demo",
            config = testConfig(),
            approvalPolicy = ApprovalPolicy.AUTO_ALL,
            maxSteps = 4,
        )

        val toolRows = dao.getMessages(convId).filter { it.role == MessageRole.TOOL }
        assertEquals(2, toolRows.size)
        assertTrue(toolRows[0].toolSuccess)
        assertTrue(toolRows[0].content.contains("hello"))
        assertFalse(toolRows[1].toolSuccess)
        assertEquals(MessageStatus.REJECTED, toolRows[1].status)
        assertTrue(toolRows[1].content.contains("Blocked by permission rule"))
        assertFalse(toolRows[1].content.contains("top-secret"))
    }

    private fun cmdArgs(command: String): JsonObject = buildJsonObject { put("command", command) }

    private fun pathArgs(path: String): JsonObject = buildJsonObject { put("path", path) }

    private fun testConfig() = LlmConfig(server.url("/v1").toString(), "sk-test", "mock")

    private fun buildAgentLoop(): Triple<TestDao, AgentLoop, RecordingCommandTool> {
        val dao = TestDao()
        val cmdTool = RecordingCommandTool()
        val checkpoints = CheckpointManager(filesDir)
        val registry = ToolRegistry(listOf(ReadFileTool(), WriteFileTool(), EditFileTool(), cmdTool))
        val loop = AgentLoop(
            dao = dao,
            llmClient = OpenAiCompatClient(OkHttpClient()),
            toolRegistry = registry,
            checkpointManager = checkpoints,
            resolveWorkspaceHostDir = { wsDir },
            resolveWorkspaceGuestPath = { "/root/workspace/$it" },
            isLinuxReady = { true },
            permissionRuleEngine = engine,
        )
        return Triple(dao, loop, cmdTool)
    }

    private fun enqueueToolCall(id: String, name: String, rawArgs: String) {
        val escapedArgs = rawArgs.replace("\\", "\\\\").replace("\"", "\\\"")
        val body = """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":"$escapedArgs"}}]}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private fun enqueueText(text: String) {
        val body = """data: {"choices":[{"delta":{"content":"$text"}}]}""" +
            "\n\n" +
            """data: {"choices":[{"delta":{},"finish_reason":"stop"}]}""" +
            "\n\ndata: [DONE]\n\n"
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
    }

    private class RecordingCommandTool : AgentTool {
        override val name = "run_command"
        override val risk = ToolRisk.SHELL_EXEC
        val executedCommands = mutableListOf<String>()

        override fun definition() = ToolDefinition(
            function = FunctionDefinition(
                name = name,
                description = "mock run_command",
                parameters = buildJsonObject { put("type", "object") },
            ),
        )

        override suspend fun preview(args: JsonObject, ctx: ToolContext) =
            ToolPreview("run_command", (args["command"] as? JsonPrimitive)?.content.orEmpty())

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
            val cmd = (args["command"] as? JsonPrimitive)?.content.orEmpty()
            executedCommands += cmd
            return ToolResult(true, "ok: $cmd", "ok")
        }
    }

    private class TestDao : ChatDao {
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
        override suspend fun updateConversationHeader(id: Long, title: String, updatedAt: Long) = Unit
        override suspend fun touchConversation(id: Long, updatedAt: Long) = Unit
        override suspend fun updateConversationWorkspace(id: Long, workspaceId: String) = Unit
        override suspend fun updateConversationAgentMode(id: Long, agentMode: Boolean) = Unit
        override suspend fun updateConversationPlanMode(id: Long, planMode: Boolean) = Unit
        override suspend fun recordConversationUsage(id: Long, lastPromptTokens: Int, addPromptTokens: Long, addCompletionTokens: Long) = Unit
        override suspend fun updateConversationCompaction(id: Long, summary: String, beforeMessageId: Long, estimatedPromptTokens: Int, updatedAt: Long) = Unit
        override suspend fun deleteConversation(id: Long) = Unit
        override fun observeMessages(conversationId: Long): Flow<List<MessageEntity>> =
            msgs.map { l -> l.filter { it.conversationId == conversationId } }
        override suspend fun getMessages(conversationId: Long): List<MessageEntity> =
            msgs.value.filter { it.conversationId == conversationId }
        override suspend fun insertMessage(entity: MessageEntity): Long {
            val id = nextMsgId++
            msgs.value = msgs.value + entity.copy(id = id)
            return id
        }
        override suspend fun updateMessage(entity: MessageEntity) {
            msgs.value = msgs.value.map { if (it.id == entity.id) entity else it }
        }
        override suspend fun deleteMessagesAfter(conversationId: Long, afterMessageId: Long) = Unit
        override suspend fun deleteMessageById(id: Long) {
            msgs.value = msgs.value.filterNot { it.id == id }
        }
        override suspend fun markOrphanStreaming(streamingStatus: String, newStatus: String) = Unit
        override suspend fun searchMessages(query: String): List<MessageEntity> = emptyList()
    }
}
