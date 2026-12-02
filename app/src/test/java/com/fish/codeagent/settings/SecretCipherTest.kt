package com.fish.codeagent.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.InvalidKeyException
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretCipherTest {
    private fun newAesKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun `encryptWithRecovery and decryptWithKeyProvider round-trip secrets cleanly`() {
        val key = newAesKey()
        val cipherText = SecretCipher.encryptWithRecovery(
            plainText = "sk-live-secret-12345",
            keyProvider = { key },
            keyResetter = {},
        )
        assertTrue(cipherText.contains(":"))
        val plain = SecretCipher.decryptWithKeyProvider(
            stored = cipherText,
            keyProvider = { key },
        )
        assertEquals("sk-live-secret-12345", plain)
    }

    @Test
    fun `encryptWithRecovery resets key only on permanent invalidation and succeeds on retry`() {
        var currentKey: SecretKey? = null
        val resets = AtomicInteger(0)
        val calls = AtomicInteger(0)

        val encrypted = SecretCipher.encryptWithRecovery(
            plainText = "sk-recovered",
            keyProvider = {
                if (calls.incrementAndGet() == 1) {
                    throw InvalidKeyException("Simulated KeyPermanentlyInvalidatedException")
                }
                currentKey ?: newAesKey().also { currentKey = it }
            },
            keyResetter = {
                resets.incrementAndGet()
                currentKey = newAesKey()
            },
        )

        assertEquals(1, resets.get())
        assertTrue(encrypted.isNotBlank())
        assertEquals(
            "sk-recovered",
            SecretCipher.decryptWithKeyProvider(encrypted, keyProvider = { currentKey!! }),
        )
    }

    @Test
    fun `encryptWithRecovery retries transient error without wiping key and throws SecretEncryptionException on persistent failure`() {
        val stableKey = newAesKey()
        val resets = AtomicInteger(0)
        val cacheClears = AtomicInteger(0)
        val calls = AtomicInteger(0)

        // Single transient error recovers via cache invalidation WITHOUT deleting keystore key
        val recovered = SecretCipher.encryptWithRecovery(
            plainText = "sk-transient",
            keyProvider = {
                if (calls.incrementAndGet() == 1) throw IllegalStateException("Keystore IPC busy")
                stableKey
            },
            keyResetter = { resets.incrementAndGet() },
            cacheInvalidator = { cacheClears.incrementAndGet() },
        )
        assertEquals(0, resets.get())
        assertEquals(1, cacheClears.get())
        assertEquals("sk-transient", SecretCipher.decryptWithKeyProvider(recovered, keyProvider = { stableKey }))

        // Persistent failure throws SecretEncryptionException (never silently wipes API key to "") and never resets key
        try {
            SecretCipher.encryptWithRecovery(
                plainText = "sk-fail",
                keyProvider = { throw IllegalStateException("Keystore unavailable") },
                keyResetter = { resets.incrementAndGet() },
                cacheInvalidator = { cacheClears.incrementAndGet() },
            )
            fail("Expected SecretEncryptionException on persistent failure")
        } catch (_: SecretEncryptionException) {
            // expected
        }
        assertEquals(0, resets.get())

        assertEquals(
            "",
            SecretCipher.decryptWithKeyProvider("not-a-valid-blob", keyProvider = { newAesKey() }),
        )
        assertEquals(
            "",
            SecretCipher.decryptWithKeyProvider("AAAA:BBBB", keyProvider = { newAesKey() }),
        )
    }

    @Test
    fun `isNonLocalCleartextUrl distinguishes numeric LAN IPs from spoofed public domains`() {
        assertFalse(isNonLocalCleartextUrl("https://api.openai.com/v1"))
        assertFalse(isNonLocalCleartextUrl("http://localhost:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://127.0.0.1:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://10.0.2.2:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://192.168.1.25:11434/v1"))
        assertFalse(isNonLocalCleartextUrl("http://172.20.0.5:8080/v1"))
        assertTrue(isNonLocalCleartextUrl("http://api.example.com/v1"))
        assertTrue("Public domain starting with 10. must trigger cleartext warning", isNonLocalCleartextUrl("http://10.evil.com/v1"))
        assertTrue("Public domain starting with 192.168. must trigger cleartext warning", isNonLocalCleartextUrl("http://192.168.evil.com/v1"))
        assertTrue("Userinfo spoofing localhost@evil.com must trigger cleartext warning", isNonLocalCleartextUrl("http://localhost@evil.com/v1"))
    }
}
