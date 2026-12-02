package com.fish.codeagent.sandbox

import com.fish.codeagent.common.NetworkSafety
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight in-App loopback HTTP & HTTPS CONNECT allowlist proxy for sandboxed Debian commands.
 * Enforces domain allowlist, DNS IP pinning (preventing DNS-rebinding SSRF into private/link-local/
 * self-proxy endpoints), strict HTTP framing (blocking domain fronting & CL/TE smuggling), bounded
 * concurrency, and deterministic socket teardown on [close].
 */
class SandboxNetworkProxy internal constructor(
    private val isDomainAllowed: (host: String) -> Boolean,
    private val dnsResolver: (host: String) -> Array<InetAddress>,
) : Closeable {
    constructor(isDomainAllowed: (host: String) -> Boolean) : this(
        isDomainAllowed = isDomainAllowed,
        dnsResolver = { InetAddress.getAllByName(it) },
    )

    private val serverSocket = ServerSocket(0, 32, InetAddress.getLoopbackAddress())
    private val running = AtomicBoolean(true)
    private val blocked = Collections.synchronizedSet(LinkedHashSet<String>())
    private val activeSockets: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val connectionPermits = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val pool: ExecutorService = ThreadPoolExecutor(
        0,
        MAX_WORKER_THREADS,
        30L,
        TimeUnit.SECONDS,
        SynchronousQueue(),
        ThreadFactory { r -> Thread(r, "sandbox-proxy-worker").apply { isDaemon = true } },
    )
    private val acceptThread: Thread

    val port: Int = serverSocket.localPort

    init {
        acceptThread = Thread(::acceptLoop, "sandbox-proxy-accept").apply {
            isDaemon = true
            start()
        }
    }

    fun blockedDomainsSnapshot(): List<String> = synchronized(blocked) { blocked.toList() }

    private fun acceptLoop() {
        while (running.get() && !serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: Exception) {
                break
            }
            if (!running.get() || !connectionPermits.tryAcquire()) {
                rejectAndClose(client, "Proxy connection limit reached.")
                continue
            }
            activeSockets.add(client)
            try {
                pool.execute {
                    try {
                        handleClient(client)
                    } finally {
                        activeSockets.remove(client)
                        runCatching { client.close() }
                        connectionPermits.release()
                    }
                }
            } catch (_: RejectedExecutionException) {
                activeSockets.remove(client)
                connectionPermits.release()
                rejectAndClose(client, "Proxy worker pool busy.")
            }
        }
    }

    private fun rejectAndClose(client: Socket, message: String) {
        runCatching {
            SandboxProxyProtocol.writeError(client.getOutputStream(), 503, "Service Unavailable", message)
            client.close()
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = CLIENT_READ_TIMEOUT_MS
            val rawIn = BufferedInputStream(client.getInputStream())
            val rawOut = client.getOutputStream()

            val headerBytes = SandboxProxyProtocol.readHeaderBlock(rawIn) ?: return
            val lines = String(headerBytes, StandardCharsets.ISO_8859_1).removeSuffix("\r\n\r\n").split("\r\n")
            if (lines.any { it.contains('\n') || it.contains('\r') }) {
                return badRequest(rawOut, "Malformed header line delimiter")
            }
            val parts = lines.firstOrNull()?.trim().orEmpty().split(' ')
            if (parts.size != 3) return badRequest(rawOut, "Malformed HTTP request line")

            val method = parts[0].uppercase()
            val target = parts[1]
            val version = parts[2].uppercase()
            if (!SandboxProxyProtocol.METHOD_REGEX.matches(method) || (version != "HTTP/1.1" && version != "HTTP/1.0")) {
                return badRequest(rawOut, "Unsupported HTTP method or version")
            }

            if (method == "CONNECT") {
                handleConnectTunnel(target, client, rawIn, rawOut)
            } else {
                handlePlainHttp(method, target, version, lines.drop(1), rawIn, rawOut)
            }
        } catch (_: Exception) {
            // Connection closed or malformed proxy client request
        }
    }

    private fun handleConnectTunnel(
        authority: String,
        client: Socket,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val (host, targetPort) = SandboxProxyProtocol.parseHostPort(authority, defaultPort = 443)
            ?: return badRequest(clientOut, "Invalid CONNECT target: $authority")
        if (!checkDomainAllowed(host, clientOut)) return
        val upstream = connectUpstream(host, targetPort, readTimeoutMs = 0, clientOut = clientOut) ?: return

        try {
            val upIn = upstream.getInputStream()
            val upOut = upstream.getOutputStream()
            val tunnelReady = CountDownLatch(1)
            val tunnelProceed = AtomicBoolean(false)
            val c2u = try {
                pool.submit {
                    if (tunnelReady.await(5, TimeUnit.SECONDS) && tunnelProceed.get()) {
                        SandboxProxyProtocol.pipeQuietly(clientIn, upOut)
                        runCatching { upstream.shutdownOutput() }
                    }
                }
            } catch (_: RejectedExecutionException) {
                SandboxProxyProtocol.writeError(clientOut, 503, "Service Unavailable", "Proxy worker pool busy.")
                return
            }

            try {
                client.soTimeout = 0
                clientOut.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                clientOut.flush()
                tunnelProceed.set(true)
            } finally {
                tunnelReady.countDown()
            }

            if (tunnelProceed.get()) {
                SandboxProxyProtocol.pipeQuietly(upIn, clientOut)
                runCatching { client.shutdownOutput() }
                runCatching { c2u.get(2, TimeUnit.SECONDS) }
            }
            c2u.cancel(true)
        } finally {
            activeSockets.remove(upstream)
            runCatching { upstream.close() }
        }
    }

    private fun handlePlainHttp(
        method: String,
        target: String,
        version: String,
        headerLines: List<String>,
        clientIn: InputStream,
        clientOut: OutputStream,
    ) {
        val isOriginForm = target.startsWith("/") && !target.startsWith("//")
        val uri = runCatching { URI(target) }.getOrNull()
        if (!isOriginForm && uri == null) return badRequest(clientOut, "Malformed absolute request URI")
        if (uri != null && !uri.scheme.isNullOrEmpty() && !uri.scheme.equals("http", ignoreCase = true)) {
            return badRequest(clientOut, "Unsupported proxy URI scheme")
        }

        val hostHeaders = headerLines.filter { it.startsWith("Host:", ignoreCase = true) }
        if (hostHeaders.size > 1) return badRequest(clientOut, "Duplicate Host headers are forbidden")
        val hostHeaderRaw = hostHeaders.firstOrNull()?.substringAfter(':')?.trim()
        val hostFromHeader = hostHeaderRaw?.let { SandboxProxyProtocol.parseHostPort(it, defaultPort = 80) }
        if (hostHeaderRaw != null && hostFromHeader == null) return badRequest(clientOut, "Invalid Host header")

        val hostFromUri = uri?.host?.removePrefix("[")?.removeSuffix("]")
        val uriParsed = if (!hostFromUri.isNullOrBlank()) {
            val p = if (uri.port == -1) 80 else uri.port
            if (p !in 1..65535) return badRequest(clientOut, "Invalid target port")
            hostFromUri to p
        } else {
            null
        }
        if (uriParsed != null && hostFromHeader != null) {
            val sameHost = uriParsed.first.trimEnd('.').equals(hostFromHeader.first.trimEnd('.'), ignoreCase = true)
            if (!sameHost || uriParsed.second != hostFromHeader.second) {
                return badRequest(clientOut, "Host header does not match request URI authority")
            }
        }

        val (host, targetPort) = uriParsed ?: hostFromHeader ?: return badRequest(clientOut, "Missing target host")
        if (!checkDomainAllowed(host, clientOut)) return

        val framing = SandboxProxyProtocol.parseFramingHeaders(headerLines)
            ?: return badRequest(clientOut, "Ambiguous or invalid Content-Length / Transfer-Encoding headers")

        val originPath = buildString {
            append(uri?.rawPath?.ifEmpty { "/" } ?: if (target.startsWith("/")) target else "/")
            if (!uri?.rawQuery.isNullOrBlank()) append('?').append(uri.rawQuery)
        }
        if (originPath.contains('\r') || originPath.contains('\n') || originPath.contains(' ')) {
            return badRequest(clientOut, "Invalid request path")
        }

        val upstream = connectUpstream(host, targetPort, UPSTREAM_READ_TIMEOUT_MS, clientOut) ?: return
        try {
            val connectionNominatedHeaders = headerLines
                .filter { it.startsWith("Connection:", ignoreCase = true) }
                .flatMap { it.substringAfter(':').split(',') }
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toSet()

            val rebuilt = buildString {
                append("$method $originPath $version\r\n")
                append("Host: ").append(SandboxProxyProtocol.formatHostHeader(host, targetPort)).append("\r\n")
                for (line in headerLines) {
                    val colonIdx = line.indexOf(':')
                    if (colonIdx <= 0) continue
                    val nameLower = line.substring(0, colonIdx).trim().lowercase()
                    if (nameLower == "host" || nameLower == "content-length" || nameLower == "transfer-encoding" ||
                        nameLower in SandboxProxyProtocol.HOP_BY_HOP_HEADERS || nameLower in connectionNominatedHeaders
                    ) continue
                    append(line).append("\r\n")
                }
                when {
                    framing.isChunked -> append("Transfer-Encoding: chunked\r\n")
                    framing.contentLength != null -> append("Content-Length: ").append(framing.contentLength).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }

            val upOut = upstream.getOutputStream()
            upOut.write(rebuilt.toByteArray(StandardCharsets.ISO_8859_1))
            val contentLength = framing.contentLength
            if (framing.isChunked) {
                SandboxProxyProtocol.forwardChunkedBody(clientIn, upOut)
            } else if (contentLength != null && contentLength > 0L) {
                SandboxProxyProtocol.copyFixedBytes(clientIn, upOut, contentLength)
            }
            upOut.flush()
            SandboxProxyProtocol.pipeQuietly(upstream.getInputStream(), clientOut)
        } finally {
            activeSockets.remove(upstream)
            runCatching { upstream.close() }
        }
    }

    private fun checkDomainAllowed(host: String, clientOut: OutputStream): Boolean {
        if (isDomainAllowed(host)) return true
        blocked.add(host.lowercase())
        SandboxProxyProtocol.writeError(clientOut, 403, "Forbidden", "Blocked by Code Agent Sandbox: '$host' is not in allowlist.")
        return false
    }

    private fun badRequest(out: OutputStream, message: String) {
        SandboxProxyProtocol.writeError(out, 400, "Bad Request", message)
    }

    private fun connectUpstream(host: String, targetPort: Int, readTimeoutMs: Int, clientOut: OutputStream): Socket? {
        val resolvedAddr = resolveAndValidateAddress(host, targetPort, clientOut) ?: return null
        return try {
            Socket().apply {
                connect(InetSocketAddress(resolvedAddr, targetPort), UPSTREAM_CONNECT_TIMEOUT_MS)
                soTimeout = readTimeoutMs
            }.also { activeSockets.add(it) }
        } catch (e: Exception) {
            SandboxProxyProtocol.writeError(clientOut, 502, "Bad Gateway", "Upstream connect failed: ${e.message}")
            null
        }
    }

    private fun resolveAndValidateAddress(host: String, targetPort: Int, clientOut: OutputStream): InetAddress? {
        val addresses = try {
            dnsResolver(host)
        } catch (e: Exception) {
            SandboxProxyProtocol.writeError(clientOut, 502, "Bad Gateway", "DNS resolution failed for '$host': ${e.message}")
            return null
        }
        if (addresses.isEmpty()) {
            SandboxProxyProtocol.writeError(clientOut, 502, "Bad Gateway", "No DNS records for '$host'")
            return null
        }
        val explicitLoopback = NetworkSafety.isExplicitLoopbackHost(host)
        for (addr in addresses) {
            val effective = NetworkSafety.unwrapIpv4MappedIpv6(addr)
            if (effective.isLoopbackAddress && targetPort == port) {
                blocked.add("$host:$targetPort")
                SandboxProxyProtocol.writeError(clientOut, 403, "Forbidden", "Blocked by Code Agent Sandbox: self-proxy loop forbidden.")
                return null
            }
            if (!explicitLoopback && NetworkSafety.isBlockedNonPublicAddress(addr, allowLoopback = false)) {
                blocked.add(host.lowercase())
                SandboxProxyProtocol.writeError(
                    clientOut,
                    403,
                    "Forbidden",
                    "Blocked by Code Agent Sandbox: '$host' resolved to restricted internal address.",
                )
                return null
            }
        }
        return addresses.first()
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket.close() }
        activeSockets.toList().forEach { runCatching { it.close() } }
        activeSockets.clear()
        pool.shutdownNow()
    }

    companion object {
        private const val MAX_CONCURRENT_CONNECTIONS = 32
        private const val MAX_WORKER_THREADS = 64
        private const val CLIENT_READ_TIMEOUT_MS = 15_000
        private const val UPSTREAM_CONNECT_TIMEOUT_MS = 15_000
        private const val UPSTREAM_READ_TIMEOUT_MS = 60_000

        internal fun parseHostPort(raw: String, defaultPort: Int): Pair<String, Int>? =
            SandboxProxyProtocol.parseHostPort(raw, defaultPort)
    }
}
