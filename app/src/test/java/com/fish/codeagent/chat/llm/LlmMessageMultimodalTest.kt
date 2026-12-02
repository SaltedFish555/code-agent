package com.fish.codeagent.chat.llm

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmMessageMultimodalTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    @Test
    fun `text-only message serializes content as plain string for compatibility`() {
        val msg = LlmMessage(role = "user", content = "hello world")
        val encoded = json.encodeToString(msg)
        val obj = json.parseToJsonElement(encoded).jsonObject
        assertEquals("user", obj["role"]?.jsonPrimitive?.content)
        assertTrue(obj["content"] is JsonPrimitive)
        assertEquals("hello world", obj["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `message with imageDataUrls serializes OpenAI vision content array`() {
        val dataUrl = "data:image/jpeg;base64,AAAA"
        val msg = LlmMessage(
            role = "user",
            content = "这是什么报错？",
            imageDataUrls = listOf(dataUrl),
        )
        val encoded = json.encodeToString(msg)
        val obj = json.parseToJsonElement(encoded).jsonObject
        val parts = obj["content"]?.jsonArray!!
        assertEquals(2, parts.size)

        val textPart = parts[0].jsonObject
        assertEquals("text", textPart["type"]?.jsonPrimitive?.content)
        assertEquals("这是什么报错？", textPart["text"]?.jsonPrimitive?.content)

        val imagePart = parts[1].jsonObject
        assertEquals("image_url", imagePart["type"]?.jsonPrimitive?.content)
        assertEquals(dataUrl, imagePart["image_url"]?.jsonObject?.get("url")?.jsonPrimitive?.content)
    }

    @Test
    fun `image-only message omits blank text part and decodes array content`() {
        val dataUrl = "data:image/jpeg;base64,BBBB"
        val msg = LlmMessage(role = "user", content = "", imageDataUrls = listOf(dataUrl))
        val encoded = json.encodeToString(msg)
        val parts = json.parseToJsonElement(encoded).jsonObject["content"] as JsonArray
        assertEquals(1, parts.size)
        assertEquals("image_url", (parts[0] as JsonObject)["type"]?.jsonPrimitive?.content)

        val decoded = json.decodeFromString<LlmMessage>(
            """{"role":"assistant","content":[{"type":"text","text":"第一段"},{"type":"text","text":"第二段"}]}""",
        )
        assertEquals("assistant", decoded.role)
        assertEquals("第一段\n第二段", decoded.content)

        // Round-trip multimodal message preserves both text and imageDataUrls
        val withImage = LlmMessage(role = "user", content = "look", imageDataUrls = listOf(dataUrl))
        val roundTripped = json.decodeFromString<LlmMessage>(json.encodeToString(withImage))
        assertEquals("look", roundTripped.content)
        assertEquals(listOf(dataUrl), roundTripped.imageDataUrls)
    }
}
