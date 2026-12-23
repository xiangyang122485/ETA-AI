package io.github.mangi.eta.agent.web

import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.parser.Parser

/**
 * Bing 公开搜索页：RSS 优先，HTML 兜底。
 *
 * 为什么加这一路：内置搜索原来只有 DuckDuckGo HTML 单引擎，国内网络下经常直接超时，
 * 整次搜索失败。Bing 的 `format=rss` 是稳定的结构化出口，解析成本比 HTML 低得多。
 */
internal object BingWebSearch {
    const val PROVIDER = "bing"
    const val MAX_QUERY_CHARS = 2_000
    const val MAX_RESPONSE_CHARS = 512_000
    private const val MAX_TITLE_CHARS = 512
    private const val MAX_SNIPPET_CHARS = 1_200
    private const val MAX_RESULTS = 10

    fun rssUrl(query: String, maxResults: Int): String {
        validate(query, maxResults)
        return requireNotNull(BASE.toHttpUrlOrNull()).newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("format", "rss")
            .addQueryParameter("count", maxResults.toString())
            .build().toString()
    }

    fun htmlUrl(query: String, maxResults: Int): String {
        validate(query, maxResults)
        return requireNotNull(BASE.toHttpUrlOrNull()).newBuilder()
            .addQueryParameter("q", query.trim())
            .addQueryParameter("count", maxResults.toString())
            .build().toString()
    }

    fun parseRss(xml: String, finalUrl: String, maxResults: Int): SearchPage {
        validateUrl(finalUrl)
        if (xml.length > MAX_RESPONSE_CHARS) fail("SEARCH_RESPONSE_TOO_LARGE", "Bing 响应超过解析大小限制")
        val document = Jsoup.parse(xml, finalUrl, Parser.xmlParser())
        val results = mutableListOf<SearchResult>()
        val seen = hashSetOf<String>()
        var skipped = 0
        val reasons = linkedSetOf<String>()
        for (item in document.select("item")) {
            if (results.size >= maxResults) {
                reasons += "result_limit"
                break
            }
            val title = item.selectFirst("title")?.text().orEmpty().trim()
            val link = item.selectFirst("link")?.text().orEmpty().trim()
            if (title.isBlank() || link.isBlank()) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            val url = absoluteUrl(link, finalUrl)
            if (url == null) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            if (!seen.add(url)) continue
            val rawSnippet = item.selectFirst("description")?.text().orEmpty()
                .let { Jsoup.parse(it).text() }
                .trim()
            results += SearchResult(
                title = takeComplete(title, MAX_TITLE_CHARS),
                url = url,
                snippet = takeComplete(rawSnippet, MAX_SNIPPET_CHARS),
            )
        }
        return SearchPage(
            provider = PROVIDER,
            searchUrl = finalUrl,
            results = results,
            limited = reasons.isNotEmpty(),
            limitReasons = reasons.toList(),
            skippedResults = skipped,
        )
    }

    fun parseHtml(html: String, finalUrl: String, maxResults: Int): SearchPage {
        validateUrl(finalUrl)
        if (html.length > MAX_RESPONSE_CHARS) fail("SEARCH_RESPONSE_TOO_LARGE", "Bing 响应超过解析大小限制")
        val document = Jsoup.parse(html, finalUrl)
        if (document.selectFirst("#b_captcha, form#b_captcha") != null ||
            document.title().contains("captcha", ignoreCase = true)
        ) {
            fail("SEARCH_CHALLENGE", "Bing 要求人工验证，未取得搜索结果")
        }
        val blocks = document.select("li.b_algo")
        val results = mutableListOf<SearchResult>()
        val seen = hashSetOf<String>()
        val reasons = linkedSetOf<String>()
        var skipped = 0
        for (block in blocks) {
            if (results.size >= maxResults) {
                reasons += "result_limit"
                break
            }
            val anchor = block.selectFirst("h2 a[href]") ?: block.selectFirst("a[href]")
            val title = anchor?.text().orEmpty().trim()
            val url = anchor?.attr("href")?.let { absoluteUrl(it, finalUrl) }
            if (title.isBlank() || url == null) {
                skipped++
                reasons += "invalid_result"
                continue
            }
            if (!seen.add(url)) continue
            val snippet = block.selectFirst(".b_caption p")?.text()
                ?: block.selectFirst("p")?.text().orEmpty()
            results += SearchResult(
                title = takeComplete(title, MAX_TITLE_CHARS),
                url = url,
                snippet = takeComplete(snippet.trim(), MAX_SNIPPET_CHARS),
            )
        }
        return SearchPage(
            provider = PROVIDER,
            searchUrl = finalUrl,
            results = results,
            limited = reasons.isNotEmpty(),
            limitReasons = reasons.toList(),
            skippedResults = skipped,
        )
    }

    private fun absoluteUrl(value: String, base: String): String? {
        if (value.isBlank() || value.length > PublicWebSearch.MAX_URL_CHARS) return null
        val resolved = base.toHttpUrlOrNull()?.resolve(value) ?: return null
        if (resolved.scheme !in setOf("http", "https")) return null
        if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) return null
        return resolved.toString().takeIf { it.length <= PublicWebSearch.MAX_URL_CHARS }
    }

    private fun validateUrl(finalUrl: String) {
        val host = finalUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.ROOT)
            ?: fail("SEARCH_PARSE_FAILED", "Bing 响应地址无效")
        if (host != "bing.com" && !host.endsWith(".bing.com")) {
            fail("SEARCH_PARSE_FAILED", "搜索响应没有来自预期的搜索站点")
        }
    }

    private fun validate(query: String, maxResults: Int) {
        if (maxResults !in 1..MAX_RESULTS) fail("INVALID_ARGUMENT", "max_results 必须为 1 到 10")
        if (query.isBlank() || query.length > MAX_QUERY_CHARS || '\u0000' in query ||
            !Charsets.UTF_8.newEncoder().canEncode(query)
        ) {
            fail("INVALID_ARGUMENT", "query 必须为 1 到 2000 个字符的有效文本")
        }
    }

    private fun takeComplete(value: String, max: Int): String {
        if (value.length <= max) return value
        var end = max
        if (Character.isHighSurrogate(value[end - 1])) end--
        return value.take(end)
    }

    private fun fail(code: String, message: String): Nothing = throw WebSearchException(code, message)

    private const val BASE = "https://www.bing.com/search"
}
