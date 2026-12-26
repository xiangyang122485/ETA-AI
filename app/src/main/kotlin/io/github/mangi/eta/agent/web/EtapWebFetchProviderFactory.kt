package io.github.mangi.eta.agent.web

import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginException
import io.github.mangi.eta.plugin.PluginWebFetchProvider
import io.github.mangi.eta.plugin.PluginWebFetchRequest
import io.github.mangi.eta.plugin.PluginWebFetchResult
import io.github.mangi.eta.plugin.WebFetchProviderContribution
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject
import java.util.Locale

/**
 * 把外部 ETAP 脚本包成核心 fetch_url 的网页读取服务。
 *
 * 插件返回的正文会再经过宿主长度、URL 与格式校验，然后复用 WebPageContent 的正文规范化与分页；
 * 任一步失败都会包装成 WebSearchException，由 AgentWebTools 回退到已配置的读取链路。
 */
internal object EtapWebFetchProviderFactory {
    private const val MAX_RAW_CHARS = 700_000
    private const val MAX_CONTENT_CHARS = 512_000
    private const val MAX_TITLE_CHARS = 512
    private const val MAX_URL_CHARS = 4_096
    private val CONTROL = Regex("[\\u0000-\\u001F\\u007F]")

    fun contribution(
        id: String,
        name: String,
        ownerId: String,
        script: String,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
    ): WebFetchProviderContribution = WebFetchProviderContribution(
        id = id,
        name = name,
        provider = PluginWebFetchProvider { request, isCancelled ->
            fetch(ownerId, script, execute, request, isCancelled)
        },
    )

    private fun fetch(
        ownerId: String,
        script: String,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
        request: PluginWebFetchRequest,
        isCancelled: () -> Boolean,
    ): PluginWebFetchResult {
        if (isCancelled()) throw WebSearchException("WEB_FETCH_CANCELLED", "插件网页读取已取消")
        val argumentsJson = JSONObject()
            .put("url", request.url)
            .put("maxChars", request.maxChars)
            .put("locale", Locale.getDefault().toLanguageTag())
            .toString()
        val raw = try {
            PluginCrashGuard.run(ownerId) { execute(script, argumentsJson, isCancelled) }
        } catch (failure: WebSearchException) {
            throw failure
        } catch (failure: PluginException) {
            throw WebSearchException(
                failure.code.takeIf { it.matches(Regex("^[A-Z][A-Z0-9_]{1,63}$")) } ?: "WEB_FETCH_PLUGIN_FAILED",
                "插件网页读取失败：${failure.message.orEmpty().take(240)}",
            )
        } catch (failure: Throwable) {
            if (isCancelled()) throw WebSearchException("WEB_FETCH_CANCELLED", "插件网页读取已取消")
            throw WebSearchException("WEB_FETCH_PLUGIN_FAILED", "插件网页读取异常：${failure.message.orEmpty().take(240)}")
        }
        if (isCancelled()) throw WebSearchException("WEB_FETCH_CANCELLED", "插件网页读取已取消")
        if (raw.isBlank()) throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取没有返回内容")
        if (raw.length > MAX_RAW_CHARS) throw WebSearchException("WEB_FETCH_RESPONSE_TOO_LARGE", "插件网页读取结果超过大小限制")
        val root = try {
            JSONObject(raw)
        } catch (_: Exception) {
            throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取返回的不是有效 JSON")
        }
        if (!root.optBoolean("ok", false)) {
            val code = root.optString("code").takeIf { it.matches(Regex("^[A-Z][A-Z0-9_]{1,63}$")) }
                ?: "WEB_FETCH_PLUGIN_FAILED"
            val message = clean(root.optString("message"), 300).ifBlank { "插件网页读取没有返回成功结果" }
            throw WebSearchException(code, message)
        }
        val rawContent = root.opt("content") as? String
            ?: throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取响应缺少 content 字符串")
        if (rawContent.isBlank()) throw WebSearchException("WEB_FETCH_EMPTY_CONTENT", "插件网页读取返回了空正文")
        val format = root.optString("format", "markdown").trim().lowercase(Locale.ROOT).ifEmpty { "markdown" }
        val contentType = when (format) {
            "markdown" -> "text/markdown"
            "text" -> "text/plain"
            "html" -> "text/html"
            else -> throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取返回了不支持的 format：${format.take(32)}")
        }
        val rawFinalUrl = root.optString("url").trim().ifEmpty { request.url }
        if (rawFinalUrl.length > MAX_URL_CHARS) throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取返回的 URL 过长")
        val parsed = rawFinalUrl.toHttpUrlOrNull()
            ?: throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取返回的 URL 无效")
        if (parsed.scheme != "https" && parsed.scheme != "http") {
            throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取只支持 http/https URL")
        }
        if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
            throw WebSearchException("WEB_FETCH_RESPONSE_INVALID", "插件网页读取返回的 URL 不能包含账号密码")
        }
        val content = if (rawContent.length > MAX_CONTENT_CHARS) {
            takeCompleteCharacters(rawContent.replace('\u0000', ' '), MAX_CONTENT_CHARS)
        } else {
            rawContent.replace('\u0000', ' ')
        }
        val truncated = root.optBoolean("truncated", false) || content.length < rawContent.length
        val title = clean(root.optString("title"), MAX_TITLE_CHARS).ifBlank { null }
        return PluginWebFetchResult(
            finalUrl = parsed.toString(),
            title = title,
            content = content,
            contentType = contentType,
            truncated = truncated,
        )
    }

    private fun clean(value: String, maxChars: Int): String =
        value.replace(CONTROL, " ").trim().take(maxChars)
}
