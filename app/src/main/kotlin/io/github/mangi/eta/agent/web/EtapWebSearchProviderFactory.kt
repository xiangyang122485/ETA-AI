package io.github.mangi.eta.agent.web

import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginException
import io.github.mangi.eta.plugin.PluginWebSearchProvider
import io.github.mangi.eta.plugin.PluginWebSearchRequest
import io.github.mangi.eta.plugin.PluginWebSearchResult
import io.github.mangi.eta.plugin.WebSearchProviderContribution
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.Locale

/**
 * 把外部 ETAP 脚本包成核心 web_search 的搜索服务。
 *
 * 只信任脚本返回的字段，所有长度、数量和 URL 都由宿主再校验一遍；
 * 脚本异常会包装成搜索错误，交给 AgentWebTools 回退到内置搜索。
 */
internal object EtapWebSearchProviderFactory {
    private const val MAX_RAW_CHARS = 512_000
    private const val MAX_RETURNED_RESULTS = 16
    private const val MAX_TITLE_CHARS = 512
    private const val MAX_SNIPPET_CHARS = 1_200
    private const val MAX_SUMMARY_CHARS = 600
    private const val MAX_SITE_CHARS = 128
    private const val MAX_DATE_CHARS = 64
    private const val MAX_URL_CHARS = 4_096
    private val CONTROL = Regex("[\\u0000-\\u001F\\u007F]")

    fun contribution(
        id: String,
        name: String,
        ownerId: String,
        script: String,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
    ): WebSearchProviderContribution = WebSearchProviderContribution(
        id = id,
        name = name,
        provider = PluginWebSearchProvider { request, isCancelled ->
            search(ownerId, script, execute, request, isCancelled)
        },
    )

    private fun search(
        ownerId: String,
        script: String,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
        request: PluginWebSearchRequest,
        isCancelled: () -> Boolean,
    ): List<PluginWebSearchResult> {
        if (isCancelled()) throw WebSearchException("SEARCH_PLUGIN_CANCELLED", "插件搜索已取消")
        val argumentsJson = JSONObject()
            .put("query", request.query)
            .put("maxResults", request.maxResults)
            .put("locale", Locale.getDefault().toLanguageTag())
            .toString()
        val raw = try {
            PluginCrashGuard.run(ownerId) { execute(script, argumentsJson, isCancelled) }
        } catch (failure: WebSearchException) {
            throw failure
        } catch (failure: PluginException) {
            throw WebSearchException(
                failure.code.takeIf { it.matches(Regex("^[A-Z][A-Z0-9_]{1,63}$")) } ?: "SEARCH_PLUGIN_FAILED",
                "插件搜索失败：${failure.message.orEmpty().take(240)}",
            )
        } catch (failure: Throwable) {
            if (isCancelled()) throw WebSearchException("SEARCH_PLUGIN_CANCELLED", "插件搜索已取消")
            throw WebSearchException("SEARCH_PLUGIN_FAILED", "插件搜索异常：${failure.message.orEmpty().take(240)}")
        }
        if (isCancelled()) throw WebSearchException("SEARCH_PLUGIN_CANCELLED", "插件搜索已取消")
        if (raw.isBlank()) throw WebSearchException("SEARCH_PLUGIN_RESPONSE_INVALID", "插件搜索没有返回内容")
        if (raw.length > MAX_RAW_CHARS) throw WebSearchException("SEARCH_PLUGIN_RESPONSE_TOO_LARGE", "插件搜索结果超过大小限制")
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw WebSearchException("SEARCH_PLUGIN_RESPONSE_INVALID", "插件搜索返回的不是有效 JSON")
        }
        if (!root.optBoolean("ok", false)) {
            val code = root.optString("code").takeIf { it.matches(Regex("^[A-Z][A-Z0-9_]{1,63}$")) }
                ?: "SEARCH_PLUGIN_FAILED"
            val message = clean(root.optString("message"), 300).ifBlank { "插件搜索没有返回成功结果" }
            throw WebSearchException(code, message)
        }
        val array = root.optJSONArray("results")
            ?: throw WebSearchException("SEARCH_PLUGIN_RESPONSE_INVALID", "插件搜索响应缺少 results 数组")
        val results = ArrayList<PluginWebSearchResult>()
        for (index in 0 until minOf(array.length(), MAX_RETURNED_RESULTS)) {
            val item = array.opt(index) as? JSONObject ?: continue
            val title = clean(item.optString("title"), MAX_TITLE_CHARS)
            val url = item.optString("url").trim()
            val snippet = clean(item.optString("snippet"), MAX_SNIPPET_CHARS)
            if (title.isBlank() || url.isBlank()) continue
            val parsed = url.takeIf { it.length <= MAX_URL_CHARS }?.toHttpUrlOrNull() ?: continue
            if (parsed.scheme != "https" && parsed.scheme != "http") continue
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) continue
            val summary = clean(item.optString("summary"), MAX_SUMMARY_CHARS).ifBlank { null }
            val siteName = clean(item.optString("site_name"), MAX_SITE_CHARS).ifBlank { null }
            val date = clean(item.optString("date"), MAX_DATE_CHARS).ifBlank { null }
            val authority = (item.opt("authority") as? Number)?.toInt()?.coerceIn(0, 100)
            val rerank = (item.opt("rerank_score") as? Number)?.toDouble()?.takeIf { it.isFinite() }
            results += PluginWebSearchResult(
                title = title,
                url = parsed.toString(),
                snippet = snippet,
                summary = summary,
                siteName = siteName,
                date = date,
                authority = authority,
                rerankScore = rerank,
            )
        }
        return results
    }

    private fun clean(value: String, maxChars: Int): String =
        value.replace(CONTROL, " ").trim().take(maxChars)
}