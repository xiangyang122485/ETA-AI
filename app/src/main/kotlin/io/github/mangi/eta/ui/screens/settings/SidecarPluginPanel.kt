package io.github.mangi.eta.ui.screens.settings

import org.json.JSONArray
import org.json.JSONObject

/** 侧车插件面板的数据解析：只读取 `plugins.list` / `plugins.reload` 的公开结构，不持有运行时引用。 */
internal object SidecarPluginPanel {
    const val OWNER_ID = "io.github.mangi.eta.sidecar.settings"

    data class PluginSummary(
        val id: String,
        val ownerId: String?,
        val name: String,
        val version: String,
        val state: String,
        val error: String?,
        val compat: String,
        val tools: List<String>,
        val methods: List<String>,
        val promptSections: List<String>,
        val configKeys: List<String>,
        val calls: Int,
        val failures: Int,
        val timeouts: Int,
        val lastDurationMs: Long,
        val lastError: String?,
    ) {
        val loaded: Boolean get() = state == "loaded" || state == "ready" || state == "active"
    }

    fun parse(rawJson: String): List<PluginSummary> {
        val root = runCatching { JSONObject(rawJson.trim()) }.getOrNull() ?: return emptyList()
        val payload = root.optJSONObject("result") ?: root
        val plugins = payload.optJSONArray("plugins") ?: return emptyList()
        val result = ArrayList<PluginSummary>()
        for (index in 0 until plugins.length()) {
            val item = plugins.optJSONObject(index) ?: continue
            val id = item.optString("id").trim()
            if (id.isEmpty()) continue
            val stats = item.optJSONObject("stats")
            result += PluginSummary(
                id = id,
                ownerId = item.optString("owner").trim().takeIf { it.isNotEmpty() && it != "null" },
                name = item.optString("name").trim().ifEmpty { id },
                version = item.optString("version").trim().ifEmpty { "1.0.0" },
                state = item.optString("state").trim().ifEmpty { "unknown" },
                error = item.optString("error").orEmpty().takeIf { it.isNotBlank() && it != "null" },
                compat = item.optString("compat").trim().ifEmpty { "eta" },
                tools = stringList(item.optJSONArray("tools")),
                methods = stringList(item.optJSONArray("methods")),
                promptSections = promptSectionNames(item.optJSONArray("promptSections")),
                configKeys = stringList(item.optJSONArray("configKeys")),
                calls = stats?.optInt("calls", 0) ?: 0,
                failures = stats?.optInt("failures", 0) ?: 0,
                timeouts = stats?.optInt("timeouts", 0) ?: 0,
                lastDurationMs = stats?.optLong("lastDurationMs", 0L) ?: 0L,
                lastError = stats?.optString("lastError").orEmpty().takeIf { it.isNotBlank() && it != "null" },
            )
        }
        return result
    }

    private fun promptSectionNames(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = item.optString("name").trim().ifEmpty { "section" }
            result += name
        }
        return result
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val value = array.optString(index).trim()
            if (value.isNotEmpty()) result += value
        }
        return result
    }
}