package com.fish.codeagent.settings

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.security.InvalidKeyException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecretEncryptionException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

object SecretCipher {
    private const val TAG = "SecretCipher"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "code_agent_api_key_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private val keyLock = Any()

    @Volatile
    private var cachedKey: SecretKey? = null

    fun encrypt(plainText: String): String {
        if (plainText.isEmpty()) return ""
        return encryptWithRecovery(
            plainText = plainText,
            keyProvider = ::getOrCreateKey,
            cacheInvalidator = { synchronized(keyLock) { cachedKey = null } },
            keyResetter = ::resetKey,
        )
    }

    internal fun encryptWithRecovery(
        plainText: String,
        keyProvider: () -> SecretKey,
        keyResetter: () -> Unit,
        cacheInvalidator: () -> Unit = {},
    ): String {
        if (plainText.isEmpty()) return ""
        return try {
            encryptWithKey(plainText, keyProvider())
        } catch (firstErr: Exception) {
            if (isPermanentKeyInvalidation(firstErr)) {
                safeLogWarn("Keystore key permanently invalidated (${firstErr.javaClass.simpleName}); rotating key", firstErr)
                try {
                    keyResetter()
                    return encryptWithKey(plainText, keyProvider())
                } catch (retryErr: Exception) {
                    safeLogError("Encrypt failed after keystore key rotation", retryErr)
                    throw SecretEncryptionException("安全存储加密失败（密钥重置后仍不可用），请稍后重试", retryErr)
                }
            }
            safeLogWarn("Transient encrypt failure (${firstErr.javaClass.simpleName}); retrying without deleting keystore key", firstErr)
            try {
                cacheInvalidator()
                encryptWithKey(plainText, keyProvider())
            } catch (retryErr: Exception) {
                safeLogError("Encrypt failed after transient retry without wiping keystore key", retryErr)
                throw SecretEncryptionException("安全存储暂时不可用，未覆盖原配置，请稍后重试", retryErr)
            }
        }
    }

    internal fun isPermanentKeyInvalidation(err: Throwable): Boolean {
        var cur: Throwable? = err
        var depth = 0
        while (cur != null && depth++ < 8) {
            if (cur is KeyPermanentlyInvalidatedException ||
                cur is UnrecoverableKeyException ||
                cur is InvalidKeyException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    private fun encryptWithKey(plainText: String, key: SecretKey): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val ivStr = encodeBase64(iv)
        val dataStr = encodeBase64(encrypted)
        return "$ivStr:$dataStr"
    }

    fun decrypt(stored: String): String {
        if (stored.isBlank()) return ""
        return decryptWithKeyProvider(
            stored = stored,
            keyProvider = ::getOrCreateKey,
            onKeyFailure = { synchronized(keyLock) { cachedKey = null } },
        )
    }

    internal fun decryptWithKeyProvider(
        stored: String,
        keyProvider: () -> SecretKey,
        onKeyFailure: () -> Unit = {},
    ): String {
        if (stored.isBlank()) return ""
        return try {
            val parts = stored.split(":")
            if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return ""
            val iv = decodeBase64(parts[0])
            val data = decodeBase64(parts[1])
            if (iv.isEmpty() || data.isEmpty()) return ""
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(data), Charsets.UTF_8)
        } catch (e: Exception) {
            onKeyFailure()
            safeLogWarn("Decrypt failed (${e.javaClass.simpleName})", e)
            ""
        }
    }

    private fun getOrCreateKey(): SecretKey {
        cachedKey?.let { return it }
        synchronized(keyLock) {
            cachedKey?.let { return it }
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            if (existing != null) {
                cachedKey = existing
                return existing
            }
            val generated = generateNewKey()
            cachedKey = generated
            return generated
        }
    }

    private fun resetKey() {
        synchronized(keyLock) {
            cachedKey = null
            runCatching {
                val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
                if (keyStore.containsAlias(KEY_ALIAS)) {
                    keyStore.deleteEntry(KEY_ALIAS)
                }
            }
        }
    }

    private fun generateNewKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encodeBase64(bytes: ByteArray): String = try {
        Base64.encodeToString(bytes, Base64.NO_WRAP)
    } catch (_: Throwable) {
        java.util.Base64.getEncoder().encodeToString(bytes)
    }

    private fun decodeBase64(raw: String): ByteArray = try {
        Base64.decode(raw, Base64.NO_WRAP)
    } catch (_: Throwable) {
        java.util.Base64.getDecoder().decode(raw)
    }

    private fun safeLogWarn(message: String, err: Throwable) {
        runCatching { Log.w(TAG, message, err) }
    }

    private fun safeLogError(message: String, err: Throwable) {
        runCatching { Log.e(TAG, message, err) }
    }
}
