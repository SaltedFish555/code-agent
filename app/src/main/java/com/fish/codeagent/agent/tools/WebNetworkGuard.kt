package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.NetworkSafety
import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import com.fish.codeagent.sandbox.SandboxNetworkMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import kotlin.coroutines.resumeWithException

internal data class BoundedHttpPayload(
    val finalUrl: String,
    val statusCode: Int,
    val contentType: String,
    val bodyText: String,
    val bodyTruncated: Boolean,
)

internal data class ValidatedEndpoint(
    val url: HttpUrl,
    val addresses: List<InetAddress>,
    val isExplicitLoopback: Boolean,
)

/**
 * Shared SSRF, DNS-pinning, redirect, sandbox-network, size-limit, and cancellation guard for `web_fetch` and `web_search`.
 */
internal object WebNetworkGuard {
    const val DEFAULT_MAX_BODY_BYTES = 2 * 1024 * 1024
    const val MAX_REDIRECTS = 5

    private val BLOCKED_BINARY_PREFIXES = listOf("video/", "audio/", "image/", "font/")
    private val BLOCKED_BINARY_TYPES = setOf(
        "application/octet-stream", "application/zip", "application/gzip",
        "application/x-gzip", "application/x-tar", "application/pdf",
        "application/vnd.android.package-archive",
    )
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private val SENSITIVE_REDIRECT_HEADERS = setOf(
        "authorization", "proxy-authorization", "cookie", "x-subscription-token", "x-api-key",
    )

    fun validateUrlAndPolicy(
        rawUrl: String,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        allowLoopback: Boolean = true,
        enforceAllowlist: Boolean = true,
        dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
    ): ValidatedEndpoint {
        val parsed = rawUrl.trim().toHttpUrlOrNull()
            ?: throw SecurityException("Invalid URL (must be http:// or https://): $rawUrl")
        if (parsed.scheme != "http" && parsed.scheme != "https") {
            throw SecurityException("Only http:// and https:// URLs are allowed.")
        }
        val host = parsed.host.trim().trimEnd('.').lowercase()
        if (host.isEmpty()) throw SecurityException("URL host is empty.")

        val explicitLoopback = NetworkSafety.isExplicitLoopbackHost(host)
        when (sandboxConfig.effectiveNetworkMode(sandboxMode)) {
            SandboxNetworkMode.OFFLINE -> if (!explicitLoopback) {
                throw SecurityException(
                    "Sandbox network is OFFLINE; outbound request to '$host' is blocked (only explicit loopback is permitted).",
                )
            }
            SandboxNetworkMode.ALLOWLIST_PROXY -> if (enforceAllowlist && !explicitLoopback && !sandboxConfig.isDomainAllowed(host)) {
                throw SecurityException(
                    "Sandbox network allowlist blocked outbound request to '$host'. Ask the user to allowlist this domain or switch network mode.",
                )
            }
            SandboxNetworkMode.UNRESTRICTED -> Unit
        }

        val addresses = try {
            dnsResolver(host).toList()
        } catch (e: Exception) {
            throw IOException("Failed to resolve host '$host': ${e.message}", e)
        }
        if (addresses.isEmpty()) throw IOException("No DNS addresses found for host '$host'.")

        val permitLoopbackAddress = allowLoopback && explicitLoopback
        for (addr in addresses) {
            if (explicitLoopback && !NetworkSafety.unwrapIpv4MappedIpv6(addr).isLoopbackAddress) {
                throw SecurityException(
                    "Blocked SSRF: explicit loopback host '$host' resolved to non-loopback address (${addr.hostAddress}).",
                )
            }
            validateAddress(host, addr, allowLoopback = permitLoopbackAddress)
        }
        return ValidatedEndpoint(parsed, addresses, explicitLoopback)
    }

    internal fun unwrapIpv4MappedIpv6(addr: InetAddress): InetAddress = NetworkSafety.unwrapIpv4MappedIpv6(addr)

    internal fun validateAddress(host: String, addr: InetAddress, allowLoopback: Boolean) {
        if (NetworkSafety.isBlockedNonPublicAddress(addr, allowLoopback = allowLoopback)) {
            throw SecurityException("Blocked SSRF request to non-public/reserved address ($host -> ${addr.hostAddress}).")
        }
    }

    internal fun buildPinnedNoRedirectClient(
        httpClient: OkHttpClient,
        expectedHost: String,
        pinnedAddresses: List<InetAddress>,
    ): OkHttpClient {
        val normalizedExpected = normalizeHost(expectedHost)
        val pinnedCopy = pinnedAddresses.toList()
        return httpClient.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .dns { requestedHost ->
                if (normalizeHost(requestedHost) != normalizedExpected) {
                    throw SecurityException("Unexpected DNS lookup for unvalidated host '$requestedHost' (expected '$normalizedExpected').")
                }
                pinnedCopy
            }
            .build()
    }

    suspend fun fetchWithValidatedRedirects(
        httpClient: OkHttpClient,
        initialUrl: String,
        userAgent: String,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig,
        maxBodyBytes: Int = DEFAULT_MAX_BODY_BYTES,
        dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
        extraHeaders: Map<String, String> = emptyMap(),
        blockBinaryTypes: Boolean = true,
        readErrorBody: Boolean = false,
    ): BoundedHttpPayload {
        var currentEndpoint = validateUrlAndPolicy(initialUrl, sandboxMode, sandboxConfig, true, true, dnsResolver)
        var activeHeaders = extraHeaders
        var crossedNonLoopback = !currentEndpoint.isExplicitLoopback
        var hops = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val currentUrl = currentEndpoint.url
            val hopClient = buildPinnedNoRedirectClient(httpClient, currentUrl.host, currentEndpoint.addresses)
            val request = Request.Builder().url(currentUrl).header("User-Agent", userAgent).apply {
                activeHeaders.forEach { (k, v) -> header(k, v) }
            }.get().build()

            val (payload, resolved) = executeCancellableAndUse(hopClient, request) { res ->
                val code = res.code
                if (code in REDIRECT_CODES) {
                    val location = res.header("Location")?.trim().orEmpty()
                    if (location.isEmpty()) {
                        return@executeCancellableAndUse BoundedHttpPayload(currentUrl.toString(), code, "", "", false) to null
                    }
                    if (++hops > MAX_REDIRECTS) throw IOException("Too many redirects (>$MAX_REDIRECTS) while fetching $initialUrl")
                    val target = currentUrl.resolve(location) ?: throw SecurityException("Invalid redirect target: $location")
                    return@executeCancellableAndUse null to target
                }
                val contentType = res.header("Content-Type").orEmpty()
                if (!res.isSuccessful) {
                    val errText = if (readErrorBody) readBoundedBodyCancellable(res.body, minOf(maxBodyBytes, 64 * 1024)).first else ""
                    return@executeCancellableAndUse BoundedHttpPayload(currentUrl.toString(), code, contentType, errText, false) to null
                }
                if (blockBinaryTypes) {
                    val mime = contentType.substringBefore(';').trim().lowercase()
                    if (mime in BLOCKED_BINARY_TYPES || BLOCKED_BINARY_PREFIXES.any { mime.startsWith(it) }) {
                        throw IOException("Unsupported binary Content-Type '$mime' for web_fetch.")
                    }
                }
                val (text, truncated) = readBoundedBodyCancellable(res.body, maxBodyBytes)
                BoundedHttpPayload(currentUrl.toString(), code, contentType, text, truncated) to null
            }

            if (payload != null) return payload
            val nextUrl = resolved ?: throw IOException("Redirect resolution failed for $initialUrl")
            val nextEndpoint = validateUrlAndPolicy(
                rawUrl = nextUrl.toString(),
                sandboxMode = sandboxMode,
                sandboxConfig = sandboxConfig,
                allowLoopback = !crossedNonLoopback,
                enforceAllowlist = true,
                dnsResolver = dnsResolver,
            )
            if (nextUrl.host != currentUrl.host || nextUrl.port != currentUrl.port || nextUrl.scheme != currentUrl.scheme) {
                activeHeaders = activeHeaders.filterKeys { it.lowercase() !in SENSITIVE_REDIRECT_HEADERS }
            }
            if (!nextEndpoint.isExplicitLoopback) crossedNonLoopback = true
            currentEndpoint = nextEndpoint
        }
    }

    suspend fun <T> executeCancellableAndUse(
        client: OkHttpClient,
        request: Request,
        block: suspend (Response) -> T,
    ): T {
        val call = client.newCall(request)
        return NetworkSafety.withImmediateCancellation(onCancel = { call.cancel() }) {
            awaitCallResponse(call).use { res ->
                currentCoroutineContext().ensureActive()
                block(res)
            }
        }
    }

    private suspend fun awaitCallResponse(call: Call): Response =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) cont.resume(response) { _, res, _ -> res.close() } else response.close()
                }
            })
        }

    suspend fun readBoundedBodyCancellable(
        body: ResponseBody?,
        maxBytes: Int = DEFAULT_MAX_BODY_BYTES,
    ): Pair<String, Boolean> {
        if (body == null) return "" to false
        val charset = body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8192)
        var total = 0
        var truncated = false
        try {
            body.byteStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buf)
                    if (read <= 0) break
                    val remaining = maxBytes - total
                    if (remaining <= 0) {
                        truncated = true
                        break
                    }
                    val toWrite = minOf(read, remaining)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                    if (read > remaining) {
                        truncated = true
                        break
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw e
        }
        return String(out.toByteArray(), charset) to truncated
    }

    private fun normalizeHost(raw: String): String =
        raw.trim().trimEnd('.').removePrefix("[").removeSuffix("]").lowercase()
}
