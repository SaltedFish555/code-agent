package com.fish.codeagent.workspace

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProjectRulesLoaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `prefers AGENTS md over CLAUDE md and truncates oversized files`() {
        val ws = tmp.newFolder("proj")
        assertNull(ProjectRulesLoader.loadRules(ws))

        File(ws, "CLAUDE.md").writeText("Use pytest")
        assertEquals("CLAUDE.md", ProjectRulesLoader.loadRules(ws)?.fileName)

        ProjectRulesLoader.saveAgentsMd(ws, "Always run ruff before commit")
        val loaded = ProjectRulesLoader.loadRules(ws)
        assertNotNull(loaded)
        assertEquals("AGENTS.md", loaded!!.fileName)
        assertEquals("Always run ruff before commit", loaded.content)
        assertFalse(loaded.truncated)

        // Blank save deletes AGENTS.md
        ProjectRulesLoader.saveAgentsMd(ws, "   ")
        assertFalse(File(ws, "AGENTS.md").exists())

        // Oversized >16KB gets safely truncated
        File(ws, "AGENTS.md").writeText("A".repeat(20_000))
        val big = ProjectRulesLoader.loadRules(ws)
        assertTrue(big!!.truncated)
        assertTrue(big.content.length <= 16 * 1024)
    }
}
