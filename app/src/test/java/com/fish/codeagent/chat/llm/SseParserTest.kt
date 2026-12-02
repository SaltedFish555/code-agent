package com.fish.codeagent.chat.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SseParserTest {
    @Test
    fun `parses normal content reasoning comments and done`() {
        val parser = SseParser()
        val stream = listOf(
            ": keep-alive",
            "",
            """data: {"choices":[{"delta":{"reasoning_content":"先想一下"}}]}""",
            """data: {"choices":[{"delta":{"content":"你好"}}]}""",
            """data: {"choices":[{"delta":{"content":"世界"}}]}""",
            "data: [DONE]",
        ).joinToString("\n") + "\n"

        val events = parser.feedChunk(stream)
        assertEquals(
            listOf(
                ChatDelta.Reasoning("先想一下"),
                ChatDelta.Content("你好"),
                ChatDelta.Content("世界"),
                ChatDelta.Done,
            ),
            events,
        )
    }

    @Test
    fun `handles split TCP chunks across lines`() {
        val parser = SseParser()
        val full = """data: {"choices":[{"delta":{"content":"hello"}}]}""" + "\n" +
            """data: {"choices":[{"delta":{"content":" world"}}]}""" + "\n" +
            "data: [DONE]\n"

        val part1 = full.substring(0, 22)
        val part2 = full.substring(22, 65)
        val part3 = full.substring(65)

        val collected = parser.feedChunk(part1) + parser.feedChunk(part2) + parser.feedChunk(part3) + parser.flush()
        assertEquals(
            listOf(
                ChatDelta.Content("hello"),
                ChatDelta.Content(" world"),
                ChatDelta.Done,
            ),
            collected,
        )
    }

    @Test
    fun `throws LlmException on error payload`() {
        val parser = SseParser()
        var thrown: LlmException? = null
        try {
            parser.parseLine("""data: {"error":{"message":"rate limit exceeded"}}""")
        } catch (e: LlmException) {
            thrown = e
        }
        assertTrue(thrown != null && thrown.message.contains("rate limit exceeded"))
    }

    @Test
    fun `decodes numeric error codes and prompt cache hit usage`() {
        val parser = SseParser()
        var err: LlmException? = null
        try {
            parser.parseLine("""data: {"error":{"code":429,"message":"quota exceeded"}}""")
        } catch (e: LlmException) {
            err = e
        }
        assertTrue(err != null && err.message.contains("quota exceeded"))

        val usageEvents = parser.parseLine(
            """data: {"choices":[],"usage":{"prompt_tokens":1000,"completion_tokens":50,"prompt_tokens_details":{"cached_tokens":600},"prompt_cache_hit_tokens":750}}""",
        )
        assertEquals(
            listOf(ChatDelta.Usage(promptTokens = 1000, completionTokens = 50, totalTokens = 1050, cachedTokens = 750)),
            usageEvents,
        )

        val reasoningEvents = parser.parseLine("""data: {"choices":[{"delta":{"reasoning":"think"},"finish_reason":"stop"}]}""")
        assertEquals(
            listOf(ChatDelta.Reasoning("think"), ChatDelta.Finish("stop")),
            reasoningEvents,
        )
    }
}
