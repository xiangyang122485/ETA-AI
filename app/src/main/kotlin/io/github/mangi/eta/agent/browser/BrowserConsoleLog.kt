package io.github.mangi.eta.agent.browser

/**
 * 人类调试面板的控制台记录：所有级别都留，比给模型的诊断更全。
 *
 * 与 [BrowserPageDiagnostics] 分开：这里的内容只给用户看，不进入任何工具回包，
 * 所以页面打印的登录过程、用户自己执行的表达式结果都不会被代理读到。
 */
internal class BrowserConsoleLog(private val limit: Int = 200) {
    data class Entry(
        val level: String,
        val message: String,
        val source: String,
        val line: Int,
    )

    private val entries = ArrayDeque<Entry>()

    fun record(level: String, message: String, source: String = "", line: Int = 0): Entry? {
        val text = message.trim().take(MAX_MESSAGE_CHARS)
        if (text.isEmpty()) return null
        val entry = Entry(
            level = level,
            message = text,
            source = source.trim().take(MAX_SOURCE_CHARS),
            line = line,
        )
        synchronized(this) {
            entries.addLast(entry)
            while (entries.size > limit) entries.removeFirst()
        }
        return entry
    }

    fun snapshot(): List<Entry> = synchronized(this) { entries.toList() }

    fun clear() = synchronized(this) { entries.clear() }

    private companion object {
        const val MAX_MESSAGE_CHARS = 1000
        const val MAX_SOURCE_CHARS = 160
    }
}

/**
 * `evaluateJavascript` 的回调是 JSON 编码的结果：字符串带引号、`null` 表示没有值。
 * 控制台要给人看，还原成可读文本；解析不了就原样显示，好过吞掉。
 */
internal fun decodeConsoleResult(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty() || text == "null") return "undefined"
    return runCatching {
        when (val value = org.json.JSONTokener(text).nextValue()) {
            is String -> value
            else -> value.toString()
        }
    }.getOrDefault(text)
}
