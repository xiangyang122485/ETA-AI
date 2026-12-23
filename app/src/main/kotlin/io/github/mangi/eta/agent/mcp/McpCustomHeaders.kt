package io.github.mangi.eta.agent.mcp

import okhttp3.Request

/**
 * HTTP MCP 服务器的自定义请求头：设置页里逐行写 `Name: Value`。
 *
 * 头名落数据库（详情页要显示配了哪些），头值属于凭据，只进 Keystore 密文。
 * 传输层自己写的头（协议版本、方法、会话、正文类型）不允许覆盖，否则用户一次手滑就会把握手弄坏。
 */
internal object McpCustomHeaders {
    const val MAX_HEADERS = 16
    const val MAX_NAME_CHARS = 64
    const val MAX_VALUE_CHARS = 4_096
    const val MAX_TEXT_CHARS = 32_768

    private val NAME_PATTERN = Regex("[A-Za-z0-9!#$%&'*+.^_`|~-]+")
    private val RESERVED_NAMES = setOf(
        "accept",
        "connection",
        "content-length",
        "content-type",
        "host",
    )

    fun parse(raw: String): Map<String, String> {
        require(raw.length <= MAX_TEXT_CHARS) { "MCP 请求头文本过长" }
        val headers = LinkedHashMap<String, String>()
        raw.lineSequence().forEachIndexed { index, line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val separator = trimmed.indexOf(':')
            require(separator > 0) { "MCP 请求头第 ${index + 1} 行缺少冒号" }
            val name = trimmed.substring(0, separator).trim()
            val value = trimmed.substring(separator + 1).trim()
            require(name.length <= MAX_NAME_CHARS) { "MCP 请求头名过长：$name" }
            require(NAME_PATTERN.matches(name)) { "MCP 请求头名不合法：$name" }
            require(!isReserved(name)) { "MCP 请求头 $name 由客户端管理，不能自定义" }
            require(value.isNotEmpty()) { "MCP 请求头 $name 的值为空" }
            require(value.length <= MAX_VALUE_CHARS) { "MCP 请求头 $name 的值过长" }
            require(!headers.containsKey(name)) { "MCP 请求头 $name 重复" }
            headers[name] = value
            require(headers.size <= MAX_HEADERS) { "MCP 请求头过多，最多 $MAX_HEADERS 条" }
        }
        return headers
    }

    fun toText(headers: Map<String, String>): String =
        headers.entries.joinToString("\n") { (name, value) -> "$name: $value" }

    fun apply(builder: Request.Builder, headers: Map<String, String>) {
        headers.forEach { (name, value) ->
            if (!isReserved(name)) builder.header(name, value)
        }
    }

    private fun isReserved(name: String): Boolean {
        val normalized = name.lowercase()
        return normalized in RESERVED_NAMES || normalized.startsWith("mcp-")
    }
}
