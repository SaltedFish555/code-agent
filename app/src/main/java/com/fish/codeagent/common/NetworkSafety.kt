package com.fish.codeagent.common

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shared SSRF/IP validation, HTTP header validation, immediate coroutine cancellation wrapper,
 * and Markdown code-fence stripping helpers.
 */
object NetworkSafety {
    // RFC 7230 tchar set for HTTP header field names.
    private val RFC7230_HEADER_NAME_REGEX = Regex("^[!#$%&'*+\\-.^_`|~0-9A-Za-z]+$")

    fun isExplicitLoopbackHost(rawHost: String): Boolean {
        val host = rawHost.trim()
            .trimEnd('.')
            .removePrefix("[")
            .removeSuffix("]")
            .trimEnd('.')
            .lowercase()
        return host == "localhost" ||
            host == "127.0.0.1" ||
            host == "::1" ||
            host == "0:0:0:0:0:0:0:1"
    }

    /**
     * Unwraps IPv4-mapped (`::ffff:0:0/96`), NAT64 well-known (`64:ff9b::/96`), and deprecated
     * IPv4-compatible (`::/96`, excluding `::` and `::1`) IPv6 addresses into an [Inet4Address]
     * using 1-arg `InetAddress.getByAddress(bytes)` to avoid reverse DNS lookups.
     */
    fun unwrapIpv4MappedIpv6(addr: InetAddress): InetAddress {
        if (addr is Inet6Address) {
            val b = addr.address
            if (b.size == 16) {
                val isIpv4Mapped = (0..9).all { b[it] == 0.toByte() } &&
                    b[10] == 0xFF.toByte() &&
                    b[11] == 0xFF.toByte()
                val isNat64WellKnown = b[0] == 0x00.toByte() &&
                    b[1] == 0x64.toByte() &&
                    b[2] == 0xFF.toByte() &&
                    b[3] == 0x9B.toByte() &&
                    (4..11).all { b[it] == 0.toByte() }
                val isIpv4Compatible = (0..11).all { b[it] == 0.toByte() } &&
                    !(
                        b[12] == 0.toByte() &&
                            b[13] == 0.toByte() &&
                            b[14] == 0.toByte() &&
                            (b[15] == 0.toByte() || b[15] == 1.toByte())
                        )
                if (isIpv4Mapped || isNat64WellKnown || isIpv4Compatible) {
                    return InetAddress.getByAddress(byteArrayOf(b[12], b[13], b[14], b[15]))
                }
            }
        }
        return addr
    }

    /**
     * Returns `true` if [addr] resolves to any non-public address range (loopback unless
     * [allowLoopback] is `true`, RFC-1918 private, link-local / cloud metadata, CGNAT, ULA,
     * benchmark, multicast, unspecified, or reserved).
     */
    fun isBlockedNonPublicAddress(addr: InetAddress, allowLoopback: Boolean = false): Boolean {
        val effective = unwrapIpv4MappedIpv6(addr)
        if (effective.isLoopbackAddress) {
            return !allowLoopback
        }
        if (effective.isAnyLocalAddress ||
            effective.isLinkLocalAddress ||
            effective.isSiteLocalAddress ||
            effective.isMulticastAddress
        ) {
            return true
        }
        return when (effective) {
            is Inet4Address -> isBlockedIpv4Bytes(effective.address)
            is Inet6Address -> isBlockedIpv6Bytes(effective.address)
            else -> true
        }
    }

    fun isValidHeaderName(name: String): Boolean =
        name.isNotEmpty() && RFC7230_HEADER_NAME_REGEX.matches(name)

    /**
     * Validates an HTTP header field value.
     * By default enforces strict OkHttp-safe printable ASCII (`0x20..0x7E`) plus horizontal tab (`\t`),
     * preventing CRLF injection and runtime `IllegalArgumentException` in `Request.Builder.header`.
     * Set [allowObsText] to `true` to also permit RFC-7230 ISO-8859-1 `obs-text` (`0x80..0xFF`).
     */
    fun isValidHeaderValue(value: String, allowObsText: Boolean = false): Boolean =
        value.all { ch ->
            ch == '\t' ||
                ch.code in 0x20..0x7E ||
                (allowObsText && ch.code in 0x80..0xFF)
        }

    fun sanitizeHeaders(
        headers: Map<String, String>,
        allowObsText: Boolean = false,
    ): Map<String, String> {
        if (headers.isEmpty()) return emptyMap()
        val out = linkedMapOf<String, String>()
        headers.forEach { (rawKey, rawValue) ->
            val key = rawKey.trim()
            val value = rawValue.trim()
            if (isValidHeaderName(key) && isValidHeaderValue(value, allowObsText = allowObsText)) {
                out[key] = value
            }
        }
        return out
    }

    /**
     * Runs [block] with an immediately armed `UNDISPATCHED` cancellation watcher on [Dispatchers.IO].
     * If the enclosing coroutine is cancelled while [block] is blocked on I/O, [onCancel] runs
     * immediately on a separate I/O thread to abort the underlying call/socket/process, and any
     * resulting non-cancellation exception is converted into [CancellationException].
     */
    suspend fun <T> withImmediateCancellation(
        onCancel: () -> Unit,
        block: suspend () -> T,
    ): T = coroutineScope {
        val finished = AtomicBoolean(false)
        val cancelWatcher = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) {
                    try {
                        onCancel()
                    } catch (_: Exception) {
                        // Never mask the original CancellationException
                    }
                }
            }
        }
        try {
            coroutineContext.ensureActive()
            val result = block()
            finished.set(true)
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            throw e
        } finally {
            finished.set(true)
            cancelWatcher.cancel()
        }
    }

    /**
     * Strips an outer Markdown fenced code block (3 or more leading backticks) when present.
     */
    fun stripMarkdownFence(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        var fenceLen = 0
        while (fenceLen < trimmed.length && trimmed[fenceLen] == '`') {
            fenceLen++
        }
        val fence = "`".repeat(fenceLen)
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline < 0) return trimmed
        val body = trimmed.substring(firstNewline + 1)
        val closing = body.lastIndexOf(fence)
        return if (closing >= 0) body.substring(0, closing).trim() else body.trim()
    }

    private fun isBlockedIpv4Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return true
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        return b0 == 0 || // 0.0.0.0/8 unspecified / "this" network
            b0 == 10 || // 10.0.0.0/8 RFC-1918 private
            (b0 == 100 && b1 in 64..127) || // 100.64.0.0/10 CGNAT
            b0 == 127 || // 127.0.0.0/8 loopback
            (b0 == 169 && b1 == 254) || // 169.254.0.0/16 link-local / cloud metadata
            (b0 == 172 && b1 in 16..31) || // 172.16.0.0/12 RFC-1918 private
            (b0 == 192 && b1 == 168) || // 192.168.0.0/16 RFC-1918 private
            (b0 == 198 && (b1 == 18 || b1 == 19)) || // 198.18.0.0/15 benchmark
            b0 >= 224 // multicast & reserved (224.0.0.0/3)
    }

    private fun isBlockedIpv6Bytes(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return true
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val isUniqueLocal = (b0 and 0xFE) == 0xFC // fc00::/7 ULA
        val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
        val isSiteLocal = b0 == 0xFE && (b1 and 0xC0) == 0xC0 // fec0::/10
        val isMulticast = b0 == 0xFF // ff00::/8
        val isLocalNat64 = b0 == 0x00 &&
            b1 == 0x64 &&
            bytes[2] == 0xFF.toByte() &&
            bytes[3] == 0x9B.toByte() &&
            bytes[4] == 0x00.toByte() &&
            bytes[5] == 0x01.toByte() // 64:ff9b:1::/48 RFC-8215 local-use NAT64
        return isUniqueLocal || isLinkLocal || isSiteLocal || isMulticast || isLocalNat64
    }
}
