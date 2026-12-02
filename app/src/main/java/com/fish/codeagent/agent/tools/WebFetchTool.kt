package com.fish.codeagent.agent.tools

import com.fish.codeagent.common.SafeFileIo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import java.net.InetAddress

class WebFetchTool(
    private val httpClient: OkHttpClient,
    private val maxResponseBytes: Int = WebNetworkGuard.DEFAULT_MAX_BODY_BYTES,
    private val dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) },
) : AgentTool {
    override val name = "web_fetch"
    override val risk = ToolRisk.READ_ONLY

    override fun definition() = toolDef(
        name = name,
        description = "Fetch an HTTP/HTTPS web page or documentation URL and extract readable text/Markdown.",
        required = listOf("url"),
    ) {
        prop("url", "string", "HTTP or HTTPS URL to fetch.")
        prop("max_chars", "integer", "Max output characters (default 12000, max 24000).")
    }

    override suspend fun preview(args: JsonObject, ctx: ToolContext): ToolPreview =
        ToolPreview("抓取网页", args.str("url").orEmpty())

    override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolResult = withContext(Dispatchers.IO) {
        val url = args.str("url")?.trim().orEmpty()
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            return@withContext ToolResult(false, "URL must start with http:// or https://", "无效 URL")
        }
        val maxChars = (args.intVal("max_chars") ?: DEFAULT_MAX_CHARS).coerceIn(500, HARD_MAX_CHARS)

        SafeFileIo.safeRunCatching {
            val payload = WebNetworkGuard.fetchWithValidatedRedirects(
                httpClient = httpClient,
                initialUrl = url,
                userAgent = "CodeAgent-Android/0.2",
                sandboxMode = ctx.sandboxMode,
                sandboxConfig = ctx.sandboxConfig,
                maxBodyBytes = maxResponseBytes,
                dnsResolver = dnsResolver,
            )
            if (payload.statusCode !in 200..299) {
                return@safeRunCatching ToolResult(false, "HTTP ${payload.statusCode} fetching ${payload.finalUrl}", "HTTP ${payload.statusCode}")
            }
            val rawBody = payload.bodyText
            val extracted = if (payload.contentType.lowercase().contains("html") || rawBody.trimStart().startsWith("<")) {
                htmlToReadableText(rawBody, payload.finalUrl)
            } else {
                rawBody
            }
            val cleaned = if (payload.bodyTruncated) "$extracted\n\n... (response body capped at ${maxResponseBytes / 1024}KB)" else extracted
            val spillStore = ctx.toolOutputSpillStore
            val clipped = when {
                spillStore != null && cleaned.length > maxChars -> spillStore.spillIfNeeded(ctx.conversationId, name, cleaned, maxChars).text
                cleaned.length > maxChars -> cleaned.take(maxChars) + "\n\n... (truncated at $maxChars chars)"
                else -> cleaned
            }
            ToolResult(
                success = true,
                output = "URL: ${payload.finalUrl}\n\n$clipped",
                summary = "${payload.finalUrl.removePrefix("https://").removePrefix("http://").take(40)} (${clipped.length} 字符)",
            )
        }.getOrElse { ToolResult(false, "Failed to fetch $url: ${it.message}", "抓取失败") }
    }

    private fun htmlToReadableText(html: String, baseUrl: String): String {
        val doc = Jsoup.parse(html, baseUrl)
        doc.select("script, style, noscript, svg, iframe, nav, footer, aside").remove()
        val title = doc.title().trim()
        val main = doc.selectFirst("main, article") ?: doc.body()
        val blocks = mutableListOf<String>()
        if (title.isNotBlank()) blocks += "# $title"

        main.select("h1, h2, h3, h4, p, pre, li").forEach { el ->
            if (el.parents().any { it.tagName().lowercase() in setOf("li", "pre") }) return@forEach
            val tag = el.tagName().lowercase()
            val text = (if (tag == "pre") el.wholeText() else el.text()).trim()
            if (text.isBlank()) return@forEach
            blocks += when (tag) {
                "h1" -> "# $text"
                "h2" -> "## $text"
                "h3", "h4" -> "### $text"
                "pre" -> "```\n$text\n```"
                "li" -> "- $text"
                else -> text
            }
        }
        return blocks.joinToString("\n\n").trim().ifBlank { doc.body().text().orEmpty() }
    }

    companion object {
        private const val DEFAULT_MAX_CHARS = 12_000
        private const val HARD_MAX_CHARS = 24_000
    }
}
