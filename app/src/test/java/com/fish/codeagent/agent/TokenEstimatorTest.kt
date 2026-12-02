package com.fish.codeagent.agent

import com.fish.codeagent.chat.llm.LlmMessage
import com.fish.codeagent.chat.llm.ToolCallPayload
import com.fish.codeagent.chat.llm.ToolFunctionCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TokenEstimatorTest {
    @Test
    fun `estimates ascii cjk and tool call tokens reasonably`() {
        val en = TokenEstimator.estimateText("Hello world from Android Code Agent")
        val zh = TokenEstimator.estimateText("你好，请帮我写一个快速排序函数")
        assertTrue(en in 7..12)
        assertTrue(zh in 8..14)

        val msg = LlmMessage(
            role = "assistant",
            content = null,
            toolCalls = listOf(
                ToolCallPayload("c1", "function", ToolFunctionCall("read_file", """{"path":"main.py"}""")),
            ),
        )
        assertTrue(TokenEstimator.estimateMessage(msg) > 12)
    }

    @Test
    fun `formats compact token counts`() {
        assertEquals("850", TokenEstimator.formatCompact(850))
        assertEquals("256k", TokenEstimator.formatCompact(256_000))
        assertEquals("18.4k", TokenEstimator.formatCompact(18_420))
        assertEquals("1M", TokenEstimator.formatCompact(1_000_000))
        assertEquals("1.5M", TokenEstimator.formatCompact(1_500_000))
    }
}
