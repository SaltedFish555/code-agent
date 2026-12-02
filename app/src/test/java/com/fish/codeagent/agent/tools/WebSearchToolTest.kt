package com.fish.codeagent.agent.tools

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WebSearchToolTest {
    private lateinit var server: MockWebServer
    private lateinit var tool: WebSearchTool

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tool = WebSearchTool(
            httpClient = OkHttpClient(),
            settingsProvider = { SearchSettings() },
            duckDuckGoUrl = server.url("/ddg").toString(),
            tavilyUrl = server.url("/tavily").toString(),
            braveUrl = server.url("/brave").toString(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `parses DuckDuckGo HTML and unwraps uddg redirect url`() = runBlocking {
        val html = """
            <html><body>
              <div class="result">
                <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fdocs.python.org%2F3%2F">Python 3 Docs</a>
                <a class="result__snippet">Official Python documentation.</a>
              </div>
            </body></html>
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(html))

        val res = tool.searchDirect("python docs", 5, SearchSettings(SearchProvider.DUCKDUCKGO))
        assertTrue(res.success)
        assertTrue(res.output.contains("Python 3 Docs"))
        assertTrue(res.output.contains("https://docs.python.org/3/"))
        assertTrue(res.output.contains("Official Python documentation."))
    }

    @Test
    fun `parses Tavily JSON response`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"results":[{"title":"Kotlin Coroutines","url":"https://kotlinlang.org/docs/coroutines-overview.html","content":"Asynchronous programming"}]}""",
            ),
        )
        val res = tool.searchDirect("kotlin coroutines", 3, SearchSettings(SearchProvider.TAVILY, "tvly-key"))
        assertTrue(res.success)
        assertTrue(res.output.contains("Kotlin Coroutines"))
        assertTrue(res.output.contains("https://kotlinlang.org/docs/coroutines-overview.html"))
    }

    @Test
    fun `parses Brave JSON response and sends subscription token header`() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"web":{"results":[{"title":"Room Migration","url":"https://developer.android.com/room","description":"Migrate schema cleanly"}]}}""",
            ),
        )
        val res = tool.searchDirect("room migration", 3, SearchSettings(SearchProvider.BRAVE, "brave-secret"))
        assertTrue(res.success)
        assertTrue(res.output.contains("Room Migration"))
        val req = server.takeRequest()
        assertEquals("brave-secret", req.getHeader("X-Subscription-Token"))
    }
}
