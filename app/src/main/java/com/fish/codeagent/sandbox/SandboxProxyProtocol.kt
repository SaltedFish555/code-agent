package com.fish.codeagent.sandbox

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

internal data class HttpFraming(
    val isChunked: Boolean,
    val contentLength: Long?,
)

/**
 * Pure HTTP framing, host/port parsing, and stream transfer helpers for [SandboxNetworkProxy].
 */
internal object SandboxProxyProtocol {
    const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_CHUNK_LINE_BYTES = 1024
    val METHOD_REGEX = Regex("""^[A-Z]{1,16}$""")
    val HOP_BY_HOP_HEADERS = setOf(
        "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
        "proxy-connection", "te", "trailers", "upgrade",
    )

    fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.contains('@') || trimmed.any { it.isWhitespace() || it.code < 0x20 }) {
            return null
        }
        if (trimmed.startsWith("[")) {
            val close = trimmed.indexOf(']')
            if (close <= 1) return null
            val host = trimmed.substring(1, close).trim()
            if (host.isEmpty()) return null
            val rest = trimmed.substring(close + 1)
            val port = when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(":") -> rest.drop(1).toIntOrNull() ?: return null
                else -> return null
            }
            return if (port in 1..65535) host to port else null
        }
        val colon = trimmed.lastIndexOf(':')
        if (colon == 0) return null
        return if (colon > 0) {
            val host = trimmed.substring(0, colon).trim()
            val port = trimmed.substring(colon + 1).toIntOrNull() ?: return null
            if (host.isEmpty() || host.contains(':') || port !in 1..65535) null else host to port
        } else {
            if (defaultPort in 1..65535) trimmed to defaultPort else null
        }
    }

    fun formatHostHeader(host: String, port: Int): String {
        val formattedHost = if (host.contains(':')) "[$host]" else host
        return if (port == 80) formattedHost else "$formattedHost:$port"
    }

    fun parseFramingHeaders(headerLines: List<String>): HttpFraming? {
        val teValues = headerLines
            .filter { it.startsWith("Transfer-Encoding:", ignoreCase = true) }
            .flatMap { it.substringAfter(':').split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        val clValues = headerLines
            .filter { it.startsWith("Content-Length:", ignoreCase = true) }
            .map { it.substringAfter(':').trim() }

        if (teValues.isNotEmpty() && clValues.isNotEmpty()) return null // Reject CL + TE smuggling
        if (teValues.isNotEmpty()) {
            return if (teValues.size == 1 && teValues.first() == "chunked") {
                HttpFraming(isChunked = true, contentLength = null)
            } else {
                null
            }
        }
        if (clValues.isEmpty()) return HttpFraming(isChunked = false, contentLength = null)
        val parsedLengths = clValues.map { raw ->
            raw.toLongOrNull()?.takeIf { it >= 0L } ?: return null
        }.distinct()
        return if (parsedLengths.size == 1) HttpFraming(isChunked = false, contentLength = parsedLengths.first()) else null
    }

    fun readHeaderBlock(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null // Reject incomplete/premature EOF header blocks
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    fun forwardChunkedBody(src: InputStream, dst: OutputStream) {
        while (true) {
            val sizeLine = readCrLfLine(src) ?: throw IOException("Truncated chunk header")
            val sizeToken = sizeLine.substringBefore(';').trim()
            val chunkSize = sizeToken.toLongOrNull(16)?.takeIf { it >= 0L }
                ?: throw IOException("Invalid chunk size: $sizeToken")
            dst.write("$sizeLine\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            if (chunkSize == 0L) {
                while (true) {
                    val trailer = readCrLfLine(src) ?: throw IOException("Truncated chunked trailer")
                    dst.write("$trailer\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                    if (trailer.isEmpty()) return
                }
            }
            copyFixedBytes(src, dst, chunkSize)
            if (src.read() != '\r'.code || src.read() != '\n'.code) {
                throw IOException("Missing CRLF after chunk payload")
            }
            dst.write('\r'.code)
            dst.write('\n'.code)
        }
    }

    fun copyFixedBytes(src: InputStream, dst: OutputStream, count: Long) {
        val buf = ByteArray(8192)
        var remaining = count
        while (remaining > 0) {
            val n = src.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) throw IOException("Premature EOF while copying fixed HTTP body")
            dst.write(buf, 0, n)
            remaining -= n
        }
    }

    fun pipeQuietly(src: InputStream, dst: OutputStream) {
        val buf = ByteArray(16384)
        try {
            while (true) {
                val n = src.read(buf)
                if (n <= 0) break
                dst.write(buf, 0, n)
                dst.flush()
            }
        } catch (_: Exception) {
            // Normal EOF / socket close
        }
    }

    fun writeError(out: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val resp = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: text/plain; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        runCatching {
            out.write(resp.toByteArray(StandardCharsets.ISO_8859_1))
            out.write(bytes)
            out.flush()
        }
    }

    private fun readCrLfLine(input: InputStream): String? {
        val out = ByteArrayOutputStream(64)
        var prevCr = false
        while (out.size() < MAX_CHUNK_LINE_BYTES) {
            val b = input.read()
            if (b < 0) return null
            if (prevCr && b == '\n'.code) {
                val bytes = out.toByteArray()
                return String(bytes, 0, bytes.size - 1, StandardCharsets.ISO_8859_1)
            }
            out.write(b)
            prevCr = (b == '\r'.code)
        }
        throw IOException("Chunk header line too long")
    }
}
