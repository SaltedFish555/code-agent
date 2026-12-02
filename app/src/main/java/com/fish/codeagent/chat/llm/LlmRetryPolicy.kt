package com.fish.codeagent.chat.llm

import kotlinx.coroutines.delay
import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.net.ssl.SSLException
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Retry policy for transient LLM HTTP and network failures with Retry-After support
 * and jittered exponential backoff.
 */
data class LlmRetryPolicy(
    val maxRetries: Int = DEFAULT_MAX_RETRIES,
    val initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
    val jitterRatio: Double = DEFAULT_JITTER_RATIO,
    val delayFn: suspend (Long) -> Unit = { delay(it) },
    val randomDouble: () -> Double = { Random.nextDouble() },
    val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    fun isRetryableStatusCode(code: Int): Boolean = code in RETRYABLE_STATUS_CODES

    fun isRetryableIoException(e: IOException): Boolean {
        if (e is LlmException) return false
        if (e is SSLException ||
            e is ProtocolException ||
            e is UnknownServiceException ||
            e is MalformedURLException
        ) {
            return false
        }
        return true
    }

    /**
     * Parses HTTP `Retry-After` header (delta-seconds or RFC-1123 HTTP-date) capped to [maxDelayMs].
     */
    fun parseRetryAfterMs(headerValue: String?): Long? {
        val trimmed = headerValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return null

        val numericSeconds = trimmed.toDoubleOrNull()
        if (numericSeconds != null && numericSeconds.isFinite() && numericSeconds >= 0.0) {
            val ms = (numericSeconds * 1000.0).roundToLong()
            return ms.coerceIn(0L, maxDelayMs.coerceAtLeast(0L))
        }

        val parsedDateMs = try {
            ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant()
                .toEpochMilli()
        } catch (_: Exception) {
            null
        }
        if (parsedDateMs != null) {
            val delta = (parsedDateMs - nowMs()).coerceAtLeast(0L)
            return delta.coerceIn(0L, maxDelayMs.coerceAtLeast(0L))
        }

        return null
    }

    /**
     * Computes retry delay for 1-based [attempt]: honors `Retry-After` when present,
     * otherwise uses exponential backoff (`initialDelayMs * 2^(attempt-1)`) with bounded jitter.
     */
    fun computeDelayMs(attempt: Int, retryAfterHeader: String? = null): Long {
        val cap = maxDelayMs.coerceAtLeast(0L)
        parseRetryAfterMs(retryAfterHeader)?.let { return it.coerceAtMost(cap) }

        val safeAttempt = attempt.coerceAtLeast(1)
        val shift = (safeAttempt - 1).coerceAtMost(10)
        val base = (initialDelayMs.coerceAtLeast(0L) * (1L shl shift)).coerceAtMost(cap)
        if (base == 0L || jitterRatio <= 0.0) return base

        val clampedRatio = jitterRatio.coerceIn(0.0, 0.5)
        val centered = (randomDouble().coerceIn(0.0, 1.0) * 2.0) - 1.0
        val jittered = (base.toDouble() * (1.0 + centered * clampedRatio)).roundToLong()
        return jittered.coerceIn(0L, cap)
    }

    fun reasonForStatus(code: Int): String = when (code) {
        408 -> "请求超时 408"
        429 -> "遇到限流 429"
        in 500..599 -> "服务端临时错误 $code"
        else -> "临时错误 HTTP $code"
    }

    fun reasonForIoException(e: IOException): String = when (e) {
        is SocketTimeoutException -> "网络连接超时"
        is ConnectException -> "连接服务失败"
        is UnknownHostException -> "域名解析临时失败"
        else -> "网络临时中断"
    }

    companion object {
        const val DEFAULT_MAX_RETRIES = 3
        const val DEFAULT_INITIAL_DELAY_MS = 1_000L
        const val DEFAULT_MAX_DELAY_MS = 30_000L
        const val DEFAULT_JITTER_RATIO = 0.20

        val RETRYABLE_STATUS_CODES: Set<Int> = setOf(408, 429, 500, 502, 503, 504)

        val DEFAULT = LlmRetryPolicy()
        val NONE = LlmRetryPolicy(maxRetries = 0)

        fun formatStatusBanner(notice: ChatDelta.RetryNotice): String {
            val delayLabel = when {
                notice.delayMs <= 0L -> null
                notice.delayMs < 1_000L -> "${notice.delayMs}ms"
                else -> "${((notice.delayMs + 500L) / 1_000L).coerceAtLeast(1L)}s"
            }
            return if (delayLabel == null) {
                "${notice.reason}，正在自动重试 (${notice.attempt}/${notice.maxAttempts})..."
            } else {
                "${notice.reason}，$delayLabel 后自动重试 (${notice.attempt}/${notice.maxAttempts})..."
            }
        }
    }
}
