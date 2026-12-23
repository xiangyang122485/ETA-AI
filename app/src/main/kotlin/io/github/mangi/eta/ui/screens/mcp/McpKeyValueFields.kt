package io.github.mangi.eta.ui.screens.mcp

/** 环境变量或请求头的一行；[key] 是变量名/头名，[value] 是用户要填的值。 */
internal data class McpKeyValueField(
    val key: String,
    val value: String,
)

/**
 * 把 `KEY=VALUE`（stdio 环境变量）与 `Name: Value`（请求头）两种逐行文本，
 * 在逐项表单与整块文本之间来回转。表单只改值，键名保留模板里预置的写法；
 * 新增一项就是追加一行，删掉一项就是去掉一行。
 */
internal object McpKeyValueFields {
    const val ENVIRONMENT_SEPARATOR = '='
    const val HEADER_SEPARATOR = ':'

    fun parseEnvironment(text: String): List<McpKeyValueField> =
        parse(text, ENVIRONMENT_SEPARATOR)

    fun parseHeaders(text: String): List<McpKeyValueField> =
        parse(text, HEADER_SEPARATOR)

    /** 值留空的行照样保留，等用户补；没有名字的行不参与合成，避免生成 `=value` 这种脏行。 */
    fun compose(fields: List<McpKeyValueField>, separator: Char): String {
        val joiner = if (separator == HEADER_SEPARATOR) ": " else "="
        return fields
            .map { it.copy(key = it.key.trim(), value = it.value.trim()) }
            .filter { it.key.isNotEmpty() }
            .joinToString("\n") { "${it.key}$joiner${it.value}" }
    }

    /**
     * 值是否按密码框显示。键名里带 token/secret/password/key 的按凭据对待；
     * 请求头再补上 Authorization、Cookie 这类固定命名。
     */
    fun isSecretKey(key: String, separator: Char): Boolean {
        val name = key.trim().lowercase()
        if (name.isEmpty()) return false
        if (separator == HEADER_SEPARATOR && name in SECRET_HEADER_NAMES) return true
        return SECRET_KEY_MARKERS.any { name.contains(it) }
    }

    private fun parse(text: String, separator: Char): List<McpKeyValueField> =
        text.lineSequence()
            .map { it.trim().trimEnd('\r') }
            .filter { it.isNotEmpty() }
            .map { line ->
                val index = line.indexOf(separator)
                // 还没写分隔符的行先当名字保留，用户接着填值即可，文本不会被吞掉。
                if (index <= 0) {
                    McpKeyValueField(line.trim(), "")
                } else {
                    McpKeyValueField(
                        key = line.substring(0, index).trim(),
                        value = line.substring(index + 1).trim(),
                    )
                }
            }
            .toList()

    private val SECRET_HEADER_NAMES = setOf("authorization", "cookie", "proxy-authorization")
    private val SECRET_KEY_MARKERS = listOf(
        "token",
        "secret",
        "password",
        "passwd",
        "apikey",
        "api_key",
        "api-key",
        "access_key",
        "credential",
    )
}
