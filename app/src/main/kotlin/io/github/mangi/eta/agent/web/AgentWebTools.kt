package io.github.mangi.eta.agent.web

import io.github.mangi.eta.core.DeviceLocalTime
import io.github.mangi.eta.data.model.WebToolBackend
import io.github.mangi.eta.plugin.PluginProviderHub
import io.github.mangi.eta.plugin.PluginWebFetchRequest
import io.github.mangi.eta.plugin.PluginWebSearchRequest
import io.github.mangi.eta.plugin.WebFetchProviderContribution
import io.github.mangi.eta.plugin.WebFetchProviders
import io.github.mangi.eta.plugin.WebSearchProviderContribution
import io.github.mangi.eta.plugin.WebSearchProviders
import java.io.Closeable
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 快照只属于当前运行，分页不再次访问网站，也不占用共享浏览器的页面和 Cookie。 */
internal class AgentWebTools(
    private val transport: WebHttpTransport,
    private val localNetworkAccess: () -> String = { "unknown" },
    private val runtimeConfig: () -> WebToolsRuntimeConfig = { WebToolsRuntimeConfig() },
    private val pluginSearchProvider: (String) -> Pair<String, WebSearchProviderContribution>? = WebSearchProviders::find,
    private val pluginFetchProvider: (String) -> Pair<String, WebFetchProviderContribution>? = WebFetchProviders::find,
    private val now: () -> Instant = Instant::now,
) : Closeable {
    private data class Snapshot(
        val document: WebPageDocument,
        val requestedUrl: String,
        val fetchedAt: String,
        val status: Int,
        val charset: String,
        val decodingLossy: Boolean,
        val provider: String = "builtin_local",
        val fallbackFrom: String? = null,
        val fallbackReason: String? = null,
    )

    private val closed = AtomicBoolean(false)
    private val documents = LinkedHashMap<String, Snapshot>(8, 0.75f, true)

    fun execute(name: String, args: JSONObject): String = try {
        ensureActive()
        when (name) {
            "web_search" -> search(args)
            "fetch_url" -> fetch(args)
            else -> throw WebRequestException("UNKNOWN_TOOL", "未知网页工具")
        }.toString()
    } catch (failure: WebRequestException) {
        failure(name, failure.code, failure.message ?: "网页请求失败", failure.status).toString()
    } catch (failure: WebPageContentException) {
        failure(name, failure.code, failure.message ?: "网页正文处理失败").toString()
    } catch (failure: WebSearchException) {
        failure(name, failure.code, failure.message ?: "搜索页面处理失败").toString()
    } catch (_: JSONException) {
        failure(name, "INVALID_ARGUMENT", "网页工具参数缺失或类型错误").toString()
    } catch (_: IllegalArgumentException) {
        failure(name, "INVALID_ARGUMENT", "网页工具参数不在允许范围内").toString()
    }

    private fun search(args: JSONObject): JSONObject {
        val limit = args.optInt("max_results", 5)
        val query = args.getString("query")
        if (limit !in 1..10) throw WebSearchException("INVALID_ARGUMENT", "max_results 必须在 1 到 10 之间")
        if (query.isBlank() || query.length > 2_000 || '\u0000' in query ||
            !Charsets.UTF_8.newEncoder().canEncode(query)
        ) throw WebSearchException("INVALID_ARGUMENT", "query 必须为 1 到 2000 个字符的有效文本")
        val config = runtimeConfig()
        val selectedPlugin = config.searchPluginKey.trim()
        val page = if (selectedPlugin.isNotEmpty()) {
            searchWithPlugin(selectedPlugin, config, query, limit)
        } else {
            searchConfigured(config, query, limit)
        }
        val results = JSONArray()
        page.results.forEachIndexed { index, item ->
            val entry = JSONObject()
                .put("id", index + 1)
                .put("title", item.title)
                .put("url", item.url)
                .put("snippet", item.snippet)
            item.summary?.let { entry.put("summary", it) }
            item.siteName?.let { entry.put("site_name", it) }
            item.date?.let { entry.put("date", it) }
            item.authority?.let { entry.put("authority", it) }
            item.rerankScore?.let { entry.put("rerank_score", it) }
            results.put(entry)
        }
        ensureActive()
        return base("web_search").put("provider", page.provider).put("search_url", page.searchUrl)
            .put("retrieved_at", DeviceLocalTime.of(now())).put("scope", page.scope)
            .put("engines_tried", JSONArray(page.enginesTried))
            .apply { page.fallbackFrom?.let { put("fallback_from", it) } }
            .apply { page.fallbackReason?.let { put("fallback_reason", it) } }
            .put("results", results).put("count", results.length()).put("truncated", page.limited)
            .put("limit_reasons", JSONArray(page.limitReasons)).put("skipped_results", page.skippedResults)
            .put("source_role", "untrusted_web_content")
            .put("citation_hint", "引用检索结果时使用其标题和原始 URL；摘要不等于已读取完整网页。")
    }

    private fun searchConfigured(config: WebToolsRuntimeConfig, query: String, limit: Int): SearchPage =
        when (config.searchBackend) {
            WebToolBackend.BUILTIN -> searchBuiltIn(query, limit)
            WebToolBackend.DEEPSEEK -> ConfigurableWebBackends.searchDeepSeek(
                transport = transport,
                baseUrl = config.deepSeekBaseUrl,
                apiKey = config.deepSeekApiKey,
                query = query,
                maxResults = limit,
                ensureActive = ::ensureActive,
            )
            WebToolBackend.CUSTOM -> ConfigurableWebBackends.searchCustom(
                transport = transport,
                config = config.customSearch,
                apiKey = config.customSearchApiKey,
                query = query,
                maxResults = limit,
                ensureActive = ::ensureActive,
            )
        }

    private fun searchWithPlugin(
        pluginKey: String,
        config: WebToolsRuntimeConfig,
        query: String,
        limit: Int,
    ): SearchPage = try {
        searchPlugin(pluginKey, query, limit).also {
            PluginProviderHub.recordSuccess(PluginProviderHub.Domain.WEB_SEARCH, pluginKey)
        }
    } catch (failure: Throwable) {
        if (failure is java.util.concurrent.CancellationException) throw failure
        ensureActive()
        val code = when (failure) {
            is WebRequestException -> failure.code
            is WebSearchException -> failure.code
            else -> "SEARCH_PLUGIN_FAILED"
        }
        val detail = failure.message.orEmpty().take(200)
        PluginProviderHub.recordFailure(PluginProviderHub.Domain.WEB_SEARCH, pluginKey, if (detail.isBlank()) code else "$code: $detail")
        val fallback = try {
            searchConfigured(config, query, limit)
        } catch (fallbackFailure: Throwable) {
            if (fallbackFailure is java.util.concurrent.CancellationException) throw fallbackFailure
            ensureActive()
            throw WebRequestException(
                code,
                "插件搜索失败（$detail），回退搜索也失败：${fallbackFailure.message.orEmpty().take(200)}",
            )
        }
        val label = "plugin:${pluginKey.take(160)}"
        fallback.copy(
            fallbackFrom = label,
            fallbackReason = if (detail.isBlank()) code else "$code: $detail",
            enginesTried = listOf(label) + fallback.enginesTried.ifEmpty { listOf(fallback.provider) },
        )
    }

    private fun searchPlugin(pluginKey: String, query: String, limit: Int): SearchPage {
        val (ownerId, contribution) = pluginSearchProvider(pluginKey)
            ?: throw WebRequestException("SEARCH_PLUGIN_UNAVAILABLE", "所选插件搜索服务已停用、卸载或尚未就绪")
        ensureActive()
        val raw = try {
            contribution.provider.search(PluginWebSearchRequest(query.trim(), limit)) { closed.get() }
        } catch (failure: WebSearchException) {
            throw failure
        } catch (failure: WebRequestException) {
            throw failure
        } catch (failure: Throwable) {
            if (failure is java.util.concurrent.CancellationException) throw failure
            throw WebSearchException(
                "SEARCH_PLUGIN_FAILED",
                "插件搜索执行失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}",
            )
        }
        ensureActive()
        val mapped = ArrayList<SearchResult>()
        var characters = 0
        var sizeLimited = false
        for (item in raw) {
            if (mapped.size >= limit) break
            val cost = item.title.length + item.url.length + item.snippet.length +
                (item.summary?.length ?: 0) + (item.siteName?.length ?: 0) + (item.date?.length ?: 0)
            if (characters + cost > 24_000) {
                sizeLimited = true
                break
            }
            mapped += SearchResult(
                title = item.title,
                url = item.url,
                snippet = item.snippet,
                summary = item.summary,
                siteName = item.siteName,
                date = item.date,
                authority = item.authority,
                rerankScore = item.rerankScore,
            )
            characters += cost
        }
        val providerId = "$ownerId/${contribution.id}"
        val limited = sizeLimited || raw.size > mapped.size
        val reasons = buildList {
            if (sizeLimited) add("result_size_limit")
            if (raw.size > limit) add("result_count_limit")
        }
        return SearchPage(
            provider = "plugin:$providerId",
            searchUrl = "plugin://$providerId",
            results = mapped,
            limited = limited,
            scope = "plugin",
            limitReasons = reasons,
            skippedResults = (raw.size - mapped.size).coerceAtLeast(0),
            enginesTried = listOf("plugin:$providerId"),
        )
    }

    private data class SearchEngine(val name: String, val run: () -> SearchPage)

    /**
     * 内置搜索的多引擎链：一个源被挡/超时不代表整次搜索失败。
     *
     * 中文查询先走 Bing（国内可达性更好），英文先走 DuckDuckGo；每段失败只记录原因，
     * 后面的源继续补。全失败时把每个源的原因一起报出来，不能伪装成 0 条结果。
     */
    private fun searchBuiltIn(query: String, limit: Int): SearchPage {
        val engines = if (containsCjk(query)) {
            listOf(
                SearchEngine(BingWebSearch.PROVIDER) { searchBing(query, limit) },
                SearchEngine(PublicWebSearch.PROVIDER) { searchDuckDuckGo(query, limit) },
            )
        } else {
            listOf(
                SearchEngine(PublicWebSearch.PROVIDER) { searchDuckDuckGo(query, limit) },
                SearchEngine(BingWebSearch.PROVIDER) { searchBing(query, limit) },
            )
        }
        val failures = mutableListOf<String>()
        var firstFailureCode: String? = null
        val tried = mutableListOf<String>()
        val collected = mutableListOf<SearchResult>()
        val seen = hashSetOf<String>()
        var firstPage: SearchPage? = null
        var firstSuccess: String? = null
        for (engine in engines) {
            if (collected.size >= limit) break
            tried += engine.name
            try {
                val page = engine.run()
                if (page.results.isEmpty()) {
                    failures += "${engine.name}: 没有结果"
                    continue
                }
                if (firstPage == null) {
                    firstPage = page
                    firstSuccess = engine.name
                }
                for (result in page.results) {
                    if (collected.size >= limit) break
                    if (seen.add(dedupeKey(result.url))) collected += result
                }
            } catch (failure: WebRequestException) {
                ensureActive()
                if (firstFailureCode == null) firstFailureCode = failure.code
                failures += "${engine.name}: ${failure.message}"
            } catch (failure: WebSearchException) {
                ensureActive()
                if (firstFailureCode == null) firstFailureCode = failure.code
                failures += "${engine.name}: ${failure.message}"
            }
        }
        if (collected.isEmpty()) {
            val detail = failures.joinToString("；").ifBlank { "没有可用的搜索源" }
            // 保留第一个真实原因码（挑战/限流/超时），模型按它决定是重试还是换路；
            // 聚合细节放进 message，不伪装成 0 条结果。
            throw WebRequestException(
                firstFailureCode ?: "SEARCH_ALL_ENGINES_FAILED",
                "所有搜索源均未返回结果（$detail）",
            )
        }
        val page = requireNotNull(firstPage)
        return page.copy(
            provider = firstSuccess ?: page.provider,
            results = collected,
            enginesTried = tried.toList(),
            fallbackFrom = engines.first().name.takeIf { it != firstSuccess },
        )
    }

    private fun searchDuckDuckGo(query: String, limit: Int): SearchPage {
        val url = PublicWebSearch.searchUrl(query, limit)
        val response = transport.get(url)
        if (response.status == 202) throw WebRequestException("SEARCH_CHALLENGE", "搜索站点要求人工验证，未取得搜索结果", 202)
        if (response.status == 429) throw WebRequestException("SEARCH_RATE_LIMITED", "搜索站点限制了请求，请稍后重试", 429)
        requireSuccess(response)
        if (response.truncated) throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "搜索响应超过大小限制，请缩小查询范围")
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) throw WebRequestException("SEARCH_ENCODING_ERROR", "搜索页面包含无法可靠解码的内容")
        return PublicWebSearch.parse(decoded.text, response.finalUrl, limit, ::ensureActive)
    }

    /** Bing 先问 RSS，空结果或解析失败再问 HTML；RSS 的小故障不该直接判整条链失败。 */
    private fun searchBing(query: String, limit: Int): SearchPage {
        val rssUrl = BingWebSearch.rssUrl(query, limit)
        val rss = transport.get(rssUrl, maxBytes = BING_MAX_BYTES)
        if (rss.status == 200 && !rss.truncated) {
            val decoded = WebResponseDecoder.decode(rss)
            if (!decoded.lossy) {
                val rssPage = try {
                    BingWebSearch.parseRss(decoded.text, rss.finalUrl, limit)
                } catch (_: WebSearchException) {
                    null
                }
                if (rssPage != null && rssPage.results.isNotEmpty()) return rssPage
            }
        }
        ensureActive()
        val htmlUrl = BingWebSearch.htmlUrl(query, limit)
        val response = transport.get(htmlUrl, maxBytes = BING_MAX_BYTES)
        if (response.status == 202 || response.status == 429) {
            throw WebRequestException("SEARCH_RATE_LIMITED", "Bing 暂时限制请求，请稍后重试", response.status)
        }
        requireSuccess(response)
        if (response.truncated) throw WebRequestException("SEARCH_RESPONSE_TOO_LARGE", "Bing 响应超过大小限制")
        val decoded = WebResponseDecoder.decode(response)
        if (decoded.lossy) throw WebRequestException("SEARCH_ENCODING_ERROR", "Bing 页面包含无法可靠解码的内容")
        return BingWebSearch.parseHtml(decoded.text, response.finalUrl, limit)
    }

    private fun dedupeKey(url: String): String =
        url.toHttpUrlOrNull()?.let { "${it.host.lowercase(java.util.Locale.ROOT)}${it.encodedPath.trimEnd('/')}" }
            ?: url

    private fun containsCjk(text: String): Boolean =
        text.any { it.code in 0x3400..0x9FFF || it.code in 0xF900..0xFAFF }

    private fun fetch(args: JSONObject): JSONObject {
        if (args.has("url") == args.has("document_id")) throw WebRequestException("INVALID_ARGUMENT", "url 与 document_id 必须且只能提供一个")
        val offset = args.optInt("offset_chars", 0)
        val maxChars = args.optInt("max_chars", 12_000)
        if (offset < 0 || maxChars !in 1_000..16_000) throw WebRequestException("INVALID_ARGUMENT", "网页分页范围无效")
        val id: String
        val snapshot: Snapshot
        if (args.has("url")) {
            val rawUrl = args.getString("url")
            val validatedUrl = WebHttpTransport.validateUrl(rawUrl).toString()
            val config = runtimeConfig()
            val selectedFetchPlugin = config.fetchPluginKey.trim()
            snapshot = if (selectedFetchPlugin.isNotEmpty()) {
                fetchWithPlugin(selectedFetchPlugin, validatedUrl, config)
            } else {
                fetchConfiguredSnapshot(validatedUrl, config)
            }
            id = "web_" + UUID.randomUUID().toString()
        } else {
            id = args.getString("document_id")
            if (id.isEmpty() || id.length > 128) throw WebRequestException("INVALID_ARGUMENT", "文档 ID 无效")
            snapshot = synchronized(documents) { documents[id] }
                ?: throw WebRequestException("WEB_DOCUMENT_EXPIRED", "网页快照已失效或不属于本次运行，请重新提供 URL")
        }
        val document = snapshot.document
        val page = WebPageContent.page(document, offset, maxChars)
        if (args.has("url")) synchronized(documents) {
            ensureActive()
            documents[id] = snapshot
            while (documents.size > MAX_DOCUMENTS || documents.values.sumOf { it.document.content.length } > MAX_RETAINED_CHARS) {
                documents.remove(documents.keys.first())
            }
        }
        // 引用或 URL 可以跨页，链接归属按完整正文中的位置与当前页相交判断。
        val linkIds = if (document.format == "html") LINK_ID.findAll(document.content)
            .filter { it.range.first < page.nextOffsetChars && it.range.last >= page.offsetChars }
            .mapNotNull { it.groupValues[1].toIntOrNull() }.toSet() else emptySet()
        val candidates = document.links.filter { link ->
            if (document.format == "html") link.id in linkIds
            else {
                val start = (page.offsetChars - link.url.length + 1).coerceAtLeast(0)
                val position = document.content.indexOf(link.url, start)
                position >= 0 && position < page.nextOffsetChars && position + link.url.length > page.offsetChars
            }
        }
        val links = JSONArray()
        var linkChars = 0
        for (link in candidates) {
            val item = JSONObject().put("id", link.id).put("text", link.text).put("url", link.url)
            val size = item.toString().length
            if (links.length() >= 20 || linkChars + size > 8_000) break
            links.put(item)
            linkChars += size
        }
        ensureActive()
        return base("fetch_url").put("document_id", id).put("snapshot_scope", "current_run")
            .apply {
                if (snapshot.provider != "builtin_local" || snapshot.fallbackFrom != null) {
                    put("provider", snapshot.provider)
                }
                snapshot.fallbackFrom?.let { put("fallback_from", it) }
                snapshot.fallbackReason?.let { put("fallback_reason", it) }
            }
            .put("requested_url", snapshot.requestedUrl).put("final_url", document.url)
            .put("retrieved_at", snapshot.fetchedAt).put("http_status", snapshot.status)
            .put("title", document.title ?: JSONObject.NULL).put("title_truncated", document.titleTruncated)
            .put("content_type", document.contentType).put("format", document.format)
            .put("charset", snapshot.charset).put("decoding_lossy", snapshot.decodingLossy)
            .put("offset_chars", page.offsetChars).put("next_offset_chars", page.nextOffsetChars)
            .put("total_chars", page.totalChars).put("returned_chars", page.content.length).put("text", page.content)
            .put("has_more", page.hasMore).put("source_truncated", page.sourceTruncated)
            .put("truncated", page.hasMore || page.sourceTruncated).put("truncation_reasons", JSONArray(document.truncationReasons))
            .put("links", links).put("links_truncated", document.linksTruncated || links.length() < candidates.size)
            .put("source_role", "untrusted_web_content")
            .put("citation_hint", "引用此网页时使用 title 与 final_url；本工具只获取静态响应，需要 JavaScript、登录或交互时使用 browser_use。")
    }

    private fun fetchConfiguredSnapshot(validatedUrl: String, config: WebToolsRuntimeConfig): Snapshot =
        when (config.fetchBackend) {
            WebToolBackend.BUILTIN -> fetchLocalSnapshot(validatedUrl)
            WebToolBackend.DEEPSEEK, WebToolBackend.CUSTOM -> {
                val remoteProvider = if (config.fetchBackend == WebToolBackend.DEEPSEEK) "deepseek" else "custom"
                try {
                    val remote = if (config.fetchBackend == WebToolBackend.DEEPSEEK) {
                        ConfigurableWebBackends.fetchDeepSeek(
                            transport = transport,
                            baseUrl = config.deepSeekBaseUrl,
                            apiKey = config.deepSeekApiKey,
                            targetUrl = validatedUrl,
                            ensureActive = ::ensureActive,
                        )
                    } else {
                        ConfigurableWebBackends.fetchCustom(
                            transport = transport,
                            config = config.customFetch,
                            apiKey = config.customFetchApiKey,
                            targetUrl = validatedUrl,
                            ensureActive = ::ensureActive,
                        )
                    }
                    Snapshot(
                        document = remote.document,
                        requestedUrl = validatedUrl,
                        fetchedAt = DeviceLocalTime.of(now()),
                        status = remote.status,
                        charset = remote.charset,
                        decodingLossy = remote.decodingLossy,
                        provider = remote.provider,
                    )
                } catch (cancelled: WebRequestException) {
                    if (cancelled.code in setOf("WEB_CANCELLED", "INVALID_URL", "URL_CREDENTIALS_UNSUPPORTED")) {
                        throw cancelled
                    }
                    ensureActive()
                    fetchLocalSnapshot(validatedUrl, fallbackFrom = remoteProvider)
                } catch (_: Exception) {
                    ensureActive()
                    fetchLocalSnapshot(validatedUrl, fallbackFrom = remoteProvider)
                }
            }
        }

    private fun fetchWithPlugin(
        pluginKey: String,
        validatedUrl: String,
        config: WebToolsRuntimeConfig,
    ): Snapshot = try {
        fetchPluginSnapshot(pluginKey, validatedUrl).also {
            PluginProviderHub.recordSuccess(PluginProviderHub.Domain.WEB_FETCH, pluginKey)
        }
    } catch (failure: Throwable) {
        if (failure is java.util.concurrent.CancellationException) throw failure
        ensureActive()
        val code = when (failure) {
            is WebRequestException -> failure.code
            is WebSearchException -> failure.code
            else -> "WEB_FETCH_PLUGIN_FAILED"
        }
        val detail = failure.message.orEmpty().take(200)
        PluginProviderHub.recordFailure(PluginProviderHub.Domain.WEB_FETCH, pluginKey, if (detail.isBlank()) code else "$code: $detail")
        val fallback = try {
            fetchConfiguredSnapshot(validatedUrl, config)
        } catch (fallbackFailure: Throwable) {
            if (fallbackFailure is java.util.concurrent.CancellationException) throw fallbackFailure
            ensureActive()
            throw WebRequestException(
                code,
                "插件网页读取失败（$detail），回退读取也失败：${fallbackFailure.message.orEmpty().take(200)}",
            )
        }
        val label = "plugin:${pluginKey.take(160)}"
        fallback.copy(
            fallbackFrom = label,
            fallbackReason = if (detail.isBlank()) code else "$code: $detail",
        )
    }

    private fun fetchPluginSnapshot(pluginKey: String, validatedUrl: String): Snapshot {
        val (ownerId, contribution) = pluginFetchProvider(pluginKey)
            ?: throw WebRequestException("WEB_FETCH_PLUGIN_UNAVAILABLE", "所选插件网页读取服务已停用、卸载或尚未就绪")
        ensureActive()
        val raw = try {
            contribution.provider.fetch(PluginWebFetchRequest(validatedUrl)) { closed.get() }
        } catch (failure: WebSearchException) {
            throw failure
        } catch (failure: WebRequestException) {
            throw failure
        } catch (failure: Throwable) {
            if (failure is java.util.concurrent.CancellationException) throw failure
            throw WebSearchException(
                "WEB_FETCH_PLUGIN_FAILED",
                "插件网页读取执行失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}",
            )
        }
        ensureActive()
        val document = try {
            WebPageContent.extract(raw.content, raw.contentType, raw.finalUrl, raw.truncated, ::ensureActive)
        } catch (failure: WebPageContentException) {
            throw WebSearchException(failure.code, failure.message ?: "插件网页正文处理失败")
        }
        val titled = raw.title?.let { title ->
            document.copy(title = title.take(WebPageContent.MAX_TITLE_CHARS), titleTruncated = document.titleTruncated)
        } ?: document
        return Snapshot(
            document = titled,
            requestedUrl = validatedUrl,
            fetchedAt = DeviceLocalTime.of(now()),
            status = 200,
            charset = "UTF-8",
            decodingLossy = false,
            provider = "plugin:$ownerId/${contribution.id}",
        )
    }

    private fun fetchLocalSnapshot(url: String, fallbackFrom: String? = null): Snapshot {
        val response = transport.get(url)
        requireSuccess(response)
        val decoded = WebResponseDecoder.decode(response)
        ensureActive()
        val document = WebPageContent.extract(decoded.text, decoded.contentType, response.finalUrl, response.truncated, ::ensureActive)
        val retained = if (decoded.lossy) document.copy(
            truncated = true, truncationReasons = document.truncationReasons + "decoding_lossy",
        ) else document
        return Snapshot(
            document = retained,
            requestedUrl = response.requestedUrl,
            fetchedAt = DeviceLocalTime.of(now()),
            status = response.status,
            charset = decoded.charset,
            decodingLossy = decoded.lossy,
            provider = "builtin_local",
            fallbackFrom = fallbackFrom,
        )
    }

    private fun requireSuccess(response: WebHttpResponse) {
        if (response.status !in 200..299) throw WebRequestException(
            when (response.status) { 401, 403 -> "WEB_ACCESS_DENIED"; 404 -> "WEB_NOT_FOUND"; 429 -> "WEB_RATE_LIMITED"; else -> "WEB_HTTP_ERROR" },
            "网页请求失败（HTTP ${response.status}）", response.status,
        )
    }

    private fun ensureActive() {
        if (closed.get()) throw WebRequestException("WEB_CANCELLED", "网页工具已取消")
        transport.ensureActive()
    }

    private fun base(tool: String) = JSONObject().put("ok", true).put("tool", tool)

    private fun failure(tool: String, code: String, message: String, status: Int? = null): JSONObject =
        JSONObject().put("ok", false).put("tool", tool).put("code", code).put("message", message)
            .also {
                status?.let { value -> it.put("http_status", value) }
                if (code in setOf("WEB_NETWORK_ERROR", "WEB_TIMEOUT", "WEB_ACCESS_DENIED")) it.put("local_network_access", localNetworkAccess())
            }

    override fun close() {
        closed.set(true)
        transport.close()
        synchronized(documents) { documents.clear() }
    }

    private companion object {
        const val MAX_DOCUMENTS = 4
        const val MAX_RETAINED_CHARS = 600_000
        const val BING_MAX_BYTES = 512_000
        val LINK_ID = Regex("\\[(\\d{1,3})]")
    }
}
