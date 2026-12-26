package io.github.mangi.eta.agent.memory

import io.github.mangi.eta.plugin.MemoryProviderContribution
import io.github.mangi.eta.plugin.PluginMemoryProvider
import java.util.Locale
import org.json.JSONObject

/** Host-owned adapter of an ETAP memory provider script. */
internal object EtapMemoryProviderFactory {
    private const val MAX_RESULT_CHARS = 500_000

    class MemoryProviderFailure(message: String) : Exception(message)

    fun contribution(
        id: String,
        name: String,
        script: String,
        execute: (script: String, argumentsJson: String, isCancelled: () -> Boolean) -> String,
    ): MemoryProviderContribution {
        require(script.isNotBlank()) { "ETAP_MEMORY_SCRIPT_EMPTY" }
        return MemoryProviderContribution(
            id = id,
            name = name,
            provider = PluginMemoryProvider { action, argumentsJson, isCancelled ->
                call(script, action, argumentsJson, execute, isCancelled)
            },
        )
    }

    private fun call(
        script: String,
        action: String,
        argumentsJson: String,
        execute: (String, String, () -> Boolean) -> String,
        isCancelled: () -> Boolean,
    ): String {
        val arguments = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw MemoryProviderFailure("记忆工具参数不是合法 JSON")
        }
        val payload = JSONObject()
            .put("action", action)
            .put("arguments", arguments)
            .put("locale", Locale.getDefault().toLanguageTag())
        val raw = execute(script, payload.toString(), isCancelled)
        val response = runCatching { JSONObject(raw) }.getOrElse {
            throw MemoryProviderFailure("插件记忆服务返回了无法解析的数据")
        }
        if (!response.optBoolean("ok", false)) {
            val message = response.optString("message").trim().take(240)
            throw MemoryProviderFailure(message.ifBlank { "插件记忆服务执行失败" })
        }
        val result: JSONObject = when (val item = response.opt("result")) {
            is JSONObject -> item
            is String -> runCatching { JSONObject(item) }.getOrNull()
            else -> null
        } ?: throw MemoryProviderFailure("插件记忆服务返回缺少 result 对象")
        val serialized = result.toString()
        if (serialized.length > MAX_RESULT_CHARS) {
            throw MemoryProviderFailure("插件记忆服务返回结果过大")
        }
        return serialized
    }
}
