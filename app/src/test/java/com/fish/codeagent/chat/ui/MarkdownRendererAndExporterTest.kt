package com.fish.codeagent.chat.ui

import com.fish.codeagent.chat.ConversationMarkdownExporter
import com.fish.codeagent.chat.data.ConversationEntity
import com.fish.codeagent.chat.data.MessageEntity
import com.fish.codeagent.chat.data.MessageRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownRendererAndExporterTest {
    @Test
    fun `splitMarkdownSegments handles 4-backtick nested markdown fences without breaking`() {
        val md = """
            Before block
            ````markdown
            # Demo
            ```kotlin
            fun main() = println("hi")
            ```
            ````
            After block
        """.trimIndent()

        val segments = splitMarkdownSegments(md)
        assertEquals(3, segments.size)
        assertEquals(ContentSegment.Prose("Before block"), segments[0])
        val code = segments[1] as ContentSegment.CodeBlock
        assertEquals("markdown", code.language)
        assertTrue(code.code.contains("```kotlin"))
        assertTrue(code.code.contains("fun main()"))
        assertEquals(ContentSegment.Prose("After block"), segments[2])
    }

    @Test
    fun `splitMarkdownSegments ignores inline backticks and non-closing fence info lines`() {
        val md = """
            Use ```inline``` carefully.
            ```python
            ```not_a_close
            print(1)
            ```
            ~~~bash
            echo ok
            ~~~
        """.trimIndent()

        val segments = splitMarkdownSegments(md)
        assertEquals(3, segments.size)
        assertEquals(ContentSegment.Prose("Use ```inline``` carefully."), segments[0])
        assertEquals(ContentSegment.CodeBlock("python", "```not_a_close\nprint(1)"), segments[1])
        assertEquals(ContentSegment.CodeBlock("bash", "echo ok"), segments[2])
    }

    @Test
    fun `ConversationMarkdownExporter escapes embedded backticks safely with safeFence`() {
        val conv = ConversationEntity(id = 1L, title = "测试", createdAt = 1000L, updatedAt = 2000L)
        val msgs = listOf(
            MessageEntity(conversationId = 1L, role = MessageRole.USER, content = "看看输出", createdAt = 1001L),
            MessageEntity(
                conversationId = 1L,
                role = MessageRole.TOOL,
                content = "```nested```",
                toolName = "read_file",
                toolSuccess = true,
                createdAt = 1002L,
            ),
        )
        val md = ConversationMarkdownExporter.format(conv, msgs, exportedAtMs = 2000L)
        assertTrue(md.contains("````text"))
        assertTrue(md.contains("```nested```"))
        assertTrue(md.contains("````"))
    }
}
