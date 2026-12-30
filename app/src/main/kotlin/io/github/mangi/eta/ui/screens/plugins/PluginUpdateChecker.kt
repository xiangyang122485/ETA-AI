package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.plugin.DshGoCommunitySource
import io.github.mangi.eta.plugin.DshGoMarketClient
import io.github.mangi.eta.plugin.DshGoMarketEntry
import io.github.mangi.eta.plugin.DshGoMarketInstaller
import io.github.mangi.eta.plugin.DshGoSemver
import io.github.mangi.eta.plugin.DshPackageCompat
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapSourceProvenance
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal sealed interface PluginUpdateTarget {
    data class Dsh(val entry: DshGoMarketEntry) : PluginUpdateTarget
    data class Eta(val candidate: EtapRegistryCandidate) : PluginUpdateTarget
}

internal data class PluginUpdateInfo(
    val pluginId: String,
    val currentVersion: String,
    val latestVersion: String,
    val sourceTitle: String,
    val target: PluginUpdateTarget,
)

/**
 * 版本化插件更新检查：按已安装插件的 id 对照 Eta 官方目录（内置 + 远程）、
 * DSH Go 官方索引、社区目录及所有已添加的索引源，取高于当前版本的候选。
 */
internal object PluginUpdateChecker {
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cached: Map<String, PluginUpdateInfo>? = null

    fun invalidate() {
        cachedAt = 0L
        cached = null
    }

    suspend fun check(
        context: Context,
        manifests: List<PluginManifest>,
        force: Boolean = false,
    ): Map<String, PluginUpdateInfo> = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val snapshot = cached
        if (!force && snapshot != null && now - cachedAt < CACHE_TTL_MS) return@withContext snapshot
        val installed = manifests.associateBy { it.id }
        if (installed.isEmpty()) {
            cached = emptyMap()
            cachedAt = now
            return@withContext emptyMap()
        }
        val result = LinkedHashMap<String, PluginUpdateInfo>()
        fun consider(pluginId: String, latestVersion: String, sourceTitle: String, target: PluginUpdateTarget) {
            val current = installed[pluginId]?.version ?: return
            if (DshGoSemver.compare(latestVersion, current) <= 0) return
            val existing = result[pluginId]
            if (existing == null || DshGoSemver.compare(latestVersion, existing.latestVersion) > 0) {
                result[pluginId] = PluginUpdateInfo(pluginId, current, latestVersion, sourceTitle, target)
            }
        }

        val http = AgentHttpClient.client
        val remote = EtapMarketplaceRemoteClient(http)
        val etaCatalogs = buildList {
            runCatching { EtaPluginMarketDefaults.loadBundledCatalog(context) }.getOrNull()?.let(::add)
            runCatching {
                EtaPluginMarketDefaults.loadRemoteCatalog(
                    remote,
                    EtapRegistryCatalogCache(File(context.filesDir, "plugins/registry-cache")),
                ).catalog
            }.getOrNull()?.let(::add)
        }
        for (catalog in etaCatalogs) {
            for (candidate in catalog.candidates) {
                consider(candidate.pluginId, candidate.version, "Eta 插件市场", PluginUpdateTarget.Eta(candidate))
            }
        }

        val dshClient = DshGoMarketClient(http, File(context.filesDir, "dsh-go-market-cache"))
        fun considerDshCatalog(catalog: io.github.mangi.eta.plugin.DshGoMarketCatalog?, fallbackTitle: String) {
            if (catalog == null) return
            val title = catalog.title.resolve("zh").ifBlank { fallbackTitle }
            for (entry in catalog.entries) {
                val pluginId = DshPackageCompat.pluginIdForPackageName(entry.name)
                consider(pluginId, entry.latest.version, title, PluginUpdateTarget.Dsh(entry))
            }
        }
        // 逐个索引检查，避免同时把多个大型社区目录常驻内存。
        considerDshCatalog(
            runCatching { dshClient.loadOfficial(refresh = false) }.getOrNull(),
            "DSH Go 市场",
        )
        considerDshCatalog(
            runCatching { dshClient.loadCommunity(DshGoCommunitySource.DSH_MARKET_PRO, refresh = false) }.getOrNull(),
            "DSH Market Pro",
        )
        considerDshCatalog(
            runCatching { dshClient.loadCommunity(DshGoCommunitySource.DSHFIND, refresh = false) }.getOrNull(),
            "DSHFind",
        )
        for (custom in readCustomSources(context)) {
            val source = DshGoCommunitySource(custom.id, custom.title, listOfNotNull(custom.url))
            considerDshCatalog(
                runCatching { dshClient.loadCommunity(source, refresh = false) }.getOrNull(),
                custom.title,
            )
        }
        cached = result
        cachedAt = now
        result
    }

    /** 下载并替换已安装插件；若更新前处于启用状态，更新后自动一次性授权并重新启用。 */
    suspend fun installUpdate(context: Context, update: PluginUpdateInfo): PluginManifest = withContext(Dispatchers.IO) {
        val host = EtaKernel.pluginHost() ?: error("插件内核尚未就绪")
        val wasEnabled = host.status().any {
            (it.id == update.pluginId || it.implementationId == update.pluginId || it.ownerId == update.pluginId) &&
                it.state == PluginHost.PluginState.ENABLED
        }
        val manifest = when (val target = update.target) {
            is PluginUpdateTarget.Dsh -> {
                val installer = DshGoMarketInstaller(AgentHttpClient.client)
                val prepared = installer.prepare(target.entry, target.entry.listing)
                val existing = host.status().firstOrNull {
                    it.implementationId == prepared.pluginId || it.id == prepared.pluginId || it.ownerId == update.pluginId
                }
                if (existing != null) {
                    val review = installer.preflightUpdate(existing.ownerId, prepared)
                    EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                } else {
                    installer.install(prepared)
                }.also {
                    recordPluginInstallSource(context, it.id, "DSH Go 市场 · " + target.entry.latest.source.label)
                }
            }
            is PluginUpdateTarget.Eta -> {
                val candidate = target.candidate
                val archive = EtaPluginMarketDefaults.loadCandidateArchive(
                    context,
                    candidate,
                    EtapMarketplaceRemoteClient(AgentHttpClient.client),
                )
                val existing = host.status().firstOrNull {
                    it.implementationId == candidate.pluginId || it.id == candidate.pluginId || it.ownerId == update.pluginId
                }
                if (existing != null) {
                    val review = EtaKernel.preflightEtapReplacement(
                        existing.ownerId,
                        archive,
                        EtapSourceProvenance("registry:${candidate.effectiveArchiveSource.reference}"),
                    )
                    EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                } else {
                    EtaKernel.installEtapPackage(java.io.ByteArrayInputStream(archive))
                }.also {
                    recordPluginInstallSource(context, it.id, "Eta 插件市场")
                }
            }
        }
        if (wasEnabled) {
            runCatching { enablePluginWithAllPermissions(host, manifest.id) }
        }
        invalidate()
        manifest
    }
}
