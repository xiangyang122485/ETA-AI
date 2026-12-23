package io.github.mangi.eta.agent.browser

import org.json.JSONArray
import org.json.JSONObject

/**
 * 页面正文里看不见的加载信号：脚本报错与没有取到的子资源。
 *
 * WebView 回调在主线程写、工具线程读，所以自带锁；容量有上限，换页面时清空。
 * 同一句话反复出现只留一条，避免同一条错误把上限占满。
 */
internal class BrowserPageDiagnostics(
    private val consoleLimit: Int = 8,
    private val failureLimit: Int = 8,
) {
    private val consoleErrors = ArrayDeque<String>()
    private val failedResources = ArrayDeque<String>()

    data class Snapshot(
        val consoleErrors: List<String>,
        val failedResources: List<String>,
    )

    fun recordConsoleError(message: String, source: String, line: Int) {
        val text = message.trim().take(MAX_ENTRY_CHARS)
        if (text.isEmpty()) return
        val location = source.trim().take(MAX_SOURCE_CHARS)
        val entry = if (location.isEmpty()) text else "$text · $location:$line"
        push(consoleErrors, entry, consoleLimit)
    }

    fun recordNetworkFailure(url: String, errorCode: Int) {
        recordFailure(url, "网络错误 $errorCode")
    }

    fun recordHttpFailure(url: String, statusCode: Int) {
        recordFailure(url, "HTTP $statusCode")
    }

    fun snapshot(): Snapshot = synchronized(this) {
        Snapshot(consoleErrors.toList(), failedResources.toList())
    }

    /** 诊断为空也写空数组：模型看到空列表才知道"页面没报错"，而不是字段没给。 */
    fun appendTo(envelope: JSONObject) {
        val current = snapshot()
        envelope
            .put("console_errors", JSONArray(current.consoleErrors))
            .put("failed_resources", JSONArray(current.failedResources))
    }

    fun clear() = synchronized(this) {
        consoleErrors.clear()
        failedResources.clear()
    }

    private fun recordFailure(url: String, detail: String) {
        val target = url.trim()
        if (!target.startsWith("http://", ignoreCase = true) &&
            !target.startsWith("https://", ignoreCase = true)
        ) {
            return
        }
        // 图标取不到与"页面内容没加载出来"不是一回事，不占诊断名额。
        if (target.substringBefore('?').endsWith("/favicon.ico", ignoreCase = true)) return
        val entry = "${target.take(MAX_URL_CHARS)} · $detail"
        push(failedResources, entry, failureLimit)
    }

    private fun push(target: ArrayDeque<String>, entry: String, limit: Int) {
        synchronized(this) {
            if (target.contains(entry)) return
            target.addLast(entry)
            while (target.size > limit) target.removeFirst()
        }
    }

    private companion object {
        const val MAX_ENTRY_CHARS = 300
        const val MAX_SOURCE_CHARS = 120
        const val MAX_URL_CHARS = 220
    }
}
