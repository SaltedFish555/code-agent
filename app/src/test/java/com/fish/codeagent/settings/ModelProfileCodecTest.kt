package com.fish.codeagent.settings

import com.fish.codeagent.mcp.McpConfigCodec
import com.fish.codeagent.mcp.McpServerConfig
import com.fish.codeagent.mcp.McpTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelProfileCodecTest {
    @Test
    fun `migrates legacy single config when profiles json is absent`() {
        val list = ModelProfileCodec.decodeOrMigrate(
            rawJson = null,
            legacyBaseUrl = "https://api.deepseek.com/v1",
            legacyApiKey = "sk-legacy",
            legacyModel = "deepseek-chat",
            legacyTemperature = 0.5,
            legacyContextWindow = 128_000,
            decrypt = { it },
        )
        assertEquals(1, list.size)
        assertEquals(ModelProfile.DEFAULT_PROFILE_ID, list[0].id)
        assertEquals("deepseek-chat", list[0].model)
        assertEquals("sk-legacy", list[0].apiKey)
        assertEquals(128_000, list[0].contextWindowTokens)
    }

    @Test
    fun `round-trips multiple encrypted model profiles with custom headers and reasoning options`() {
        val original = listOf(
            ModelProfile(
                id = "p1",
                name = "DeepSeek",
                baseUrl = "https://api.deepseek.com/v1",
                apiKey = "sk-1",
                model = "deepseek-chat",
                temperature = 0.3,
                contextWindowTokens = 128_000,
                reasoningEffort = "HIGH",
                maxOutputTokens = 8192,
                customHeaders = mapOf("X-Title" to "CodeAgent", "Bad Key" to "drop", "X-NonAscii" to "中文"),
            ),
            ModelProfile("p2", "GPT", "https://api.openai.com/v1", "sk-2", "gpt-4o", 0.7, 256_000),
        )
        val encoded = ModelProfileCodec.encode(original) { plain ->
            if (plain.isEmpty()) "" else java.util.Base64.getEncoder().encodeToString(plain.toByteArray())
        }
        assertFalse("Encrypted headers must not be stored in plaintext", encoded.contains("CodeAgent"))
        assertFalse("Encrypted apiKey must not be stored in plaintext", encoded.contains("sk-1"))

        val decoded = ModelProfileCodec.decodeOrMigrate(
            rawJson = encoded,
            legacyBaseUrl = "",
            legacyApiKey = "",
            legacyModel = "",
            legacyTemperature = 0.7,
            legacyContextWindow = 256_000,
            decrypt = { cipher ->
                if (cipher.isEmpty()) "" else String(java.util.Base64.getDecoder().decode(cipher))
            },
        )
        assertEquals(2, decoded.size)
        assertEquals("DeepSeek", decoded[0].name)
        assertEquals("sk-1", decoded[0].apiKey)
        assertEquals("high", decoded[0].reasoningEffort)
        assertEquals(8192, decoded[0].maxOutputTokens)
        assertEquals(mapOf("X-Title" to "CodeAgent"), decoded[0].customHeaders)
        assertEquals("GPT · gpt-4o", decoded[1].displayLabel())
        assertEquals(256_000, decoded[1].contextWindowTokens)
    }

    @Test
    fun `parseHeadersText and sanitizeHeaders enforce RFC-7230 and ISO-8859-1 rules`() {
        val parsed = ModelProfile.parseHeadersText(
            """
            # comment line
            X-App: CodeAgent
            Invalid Name: foo
            X-Control: bad${'\u0007'}val
            X-Unicode: 你好
            Accept-Language: en-US
            """.trimIndent(),
        )
        assertEquals(mapOf("X-App" to "CodeAgent", "Accept-Language" to "en-US"), parsed)
    }

    @Test
    fun `isNonLocalCleartextUrl warns on public http and allows local or LAN or https`() {
        assertTrue(isNonLocalCleartextUrl("http://api.openai.com/v1"))
        assertFalse(isNonLocalCleartextUrl("https://api.openai.com/v1"))
        assertFalse(isNonLocalCleartextUrl("http://localhost:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://127.0.0.1:8080/v1"))
        assertFalse(isNonLocalCleartextUrl("http://192.168.1.50:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://10.0.0.5:8000/v1"))
        assertFalse(isNonLocalCleartextUrl("http://172.16.0.2:8000/v1"))
        assertTrue(isNonLocalCleartextUrl("http://172.32.0.2:8000/v1"))
    }

    @Test
    fun `stored model profile wire mutations preserve untouched ciphertexts without decrypting`() {
        val initial = listOf(
            StoredModelProfile(
                id = "p1",
                name = "Primary",
                baseUrl = "https://api.openai.com/v1",
                encryptedApiKey = "CIPHER_KEY_P1",
                model = "gpt-4o",
                reasoningEffort = "",
                encryptedCustomHeaders = "CIPHER_HDR_P1",
            ),
            StoredModelProfile(
                id = "p2",
                name = "Secondary",
                baseUrl = "https://api.deepseek.com/v1",
                encryptedApiKey = "CIPHER_KEY_P2",
                model = "deepseek-chat",
                reasoningEffort = "low",
                encryptedCustomHeaders = "CIPHER_HDR_P2",
            ),
        )

        // Non-secret reasoning effort update must not touch ciphertexts
        val effortRes = ModelProfileCodec.updateStoredReasoningEffort(initial, activeId = "p1", effort = "high")
        assertNotNull(effortRes)
        val (afterEffort, activeAfterEffort) = checkNotNull(effortRes)
        assertEquals("high", activeAfterEffort.reasoningEffort)
        assertEquals("CIPHER_KEY_P1", afterEffort[0].encryptedApiKey)
        assertEquals("CIPHER_HDR_P1", afterEffort[0].encryptedCustomHeaders)
        assertEquals("CIPHER_KEY_P2", afterEffort[1].encryptedApiKey)
        assertEquals("CIPHER_HDR_P2", afterEffort[1].encryptedCustomHeaders)

        // Saving p2 encrypts ONLY p2 and keeps p1's raw ciphertexts verbatim
        val encryptedInputs = mutableListOf<String>()
        val (afterUpsert, savedP2) = ModelProfileCodec.upsertStoredProfile(
            current = afterEffort,
            profile = ModelProfile(
                id = "p2",
                name = "Secondary Edited",
                baseUrl = "https://api.deepseek.com/v1",
                apiKey = "sk-new-p2",
                model = "deepseek-reasoner",
            ),
            encrypt = { plain ->
                if (plain.isEmpty()) "" else {
                    encryptedInputs += plain
                    "ENC($plain)"
                }
            },
        )
        assertEquals(listOf("sk-new-p2"), encryptedInputs)
        assertEquals("ENC(sk-new-p2)", savedP2.encryptedApiKey)
        assertEquals("CIPHER_KEY_P1", afterUpsert[0].encryptedApiKey)
        assertEquals("CIPHER_HDR_P1", afterUpsert[0].encryptedCustomHeaders)

        // Deleting p2 keeps p1's raw ciphertexts verbatim without calling Keystore
        val deleteRes = ModelProfileCodec.deleteStoredProfile(afterUpsert, profileId = "p2", currentActiveId = "p2")
        assertNotNull(deleteRes)
        val (remaining, nextActive) = checkNotNull(deleteRes)
        assertEquals(1, remaining.size)
        assertEquals("p1", nextActive.id)
        assertEquals("CIPHER_KEY_P1", remaining[0].encryptedApiKey)
        assertEquals("CIPHER_HDR_P1", remaining[0].encryptedCustomHeaders)

        // Legacy migration on wire preserves raw encrypted key verbatim
        val migrated = ModelProfileCodec.decodeStoredOrMigrate(
            rawJson = null,
            legacyBaseUrl = "https://api.openai.com/v1",
            legacyEncryptedApiKey = "LEGACY_CIPHER_KEY",
            legacyModel = "gpt-4o-mini",
            legacyTemperature = 0.7,
            legacyContextWindow = 128_000,
        )
        assertEquals(1, migrated.size)
        assertEquals("LEGACY_CIPHER_KEY", migrated[0].encryptedApiKey)
    }

    @Test
    fun `SettingsWireJson MCP mutations preserve untouched ciphertexts on toggle, delete, and upsert`() {
        val srv1 = McpServerConfig(
            id = "mcp_1",
            name = "Server One",
            enabled = true,
            transport = McpTransport.STREAMABLE_HTTP,
            url = "https://mcp1.example.com",
            bearerToken = "tok1",
            customHeaders = "X-Secret: alpha",
        )
        val srv2 = McpServerConfig(
            id = "mcp_2",
            name = "Server Two",
            enabled = true,
            transport = McpTransport.STDIO,
            command = "npx mcp-two",
            envVars = "TOKEN=beta",
        )
        val raw = McpConfigCodec.encode(listOf(srv1, srv2)) { plain -> "RAW_CIPHER($plain)" }

        // Toggle srv1 off: zero decrypt/re-encrypt, all ciphertexts preserved verbatim
        val afterToggle = SettingsWireJson.toggleMcpServer(raw, "mcp_1", enabled = false)
        assertNotNull(afterToggle)
        val toggledJson = checkNotNull(afterToggle)
        assertTrue(toggledJson.contains("RAW_CIPHER(tok1)"))
        assertTrue(toggledJson.contains("RAW_CIPHER(X-Secret: alpha)"))
        assertTrue(toggledJson.contains("RAW_CIPHER(TOKEN=beta)"))
        val decodedAfterToggle = McpConfigCodec.decode(toggledJson) { it }
        assertFalse(decodedAfterToggle.first { it.id == "mcp_1" }.enabled)
        assertTrue(decodedAfterToggle.first { it.id == "mcp_2" }.enabled)

        // Upsert srv2: encrypts ONLY srv2's secrets; srv1's raw ciphertexts remain byte-for-byte untouched
        val encryptedInputs = mutableListOf<String>()
        val afterUpsert = SettingsWireJson.upsertMcpServer(
            rawJson = toggledJson,
            server = srv2.copy(envVars = "TOKEN=gamma"),
            encrypt = { plain ->
                encryptedInputs += plain
                "NEW_CIPHER($plain)"
            },
        )
        assertEquals(listOf("TOKEN=gamma"), encryptedInputs)
        assertTrue(afterUpsert.contains("RAW_CIPHER(tok1)"))
        assertTrue(afterUpsert.contains("RAW_CIPHER(X-Secret: alpha)"))
        assertTrue(afterUpsert.contains("NEW_CIPHER(TOKEN=gamma)"))

        // Delete srv2: removes only srv2, preserving srv1's raw ciphertexts verbatim
        val afterDelete = SettingsWireJson.deleteMcpServer(afterUpsert, "mcp_2")
        assertNotNull(afterDelete)
        val deletedJson = checkNotNull(afterDelete)
        assertTrue(deletedJson.contains("RAW_CIPHER(tok1)"))
        assertTrue(deletedJson.contains("RAW_CIPHER(X-Secret: alpha)"))
        assertFalse(deletedJson.contains("mcp_2"))
    }
}
