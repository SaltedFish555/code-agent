package com.fish.codeagent.agent.tools

import com.fish.codeagent.sandbox.SandboxConfig
import com.fish.codeagent.sandbox.SandboxMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import java.net.URLEncoder

enum class SearchProvider(val id: String, val displayName: String, val requiresKey: Boolean) {
    DUCKDUCKGO("duckduckgo", "DuckDuckGo（免 Key）", false),
    TAVILY("tavily", "Tavily API", true),
    BRAVE("brave", "Brave Search API", true);

    companion object {
        fun fromId(id: String?): SearchProvider = entries.firstOrNull { it.id == id } ?: DUCKDUCKGO
    }
}

data class SearchSettings(
    val provider: SearchProvider = SearchProvider.DUCKDUCKGO,
    val apiKey: String = "",
)

data class WebSearchHit(
    val title: String,
    val url: String,
    val snippet: String,
)

class WebSearchTool(
    private val httpClient: OkHttpClient,
    private val settingsProvider: suspend () -> SearchSettings,
    private val duckDuckGoUrl: String = DEFAULT_DDG_URL,
    private val tavilyUrl: String = DEFAULT_TAVILY_URL,
    private val braveUrl: String = DEFAULT_BRAVE_URL,
) : AgentTool {
    private val json = Json { ignoreUnknownKeys = true }

    override val name = "web_search"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "Search the web for documentation, API references, or error solutions. Returns titles, URLs, and snippets.",
        required = listOf("query"),
    ) {
        prop("query", "string", "Search query keywords.")
        prop("max_results", "integer", "Number of results to return (default 5, max 10).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("联网搜索", args.str("query").orEmpty())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult {
        val query = args.str("query")?.trim().orEmpty()
        if (query.isEmpty()) return ToolResult(false, "Missing required argument: query", "缺少 query")
        val maxResults = (args.intVal("max_results") ?: 5).coerceIn(1, 10)
        return searchDirect(query, maxResults, settingsProvider(), ctx.sandboxMode, ctx.sandboxConfig)
    }

    suspend fun searchDirect(
        query: String,
        maxResults: Int = 5,
        settings: SearchSettings,
        sandboxMode: SandboxMode = SandboxMode.WORKSPACE_WRITE,
        sandboxConfig: SandboxConfig? = null,
    ): ToolResult = withContext(Dispatchers.IO) {
        try {
            val hits = when (settings.provider) {
                SearchProvider.DUCKDUCKGO -> searchDuckDuckGo(query, maxResults, sandboxMode, sandboxConfig)
                SearchProvider.TAVILY -> searchTavily(query, maxResults, settings.apiKey, sandboxMode, sandboxConfig)
                SearchProvider.BRAVE -> searchBrave(query, maxResults, settings.apiKey, sandboxMode, sandboxConfig)
            }
            if (hits.isEmpty()) {
                ToolResult(
                    success = false,
                    output = "No search results returned from ${settings.provider.displayName} for \"$query\". " +
                        "If using DuckDuckGo and rate-limited, try web_fetch directly or configure Tavily/Brave in Settings.",
                    summary = "无搜索结果（${settings.provider.id}）",
                )
            } else {
                val formatted = buildString {
                    appendLine("Search results for \"$query\" (${settings.provider.displayName}):")
                    hits.forEachIndexed { idx, hit ->
                        appendLine("${idx + 1}. **${hit.title}**")
                        appendLine("   URL: ${hit.url}")
                        if (hit.snippet.isNotBlank()) appendLine("   ${hit.snippet}")
                    }
                }.trimEnd()
                ToolResult(true, formatted, "$query (${hits.size} 条结果)")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            ToolResult(false, "web_search is blocked by sandbox network policy: ${e.message}", "沙箱网络策略拦截搜索")
        } catch (e: Exception) {
            val safeMsg = redactSecret(e.message.orEmpty(), settings.apiKey)
            ToolResult(false, "web_search (${settings.provider.displayName}) failed: $safeMsg", "搜索失败")
        }
    }

    private suspend fun fetchGetBody(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig?,
        errorPrefix: String,
        secretToRedact: String = "",
        readErrorBody: Boolean = false,
    ): String {
        if (sandboxConfig != null) {
            val payload = WebNetworkGuard.fetchWithValidatedRedirects(
                httpClient = httpClient,
                initialUrl = url,
                userAgent = userAgent,
                sandboxMode = sandboxMode,
                sandboxConfig = sandboxConfig,
                extraHeaders = headers,
                blockBinaryTypes = false,
                readErrorBody = readErrorBody,
            )
            if (payload.statusCode !in 200..299) {
                val detail = if (readErrorBody) ": ${redactSecret(payload.bodyText.take(200), secretToRedact)}" else ""
                error("$errorPrefix HTTP ${payload.statusCode}$detail")
            }
            return payload.bodyText
        }
        val request = Request.Builder().url(url).header("User-Agent", userAgent).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.get().build()
        return WebNetworkGuard.executeCancellableAndUse(httpClient, request) { res ->
            val (text, _) = WebNetworkGuard.readBoundedBodyCancellable(res.body)
            if (!res.isSuccessful) {
                val detail = if (readErrorBody) ": ${redactSecret(text.take(200), secretToRedact)}" else ""
                error("$errorPrefix HTTP ${res.code}$detail")
            }
            text
        }
    }

    private suspend fun searchDuckDuckGo(
        query: String,
        limit: Int,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig?,
    ): List<WebSearchHit> {
        val sep = if (duckDuckGoUrl.contains("?")) "&" else "?"
        val targetUrl = "$duckDuckGoUrl${sep}q=${URLEncoder.encode(query, "UTF-8")}"
        val html = fetchGetBody(
            url = targetUrl,
            userAgent = DDG_USER_AGENT,
            headers = mapOf("Accept-Language" to "zh-CN,zh;q=0.9,en;q=0.8"),
            sandboxMode = sandboxMode,
            sandboxConfig = sandboxConfig,
            errorPrefix = "DuckDuckGo",
        )
        val doc = Jsoup.parse(html, duckDuckGoUrl)
        val hits = mutableListOf<WebSearchHit>()
        doc.select(".result, .results_links").forEach { el ->
            if (hits.size >= limit) return@forEach
            val link = el.selectFirst("a.result__a") ?: return@forEach
            val title = link.text().trim()
            val url = unwrapDuckDuckGoHref(link.attr("href").trim())
            val snippet = el.selectFirst(".result__snippet")?.text()?.trim().orEmpty()
            if (title.isNotBlank() && url.startsWith("http")) hits += WebSearchHit(title, url, snippet)
        }
        return hits
    }

    internal fun unwrapDuckDuckGoHref(href: String): String {
        val full = if (href.startsWith("//")) "https:$href" else href
        val parsed = full.toHttpUrlOrNull() ?: return full
        return parsed.queryParameter("uddg")?.takeIf { it.isNotBlank() } ?: full
    }

    private suspend fun searchTavily(
        query: String,
        limit: Int,
        apiKey: String,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig?,
    ): List<WebSearchHit> {
        val client = if (sandboxConfig != null) {
            val validated = WebNetworkGuard.validateUrlAndPolicy(tavilyUrl, sandboxMode, sandboxConfig)
            WebNetworkGuard.buildPinnedNoRedirectClient(httpClient, validated.url.host, validated.addresses)
        } else {
            httpClient
        }
        val cleanKey = apiKey.trim().ifBlank { error("请先在设置页填写 Tavily API Key") }
        val body = json.encodeToString(TavilyRequest(cleanKey, query, limit, include_answer = false))
        val request = Request.Builder().url(tavilyUrl).post(body.toRequestBody(JSON_MEDIA)).build()
        return WebNetworkGuard.executeCancellableAndUse(client, request) { res ->
            val (raw, _) = WebNetworkGuard.readBoundedBodyCancellable(res.body)
            if (!res.isSuccessful) error("Tavily HTTP ${res.code}: ${redactSecret(raw.take(200), cleanKey)}")
            json.decodeFromString<TavilyResponse>(raw).results.take(limit).map {
                WebSearchHit(it.title, it.url, it.content.take(320))
            }
        }
    }

    private suspend fun searchBrave(
        query: String,
        limit: Int,
        apiKey: String,
        sandboxMode: SandboxMode,
        sandboxConfig: SandboxConfig?,
    ): List<WebSearchHit> {
        val cleanKey = apiKey.trim().ifBlank { error("请先在设置页填写 Brave Search API Key") }
        val sep = if (braveUrl.contains("?")) "&" else "?"
        val targetUrl = "$braveUrl${sep}q=${URLEncoder.encode(query, "UTF-8")}&count=$limit"
        val raw = fetchGetBody(
            url = targetUrl,
            userAgent = "CodeAgent-Android/0.2",
            headers = mapOf("X-Subscription-Token" to cleanKey, "Accept" to "application/json"),
            sandboxMode = sandboxMode,
            sandboxConfig = sandboxConfig,
            errorPrefix = "Brave",
            secretToRedact = cleanKey,
            readErrorBody = true,
        )
        return json.decodeFromString<BraveResponse>(raw).web?.results?.take(limit)?.map {
            WebSearchHit(it.title, it.url, it.description.take(320))
        }.orEmpty()
    }

    private fun redactSecret(message: String, secret: String): String {
        val trimmed = secret.trim()
        return if (trimmed.length >= 4) message.replace(trimmed, "[REDACTED]") else message
    }

    @Serializable
    private data class TavilyRequest(val api_key: String, val query: String, val max_results: Int, val include_answer: Boolean)

    @Serializable
    private data class TavilyResponse(val results: List<TavilyItem> = emptyList())

    @Serializable
    private data class TavilyItem(val title: String = "", val url: String = "", val content: String = "")

    @Serializable
    private data class BraveResponse(val web: BraveWebBlock? = null)

    @Serializable
    private data class BraveWebBlock(val results: List<BraveItem> = emptyList())

    @Serializable
    private data class BraveItem(val title: String = "", val url: String = "", val description: String = "")

    companion object {
        private const val DEFAULT_DDG_URL = "https://html.duckduckgo.com/html/"
        private const val DEFAULT_TAVILY_URL = "https://api.tavily.com/search"
        private const val DEFAULT_BRAVE_URL = "https://api.search.brave.com/res/v1/web/search"
        private const val DDG_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
