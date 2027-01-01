package io.github.mangi.eta.ui.screens.plugins

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapPublisherSignatureVerifier
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalog
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapReplacementReview
import io.github.mangi.eta.plugin.EtapSourceProvenance
import io.github.mangi.eta.plugin.EtapVersionRelation
import io.github.mangi.eta.plugin.PersistentEtapPublisherTrustStore
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private sealed interface MarketInstallFlow {
    data object Idle : MarketInstallFlow
    data class Preparing(val candidate: EtapRegistryCandidate) : MarketInstallFlow
    data class Review(
        val candidate: EtapRegistryCandidate,
        val request: EtapRegistryImportRequest,
        val replacement: EtapReplacementReview?,
    ) : MarketInstallFlow
    data class Installing(
        val candidate: EtapRegistryCandidate,
        val request: EtapRegistryImportRequest?,
        val replacement: EtapReplacementReview?,
    ) : MarketInstallFlow
    data class Failed(
        val candidate: EtapRegistryCandidate,
        val message: String,
    ) : MarketInstallFlow
}

private const val MarketTabMarket = "market"
private const val MarketTabInstalled = "installed"
private const val MarketTabCompat = "compat"

private val MarketCardHorizontalPadding = 12.dp

/**
 * 插件市场：一个入口完成浏览、安装、更新与管理，不再把注册表、兼容市场和高级设置堆在首页。
 */
@Composable
internal fun PluginMarketScreen(
    onBack: () -> Unit,
    onOpenPage: (String) -> Unit = {},
    onOpenRuntimeMarket: (String) -> Unit = {},
) {
    var tab by rememberSaveable { mutableStateOf(MarketTabMarket) }
    when (tab) {
        MarketTabCompat -> DshGoMarketScreen(
            onBack = { tab = MarketTabMarket },
            onOpenEtapRegistry = { tab = MarketTabMarket },
        )
        MarketTabInstalled -> PluginSettingsScreen(
            onBack = { tab = MarketTabMarket },
            onOpenPage = onOpenPage,
            onOpenRuntimeMarket = onOpenRuntimeMarket,
            onOpenMarket = { tab = MarketTabMarket },
        )
        else -> EtaPluginMarketHome(
            onBack = onBack,
            selectedTab = MarketTabMarket,
            onSelectTab = { tab = it },
            onOpenManager = { tab = MarketTabInstalled },
        )
    }
}

@Composable
private fun EtaPluginMarketHome(
    onBack: () -> Unit,
    selectedTab: String,
    onSelectTab: (String) -> Unit,
    onOpenManager: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { EtapMarketplaceRemoteClient(AgentHttpClient.client) }
    val cache = remember(context) { EtapRegistryCatalogCache(File(context.filesDir, "eta-plugin-market-cache")) }
    var catalog by remember { mutableStateOf<EtapRegistryCatalog?>(null) }
    var refreshing by remember { mutableStateOf(false) }
    var sourceNote by remember { mutableStateOf("") }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("全部") }
    var installedToken by remember { mutableIntStateOf(0) }
    var detailCandidate by remember { mutableStateOf<EtapRegistryCandidate?>(null) }
    var installFlow by remember { mutableStateOf<MarketInstallFlow>(MarketInstallFlow.Idle) }
    var showGuide by remember { mutableStateOf(false) }

    fun refresh(initial: Boolean) {
        if (refreshing) return
        refreshing = true
        scope.launch {
            val result = runCatching { EtaPluginMarketDefaults.loadRemoteCatalog(client, cache) }
            refreshing = false
            result.onSuccess { document ->
                catalog = document.catalog
                sourceNote = context.getString(R.string.plugins_market_source_online, document.catalog.candidates.size)
            }.onFailure { failure ->
                if (!initial) {
                    Toast.makeText(
                        context,
                        failure.message ?: failure.javaClass.simpleName,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        R.string.plugins_market_refresh_failed,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                if (catalog == null) {
                    catalog = runCatching { cache.read(EtaPluginMarketDefaults.CATALOG_URL) }.getOrNull()
                }
                sourceNote = if (catalog?.candidates.isNullOrEmpty()) {
                    context.getString(R.string.plugins_market_source_offline)
                } else {
                    context.getString(R.string.plugins_market_source_cached, catalog?.candidates?.size ?: 0)
                }
            }
        }
    }

    LaunchedEffect(Unit) { refresh(initial = true) }

    val statuses = remember(installedToken) { EtaKernel.pluginHost()?.status().orEmpty() }
    val installedManifests = remember(installedToken) { EtaKernel.installedEtapManifests() }
    val filtered = remember(catalog, query, category) {
        EtaPluginMarketDefaults.filterCandidates(catalog, query, category)
    }
    val categories = remember(catalog) {
        EtaPluginMarketDefaults.categoriesFor(catalog)
    }
    val busy = installFlow is MarketInstallFlow.Preparing || installFlow is MarketInstallFlow.Installing

    fun prepareInstall(candidate: EtapRegistryCandidate) {
        if (busy) return
        detailCandidate = null
        installFlow = MarketInstallFlow.Preparing(candidate)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val archive = EtaPluginMarketDefaults.loadCandidateArchive(candidate, client)
                    val request = createEtapRegistryImportRequest(candidate, archive)
                    val ownerId = registryUpdateOwner(candidate, EtaKernel.pluginHost()?.status().orEmpty())
                    if (ownerId != null) {
                        val review = EtaKernel.preflightEtapReplacement(
                            ownerId,
                            request.archiveBytes,
                            EtapSourceProvenance("registry:${candidate.effectiveArchiveSource.reference}"),
                        )
                        require(review.preflight.version.relation == EtapVersionRelation.NEWER) {
                            "REGISTRY_UPDATE_NOT_NEWER"
                        }
                        MarketInstallFlow.Review(candidate, request, review)
                    } else {
                        MarketInstallFlow.Review(candidate, request, null)
                    }
                }
            }
            result.onSuccess { installFlow = it }
                .onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    installFlow = MarketInstallFlow.Failed(
                        candidate,
                        failure.message ?: failure.javaClass.simpleName,
                    )
                }
        }
    }

    fun confirmInstall(flow: MarketInstallFlow.Review) {
        if (installFlow !is MarketInstallFlow.Review) return
        installFlow = MarketInstallFlow.Installing(flow.candidate, flow.request, flow.replacement)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val manifest = if (flow.replacement != null) {
                        EtaKernel.replaceEtapPackage(flow.replacement, explicitlyConfirmed = true)
                    } else {
                        confirmEtapRegistryImport(flow.request, flow.request) { installEtapBytes(it) }
                    }
                    // 一键安装并启用：必须先授予插件声明的全部能力，否则外部插件 enable() 会直接
                    // CAPABILITY_DENIED，界面却显示“已安装并启用”，预设等贡献永远不会出现。
                    val enableError = runCatching {
                        EtaKernel.pluginHost()?.let { enablePluginWithAllPermissions(it, manifest.id) }
                    }.exceptionOrNull()
                    manifest to enableError
                }
            }
            result.onSuccess { (manifest, enableError) ->
                installedToken += 1
                installFlow = MarketInstallFlow.Idle
                val message = if (enableError == null) {
                    context.getString(R.string.plugins_market_installed_enabled, manifest.name)
                } else {
                    "已安装，但自动启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                installFlow = MarketInstallFlow.Failed(
                    flow.candidate,
                    failure.message ?: failure.javaClass.simpleName,
                )
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.plugins_market_title),
        onBack = onBack,
        actions = {
            EtaTextButton(
                text = stringResource(if (refreshing) R.string.plugins_market_refreshing else R.string.plugins_market_refresh),
                enabled = !refreshing,
                onClick = { if (!refreshing) refresh(initial = false) },
            )
        },
        itemSpacing = 10.dp,
    ) {
        item(key = "market_tabs") {
            MarketTabBar(
                selected = selectedTab,
                onSelect = onSelectTab,
            )
        }
        item(key = "market_search") {
            EtaPluginMarketDefaultsSearch(
                query = query,
                onQueryChange = { query = it },
            )
        }
        item(key = "market_categories") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MarketCardHorizontalPadding),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                (listOf(io.github.mangi.eta.plugin.EtapRegistryCategory("全部", "全部")) + categories).forEach { item ->
                    val selected = category == item.id
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { category = item.id },
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = item.title,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                            style = MiuixTheme.textStyles.footnote1,
                            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
        item(key = "market_count") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(
                        R.string.plugins_market_count,
                        catalog?.candidates?.size ?: 0,
                        filtered.size,
                        installedManifests.size,
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = if (refreshing) stringResource(R.string.plugins_market_refreshing) else sourceNote,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        if (filtered.isEmpty()) {
            item(key = "market_empty") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = MarketCardHorizontalPadding)
                        .padding(bottom = 12.dp),
                ) {
                    ListEmptyState(
                        title = stringResource(R.string.plugins_market_empty),
                        summary = stringResource(R.string.plugins_market_empty_summary),
                    )
                }
            }
        } else {
            filtered.forEach { candidate ->
                val ownerStatus = statuses.firstOrNull {
                    it.external && (it.implementationId == candidate.pluginId || it.ownerId == candidate.pluginId)
                }
                val installedVersion = installedManifests.firstOrNull { it.id == candidate.pluginId }?.version
                val installed = ownerStatus != null || installedVersion != null
                val upToDate = installed && installedVersion == candidate.version
                item(key = "market_${candidate.pluginId}_${candidate.version}") {
                    val signatureVerified = remember(catalog, candidate.pluginId, candidate.version) {
                        val current = catalog ?: return@remember false
                        runCatching {
                            EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context))
                                .verify(current, candidate)
                        }.getOrDefault(false)
                    }
                    MarketPluginCard(
                        candidate = candidate,
                        catalog = catalog,
                        installed = installed,
                        upToDate = upToDate,
                        busy = busy,
                        signatureVerified = signatureVerified,
                        onOpen = { detailCandidate = candidate },
                        onInstall = { prepareInstall(candidate) },
                        onOpenManager = onOpenManager,
                    )
                }
            }
        }
        item(key = "market_footer") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = MarketCardHorizontalPadding, vertical = 4.dp),
                horizontalArrangement = Arrangement.Center,
            ) {
                EtaTextButton(
                    text = stringResource(R.string.plugins_market_guide_entry),
                    onClick = { showGuide = true },
                )
            }
        }
    }

    detailCandidate?.let { candidate ->
        val guide = EtaPluginMarketDefaults.guideFor(candidate, catalog)
        val installed = statuses.any {
            it.external && (it.implementationId == candidate.pluginId || it.ownerId == candidate.pluginId)
        } || installedManifests.any { it.id == candidate.pluginId }
        val upToDate = installed && installedManifests.firstOrNull { it.id == candidate.pluginId }?.version == candidate.version
        val signatureVerified = remember(catalog, candidate.pluginId, candidate.version) {
            val current = catalog ?: return@remember false
            runCatching {
                EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context))
                    .verify(current, candidate)
            }.getOrDefault(false)
        }
        EtaWindowDialog(
            show = true,
            title = candidate.name,
            summary = stringResource(
                R.string.plugins_market_package_info,
                candidate.version,
                guide.categoryTitle,
                candidate.source.publisher,
            ),
            onDismissRequest = { detailCandidate = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = candidate.summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                MarketSecuritySummary(
                    publisher = candidate.source.publisher,
                    signatureVerified = signatureVerified,
                    capabilityLabels = emptyList(),
                )
                MarketGuideHighlights(guide)
            }
            DialogActions(
                confirmText = stringResource(
                    when {
                        upToDate -> R.string.plugins_market_manage
                        installed -> R.string.plugins_market_update
                        else -> R.string.plugins_market_install
                    },
                ),
                cancelText = stringResource(R.string.action_close),
                confirmEnabled = !busy,
                onCancel = { detailCandidate = null },
                onConfirm = {
                    detailCandidate = null
                    if (upToDate) onOpenManager() else prepareInstall(candidate)
                },
            )
        }
    }

    when (val flow = installFlow) {
        MarketInstallFlow.Idle -> Unit
        is MarketInstallFlow.Preparing -> {
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.plugins_market_prepare_title, flow.candidate.name),
                summary = stringResource(R.string.plugins_market_prepare_summary),
                onDismissRequest = null,
            ) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(size = 30.dp)
                }
            }
        }
        is MarketInstallFlow.Review -> {
            val signatureVerified = remember(catalog, flow.candidate.pluginId, flow.candidate.version) {
                val current = catalog ?: return@remember false
                runCatching {
                    EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context))
                        .verify(current, flow.candidate)
                }.getOrDefault(false)
            }
            val updating = flow.replacement != null
            val capabilityLabels = flow.request.manifest.capabilities.sorted().map {
                stringResource(pluginCapabilityLabelRes(it))
            }
            val usesSidecar = flow.request.manifest.runtimeProfile != "v8" ||
                flow.request.manifest.capabilities.any { it.equals("sidecar_plugin", ignoreCase = true) }
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.plugins_market_security_title),
                summary = stringResource(
                    R.string.plugins_market_package_info,
                    flow.request.manifest.name,
                    flow.request.manifest.version,
                    flow.candidate.source.publisher,
                ),
                onDismissRequest = { if (!busy) installFlow = MarketInstallFlow.Idle },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MarketSecuritySummary(
                        publisher = flow.candidate.source.publisher,
                        signatureVerified = signatureVerified,
                        capabilityLabels = capabilityLabels,
                        usesSidecar = usesSidecar,
                    )
                    if (!signatureVerified) {
                        Text(
                            text = stringResource(R.string.plugins_market_security_unsigned_warn),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                    if (updating) {
                        Text(
                            text = stringResource(R.string.plugins_market_update_review_summary),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
                DialogActions(
                    confirmText = stringResource(
                        if (updating) R.string.plugins_market_update_enable else R.string.plugins_market_install_enable,
                    ),
                    cancelText = stringResource(R.string.action_cancel),
                    cancelEnabled = !busy,
                    confirmEnabled = !busy,
                    onCancel = { installFlow = MarketInstallFlow.Idle },
                    onConfirm = { confirmInstall(flow) },
                )
            }
        }
        is MarketInstallFlow.Installing -> {
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.plugins_market_installing_title, flow.candidate.name),
                summary = stringResource(R.string.plugins_market_installing_summary),
                onDismissRequest = null,
            ) {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
                    InfiniteProgressIndicator(size = 30.dp)
                }
            }
        }
        is MarketInstallFlow.Failed -> {
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.plugins_market_failed_title),
                summary = flow.message,
                onDismissRequest = { installFlow = MarketInstallFlow.Idle },
            ) {
                DialogActions(
                    confirmText = stringResource(R.string.plugins_market_retry),
                    cancelText = stringResource(R.string.action_close),
                    onCancel = { installFlow = MarketInstallFlow.Idle },
                    onConfirm = { prepareInstall(flow.candidate) },
                )
            }
        }
    }

    PluginGuideDialog(show = showGuide, onDismiss = { showGuide = false })
}

@Composable
private fun MarketTabBar(
    selected: String,
    onSelect: (String) -> Unit,
) {
    val tabs = listOf(
        MarketTabMarket to stringResource(R.string.plugins_market_tab_market),
        MarketTabInstalled to stringResource(R.string.plugins_market_tab_installed),
        MarketTabCompat to stringResource(R.string.plugins_market_tab_compat),
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MarketCardHorizontalPadding),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEach { (key, label) ->
            val active = key == selected
            Surface(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onSelect(key) },
                shape = RoundedCornerShape(14.dp),
                color = if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
            ) {
                Box(modifier = Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.button,
                        color = if (active) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun EtaPluginMarketDefaultsSearch(
    query: String,
    onQueryChange: (String) -> Unit,
) {
    Box(modifier = Modifier.padding(horizontal = MarketCardHorizontalPadding)) {
        SettingsTextField(
            label = stringResource(R.string.plugins_market_search_hint),
            value = query,
            singleLine = true,
            onChange = onQueryChange,
        )
    }
}

@Composable
private fun MarketSecuritySummary(
    publisher: String,
    signatureVerified: Boolean,
    capabilityLabels: List<String>,
    usesSidecar: Boolean = false,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.plugins_market_security_title),
                style = MiuixTheme.textStyles.body1,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurface,
            )
            SecurityRow(
                label = stringResource(R.string.plugins_market_security_source),
                value = publisher,
                ok = true,
            )
            SecurityRow(
                label = stringResource(R.string.plugins_market_security_signature),
                value = stringResource(
                    if (signatureVerified) R.string.plugins_market_signature_verified_short
                    else R.string.plugins_market_signature_unsigned_short,
                ),
                ok = signatureVerified,
            )
            SecurityRow(
                label = stringResource(R.string.plugins_market_security_scope),
                value = if (capabilityLabels.isEmpty()) {
                    stringResource(R.string.plugins_market_security_scope_pending)
                } else {
                    capabilityLabels.joinToString(" · ")
                },
                ok = true,
            )
            if (usesSidecar) {
                Text(
                    text = stringResource(R.string.plugins_market_sidecar_warning),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
    }
}

@Composable
private fun SecurityRow(label: String, value: String, ok: Boolean) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.padding(end = 10.dp),
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1,
            color = if (ok) MiuixTheme.colorScheme.onSurface else MiuixTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun MarketPluginCard(
    candidate: EtapRegistryCandidate,
    catalog: EtapRegistryCatalog? = null,
    installed: Boolean,
    upToDate: Boolean,
    busy: Boolean,
    signatureVerified: Boolean = false,
    onOpen: () -> Unit,
    onInstall: () -> Unit,
    onOpenManager: () -> Unit,
) {
    val guide = EtaPluginMarketDefaults.guideFor(candidate, catalog)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MarketCardHorizontalPadding)
            .clickable(onClick = onOpen),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = candidate.name,
                        style = MiuixTheme.textStyles.title4,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(
                            R.string.plugins_market_package_info,
                            candidate.version,
                            guide.categoryTitle,
                            candidate.source.publisher,
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MiuixTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Text(
                        text = stringResource(
                            if (signatureVerified) R.string.plugins_market_signature_verified_short
                            else R.string.plugins_market_signature_unsigned_short,
                        ),
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        style = MiuixTheme.textStyles.footnote2,
                        color = if (signatureVerified) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                if (installed) {
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = stringResource(
                                if (upToDate) R.string.plugins_market_installed else R.string.plugins_market_can_update,
                            ),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            style = MiuixTheme.textStyles.footnote2,
                            color = if (upToDate) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.error,
                        )
                    }
                }
            }
            Text(
                text = candidate.summary,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = guide.tags.joinToString(" · "),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EtaTextButton(
                    text = stringResource(
                        when {
                            upToDate -> R.string.plugins_market_manage_short
                            installed -> R.string.plugins_market_update
                            else -> R.string.plugins_market_install
                        },
                    ),
                    enabled = !busy,
                    onClick = { if (upToDate) onOpenManager() else onInstall() },
                )
            }
        }
    }
}

@Composable
private fun MarketGuideHighlights(
    guide: EtaPluginMarketDefaults.MarketGuide,
    includeTitle: Boolean = true,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (includeTitle) {
            Text(
                text = stringResource(R.string.plugins_market_guide_highlights),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurface,
            )
        }
        guide.highlights.forEach { line ->
            Text(
                text = "· $line",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}
