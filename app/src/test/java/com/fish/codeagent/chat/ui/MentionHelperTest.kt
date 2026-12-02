package com.fish.codeagent.chat.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MentionHelperTest {
    @Test
    fun `extractActiveQuery parses trailing mention and ignores email addresses`() {
        assertEquals("", MentionHelper.extractActiveQuery("@"))
        assertEquals("src/ma", MentionHelper.extractActiveQuery("请帮我看一下 @src/ma"))
        assertEquals("app.kt", MentionHelper.extractActiveQuery("第一行\n@app.kt"))
        assertNull(MentionHelper.extractActiveQuery("contact user@example.com"))
        assertNull(MentionHelper.extractActiveQuery("普通提问"))
        assertNull(MentionHelper.extractActiveQuery("@README.md 已经结束"))
    }

    @Test
    fun `filterFiles prioritizes prefix matches and applies selection cleanly`() {
        val files = listOf(
            "docs/readme.md",
            "app/src/main/Main.kt",
            "src/helper/main_util.py",
            "src/other.py",
        )
        val filtered = MentionHelper.filterFiles(files, "main", limit = 6)
        assertEquals(listOf("app/src/main/Main.kt", "src/helper/main_util.py"), filtered)

        val applied = MentionHelper.applySelection("请检查 @main", "app/src/main/Main.kt")
        assertEquals("请检查 @app/src/main/Main.kt ", applied)
    }
}
