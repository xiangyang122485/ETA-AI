package io.github.mangi.eta.ui.screens.plugins

import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapNpmPackageReference
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalog
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapRegistryCatalogDocument
import io.github.mangi.eta.plugin.EtapRegistrySource
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Eta 自有插件市场的默认目录与展示元数据。
 *
 * 目录与插件包全部托管在开源仓库，APK 不再内置目录或包副本；打开市场时拉取远程目录并写入本地缓存，
 * 离线时只读取上次同步的缓存目录，安装或更新时按目录声明的 SHA-256 校验远程包。
 */
internal object EtaPluginMarketDefaults {
    const val CATALOG_URL = "https://raw.githubusercontent.com/xiangyang122485/ETA-AI/market/samples/plugins/registry.json"
    val catalogSource = EtapRegistrySource("remote", CATALOG_URL, "Eta")

    data class MarketGuide(
        val category: String,
        val categoryTitle: String,
        val tags: List<String>,
        val highlights: List<String>,
        val tryPrompt: String? = null,
        val setupHint: String = "",
    )

    private val defaultGuide = MarketGuide(
        category = "extension",
        categoryTitle = "扩展",
        tags = listOf("插件"),
        highlights = listOf("安装并启用后，按插件清单声明向宿主贡献能力"),
        setupHint = "安装后到插件管理查看详情，授予所需能力并打开开关。",
    )

    fun categoriesFor(catalog: EtapRegistryCatalog?): List<io.github.mangi.eta.plugin.EtapRegistryCategory> =
        catalog?.categories.orEmpty()

    fun categoryTitle(catalog: EtapRegistryCatalog?, category: String): String {
        if (category.isBlank()) return defaultGuide.categoryTitle
        return catalog?.categories?.firstOrNull { it.id == category || it.title == category }?.title ?: category
    }

    fun guideFor(candidate: EtapRegistryCandidate, catalog: EtapRegistryCatalog? = null): MarketGuide {
        val categoryId = candidate.category.ifBlank { defaultGuide.category }
        val categoryTitle = categoryTitle(catalog, categoryId)
        return MarketGuide(
            category = categoryId,
            categoryTitle = categoryTitle,
            tags = candidate.tags.ifEmpty { defaultGuide.tags },
            highlights = candidate.highlights.ifEmpty { defaultGuide.highlights },
            tryPrompt = candidate.tryPrompt,
            setupHint = candidate.setupHint.ifBlank { defaultGuide.setupHint },
        )
    }

    /** 按插件包名、插件 ID 或展示名在目录中匹配候选，供「远程安装」输入框复用。 */
    fun findCandidate(catalog: EtapRegistryCatalog?, reference: String): EtapRegistryCandidate? {
        val raw = reference.trim()
        if (raw.isEmpty()) return null
        val withoutNpm = raw.removePrefix("npm:").trim()
        val normalized = raw.lowercase().replace(Regex("\\s+"), "-")
        return catalog?.candidates?.firstOrNull { candidate ->
            candidate.pluginId.equals(raw, ignoreCase = true) ||
                candidate.name.equals(raw, ignoreCase = true) ||
                candidate.pluginId.replace('.', '-').equals(normalized, ignoreCase = true) ||
                candidate.name.lowercase().replace(Regex("\\s+"), "-") == normalized ||
                (candidate.effectiveArchiveSource.kind == "npm" && runCatching {
                    val packageName = EtapNpmPackageReference.parse(candidate.effectiveArchiveSource.reference).packageName
                    packageName.equals(raw, ignoreCase = true) ||
                        packageName.equals(withoutNpm, ignoreCase = true) ||
                        packageName.substringAfterLast('/').equals(normalized, ignoreCase = true)
                }.getOrDefault(false))
        }
    }

    fun filterCandidates(
        catalog: EtapRegistryCatalog?,
        query: String,
        category: String,
    ): List<EtapRegistryCandidate> {
        val candidates = catalog?.candidates.orEmpty()
        val needle = query.trim()
        val selectedTitle = catalog?.categories?.firstOrNull { it.id == category || it.title == category }?.title
        return candidates.filter { candidate ->
            if (category != "全部" && candidate.category != category && candidate.category != selectedTitle) {
                return@filter false
            }
            if (needle.isEmpty()) return@filter true
            val guide = guideFor(candidate, catalog)
            (candidate.name.contains(needle, ignoreCase = true) ||
                candidate.pluginId.contains(needle, ignoreCase = true) ||
                candidate.summary.contains(needle, ignoreCase = true) ||
                candidate.tags.any { it.contains(needle, ignoreCase = true) } ||
                guide.categoryTitle.contains(needle, ignoreCase = true))
        }
    }

    /**
     * 从远程目录声明的来源下载插件包并校验 SHA-256（支持 HTTPS 直链与 npm 来源）。
     * 只有摘要一致的包才会被返回，后续还会经过 manifest 与安装前审查。
     */
    suspend fun loadCandidateArchive(
        candidate: EtapRegistryCandidate,
        client: EtapMarketplaceRemoteClient,
    ): ByteArray = withContext(Dispatchers.IO) {
        client.fetchArchive(candidate)
    }

    suspend fun loadRemoteCatalog(
        client: EtapMarketplaceRemoteClient,
        cache: EtapRegistryCatalogCache,
    ): EtapRegistryCatalogDocument = withContext(Dispatchers.IO) {
        var lastFailure: Throwable? = null
        val jsdelivrCatalog = "https://cdn.jsdelivr.net/gh/xiangyang122485/ETA-AI@market/samples/plugins/registry.json"
        // GitHub raw 分支缓存偶尔滞后，带时间参数的地址可强制回源；CDN 作为后备。
        val freshRaw = "$CATALOG_URL?t=${System.currentTimeMillis() / 60_000L}"
        // 刷新永远先走远程，缓存只在界面层作为离线回退；GitHub raw 超过 7 秒就切到更快的 jsDelivr，
        // 避免 raw 卡住拖满 20 秒才回退，也避免本地缓存把刷新“锁死”。
        val candidates = listOf(
            7_000L to freshRaw,
            12_000L to jsdelivrCatalog,
            12_000L to CATALOG_URL,
        )
        val seen = LinkedHashSet<String>()
        for ((timeoutMs, reference) in candidates) {
            if (!seen.add(reference)) continue
            val document = withTimeoutOrNull(timeoutMs) {
                runCatching {
                    client.fetchCatalogDocument(catalogSource, reference)
                }.getOrElse {
                    lastFailure = it
                    null
                }
            }
            if (document == null) continue
            runCatching { cache.write(CATALOG_URL, document) }
            return@withContext document
        }
        throw lastFailure ?: IllegalStateException("REGISTRY_CATALOG_UNAVAILABLE")
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun shortDigest(digest: String): String =
        if (digest.length <= 16) digest else digest.take(8) + "…" + digest.takeLast(8)
}