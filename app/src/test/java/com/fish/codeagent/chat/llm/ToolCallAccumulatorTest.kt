package com.fish.codeagent.chat.llm

import org.junit.Assert.assertEquals
import org.junit.Test

class ToolCallAccumulatorTest {
    @Test
    fun `reassembles parallel streamed tool calls and reasoning`() {
        val parser = SseParser()
        val acc = ToolCallAccumulator()
        val reasoning = StringBuilder()
        var finishReason: String? = null

        val sse = listOf(
            """data: {"choices":[{"delta":{"reasoning_content":"先查目录再读文件"}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_a","type":"function","function":{"name":"list_dir","arguments":"{\"path\":"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"\".\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{"tool_calls":[{"index":1,"id":"call_b","type":"function","function":{"name":"read_file","arguments":"{\"path\":\"a.py\"}"}}]}}]}""",
            """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "data: [DONE]",
        ).joinToString("\n") + "\n"

        for (event in parser.feedChunk(sse)) {
            when (event) {
                is ChatDelta.Reasoning -> reasoning.append(event.text)
                is ChatDelta.ToolCallChunk -> acc.append(event)
                is ChatDelta.Finish -> finishReason = event.reason
                else -> Unit
            }
        }

        assertEquals("先查目录再读文件", reasoning.toString())
        assertEquals("tool_calls", finishReason)
        val calls = acc.build()
        assertEquals(2, calls.size)
        assertEquals("call_a", calls[0].id)
        assertEquals("list_dir", calls[0].function.name)
        assertEquals("""{"path":"."}""", calls[0].function.arguments)
        assertEquals("call_b", calls[1].id)
        assertEquals("read_file", calls[1].function.name)
        assertEquals("""{"path":"a.py"}""", calls[1].function.arguments)
    }

    @Test
    fun `generates fallback id and default empty json args`() {
        val acc = ToolCallAccumulator()
        acc.append(ChatDelta.ToolCallChunk(index = 0, id = null, name = "list_dir", argumentsDelta = ""))
        val calls = acc.build()
        assertEquals(1, calls.size)
        assertEquals("call_0", calls[0].id)
        assertEquals("{}", calls[0].function.arguments)
    }

    @Test
    fun `separates distinct tool calls when provider omits index and defaults to zero`() {
        val acc = ToolCallAccumulator()
        acc.append(ChatDelta.ToolCallChunk(index = 0, id = "call_1", name = "read_file", argumentsDelta = """{"path":"a.kt"}"""))
        acc.append(ChatDelta.ToolCallChunk(index = 0, id = "call_2", name = "write_file", argumentsDelta = """{"path":"""))
        acc.append(ChatDelta.ToolCallChunk(index = 0, id = null, name = null, argumentsDelta = """"b.kt"}"""))

        val calls = acc.build()
        assertEquals(2, calls.size)
        assertEquals("call_1", calls[0].id)
        assertEquals("read_file", calls[0].function.name)
        assertEquals("""{"path":"a.kt"}""", calls[0].function.arguments)
        assertEquals("call_2", calls[1].id)
        assertEquals("write_file", calls[1].function.name)
        assertEquals("""{"path":"b.kt"}""", calls[1].function.arguments)
    }

    @Test
    fun `isNotEmpty agrees with build when name is blank`() {
        val acc = ToolCallAccumulator()
        acc.append(ChatDelta.ToolCallChunk(index = 0, id = "c1", name = "   ", argumentsDelta = "{}"))
        assertEquals(false, acc.isNotEmpty())
        assertEquals(0, acc.build().size)
    }
}
