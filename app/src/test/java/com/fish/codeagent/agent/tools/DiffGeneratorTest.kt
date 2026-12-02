package com.fish.codeagent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffGeneratorTest {
    @Test
    fun `generates new file unified diff`() {
        val diff = DiffGenerator.unifiedDiff("hello.py", null, "print('a')\nprint('b')\n")
        assertEquals(2, diff.addedLines)
        assertEquals(0, diff.removedLines)
        assertTrue(diff.unifiedDiff.contains("--- /dev/null"))
        assertTrue(diff.unifiedDiff.contains("+++ b/hello.py"))
        assertTrue(diff.unifiedDiff.contains("+print('a')"))
    }

    @Test
    fun `generates targeted unified diff with context`() {
        val oldText = "line1\nline2\nold_val = 1\nline4\nline5\n"
        val newText = "line1\nline2\nnew_val = 2\nadded = 3\nline4\nline5\n"
        val diff = DiffGenerator.unifiedDiff("app.py", oldText, newText)

        assertEquals(2, diff.addedLines)
        assertEquals(1, diff.removedLines)
        assertTrue(diff.unifiedDiff.contains("@@ "))
        assertTrue(diff.unifiedDiff.contains("-old_val = 1"))
        assertTrue(diff.unifiedDiff.contains("+new_val = 2"))
        assertTrue(diff.unifiedDiff.contains("+added = 3"))
        assertTrue(diff.unifiedDiff.contains(" line2"))
    }

    @Test
    fun `returns empty diff when content unchanged`() {
        val diff = DiffGenerator.unifiedDiff("same.py", "a\nb\n", "a\nb\n")
        assertEquals("", diff.unifiedDiff)
        assertEquals(0, diff.addedLines)
        assertEquals(0, diff.removedLines)
    }
}
