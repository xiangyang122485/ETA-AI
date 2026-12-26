package io.github.mangi.eta.agent.mcp

import io.github.mangi.eta.plugin.ConnectorCatalogProviderContribution
import io.github.mangi.eta.plugin.EtapPackageLoader
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** 把 ETAP 连接器目录脚本适配成宿主目录：支持整份替换，失败时由调用方回退内置目录。 */
internal object EtapConnectorCatalogProviderFactory {
    fun contribution(
        id: String,
        name: String,
        script: String,
        execute: (String, String, () -> Boolean) -> String,
    ): ConnectorCatalogProviderContribution = ConnectorCatalogProviderContribution(
        id = id,
        name = name,
        provider = PluginConnectorCatalogProviderImpl(id, name, script, execute),
    )

    private class PluginConnectorCatalogProviderImpl(
        private val id: String,
        private val name: String,
        private val script: String,
        private val execute: (String, String, () -> Boolean) -> String,
    ) : io.github.mangi.eta.plugin.PluginConnectorCatalogProvider {
        override fun load(isCancelled: () -> Boolean): List<io.github.mangi.eta.plugin.ConnectorCatalogContribution> {
            val arguments = JSONObject()
                .put("locale", Locale.getDefault().toLanguageTag())
                .toString()
            val raw = execute(script, arguments, isCancelled).trim()
            val entries: JSONArray = if (raw.startsWith("[")) {
                JSONArray(raw)
            } else {
                val response = JSONObject(raw)
                if (response.has("ok") && response.opt("ok") == false) {
                    throw IllegalStateException(
                        response.optString("message").ifBlank { "CONNECTOR_CATALOG_PROVIDER_FAILED" },
                    )
                }
                response.optJSONArray("entries") ?: error("CONNECTOR_CATALOG_ENTRIES_INVALID")
            }
            val parsed = EtapPackageLoader.parseConnectorCatalogEntries(
                entriesJson = entries,
                maxEntries = EtapPackageLoader.MAX_CONNECTOR_PROVIDER_ENTRIES,
            )
            require(parsed.isNotEmpty()) { "CONNECTOR_CATALOG_EMPTY" }
            return parsed
        }
    }
}
