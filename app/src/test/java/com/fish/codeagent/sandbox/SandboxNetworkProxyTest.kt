package com.fish.codeagent.sandbox

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.charset.StandardCharsets

class SandboxNetworkProxyTest {
    private lateinit var upstream: MockWebServer

    @Before
    fun setUp() {
        upstream = MockWebServer().apply { start() }
    }

    @After
    fun tearDown() {
        upstream.shutdown()
    }

    @Test(timeout = 10_000)
    fun `forwards allowlisted plain HTTP and blocks non-allowlisted domain with 403`() {
        upstream.enqueue(MockResponse().setResponseCode(200).setBody("hello-through-proxy"))

        val allowedProxy = SandboxNetworkProxy { host -> host == "127.0.0.1" || host == "localhost" }
        try {
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", allowedProxy.port)))
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .build()

            val okResp = client.newCall(Request.Builder().url(upstream.url("/ping")).build()).execute()
            okResp.use {
                assertEquals(200, it.code)
                assertEquals("hello-through-proxy", it.body.string())
            }
        } finally {
            allowedProxy.close()
        }

        val strictProxy = SandboxNetworkProxy { host -> host == "pypi.org" }
        try {
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", strictProxy.port)))
                .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                .build()

            val blockedResp = client.newCall(
                Request.Builder().url("http://blocked.example.com/secret").build(),
            ).execute()
            blockedResp.use {
                assertEquals(403, it.code)
                assertTrue(it.body.string().contains("Blocked by Code Agent Sandbox"))
            }
            assertTrue(strictProxy.blockedDomainsSnapshot().contains("blocked.example.com"))
        } finally {
            strictProxy.close()
        }
    }

    @Test(timeout = 10_000)
    fun `handles HTTPS CONNECT tunneling for allowlisted host and rejects blocked host`() {
        val proxy = SandboxNetworkProxy { host -> host == "127.0.0.1" }
        try {
            // 1. Blocked CONNECT target
            Socket("127.0.0.1", proxy.port).use { s ->
                val out = s.getOutputStream()
                out.write("CONNECT evil.example.org:443 HTTP/1.1\r\nHost: evil.example.org:443\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()
                val statusLine = BufferedReader(InputStreamReader(s.getInputStream())).readLine()
                assertTrue("Expected 403 status, got: $statusLine", statusLine.contains("403"))
            }
            assertTrue(proxy.blockedDomainsSnapshot().contains("evil.example.org"))

            // 2. Allowed CONNECT target to local MockWebServer
            upstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("tunneled-ok")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
            )
            Socket("127.0.0.1", proxy.port).use { s ->
                s.soTimeout = 3_000
                val out = s.getOutputStream()
                val reader = BufferedReader(InputStreamReader(s.getInputStream()))
                out.write(
                    "CONNECT 127.0.0.1:${upstream.port} HTTP/1.1\r\nHost: 127.0.0.1:${upstream.port}\r\n\r\n"
                        .toByteArray(StandardCharsets.ISO_8859_1),
                )
                out.flush()
                val connectResp = reader.readLine()
                assertTrue("Expected 200 Connection Established, got: $connectResp", connectResp.contains("200"))
                reader.readLine() // blank line

                out.write("GET /test HTTP/1.1\r\nHost: 127.0.0.1:${upstream.port}\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                out.flush()
                s.shutdownOutput()
                val body = reader.readText()
                assertTrue("Expected tunneled body, got: $body", body.contains("tunneled-ok"))
            }
        } finally {
            proxy.close()
        }
    }

    @Test(timeout = 10_000)
    fun `blocks self-proxy loop DNS rebinding SSRF domain fronting and CL-TE smuggling`() {
        // 1. Self-proxy loop blocked with 403 even when 127.0.0.1 is allowlisted
        val loopProxy = SandboxNetworkProxy(isDomainAllowed = { true })
        try {
            val status = sendRawProxyRequest(
                loopProxy.port,
                "CONNECT 127.0.0.1:${loopProxy.port} HTTP/1.1\r\nHost: 127.0.0.1:${loopProxy.port}\r\n\r\n",
            )
            assertTrue("Self-proxy CONNECT must return 403, got: $status", status.contains("403"))
        } finally {
            loopProxy.close()
        }

        // 2. DNS rebinding / SSRF: allowlisted external domain resolving to metadata/private IP blocked with 403
        val ssrfProxy = SandboxNetworkProxy(
            isDomainAllowed = { host -> host == "rebind.pypi.org" || host == "lan.github.com" },
            dnsResolver = { host ->
                when (host) {
                    "rebind.pypi.org" -> arrayOf(InetAddress.getByName("169.254.169.254"))
                    "lan.github.com" -> arrayOf(InetAddress.getByName("192.168.1.1"))
                    else -> arrayOf(InetAddress.getLoopbackAddress())
                }
            },
        )
        try {
            val metaStatus = sendRawProxyRequest(
                ssrfProxy.port,
                "CONNECT rebind.pypi.org:443 HTTP/1.1\r\nHost: rebind.pypi.org:443\r\n\r\n",
            )
            assertTrue("Metadata IP SSRF must return 403, got: $metaStatus", metaStatus.contains("403"))

            val lanStatus = sendRawProxyRequest(
                ssrfProxy.port,
                "GET http://lan.github.com/secret HTTP/1.1\r\nHost: lan.github.com\r\n\r\n",
            )
            assertTrue("Private LAN IP SSRF must return 403, got: $lanStatus", lanStatus.contains("403"))
        } finally {
            ssrfProxy.close()
        }

        // 3. Domain fronting (URI host != Host header) & CL+TE smuggling rejected with 400
        val httpProxy = SandboxNetworkProxy(isDomainAllowed = { true })
        try {
            val frontingStatus = sendRawProxyRequest(
                httpProxy.port,
                "GET http://127.0.0.1:${upstream.port}/ping HTTP/1.1\r\nHost: evil.attacker.com\r\n\r\n",
            )
            assertTrue("Domain fronting mismatch must return 400, got: $frontingStatus", frontingStatus.contains("400"))

            val smuggleStatus = sendRawProxyRequest(
                httpProxy.port,
                "POST http://127.0.0.1:${upstream.port}/ping HTTP/1.1\r\n" +
                    "Host: 127.0.0.1:${upstream.port}\r\n" +
                    "Content-Length: 4\r\n" +
                    "Transfer-Encoding: chunked\r\n\r\n0\r\n\r\n",
            )
            assertTrue("CL+TE smuggling must return 400, got: $smuggleStatus", smuggleStatus.contains("400"))

            val portZeroStatus = sendRawProxyRequest(
                httpProxy.port,
                "GET http://127.0.0.1:0/ping HTTP/1.1\r\nHost: 127.0.0.1:0\r\n\r\n",
            )
            assertTrue("Explicit :0 port must return 400, got: $portZeroStatus", portZeroStatus.contains("400"))

            val malformedAbsUriStatus = sendRawProxyRequest(
                httpProxy.port,
                "GET http://127.0.0.1:${upstream.port}/api?filter={1}|bad HTTP/1.1\r\nHost: 127.0.0.1:${upstream.port}\r\n\r\n",
            )
            assertTrue(
                "Malformed absolute URI must return 400 instead of silently truncating to '/', got: $malformedAbsUriStatus",
                malformedAbsUriStatus.contains("400"),
            )

            // Premature EOF after `0\r\n` chunk terminator without final CRLF must abort cleanly without 60s hang
            java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { sinkServer ->
                val sinkThread = Thread {
                    runCatching {
                        sinkServer.accept().use { conn ->
                            conn.soTimeout = 3_000
                            val buf = ByteArray(1024)
                            while (conn.getInputStream().read(buf) > 0) {
                                // drain until proxy closes on truncated trailer IOException
                            }
                        }
                    }
                }.apply { isDaemon = true; start() }
                Socket("127.0.0.1", httpProxy.port).use { s ->
                    s.soTimeout = 3_000
                    val out = s.getOutputStream()
                    out.write(
                        ("POST http://127.0.0.1:${sinkServer.localPort}/truncated HTTP/1.1\r\n" +
                            "Host: 127.0.0.1:${sinkServer.localPort}\r\n" +
                            "Transfer-Encoding: chunked\r\n\r\n" +
                            "0\r\n").toByteArray(StandardCharsets.ISO_8859_1),
                    )
                    out.flush()
                    s.shutdownOutput()
                    val closedPromptly = try {
                        s.getInputStream().read() == -1
                    } catch (_: Exception) {
                        true
                    }
                    assertTrue("Truncated chunked trailer must terminate promptly", closedPromptly)
                }
                sinkThread.join(2_000)
            }

            // Valid chunked POST forwards cleanly EVEN IF client nominates Transfer-Encoding in Connection header
            upstream.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("chunk-ok")
                    .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END),
            )
            Socket("127.0.0.1", httpProxy.port).use { s ->
                s.soTimeout = 3_000
                val out = s.getOutputStream()
                out.write(
                    ("POST http://127.0.0.1:${upstream.port}/upload HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:${upstream.port}\r\n" +
                        "Connection: Transfer-Encoding\r\n" +
                        "Transfer-Encoding: chunked\r\n\r\n" +
                        "5\r\nhello\r\n0\r\n\r\n").toByteArray(StandardCharsets.ISO_8859_1),
                )
                out.flush()
                val resp = BufferedReader(InputStreamReader(s.getInputStream())).readText()
                assertTrue("Chunked POST should return 200 chunk-ok, got: $resp", resp.contains("chunk-ok"))
            }
            val recorded = upstream.takeRequest()
            assertEquals("hello", recorded.body.readUtf8())
            assertEquals("chunked", recorded.getHeader("Transfer-Encoding"))
        } finally {
            httpProxy.close()
        }
    }

    @Test(timeout = 10_000)
    fun `parseHostPort rejects invalid ports and malformed IPv6 and close tears down active tunnel`() {
        assertNull(SandboxNetworkProxy.parseHostPort("example.com:0", 443))
        assertNull(SandboxNetworkProxy.parseHostPort("example.com:70000", 443))
        assertNull(SandboxNetworkProxy.parseHostPort("example.com:-1", 443))
        assertNull(SandboxNetworkProxy.parseHostPort("[127.0.0.1]evil.com", 443))
        assertEquals("::1" to 8080, SandboxNetworkProxy.parseHostPort("[::1]:8080", 443))

        // Open an idle CONNECT tunnel and verify proxy.close() tears down the client socket promptly
        upstream.enqueue(MockResponse().setSocketPolicy(SocketPolicy.KEEP_OPEN))
        val proxy = SandboxNetworkProxy { host -> host == "127.0.0.1" }
        Socket("127.0.0.1", proxy.port).use { s ->
            s.soTimeout = 3_000
            val out = s.getOutputStream()
            val reader = BufferedReader(InputStreamReader(s.getInputStream()))
            out.write("CONNECT 127.0.0.1:${upstream.port} HTTP/1.1\r\nHost: 127.0.0.1:${upstream.port}\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()
            assertTrue(reader.readLine().contains("200"))
            reader.readLine()

            proxy.close()
            // Reading from client must terminate with EOF/IOException rather than hanging indefinitely
            val eofOrError = try {
                reader.read() == -1
            } catch (_: Exception) {
                true
            }
            assertTrue("Closing proxy must tear down active CONNECT sockets", eofOrError)
        }
    }

    private fun sendRawProxyRequest(proxyPort: Int, rawRequest: String): String {
        Socket("127.0.0.1", proxyPort).use { s ->
            s.soTimeout = 3_000
            val out = s.getOutputStream()
            out.write(rawRequest.toByteArray(StandardCharsets.ISO_8859_1))
            out.flush()
            return BufferedReader(InputStreamReader(s.getInputStream())).readLine().orEmpty()
        }
    }
}
