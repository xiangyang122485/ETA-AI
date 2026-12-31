package io.github.mangi.eta.ui.screens.mcp

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

/**
 * 网络连接器目录：Eta 的连接器清单从市场分支远程下载并落盘缓存，应用升级无需重新发版。
 * 磁盘缓存优先用于冷启动，网络刷新成功后整份替换；离线时保留上一次成功下载的版本。
 * 内置的静态目录只作为首次启动且没有网络时的兜底。
 */
internal object McpConnectorRemoteCatalog {
    private const val RAW_CATALOG_URL =
        "https://raw.githubusercontent.com/xiangyang122485/ETA-AI/market/samples/mcp/connectors.json"
    private const val CDN_CATALOG_URL =
        "https://cdn.jsdelivr.net/gh/xiangyang122485/ETA-AI@market/samples/mcp/connectors.json"
    private const val CACHE_DIR = "eta-mcp-connector-catalog"
    private const val CACHE_FILE = "connectors.json"

    private fun cacheFile(context: Context): File =
        File(File(context.applicationContext.filesDir, CACHE_DIR), CACHE_FILE)

    /** 冷启动时同步应用磁盘缓存，不阻塞网络；随后在后台刷新远程目录。 */
    fun loadCached(context: Context): Int = runCatching {
        val file = cacheFile(context)
        if (!file.isFile) return 0
        val entries = parse(file.readText())
        McpConnectorCatalog.installRemoteCatalog(entries)
        entries.size
    }.getOrDefault(0)

    /** 拉取远程目录并更新内存与缓存；返回已生效条目数。 */
    suspend fun refresh(context: Context, force: Boolean = true): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val urls = buildList {
                add(RAW_CATALOG_URL + if (force) "?t=${System.currentTimeMillis()}" else "")
                add(CDN_CATALOG_URL)
            }
            var lastFailure: Throwable? = null
            for (url in urls) {
                val attempt = runCatching {
                    val request = Request.Builder()
                        .url(url)
                        .header("Accept", "application/json")
                        .header("User-Agent", "Eta-MCP-Catalog")
                        .build()
                    AgentHttpClient.client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) error("HTTP ${response.code}")
                        val body = response.body?.string().orEmpty()
                        if (body.isBlank()) error("远程目录为空")
                        val entries = parse(body)
                        require(entries.isNotEmpty()) { "远程目录没有条目" }
                        val file = cacheFile(context)
                        file.parentFile?.mkdirs()
                        val tmp = File(file.parentFile, "$CACHE_FILE.tmp")
                        tmp.writeText(body)
                        if (!tmp.renameTo(file)) {
                            file.writeText(body)
                            tmp.delete()
                        }
                        McpConnectorCatalog.installRemoteCatalog(entries)
                        entries.size
                    }
                }
                if (attempt.isSuccess) return@withContext attempt
                lastFailure = attempt.exceptionOrNull()
            }
            throw lastFailure ?: IllegalStateException("无法下载连接器目录")
        }
    }

    /** 先读缓存再尝试联网刷新；失败不抛出，保留现有目录。 */
    suspend fun loadCachedAndRefresh(context: Context) {
        loadCached(context)
        runCatching { refresh(context, force = false) }
    }

    internal fun parse(body: String): List<McpConnectorEntry> {
        val root = JSONObject(body)
        val items = root.optJSONArray("items") ?: error("目录缺少 items")
        val entries = buildList {
            for (index in 0 until items.length()) {
                val item = items.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty()) continue
                val name = item.optString("name").trim()
                if (name.isEmpty()) continue
                add(
                    McpConnectorEntry(
                        id = id,
                        description = item.optString("description"),
                        category = categoryOf(item.optString("category")),
                        auth = authOf(item.optString("auth")),
                        monogram = item.optString("monogram").ifBlank { name.take(1) },
                        color = item.optLong("color", 0xFF5B8DEF).let { if (it == 0L) 0xFF5B8DEF else it },
                        name = name,
                        endpoint = item.optString("endpoint"),
                        keyParam = item.optString("keyParam").ifBlank { "key" },
                        headersTemplate = item.optString("headersTemplate"),
                        command = item.optString("command"),
                        environmentTemplate = item.optString("environmentTemplate"),
                        optionalEnvironmentTemplate = item.optString("optionalEnvironmentTemplate"),
                        cookieLoginUrl = item.optString("cookieLoginUrl"),
                        cookieEnvKey = item.optString("cookieEnvKey"),
                        hint = item.optString("hint"),
                        keywords = item.optJSONArray("keywords")?.let { array ->
                            buildList { for (i in 0 until array.length()) array.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
                        }.orEmpty(),
                        tokenUrl = item.optString("tokenUrl"),
                        tokenLabel = item.optString("tokenLabel"),
                        emailLoginMethods = item.optJSONArray("emailLoginMethods")?.let { array ->
                            buildList {
                                for (i in 0 until array.length()) {
                                    runCatching { EmailLoginMethod.valueOf(array.optString(i)) }.getOrNull()?.let(::add)
                                }
                            }
                        }.orEmpty(),
                        domestic = item.optBoolean("domestic", false),
                        oauthCallbackPath = item.optString("oauthCallbackPath").ifBlank { "/auth/callback" },
                        cloudProviderId = item.optString("cloudProviderId").takeIf { it.isNotBlank() },
                        builtinRouteId = item.optString("builtinRouteId").takeIf { it.isNotBlank() },
                        localAlternativeId = item.optString("localAlternativeId").takeIf { it.isNotBlank() },
                    )
                )
            }
        }
        return entries.distinctBy { it.id }
    }

    private fun categoryOf(raw: String): McpConnectorCategory = runCatching {
        McpConnectorCategory.valueOf(raw.trim().uppercase())
    }.getOrDefault(McpConnectorCategory.LOCAL)

    private fun authOf(raw: String): McpConnectorAuth = runCatching {
        McpConnectorAuth.valueOf(raw.trim().uppercase())
    }.getOrDefault(McpConnectorAuth.CUSTOM)
}
