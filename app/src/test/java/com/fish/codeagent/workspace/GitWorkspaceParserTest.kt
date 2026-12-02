package com.fish.codeagent.workspace

import org.junit.Assert.assertEquals
import org.junit.Test

class GitWorkspaceParserTest {
    @Test
    fun `parses branch name and all porcelain status kinds`() {
        val output = """
            ## main...origin/main [ahead 1]
             M src/app.py
            A  src/new_file.py
             D old.py
            R  a.py -> b.py
            ?? untracked.txt
        """.trimIndent()

        val (branch, changes) = GitWorkspaceManager.parsePorcelainStatus(output)
        assertEquals("main", branch)
        assertEquals(5, changes.size)
        assertEquals(GitChangeKind.MODIFIED, changes[0].kind)
        assertEquals("src/app.py", changes[0].path)
        assertEquals(GitChangeKind.ADDED, changes[1].kind)
        assertEquals(GitChangeKind.DELETED, changes[2].kind)
        assertEquals(GitChangeKind.RENAMED, changes[3].kind)
        assertEquals("b.py", changes[3].path)
        assertEquals(GitChangeKind.UNTRACKED, changes[4].kind)
        assertEquals("untracked.txt", changes[4].path)
    }

    @Test
    fun `parses initial repo without commits`() {
        val (branch, changes) = GitWorkspaceManager.parsePorcelainStatus("## No commits yet on main\n?? README.md\n")
        assertEquals("main", branch)
        assertEquals(1, changes.size)
        assertEquals("README.md", changes[0].path)
    }
}
