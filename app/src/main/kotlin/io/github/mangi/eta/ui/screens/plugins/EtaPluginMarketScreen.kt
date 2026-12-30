package io.github.mangi.eta.ui.screens.plugins

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import androidx.compose.ui.text.style.TextAlign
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
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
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
    data class Installed(
        val candidate: EtapRegistryCandidate,
        val manifest: PluginManifest,
    ) : MarketInstallFlow
    data class Failed(
        val candidate: EtapRegistryCandidate,
        val message: String,
    ) : MarketInstallFlow
}

private val MarketCardHorizontalPadding = 12.dp

/**
 * 插件市场入口：默认进入 Eta 精选插件市场；高级入口按需切换到
 * 插件管理、ETAP 注册表/本地导入和 DSH Go 兼容市场，避免常驻额外进程。
 */
@Composable
internal fun PluginMarketScreen(
    onBack: () -> Unit,
    onOpenPage: (String) -> Unit = {},
    onOpenRuntimeMarket: (String) -> Unit = {},
) {
    var showDshGo by rememberSaveable { mutableStateOf(false) }
    var showRegistry by rememberSaveable { mutableStateOf(false) }
    var showManager by rememberSaveable { mutableStateOf(false) }
    when {
        showDshGo -> DshGoMarketScreen(
            onBack = { showDshGo = false },
            onOpenEtapRegistry = {
                showDshGo = false
                showRegistry = true
            },
        )
        showRegistry -> PluginSettingsScreen(
            onBack = { showRegistry = false },
            onOpenPage = {},
            onOpenDshGoMarket = {
                showRegistry = false
                showDshGo = true
            },
            marketOnly = true,
        )
        showManager -> PluginSettingsScreen(
            onBack = { showManager = false },
            onOpenPage = onOpenPage,
            onOpenRuntimeMarket = onOpenRuntimeMarket,
            onOpenMarket = { showManager = false },
        )
        else -> EtaPluginMarketHome(
            onBack = onBack,
            onOpenDshGo = { showDshGo = true },
            onOpenRegistry = { showRegistry = true },
            onOpenManager = { showManager = true },
        )
    }
}

@Composable
private fun EtaPluginMarketHome(
    onBack: () -> Unit,
    onOpenDshGo: () -> Unit,
    onOpenRegistry: () -> Unit,
    onOpenManager: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember { EtapMarketplaceRemoteClient(AgentHttpClient.client) }
    val cache = remember(context) { EtapRegistryCatalogCache(File(context.filesDir, "eta-plugin-market-cache")) }
    val bundledCatalog = remember(context) { EtaPluginMarketDefaults.loadBundledCatalog(context) }
    var catalog by remember { mutableStateOf<EtapRegistryCatalog?>(bundledCatalog) }
    var refreshing by remember { mutableStateOf(false) }
    var sourceNote by remember { mutableStateOf(context.getString(R.string.plugins_market_source_bundled)) }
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
                if (document.catalog.candidates.isNotEmpty()) {
                    catalog = document.catalog
                    sourceNote = context.getString(R.string.plugins_market_source_online, document.catalog.candidates.size)
                }
            }.onFailure { failure ->
                if (!initial) {
                    Toast.makeText(
                        context,
                        failure.message ?: failure.javaClass.simpleName,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                if (catalog == null) {
                    catalog = runCatching { cache.read(EtaPluginMarketDefaults.CATALOG_URL) }.getOrNull()
                        ?: bundledCatalog
                }
                sourceNote = context.getString(
                    if (catalog?.candidates.isNullOrEmpty()) {
                        R.string.plugins_market_source_offline
                    } else {
                        R.string.plugins_market_source_bundled
                    },
                )
            }
        }
    }

    LaunchedEffect(Unit) {
        refresh(initial = true)
    }

    val statuses = remember(installedToken) { EtaKernel.pluginHost()?.status().orEmpty() }
    val installedManifests = remember(installedToken) { EtaKernel.installedEtapManifests() }
    val filtered = remember(catalog, query, category) {
        EtaPluginMarketDefaults.filterCandidates(catalog, query, category)
    }
    val installedCount = remember(catalog, statuses, installedManifests) {
        catalog?.candidates.orEmpty().count { candidate ->
            statuses.any {
                it.external && (it.implementationId == candidate.pluginId || it.ownerId == candidate.pluginId)
            } || installedManifests.any { it.id == candidate.pluginId }
        }
    }
    val busy = installFlow is MarketInstallFlow.Preparing || installFlow is MarketInstallFlow.Installing

    fun prepareInstall(candidate: EtapRegistryCandidate) {
        if (busy) return
        detailCandidate = null
        installFlow = MarketInstallFlow.Preparing(candidate)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val archive = EtaPluginMarketDefaults.loadCandidateArchive(context, candidate, client)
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
                    if (flow.replacement != null) {
                        EtaKernel.replaceEtapPackage(flow.replacement, explicitlyConfirmed = true)
                    } else {
                        confirmEtapRegistryImport(flow.request, flow.request) { installEtapBytes(it) }
                    }
                }
            }
            result.onSuccess { manifest ->
                installedToken += 1
                installFlow = MarketInstallFlow.Installed(flow.candidate, manifest)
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
        title = stringResource(R.string.plugins_market_eta_title),
        onBack = onBack,
    ) {
        item(key = "market_launchpad") {
            EtaPreferenceGroup(
                modifier = Modifier.padding(horizontal = MarketCardHorizontalPadding).padding(bottom = 12.dp),
            ) {
                EtaArrowPreference(
                    title = stringResource(R.string.plugins_market_refresh),
                    summary = if (refreshing) {
                        stringResource(R.string.plugins_market_refreshing)
                    } else {
                        sourceNote
                    },
                    enabled = !refreshing,
                    onClick = { if (!refreshing) refresh(initial = false) },
                )
                EtaArrowPreference(
                    title = stringResource(R.string.plugins_market_manage),
                    summary = stringResource(R.string.plugins_market_manage_summary),
                    onClick = onOpenManager,
                )
                EtaArrowPreference(
                    title = stringResource(R.string.plugins_market_registry),
                    summary = stringResource(R.string.plugins_market_registry_summary),
                    onClick = onOpenRegistry,
                )
                EtaArrowPreference(
                    title = stringResource(R.string.plugins_market_dshgo),
                    summary = stringResource(R.string.plugins_market_dshgo_summary),
                    onClick = onOpenDshGo,
                )
                EtaArrowPreference(
                    title = stringResource(R.string.plugins_market_guide_entry),
                    summary = stringResource(R.string.plugins_market_guide_entry_summary),
                    onClick = { showGuide = true },
                )
            }
        }

        item(key = "market_search") {
            EtaPreferenceGroup(
                modifier = Modifier.padding(horizontal = MarketCardHorizontalPadding).padding(bottom = 8.dp),
            ) {
                SettingsTextField(
                    label = stringResource(R.string.plugins_market_search_hint),
                    value = query,
                    singleLine = true,
                    onChange = { query = it },
                )
            }
        }

        item(key = "market_categories") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = MarketCardHorizontalPadding, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                EtaPluginMarketDefaults.CATEGORIES.forEach { item ->
                    val selected = category == item
                    Surface(
                        modifier = Modifier
                            .clip(RoundedCornerShape(16.dp))
                            .clickable { category = item },
                        shape = RoundedCornerShape(16.dp),
                        color = if (selected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = item,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            style = MiuixTheme.textStyles.footnote1,
                            color = if (selected) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }

        item(key = "market_featured_title") {
            SmallTitle(stringResource(R.string.plugins_market_featured))
        }
        item(key = "market_count") {
            Text(
                text = stringResource(
                    R.string.plugins_market_count,
                    catalog?.candidates?.size ?: 0,
                    filtered.size,
                    installedCount,
                ),
                modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 8.dp),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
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
                    MarketPluginCard(
                        candidate = candidate,
                        installed = installed,
                        upToDate = upToDate,
                        busy = busy,
                        onOpen = { detailCandidate = candidate },
                        onInstall = { prepareInstall(candidate) },
                        onOpenManager = onOpenManager,
                    )
                }
            }
        }
    }

    detailCandidate?.let { candidate ->
        val guide = EtaPluginMarketDefaults.guideFor(candidate.pluginId)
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
                EtaPluginMarketDefaults.categoryOf(candidate.pluginId),
                candidate.source.publisher,
            ),
            onDismissRequest = { detailCandidate = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = candidate.summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                MarketGuideHighlights(guide)
                Text(
                    text = stringResource(
                        R.string.plugins_market_detail_summary_source,
                        candidate.source.publisher,
                        EtaPluginMarketDefaults.shortDigest(candidate.archiveDigest),
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = stringResource(
                        if (signatureVerified) {
                            R.string.plugins_market_signature_verified
                        } else {
                            R.string.plugins_market_signature_unsigned
                        },
                    ),
                    style = MiuixTheme.textStyles.footnote1,
                    color = if (signatureVerified) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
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
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MarketStepRow(currentStep = 1)
                    InfiniteProgressIndicator(size = 28.dp)
                }
            }
        }
        is MarketInstallFlow.Review -> {
            val guide = EtaPluginMarketDefaults.guideFor(flow.candidate.pluginId)
            val signatureVerified = remember(catalog, flow.candidate.pluginId, flow.candidate.version) {
                val current = catalog ?: return@remember false
                runCatching {
                    EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context))
                        .verify(current, flow.candidate)
                }.getOrDefault(false)
            }
            val updating = flow.replacement != null
            EtaWindowDialog(
                show = true,
                title = stringResource(
                    if (updating) R.string.plugins_market_review_update_title else R.string.plugins_market_review_title,
                    flow.candidate.name,
                ),
                summary = stringResource(
                    if (updating) R.string.plugins_market_update_review_summary else R.string.plugins_market_review_summary,
                ),
                onDismissRequest = { if (!busy) installFlow = MarketInstallFlow.Idle },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MarketStepRow(currentStep = 2)
                    Text(
                        text = stringResource(
                            R.string.plugins_market_package_info,
                            flow.request.manifest.name,
                            flow.request.manifest.version,
                            flow.request.manifest.runtime.name,
                        ),
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = stringResource(
                            R.string.plugins_market_detail_summary_source,
                            flow.request.manifest.id,
                            EtaPluginMarketDefaults.shortDigest(flow.request.candidate.archiveDigest),
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = stringResource(R.string.plugins_market_capabilities),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    val capabilities = flow.request.manifest.capabilities.sorted()
                    val capabilityLabels = capabilities.map { stringResource(pluginCapabilityLabelRes(it)) }
                    if (capabilities.isEmpty()) {
                        Text(
                            text = stringResource(R.string.plugins_market_no_capabilities),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    } else {
                        Text(
                            text = capabilityLabels.joinToString(" · "),
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = stringResource(
                            if (signatureVerified) {
                                R.string.plugins_market_signature_verified
                            } else {
                                R.string.plugins_market_signature_unsigned
                            },
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = if (signatureVerified) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    MarketGuideHighlights(guide)
                }
                DialogActions(
                    confirmText = stringResource(
                        if (updating) R.string.plugins_market_confirm_update else R.string.plugins_market_confirm_install,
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
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    MarketStepRow(currentStep = 3)
                    InfiniteProgressIndicator(size = 28.dp)
                }
            }
        }
        is MarketInstallFlow.Installed -> {
            val guide = EtaPluginMarketDefaults.guideFor(flow.candidate.pluginId)
            EtaWindowDialog(
                show = true,
                title = stringResource(R.string.plugins_market_installed_title),
                summary = stringResource(
                    R.string.plugins_market_installed_summary,
                    flow.manifest.name,
                    flow.manifest.version,
                ),
                onDismissRequest = { installFlow = MarketInstallFlow.Idle },
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 430.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    MarketStepRow(currentStep = 4)
                    Text(
                        text = stringResource(R.string.plugins_market_guide_highlights),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    MarketGuideHighlights(guide, includeTitle = false)
                    Text(
                        text = stringResource(R.string.plugins_market_guide_permissions),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    val capabilities = flow.manifest.capabilities.sorted()
                    val capabilityLabels = capabilities.map { stringResource(pluginCapabilityLabelRes(it)) }
                    Text(
                        text = if (capabilities.isEmpty()) {
                            stringResource(R.string.plugins_market_no_capabilities)
                        } else {
                            capabilityLabels.joinToString(" · ")
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    Text(
                        text = stringResource(R.string.plugins_market_guide_next),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = guide.setupHint,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                    guide.tryPrompt?.takeIf { it.isNotBlank() }?.let { prompt ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MiuixTheme.colorScheme.surfaceContainerHigh,
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = prompt,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                EtaTextButton(
                                    text = stringResource(R.string.plugins_market_copy_prompt),
                                    onClick = {
                                        copyText(context, prompt)
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.plugins_market_prompt_copied),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
                DialogActions(
                    confirmText = stringResource(R.string.plugins_market_done),
                    cancelText = stringResource(R.string.plugins_market_open_manager),
                    onCancel = {
                        installFlow = MarketInstallFlow.Idle
                        onOpenManager()
                    },
                    onConfirm = { installFlow = MarketInstallFlow.Idle },
                )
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
private fun MarketPluginCard(
    candidate: EtapRegistryCandidate,
    installed: Boolean,
    upToDate: Boolean,
    busy: Boolean,
    onOpen: () -> Unit,
    onInstall: () -> Unit,
    onOpenManager: () -> Unit,
) {
    val guide = EtaPluginMarketDefaults.guideFor(candidate.pluginId)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = MarketCardHorizontalPadding)
            .padding(bottom = 10.dp)
            .clickable(onClick = onOpen),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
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
                            guide.category,
                            candidate.source.publisher,
                        ),
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (installed) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = stringResource(
                                if (upToDate) R.string.plugins_market_installed else R.string.plugins_market_update,
                            ),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MiuixTheme.textStyles.footnote2,
                            color = if (upToDate) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            Text(
                text = candidate.summary,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                guide.tags.forEach { tag ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = tag,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(R.string.plugins_market_publisher, candidate.source.publisher),
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                EtaTextButton(
                    text = stringResource(
                        when {
                            upToDate -> R.string.plugins_market_installed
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

@Composable
private fun MarketStepRow(currentStep: Int) {
    val steps = listOf(
        stringResource(R.string.plugins_market_install_step_source),
        stringResource(R.string.plugins_market_install_step_review),
        stringResource(R.string.plugins_market_install_step_install),
        stringResource(R.string.plugins_market_install_step_guide),
    )
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        steps.forEachIndexed { index, label ->
            val active = index < currentStep
            Surface(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(8.dp),
                color = if (active) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    text = "${index + 1} $label",
                    modifier = Modifier.padding(vertical = 6.dp),
                    style = MiuixTheme.textStyles.footnote2,
                    textAlign = TextAlign.Center,
                    color = if (active) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Clip,
                )
            }
        }
    }
}

private fun copyText(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Eta plugin prompt", text))
}