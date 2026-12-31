package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.data.datastore.EtapMarketIndexPreference
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapSettingField
import io.github.mangi.eta.agent.terminal.RuntimeInstaller
import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapRegistryCatalogDocument
import io.github.mangi.eta.plugin.EtapPublisherProof
import io.github.mangi.eta.plugin.EtapPublisherSignatureVerifier
import io.github.mangi.eta.plugin.EtapPublisherTrustKey
import io.github.mangi.eta.plugin.PersistentEtapPublisherTrustStore
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalogParser
import io.github.mangi.eta.plugin.EtapRegistrySource
import io.github.mangi.eta.plugin.EtapReplacementReview
import io.github.mangi.eta.plugin.EtapSourceProvenance
import io.github.mangi.eta.plugin.EtapVersionRelation
import java.io.File
import java.security.MessageDigest
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.FeatureContribution
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.UiPageContribution
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaOverlayDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaSwitch
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.TopBarActionButton
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.plugin.GitHubDownloadMirror
import io.github.mangi.eta.plugin.DshGoCommunitySource
import io.github.mangi.eta.plugin.DshGoMarketClient
import io.github.mangi.eta.plugin.DshGoMarketInstaller
import io.github.mangi.eta.plugin.DshGoMarketParser
import io.github.mangi.eta.ui.components.SettingsTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.glass.GlassTransformPopup
import top.yukonga.miuix.kmp.glass.glassPopupAnchor
import top.yukonga.miuix.kmp.glass.glassPopupAnchorContent
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Add
import top.yukonga.miuix.kmp.icon.glass.Download
import top.yukonga.miuix.kmp.icon.glass.File
import top.yukonga.miuix.kmp.icon.glass.SettingsFill
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class PluginSnapshot(
    val safeMode: Boolean,
    val statuses: List<PluginHost.PluginStatus>,
    val pages: List<UiPageContribution>,
    val features: List<FeatureContribution>,
    val capabilities: Map<String, CapabilitySnapshot>,
    val settingsSchemas: Map<String, io.github.mangi.eta.plugin.EtapPluginSettingsSchema>,
    val runtimeRequirements: Map<String, List<io.github.mangi.eta.plugin.PluginRuntimeRequirementResult>>,
    val quotas: Map<String, List<PluginHost.ContributionQuota>>,
    val lastCrash: String?,
    val rollback: Map<String, io.github.mangi.eta.plugin.EtapRollbackHistoryStatus>,
    val invalidUnregisteredPackages: List<String>,
)

private data class CapabilitySnapshot(
    val declared: Set<String>,
    val explicitlyGranted: Set<String>,
)

internal fun pluginCapabilityLabelRes(capability: String): Int = when (capability) {
    PluginCapability.AGENT_TOOLS -> R.string.plugins_capability_agent_tools
    PluginCapability.AGENT_HOOKS -> R.string.plugins_capability_agent_hooks
    PluginCapability.SKILLS -> R.string.plugins_capability_skills
    PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS -> R.string.plugins_capability_scheduler
    PluginCapability.UI -> R.string.plugins_capability_ui
    PluginCapability.PROMPT -> R.string.ui_system_prompt_word_193981
    PluginCapability.PROMPT_OVERRIDE -> R.string.plugins_capability_prompt_override
    PluginCapability.AGENT_PRESETS -> R.string.plugins_capability_agent_presets
    PluginCapability.AGENT_CONTROLS -> R.string.plugins_capability_agent_controls
    PluginCapability.MCP -> R.string.route_mcp_servers
    PluginCapability.MODEL -> R.string.plugins_capability_model
    PluginCapability.HOST_MODEL -> R.string.plugins_capability_host_model
    PluginCapability.NETWORK -> R.string.plugins_capability_network
    PluginCapability.MULTIMODAL_GENERATION -> R.string.plugins_capability_image_generation
    PluginCapability.WEB_SEARCH -> R.string.plugins_capability_web_search
    PluginCapability.WEB_FETCH -> R.string.plugins_capability_web_fetch
    PluginCapability.ASR -> R.string.plugins_capability_asr
    PluginCapability.COMPACTION -> R.string.plugins_capability_compaction
    PluginCapability.CONNECTORS -> R.string.plugins_capability_connectors
    PluginCapability.EXECUTION_ENVIRONMENT -> R.string.plugins_capability_execution_environment
    PluginCapability.TERMINAL -> R.string.plugins_capability_terminal
    PluginCapability.STORAGE -> R.string.plugins_capability_storage
    PluginCapability.FILES -> R.string.plugins_capability_files
    PluginCapability.DEVICE -> R.string.plugins_capability_device
    PluginCapability.UI_AUTOMATION -> R.string.plugins_capability_ui_automation
    PluginCapability.SECRETS -> R.string.plugins_capability_secrets
    PluginCapability.SERVICES -> R.string.plugins_capability_services
    PluginCapability.SIDECAR -> R.string.plugins_capability_sidecar
    PluginCapability.SIDECAR_PLUGIN -> R.string.plugins_capability_sidecar_plugin
    PluginCapability.RUNTIME_FAMILIES -> R.string.plugins_capability_runtime_families
    else -> R.string.plugins_status_title
}

private fun pluginQuotaLabelRes(kind: String): Int = when (kind) {
    "tools" -> R.string.plugins_quota_tools
    "sidecar_tools" -> R.string.plugins_quota_sidecar_tools
    "hooks" -> R.string.plugins_quota_hooks
    "middleware" -> R.string.plugins_quota_middleware
    "skills" -> R.string.plugins_quota_skills
    "skill_providers" -> R.string.plugins_quota_skill_providers
    "web_routes" -> R.string.plugins_quota_web_routes
    "prompt_segments" -> R.string.plugins_quota_prompt_segments
    "prompt_presets" -> R.string.plugins_quota_prompt_presets
    "ui_pages" -> R.string.plugins_quota_ui_pages
    "features" -> R.string.plugins_quota_features
    "chat_slots" -> R.string.plugins_quota_chat_slots
    "chat_suggestions" -> R.string.plugins_quota_chat_suggestions
    "mcp_servers" -> R.string.plugins_quota_mcp_servers
    "context_sources" -> R.string.plugins_quota_context_sources
    "service_providers" -> R.string.plugins_quota_service_providers
    "runtime_families" -> R.string.plugins_quota_runtime_families
    "connector_catalog" -> R.string.plugins_quota_connector_catalog
    "provider_adapters" -> R.string.plugins_quota_provider_adapters
    "multimodal_providers" -> R.string.plugins_quota_multimodal_providers
    "execution_backends" -> R.string.plugins_quota_execution_backends
    "sidecar_plugins" -> R.string.plugins_quota_sidecar_plugins
    else -> R.string.plugins_status_title
}

private fun readSnapshot(): PluginSnapshot {
    val host = EtaKernel.pluginHost()
    return PluginSnapshot(
        safeMode = EtaKernel.isSafeMode(),
        statuses = host?.status().orEmpty(),
        pages = EtaKernel.uiPages(),
        features = EtaKernel.features(),
        capabilities = host?.let { pluginHost ->
            pluginHost.status().filter { it.external }.associate { status ->
                status.id to CapabilitySnapshot(
                    pluginHost.declaredCapabilities(status.id),
                    pluginHost.explicitlyGrantedCapabilities(status.id),
                )
            }
        }.orEmpty(),
        settingsSchemas = host?.let { pluginHost ->
            pluginHost.status().filter { it.external }.mapNotNull { status ->
                pluginHost.etapSettingsSchema(status.id)?.let { status.id to it }
            }.toMap()
        }.orEmpty(),
        runtimeRequirements = host?.let { pluginHost ->
            pluginHost.status().filter { it.external }.associate { status ->
                status.id to pluginHost.runtimeRequirementResults(status.id)
            }
        }.orEmpty(),
        quotas = host?.let { pluginHost ->
            pluginHost.status().filter { it.external }.associate { status ->
                status.id to pluginHost.contributionQuotas(status.id)
            }
        }.orEmpty(),
        lastCrash = host?.lastCrash(),
        rollback = host?.status()?.filter { it.external }?.associate { it.id to runCatching {
            EtaKernel.etapRollbackHistory(it.id)
        }.getOrElse { failure ->
            io.github.mangi.eta.plugin.EtapRollbackHistoryStatus(
                if (failure.message == "ETAP_ROLLBACK_RECOVERY_REQUIRED") io.github.mangi.eta.plugin.EtapReplacementState.RECOVERY_REQUIRED
                else io.github.mangi.eta.plugin.EtapReplacementState.IDLE,
            )
        } }.orEmpty(),
        invalidUnregisteredPackages = runCatching { EtaKernel.invalidUnregisteredEtapPackages() }.getOrDefault(emptyList()),
    )
}

@Composable
private fun pluginStateLabel(state: PluginHost.PluginState): String = stringResource(
    when (state) {
        PluginHost.PluginState.REGISTERED -> R.string.plugins_state_registered
        PluginHost.PluginState.ENABLED -> R.string.plugins_state_enabled
        PluginHost.PluginState.DISABLED -> R.string.plugins_state_disabled
        PluginHost.PluginState.CRASHED -> R.string.plugins_state_crashed
        PluginHost.PluginState.UNAVAILABLE -> R.string.plugins_state_unavailable
    },
)

private fun PluginHost.PluginStatus.isExternalUserPlugin(): Boolean {
    if (!external) return false
    val ids = listOf(id, ownerId, implementationId)
    return ids.none { it.startsWith("core.") || it.startsWith("builtin.") || it == "core" }
}

private fun buildImportRequestFromArchive(archive: ByteArray, reference: String): EtapRegistryImportRequest {
    val temp = File.createTempFile("etap-add-plugin-", ".etap")
    try {
        temp.writeBytes(archive)
        val manifest = io.github.mangi.eta.plugin.EtapPackageLoader.load(temp).manifest
        val digest = MessageDigest.getInstance("SHA-256").digest(archive)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val source = EtapRegistrySource("remote", reference, "direct-source")
        val candidate = EtapRegistryCandidate(
            pluginId = manifest.id,
            name = manifest.name,
            version = manifest.version,
            archiveDigest = digest,
            source = source,
            archiveSource = source,
        )
        return createEtapRegistryImportRequest(candidate, archive)
    } finally {
        temp.delete()
    }
}

/** 插件管理：启用状态、安全模式、插件贡献的页面与功能入口。 */
@Composable
internal fun PluginSettingsScreen(
    onBack: () -> Unit,
    onOpenPage: (String) -> Unit,
    onOpenRuntimeMarket: (String) -> Unit = {},
    onOpenMarket: () -> Unit = {},
    onOpenDshGoMarket: (() -> Unit)? = null,
    onOpenNodeCompat: () -> Unit = {},
    marketOnly: Boolean = false,
    initialSettingsTarget: String? = null,
) {
    val context = LocalContext.current
    val registryCache = remember(context) {
        EtapRegistryCatalogCache(File(context.filesDir, "plugins/registry-cache"))
    }
    val scope = rememberCoroutineScope()
    val pluginHost = EtaKernel.pluginHost()
    val surfaceRevision by (pluginHost?.surfaceRevision ?: kotlinx.coroutines.flow.flowOf(0L)).collectAsState(initial = 0L)
    val runtimeRevision by RuntimeInstaller.changes.collectAsState()
    var snapshot by remember { mutableStateOf(readSnapshot()) }
    var selectedPluginTab by rememberSaveable { mutableStateOf(if (marketOnly) 1 else 0) }
    var pluginSettingsPage by rememberSaveable { mutableStateOf(false) }
    var showAddMenu by remember { mutableStateOf(false) }
    val addAnchor = rememberGlassPopupAnchor()
    var mirrorEnabled by remember { mutableStateOf(false) }
    var mirrorPrefixes by remember { mutableStateOf(GitHubDownloadMirror.builtInPrefixes) }
    var mirrorPage by rememberSaveable { mutableStateOf(false) }
    var mirrorDraft by remember { mutableStateOf("") }
    var settingsAdvanced by rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(surfaceRevision, runtimeRevision) { snapshot = readSnapshot() }
    var uninstallTarget by remember { mutableStateOf<PluginHost.PluginStatus?>(null) }
    var uninstallInProgress by remember { mutableStateOf(false) }
    var invalidPackageRemoveTarget by remember { mutableStateOf<String?>(null) }
    var invalidPackageRemoveInProgress by remember { mutableStateOf(false) }
    var importTarget by remember { mutableStateOf<Uri?>(null) }
    var importOwnerId by remember { mutableStateOf("") }
    var importDependencyBindings by remember { mutableStateOf("{}") }
    var importInProgress by remember { mutableStateOf(false) }
    var addPluginDialog by remember { mutableStateOf(false) }
    var showPluginGuide by remember { mutableStateOf(false) }
    var addPluginReference by remember { mutableStateOf("") }
    var addPluginError by remember { mutableStateOf<String?>(null) }
    var addPluginLoading by remember { mutableStateOf(false) }
    var replacementPickerTarget by remember { mutableStateOf<String?>(null) }
    var replacementReview by remember { mutableStateOf<io.github.mangi.eta.plugin.EtapReplacementReview?>(null) }
    var replacementInProgress by remember { mutableStateOf(false) }
    var registryCandidates by remember { mutableStateOf<List<EtapRegistryCandidate>>(emptyList()) }
    var registryCatalog by remember { mutableStateOf<io.github.mangi.eta.plugin.EtapRegistryCatalog?>(null) }
    var registryPublisherStates by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var registrySearchQuery by remember { mutableStateOf("") }
    var registryCatalogUrl by remember { mutableStateOf("") }
    var registryMirrorUrls by remember { mutableStateOf("") }
    var registryMirrorTarget by remember { mutableStateOf<EtapMarketIndexPreference?>(null) }
    var registryIndexes by remember { mutableStateOf<List<EtapMarketIndexPreference>>(emptyList()) }
    var registrySelectedUrl by remember { mutableStateOf("") }
    var registryReloadRequest by remember { mutableStateOf<String?>(null) }
    var registryIndexStatuses by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var publisherTrustKeys by remember { mutableStateOf<List<EtapPublisherTrustKey>>(emptyList()) }
    var publisherTrustDialog by remember { mutableStateOf(false) }
    var marketManageSourcesDialog by remember { mutableStateOf(false) }
    var marketSourceTarget by remember { mutableStateOf<EtapMarketIndexPreference?>(null) }
    var publisherKeyId by remember { mutableStateOf("") }
    var publisherKeyOwner by remember { mutableStateOf("") }
    var publisherPublicKey by remember { mutableStateOf("") }
    var registryRemoteDialog by remember { mutableStateOf(false) }
    var registryRemoteLoading by remember { mutableStateOf(false) }
    var registryCatalogJob by remember { mutableStateOf<Job?>(null) }
    var registryReviewCandidate by remember { mutableStateOf<EtapRegistryCandidate?>(null) }
    var registryPickerRequest by remember { mutableStateOf<RegistryPickerRequest?>(null) }
    var registryImportRequest by remember { mutableStateOf<EtapRegistryImportRequest?>(null) }
    var registryRequestSequence by remember { mutableStateOf(0L) }
    var registryCatalogSequence by remember { mutableStateOf(0L) }
    var registryDownloadJob by remember { mutableStateOf<Job?>(null) }
    var rollbackTarget by remember { mutableStateOf<io.github.mangi.eta.plugin.EtapRollbackSelection?>(null) }
    var rollbackInProgress by remember { mutableStateOf(false) }
    var builtinCatalog by remember { mutableStateOf<List<io.github.mangi.eta.plugin.builtin.BuiltinPlugins.CatalogItem>>(emptyList()) }
    var compositionDraft by remember { mutableStateOf("") }
    var compositionDialog by remember { mutableStateOf(false) }
    var compositionSaving by remember { mutableStateOf(false) }
    var settingsTarget by remember { mutableStateOf<String?>(null) }
    var pluginDetailTarget by remember { mutableStateOf<PluginHost.PluginStatus?>(null) }
    var pluginDetailVisible by remember { mutableStateOf(false) }
    var pluginDetailManifest by remember { mutableStateOf<io.github.mangi.eta.plugin.PluginManifest?>(null) }
    var pluginDetailBusy by remember { mutableStateOf(false) }
    var installedUpdates by remember { mutableStateOf<Map<String, PluginUpdateInfo>>(emptyMap()) }
    var checkingPluginUpdates by remember { mutableStateOf(false) }
    var updatingPluginId by remember { mutableStateOf<String?>(null) }
    var pluginDetailRefreshToken by remember { mutableStateOf(0) }
    var settingsDraft by remember { mutableStateOf<JSONObject?>(null) }
    var settingsSecrets by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var settingsClearSecrets by remember { mutableStateOf<Set<String>>(emptySet()) }
    var settingsSaving by remember { mutableStateOf(false) }
    val currentDetailPluginId = pluginDetailTarget?.id
    androidx.compose.runtime.LaunchedEffect(currentDetailPluginId, pluginDetailRefreshToken) {
        pluginDetailManifest = if (currentDetailPluginId == null) null else withContext(Dispatchers.IO) {
            runCatching {
                EtaKernel.installedEtapManifests().firstOrNull {
                    it.id == currentDetailPluginId || it.id == pluginDetailTarget?.implementationId
                }
            }.getOrNull()
        }
    }
    val installedExternalSignature = snapshot.statuses.filter { it.isExternalUserPlugin() }.joinToString(",") { it.id }
    androidx.compose.runtime.LaunchedEffect(selectedPluginTab, installedExternalSignature) {
        if (selectedPluginTab != 0 || pluginSettingsPage || mirrorPage) return@LaunchedEffect
        if (installedExternalSignature.isBlank()) {
            installedUpdates = emptyMap()
            return@LaunchedEffect
        }
        checkingPluginUpdates = true
        val manifests = withContext(Dispatchers.IO) {
            runCatching { EtaKernel.installedEtapManifests() }.getOrDefault(emptyList())
        }
        val updates = withContext(Dispatchers.IO) {
            runCatching { PluginUpdateChecker.check(context, manifests) }.getOrDefault(emptyMap())
        }
        installedUpdates = updates
        checkingPluginUpdates = false
    }
    androidx.compose.runtime.LaunchedEffect(initialSettingsTarget) {
        val pluginId = initialSettingsTarget ?: return@LaunchedEffect
        val schema = snapshot.settingsSchemas[pluginId] ?: return@LaunchedEffect
        val host = EtaKernel.pluginHost() ?: return@LaunchedEffect
        settingsTarget = pluginId
        settingsDraft = runCatching { host.etapSettings(pluginId) }.getOrElse { schema.defaults }
        settingsClearSecrets = emptySet()
        settingsSecrets = schema.fields.filter(EtapSettingField::secret).associate { field ->
            field.key to runCatching { host.etapSecretConfigured(pluginId, field.key) }.getOrDefault(false)
        }
    }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        compositionDraft = io.github.mangi.eta.plugin.PluginCompositionCodec.encode(
            EtaKernel.builtinComposition(), pretty = true,
        )
        builtinCatalog = runCatching { EtaKernel.builtinPluginCatalog() }.getOrDefault(emptyList())
        registryIndexes = SettingsDataStore.etapMarketIndexes()
        registrySelectedUrl = registryIndexes.firstOrNull { it.enabled }?.url.orEmpty()
        publisherTrustKeys = PersistentEtapPublisherTrustStore(context).all()
        runCatching { GitHubDownloadMirror.initialize(context) }
        mirrorEnabled = GitHubDownloadMirror.isEnabled(context)
        mirrorPrefixes = GitHubDownloadMirror.currentPrefixes(context)
    }
    androidx.compose.runtime.LaunchedEffect(marketOnly) {
        registryCatalogJob?.cancel()
        registryDownloadJob?.cancel()
        registryCatalogSequence++
        registryRequestSequence++
        registryRemoteLoading = false
        registryCandidates = emptyList()
        registryCatalog = null
        registryPublisherStates = emptyMap()
        registryReviewCandidate = null
        registryImportRequest = null
        registryRemoteDialog = false
        publisherTrustDialog = false
    }
    val packagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        registryRequestSequence++
        registryPickerRequest = null
        registryImportRequest = null
        importTarget = uri
        importOwnerId = ""
        importDependencyBindings = "{}"
    }
    val replacementPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val expectedId = replacementPickerTarget
        replacementPickerTarget = null
        if (uri == null || expectedId == null) {
            replacementInProgress = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val archive = context.contentResolver.openInputStream(uri)?.use(::readEtapArchiveSnapshot)
                        ?: error("Cannot open selected package")
                    EtaKernel.preflightEtapReplacement(expectedId, archive)
                }
            }
            replacementInProgress = false
            result.onSuccess { replacementReview = it }
                .onFailure { failure -> Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show() }
        }
    }
    val registryArchivePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = registryPickerRequest ?: return@rememberLauncherForActivityResult
        registryPickerRequest = null
        if (uri == null) {
            replacementInProgress = false
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use(::readEtapArchiveSnapshot)
                        ?: error("Cannot open selected package")
                    val verified = createEtapRegistryImportRequest(request.candidate, bytes)
                    request.updateOwnerId?.let { ownerId ->
                        val source = EtapSourceProvenance(
                            "registry:${request.candidate.source.kind}:${request.candidate.source.reference}",
                        )
                        val review = EtaKernel.preflightEtapReplacement(ownerId, verified.archiveBytes, source)
                        require(review.preflight.version.relation == EtapVersionRelation.NEWER) {
                            "REGISTRY_UPDATE_NOT_NEWER"
                        }
                        review
                    } ?: verified
                }
            }
            if (registryRequestSequence != request.sequence) {
                replacementInProgress = false
                return@launch
            }
            result.onSuccess { verifiedOrReview ->
                when (verifiedOrReview) {
                    is EtapReplacementReview -> {
                        replacementReview = verifiedOrReview
                        replacementInProgress = false
                    }
                    is EtapRegistryImportRequest -> registryImportRequest = verifiedOrReview
                }
            }.onFailure { failure ->
                replacementInProgress = false
                if (failure !is CancellationException) {
                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    val registryPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val sequence = ++registryCatalogSequence
        registryCatalogJob?.cancel()
        registryCatalogJob = null
        registryRemoteLoading = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val input = context.contentResolver.openInputStream(uri) ?: error("Cannot open selected catalog")
                    EtapRegistryCatalogParser.parse(input)
                }
            }
            result.onSuccess { catalog ->
                registryReviewCandidate = null
                registryImportRequest = null
                registryCatalog = catalog
                registryCandidates = catalog.candidates
                val verifier = EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context))
                registryPublisherStates = catalog.candidates.associate { candidate ->
                    candidate.pluginId + "@" + candidate.version to
                        if (verifier.verify(catalog, candidate)) context.getString(R.string.plugins_status_verified) else context.getString(R.string.plugins_status_unverified)
                }
                Toast.makeText(context, context.getString(R.string.plugins_loaded_candidates, catalog.candidates.size), Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                registryCandidates = emptyList()
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }
    fun saveRegistryIndex() {
        val normalizedUrl = runCatching {
            io.github.mangi.eta.plugin.normalizeEtapRegistryIndexReference(registryCatalogUrl)
        }.getOrNull()
        if (normalizedUrl == null) {
            Toast.makeText(context, context.getString(R.string.plugins_enter_source_url), Toast.LENGTH_LONG).show()
            return
        }
        registryRemoteLoading = true
        scope.launch {
            val result: Result<EtapRegistryCatalogDocument> = withContext(Dispatchers.IO) {
                runCatching {
                    val source = EtapRegistrySource(
                        "remote",
                        normalizedUrl,
                        runCatching { java.net.URI(normalizedUrl).host }.getOrNull().orEmpty().ifBlank { "remote-index" },
                    )
                    val client = EtapMarketplaceRemoteClient(AgentHttpClient.client)
                    var lastFailure: Throwable? = null
                    var document: EtapRegistryCatalogDocument? = null
                    for (reference in registryIndexFetchOrder(normalizedUrl, emptyList())) {
                        try {
                            document = client.fetchCatalogDocument(source, reference)
                            break
                        } catch (failure: Throwable) {
                            if (failure is CancellationException) throw failure
                            lastFailure = failure
                        }
                    }
                    document ?: throw requireNotNull(lastFailure)
                }
            }
            registryRemoteLoading = false
            result.onSuccess { document ->
                val catalog = document.catalog
                val entry = EtapMarketIndexPreference(catalog.name, normalizedUrl)
                runCatching {
                    SettingsDataStore.addEtapMarketIndex(entry)
                    document.takeIf { it.raw.isNotBlank() }?.let { registryCache.write(normalizedUrl, it) }
                    SettingsDataStore.etapMarketIndexes()
                }.onSuccess { indexes ->
                    registryIndexes = indexes
                    registryIndexStatuses = registryIndexStatuses + (entry.url to context.getString(R.string.plugins_status_not_loaded))
                    registrySelectedUrl = entry.url
                    registryRemoteDialog = false
                    registryCatalogUrl = ""
                    registryReloadRequest = entry.url
                }.onFailure { failure ->
                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                }
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun savePublisherTrustKey() {
        val key = EtapPublisherTrustKey(
            keyId = publisherKeyId.trim(),
            publisher = publisherKeyOwner.trim(),
            publicKeyBase64 = publisherPublicKey.trim(),
        )
        val result = runCatching {
            require(key.keyId.isNotBlank() && key.publisher.isNotBlank()) { context.getString(R.string.plugins_publisher_key_required) }
            val decoded = java.util.Base64.getDecoder().decode(key.publicKeyBase64)
            java.security.KeyFactory.getInstance("Ed25519").generatePublic(
                java.security.spec.X509EncodedKeySpec(decoded),
            )
            PersistentEtapPublisherTrustStore(context).put(key)
            publisherTrustKeys = PersistentEtapPublisherTrustStore(context).all()
            registryCatalog?.let { catalog ->
                registryPublisherStates = catalog.candidates.associate { candidate ->
                    candidate.pluginId + "@" + candidate.version to
                        if (EtapPublisherSignatureVerifier(PersistentEtapPublisherTrustStore(context)).verify(catalog, candidate)) {
                            "Verified publisher"
                        } else "Publisher not verified"
                }
            }
        }
        result.onSuccess {
            publisherKeyId = ""
            publisherKeyOwner = ""
            publisherPublicKey = ""
            publisherTrustDialog = false
        }.onFailure { failure ->
            Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
        }
    }

    fun revokePublisherTrustKey(keyId: String) {
        val store = PersistentEtapPublisherTrustStore(context)
        runCatching { store.revoke(keyId) }
            .onSuccess {
                publisherTrustKeys = store.all()
                registryCatalog?.let { catalog ->
                    registryPublisherStates = catalog.candidates.associate { candidate ->
                        candidate.pluginId + "@" + candidate.version to
                            if (EtapPublisherSignatureVerifier(store).verify(catalog, candidate)) {
                                "Verified publisher"
                            } else "Publisher not verified"
                    }
                }
            }
            .onFailure { failure -> Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show() }
    }

    fun saveRegistryMirrors(index: EtapMarketIndexPreference) {
        val mirrors = registryMirrorUrls.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
        scope.launch {
            val result = runCatching {
                SettingsDataStore.setEtapMarketIndexMirrors(index.url, mirrors)
                SettingsDataStore.etapMarketIndexes()
            }
            result.onSuccess { updated ->
                registryIndexes = updated
                registryRemoteDialog = false
                registryMirrorTarget = null
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: "Invalid mirror URLs", Toast.LENGTH_LONG).show()
            }
        }
    }

    fun loadRemoteRegistry(url: String = registrySelectedUrl.ifBlank { registryCatalogUrl.trim() }) {
        if (url.isBlank()) return
        val index = registryIndexes.firstOrNull { it.url == url }
        if (index != null && !index.enabled) return
        val sequence = ++registryCatalogSequence
        registryCatalogJob?.cancel()
        registryIndexStatuses = registryIndexStatuses + (url to context.getString(R.string.plugins_status_loading))
        registryCandidates = emptyList()
        registryCatalog = null
        registryPublisherStates = emptyMap()
        registrySearchQuery = ""
        registryReviewCandidate = null
        registryImportRequest = null
        registryRemoteLoading = true
        lateinit var catalogJob: Job
        catalogJob = scope.launch {
            try {
                val index = registryIndexes.firstOrNull { it.url == url }
                val result = withContext(Dispatchers.IO) {
                    val source = EtapRegistrySource("remote", url, index?.name ?: "user-index")
                    val client = EtapMarketplaceRemoteClient(AgentHttpClient.client)
                    val references = registryIndexFetchOrder(url, index?.mirrorUrls.orEmpty())
                    var lastFailure: Throwable? = null
                    for (reference in references) {
                        try {
                            return@withContext Result.success(reference to client.fetchCatalogDocument(source, reference))
                        } catch (failure: Throwable) {
                            if (failure is CancellationException) throw failure
                            lastFailure = failure
                        }
                    }
                    val cached = registryCache.read(url)
                    if (cached != null) Result.success("cache" to EtapRegistryCatalogDocument("", cached))
                    else Result.failure(requireNotNull(lastFailure))
                }
                if (sequence != registryCatalogSequence) return@launch
                result.onSuccess { (resolvedReference, document) ->
                    if (resolvedReference != "cache") {
                        runCatching { registryCache.write(url, document) }
                    }
                    val catalog = document.catalog
                    val trustStore = PersistentEtapPublisherTrustStore(context)
                    val verifier = EtapPublisherSignatureVerifier(trustStore)
                    registryCatalog = catalog
                    registryCandidates = catalog.candidates
                    registryPublisherStates = catalog.candidates.associate { candidate ->
                        candidate.pluginId + "@" + candidate.version to
                            if (verifier.verify(catalog, candidate)) context.getString(R.string.plugins_status_verified) else context.getString(R.string.plugins_status_unverified)
                    }
                    val route = when (resolvedReference) {
                        "cache" -> "offline cache"
                        url -> "primary"
                        else -> "mirror"
                    }
                    registryIndexStatuses = registryIndexStatuses + (url to "${catalog.candidates.size} plugins via $route")
                    registryRemoteDialog = false
                    Toast.makeText(context, context.getString(R.string.plugins_loaded_via, catalog.candidates.size, route), Toast.LENGTH_LONG).show()
                }.onFailure { failure ->
                    val status = failure.message ?: failure.javaClass.simpleName
                    registryIndexStatuses = registryIndexStatuses + (url to "Failed: $status")
                    Toast.makeText(context, status, Toast.LENGTH_LONG).show()
                }
            } catch (cancelled: CancellationException) {
                if (sequence == registryCatalogSequence) {
                    registryIndexStatuses = registryIndexStatuses + (url to context.getString(R.string.plugins_status_not_loaded))
                }
                throw cancelled
            } finally {
                if (sequence == registryCatalogSequence) registryRemoteLoading = false
                if (registryCatalogJob === catalogJob) registryCatalogJob = null
            }
        }
        registryCatalogJob = catalogJob
    }

    androidx.compose.runtime.LaunchedEffect(marketOnly, registryIndexes, registrySelectedUrl, registryReloadRequest) {
        val requestedUrl = registryReloadRequest
        if (requestedUrl != null) {
            registryReloadRequest = null
            loadRemoteRegistry(requestedUrl)
            return@LaunchedEffect
        }
        if (!marketOnly || registryRemoteLoading || registryCatalog != null) return@LaunchedEffect
        val selected = registryIndexes.firstOrNull { it.url == registrySelectedUrl && it.enabled }
            ?: registryIndexes.firstOrNull { it.enabled }
            ?: return@LaunchedEffect
        registrySelectedUrl = selected.url
        loadRemoteRegistry(selected.url)
    }

    fun downloadRegistryCandidate(candidate: EtapRegistryCandidate, updateOwnerId: String?) {
        if (registryDownloadJob?.isActive == true) return
        val sequence = ++registryRequestSequence
        registryImportRequest = null
        registryPickerRequest = null
        replacementInProgress = updateOwnerId != null
        var downloadJob: Job? = null
        downloadJob = scope.launch {
            try {
                val archive = EtapMarketplaceRemoteClient(AgentHttpClient.client).fetchArchive(candidate)
                val request = withContext(Dispatchers.IO) {
                    createEtapRegistryImportRequest(candidate, archive)
                }
                if (sequence != registryRequestSequence) return@launch
                if (updateOwnerId != null) {
                    val review = withContext(Dispatchers.IO) {
                        EtaKernel.preflightEtapReplacement(
                            updateOwnerId,
                            request.archiveBytes,
                            EtapSourceProvenance("registry:${candidate.effectiveArchiveSource.reference}"),
                        ).also {
                            require(it.preflight.version.relation == EtapVersionRelation.NEWER) {
                                "REGISTRY_UPDATE_NOT_NEWER"
                            }
                        }
                    }
                    if (sequence == registryRequestSequence) replacementReview = review
                } else {
                    registryImportRequest = request
                }
            } catch (failure: Throwable) {
                if (failure !is CancellationException) {
                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                }
            } finally {
                if (sequence == registryRequestSequence) replacementInProgress = false
                if (registryDownloadJob === downloadJob) registryDownloadJob = null
            }
        }
        registryDownloadJob = downloadJob
    }

    fun installSelectedPackage(uri: Uri) {
        importInProgress = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            require(total <= 4 * 1024 * 1024) { "ETAP archive is too large" }
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } ?: error("Cannot open selected package")
                    val dependencyBindings = runCatching { JSONObject(importDependencyBindings).let { json ->
                        buildMap { json.keys().forEach { key ->
                            val owner = json.get(key)
                            require(key.isNotBlank() && owner is String && owner.isNotBlank()) {
                                "Each dependency binding must map an implementation ID to a non-empty owner ID"
                            }
                            put(key, owner)
                        } }
                    } }.getOrElse { failure ->
                        throw IllegalArgumentException(
                            "Dependency owner bindings must be a JSON object mapping implementation IDs to owner IDs",
                            failure,
                        )
                    }
                    installEtapBytes(bytes, importOwnerId.trim().ifBlank { null }, dependencyBindings)
                }
            }
            importInProgress = false
            importTarget = null
            result.onSuccess { manifest ->
                withContext(Dispatchers.IO) {
                    runCatching { EtaKernel.pluginHost()?.let { enablePluginWithAllPermissions(it, manifest.id) } }
                }
                recordPluginInstallSource(context, manifest.id, "本地导入")
                Toast.makeText(context, "已安装 ${manifest.name} ${manifest.version}", Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                Toast.makeText(context, friendlyPluginInstallError(failure), Toast.LENGTH_LONG).show()
            }
            snapshot = readSnapshot()
        }
    }
    fun resolvePluginReference(reference: String) {
        if (addPluginLoading) return
        val raw = reference.trim()
        if (raw.isEmpty()) return
        addPluginLoading = true
        addPluginError = null
        scope.launch {
            val isLocalPath = raw.startsWith("file:") || raw.startsWith("/") || raw.startsWith("~/")
            val isExplicitReference = isLocalPath ||
                raw.startsWith("http://") || raw.startsWith("https://") ||
                raw.startsWith("github:") || raw.startsWith("git+") || raw.startsWith("ssh://") ||
                Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$").matches(raw) ||
                raw.startsWith("npm:") || raw.startsWith("npm+")
            val normalized = when {
                isExplicitReference -> raw
                else -> {
                    // 展示名常被用户写成 "DSH Market-Pro" 这类带空格/大写形式；npm 包名规范为小写连字符。
                    val npmName = raw.lowercase().replace(Regex("\\s+"), "-")
                    "npm:$npmName"
                }
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val localFile = when {
                        raw.startsWith("file://") -> Uri.parse(raw).path?.let(::File)
                        raw.startsWith("~/") -> File(System.getProperty("user.home") ?: "/", raw.removePrefix("~/"))
                        raw.startsWith("/") -> File(raw)
                        else -> null
                    }
                    val archive = if (localFile != null) {
                        require(localFile.isFile) { "本地插件文件不存在：${localFile.path}" }
                        require(localFile.length() <= 64L * 1024 * 1024) { "插件包过大" }
                        val rawBytes = localFile.readBytes()
                        val converted = io.github.mangi.eta.plugin.DshPackageCompat.convertIfNeeded(rawBytes)
                        if (converted.converted) converted.bytes else rawBytes
                    } else {
                        val client = EtapMarketplaceRemoteClient(AgentHttpClient.client)
                        val registryCandidate = if (isExplicitReference) {
                            null
                        } else {
                            val cache = EtapRegistryCatalogCache(File(context.filesDir, "eta-plugin-market-cache"))
                            val cachedCatalog = runCatching { cache.read(EtaPluginMarketDefaults.CATALOG_URL) }.getOrNull()
                            var matched = EtaPluginMarketDefaults.findCandidate(cachedCatalog, raw)
                            if (matched == null) {
                                val refreshed = kotlinx.coroutines.withTimeoutOrNull(6000L) {
                                    runCatching {
                                        EtaPluginMarketDefaults.loadRemoteCatalog(
                                            EtapMarketplaceRemoteClient(AgentHttpClient.client, callTimeoutSeconds = 6),
                                            cache,
                                        ).catalog
                                    }.getOrNull()
                                }
                                matched = EtaPluginMarketDefaults.findCandidate(refreshed, raw)
                            }
                            matched
                        }
                        if (registryCandidate != null) {
                            client.fetchArchive(registryCandidate)
                        } else {
                            client.resolveAndFetchPluginArchive(normalized)
                        }
                    }
                    buildImportRequestFromArchive(archive, raw)
                }
            }
            addPluginLoading = false
            result.onSuccess { request ->
                addPluginDialog = false
                addPluginReference = ""
                addPluginError = null
                registryImportRequest = request
            }.onFailure { failure ->
                addPluginError = friendlyPluginInstallError(failure)
            }
        }
    }

    fun installRegistryRequest(request: EtapRegistryImportRequest) {
        if (registryImportRequest !== request || importInProgress) return
        check(registryInstalledConflict(request.candidate, snapshot.statuses.map { it.id }) == null) {
            "ETAP_PACKAGE_ALREADY_INSTALLED"
        }
        importInProgress = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    confirmEtapRegistryImport(request, registryImportRequest) { installEtapBytes(it) }
                }
            }
            importInProgress = false
            registryImportRequest = null
            result.onSuccess { manifest ->
                withContext(Dispatchers.IO) {
                    runCatching { EtaKernel.pluginHost()?.let { enablePluginWithAllPermissions(it, manifest.id) } }
                }
                recordPluginInstallSource(context, manifest.id, "远程安装")
                Toast.makeText(context, "已安装 ${manifest.name} ${manifest.version}", Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
            snapshot = readSnapshot()
        }
    }

    fun updateInstalledPlugin(info: PluginUpdateInfo) {
        if (updatingPluginId != null) return
        updatingPluginId = info.pluginId
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { PluginUpdateChecker.installUpdate(context, info) }
            }
            updatingPluginId = null
            result.onSuccess { manifest ->
                Toast.makeText(context, "已更新 ${manifest.name} 到 ${manifest.version}", Toast.LENGTH_LONG).show()
                PluginUpdateChecker.invalidate()
                val fresh = readSnapshot()
                snapshot = fresh
                pluginDetailTarget = fresh.statuses.firstOrNull {
                    it.id == info.pluginId || it.implementationId == info.pluginId || it.ownerId == info.pluginId
                } ?: pluginDetailTarget
                pluginDetailRefreshToken += 1
                val manifests = withContext(Dispatchers.IO) {
                    runCatching { EtaKernel.installedEtapManifests() }.getOrDefault(emptyList())
                }
                installedUpdates = withContext(Dispatchers.IO) {
                    runCatching { PluginUpdateChecker.check(context, manifests, force = true) }.getOrDefault(emptyMap())
                }
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun checkPluginUpdatesNow(notifyPluginId: String?) {
        if (checkingPluginUpdates) {
            Toast.makeText(context, "正在检查更新…", Toast.LENGTH_SHORT).show()
            return
        }
        checkingPluginUpdates = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val manifests = EtaKernel.installedEtapManifests()
                    PluginUpdateChecker.check(context, manifests, force = true)
                }
            }
            checkingPluginUpdates = false
            result.onSuccess { updates ->
                installedUpdates = updates
                if (notifyPluginId != null) {
                    val update = updates[notifyPluginId]
                    val message = if (update != null) {
                        "发现新版本 ${update.latestVersion}"
                    } else {
                        "已是最新版本"
                    }
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            }.onFailure { failure ->
                Toast.makeText(context, "检查更新失败：${failure.message ?: failure.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            }
        }
    }

    ScaffoldPage(
        title = when {
            mirrorPage -> "下载加速"
            pluginSettingsPage -> "插件设置"
            else -> "插件"
        },
        onBack = when {
            mirrorPage -> ({ mirrorPage = false })
            pluginSettingsPage -> ({ pluginSettingsPage = false })
            else -> onBack
        },
        itemSpacing = 12.dp,
        actions = {
            if (!pluginSettingsPage && !mirrorPage) {
                TopBarActionButton(
                    icon = MiuixIcons.Glass.SettingsFill,
                    contentDescription = "插件设置",
                    onClick = { pluginSettingsPage = true },
                )
                GlassIconButton(
                    onClick = { showAddMenu = true },
                    backdrop = null,
                    modifier = Modifier.glassPopupAnchor(
                        anchor = addAnchor,
                        cornerRadius = GlassTopAppBarDefaults.ButtonSize / 2,
                        floating = true,
                    ),
                ) {
                    Icon(
                        imageVector = MiuixIcons.Glass.Add,
                        contentDescription = "安装插件",
                        modifier = Modifier
                            .size(28.dp)
                            .glassPopupAnchorContent(addAnchor),
                        tint = MiuixTheme.colorScheme.onSurface,
                    )
                }
            }
        },
        topBarBottomContent = { backdrop ->
            if (!pluginSettingsPage && !mirrorPage) {
                val externalCount = snapshot.statuses.count { it.isExternalUserPlugin() }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(top = 6.dp, bottom = 8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MiuixTheme.colorScheme.surfaceContainerHigh)
                        .padding(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf("已安装 · $externalCount", "插件市场").forEachIndexed { index, label ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(50))
                                .background(
                                    if (selectedPluginTab == index) MiuixTheme.colorScheme.surface
                                    else MiuixTheme.colorScheme.surfaceContainerHigh,
                                )
                                .clickable { selectedPluginTab = index }
                                .padding(vertical = 9.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MiuixTheme.textStyles.body2,
                                fontWeight = if (selectedPluginTab == index) FontWeight.SemiBold else FontWeight.Normal,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }
        },
        overlay = {
            if (!pluginSettingsPage && !mirrorPage) {
                TopLayer {
                    GlassTransformPopup(
                        show = showAddMenu,
                        onDismissRequest = { showAddMenu = false },
                        anchor = addAnchor,
                        backdrop = currentGlassOverlayBackdrop(),
                        anchorContent = {
                            Icon(
                                imageVector = MiuixIcons.Glass.Add,
                                contentDescription = null,
                                modifier = Modifier.size(28.dp),
                                tint = MiuixTheme.colorScheme.onSurface,
                            )
                        },
                    ) {
                        GlassPopupItem(
                            text = "本地安装",
                            icon = MiuixIcons.Glass.File,
                            onClick = {
                                showAddMenu = false
                                pluginSettingsPage = false
                                selectedPluginTab = 0
                                registryRequestSequence++
                                registryPickerRequest = null
                                registryImportRequest = null
                                packagePicker.launch(
                                    arrayOf("application/zip", "application/gzip", "application/x-gzip", "application/octet-stream"),
                                )
                            },
                        )
                        GlassPopupItem(
                            text = "远程安装",
                            icon = MiuixIcons.Glass.Download,
                            onClick = {
                                showAddMenu = false
                                addPluginReference = ""
                                addPluginError = null
                                addPluginDialog = true
                            },
                        )
                    }
                }
            }
            PluginGuideDialog(
                show = showPluginGuide,
                onDismiss = { showPluginGuide = false },
            )
            PluginInputSheet(
                show = addPluginDialog,
                title = "远程安装插件",
                summary = "输入插件名或 npm 包名默认从 npm 安装；GitHub 仓库、仓库链接或直链走 GitHub；开启下载加速时自动套用镜像。也支持本地路径。",
                label = "插件名 / npm 包名 / GitHub 仓库 / 链接 / 路径",
                value = addPluginReference,
                onValueChange = { addPluginReference = it; addPluginError = null },
                errorText = addPluginError,
                confirmText = if (addPluginLoading) "安装中…" else "安装",
                confirmEnabled = addPluginReference.isNotBlank(),
                loading = addPluginLoading,
                onDismissRequest = { if (!addPluginLoading) addPluginDialog = false },
                onConfirm = { resolvePluginReference(addPluginReference.trim()) },
            )
            val detail = pluginDetailTarget
            if (detail != null) {
                val hostForDetail = EtaKernel.pluginHost()
                val declaredCapabilities = snapshot.capabilities[detail.id]?.declared.orEmpty()
                val permissionItems = permissionItemsForCapabilities(declaredCapabilities)
                val sourceLabel = installedPluginSourceLabel(context, detail.id)
                val manifestForDetail = pluginDetailManifest
                val isEnabled = detail.state == PluginHost.PluginState.ENABLED
                val detailModel = PluginDetailModel(
                    key = "installed:" + detail.id + ":" + detail.state.name,
                    title = manifestForDetail?.name?.takeIf { it.isNotBlank() } ?: detail.ownerId,
                    subtitle = detail.implementationId,
                    badge = if (isEnabled) "已启用" else "已安装",
                    accent = androidx.compose.ui.graphics.Color(0xFFDCE8FF),
                    stats = listOf(
                        PluginDetailStat("版本", manifestForDetail?.version ?: "未知"),
                        PluginDetailStat("权限", declaredCapabilities.size.toString()),
                        PluginDetailStat("状态", pluginStateLabel(detail.state)),
                    ),
                    description = if (detail.id.startsWith("dsh.")) {
                        "DSH 兼容插件。声明式 Skill、提示词与工具由宿主接管；Node/Cordis 脚本仅在 Node 兼容侧车中运行。"
                    } else {
                        "外部 ETAP 插件包。启用后会在宿主授予的能力范围内向聊天、工具或界面贡献功能。"
                    },
                    tags = listOfNotNull(
                        if (detail.id.startsWith("dsh.")) "DSH 兼容" else "ETAP 插件",
                        if (detail.external) "外部安装" else null,
                    ),
                    checkTitle = if (isEnabled) "已启用，正在运行" else "已安装，尚未启用",
                    checkSummary = if (declaredCapabilities.isNotEmpty()) {
                        "点击底部「启用」会一次性授予该插件声明的 ${declaredCapabilities.size} 项权限，不再逐项询问。"
                    } else {
                        "声明式插件，不申请额外权限，点击底部「启用」即可使用。"
                    },
                    permissions = permissionItems,
                    securityNotices = securityNoticesForCapabilities(declaredCapabilities),
                    permissionsNote = if (declaredCapabilities.isNotEmpty()) {
                        "以上为该插件声明的全部权限；停用或卸载后自动失效。"
                    } else {
                        "未声明需要宿主权限。"
                    },
                    infoRows = buildList {
                        installedUpdates[detail.id]?.let { update ->
                            add("可更新" to "${update.latestVersion}（${update.sourceTitle}）")
                        }
                        add("版本" to (manifestForDetail?.version ?: "未知"))
                        add("来源" to sourceLabel)
                        add("类型" to if (detail.id.startsWith("dsh.")) "DSH 兼容插件" else "ETAP 插件包")
                        add("包名" to (manifestForDetail?.id ?: detail.implementationId))
                        add("状态" to pluginStateLabel(detail.state))
                        add("崩溃次数" to detail.crashCount.toString())
                    },
                )
                val detailUpdate = installedUpdates[detail.id]
                PluginDetailSheet(
                    model = detailModel,
                    show = pluginDetailVisible,
                    onDismissFinished = { if (!pluginDetailVisible) pluginDetailTarget = null },
                    onDismissRequest = { if (!pluginDetailBusy && updatingPluginId == null) pluginDetailVisible = false },
                    secondaryActions = if (detailUpdate != null) {
                        listOf(
                            (if (updatingPluginId == detail.id) "更新中…" else "更新到 ${detailUpdate.latestVersion}") to {
                                updateInstalledPlugin(detailUpdate)
                            },
                        )
                    } else {
                        emptyList()
                    },
                    primaryText = when {
                        pluginDetailBusy -> if (isEnabled) "停用中…" else "启用中…"
                        updatingPluginId == detail.id -> "更新中…"
                        isEnabled -> "停用"
                        else -> "启用"
                    },
                    primaryEnabled = !pluginDetailBusy && updatingPluginId == null,
                    primaryLoading = pluginDetailBusy,
                    onPrimary = {
                        if (!pluginDetailBusy && hostForDetail != null) {
                            pluginDetailBusy = true
                            scope.launch {
                                val failure = withContext(Dispatchers.IO) {
                                    runCatching {
                                        if (isEnabled) {
                                            hostForDetail.disable(detail.id)
                                        } else {
                                            enablePluginWithAllPermissions(hostForDetail, detail.id)
                                        }
                                    }.exceptionOrNull()
                                }
                                pluginDetailBusy = false
                                failure?.let {
                                    Toast.makeText(context, it.message ?: it.javaClass.simpleName, Toast.LENGTH_LONG).show()
                                }
                                val fresh = readSnapshot()
                                snapshot = fresh
                                pluginDetailTarget = fresh.statuses.firstOrNull { it.id == detail.id }
                            }
                        }
                    },
                    managementContent = {
                        val ownPages = remember(surfaceRevision, detail.id, hostForDetail) {
                            hostForDetail?.let { host ->
                                EtaKernel.uiPagesWithOwner(host)
                                    .filter { (ownerId, _) -> ownerId == detail.id }
                                    .map { it.second }
                            }.orEmpty()
                        }
                        EtaPreferenceGroup(modifier = Modifier.fillMaxWidth()) {
                            ownPages.forEachIndexed { index, page ->
                                EtaArrowPreference(
                                    title = if (index == 0) "打开插件界面" else page.title,
                                    summary = if (index == 0) {
                                        page.summary.ifBlank { page.title } + if (page.kind == UiPageContribution.KIND_WEB) " · Web UI" else " · 原生面板"
                                    } else {
                                        page.summary.ifBlank { page.title }
                                    },
                                    enabled = true,
                                    onClick = { onOpenPage(page.id) },
                                )
                            }
                            if (detail.external) {
                                EtaArrowPreference(
                                    title = "检查更新",
                                    summary = if (checkingPluginUpdates) "正在检查所有索引源…" else "检查这个插件在所有索引源中的新版本",
                                    enabled = !checkingPluginUpdates && updatingPluginId == null,
                                    onClick = { checkPluginUpdatesNow(detail.id) },
                                )
                                snapshot.settingsSchemas[detail.id]?.let { schema ->
                                    EtaArrowPreference(
                                        title = if (ownPages.isEmpty()) "打开插件界面" else stringResource(R.string.plugins_configure_settings),
                                        summary = if (ownPages.isEmpty()) "配置模型、密钥等插件设置（${schema.fields.size} 项）" else stringResource(R.string.plugins_settings_count, schema.fields.size),
                                        enabled = true,
                                        onClick = {
                                            val host = EtaKernel.pluginHost() ?: return@EtaArrowPreference
                                            settingsTarget = detail.id
                                            settingsDraft = runCatching { host.etapSettings(detail.id) }.getOrElse { schema.defaults }
                                            settingsClearSecrets = emptySet()
                                            settingsSecrets = schema.fields.filter(EtapSettingField::secret).associate { field ->
                                                field.key to runCatching { host.etapSecretConfigured(detail.id, field.key) }.getOrDefault(false)
                                            }
                                        },
                                    )
                                }
                                snapshot.rollback[detail.id]?.retained?.let { retained ->
                                    EtaArrowPreference(
                                        title = stringResource(R.string.plugins_roll_back_to, retained.version),
                                        summary = stringResource(R.string.plugins_sha_grants_cleared, retained.digest.take(12)),
                                        enabled = !rollbackInProgress && snapshot.rollback[detail.id]?.replacementState == io.github.mangi.eta.plugin.EtapReplacementState.IDLE,
                                        onClick = { rollbackTarget = retained; pluginDetailTarget = null },
                                    )
                                }
                                EtaArrowPreference(
                                    title = stringResource(R.string.plugins_simple_replace_update),
                                    summary = stringResource(R.string.plugins_replace_summary),
                                    enabled = !replacementInProgress && snapshot.rollback[detail.id]?.replacementState == io.github.mangi.eta.plugin.EtapReplacementState.IDLE,
                                    onClick = {
                                        replacementPickerTarget = detail.id
                                        replacementInProgress = true
                                        pluginDetailTarget = null
                                        replacementPicker.launch(arrayOf("application/zip", "application/octet-stream"))
                                    },
                                )
                                EtaArrowPreference(
                                    title = stringResource(R.string.plugins_simple_uninstall),
                                    summary = stringResource(R.string.plugins_uninstall_row_summary),
                                    enabled = !uninstallInProgress,
                                    onClick = { uninstallTarget = detail; pluginDetailTarget = null },
                                )
                            }
                        }
                    },
                )
            }
            val settingsOwner = settingsTarget
            val settingsSchema = settingsOwner?.let(snapshot.settingsSchemas::get)
            val draft = settingsDraft
            if (settingsOwner != null && settingsSchema != null && draft != null) {
                val settingsLocaleTag = java.util.Locale.getDefault().toLanguageTag()
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_settings_title, settingsOwner),
                    summary = stringResource(R.string.plugins_settings_summary),
                    onDismissRequest = { if (!settingsSaving) settingsTarget = null },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 520.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = 16.dp),
                    ) {
                        settingsSchema.fields.forEach { field ->
                            val value = draft.optString(field.key, field.defaultValue)
                            val fieldLabel = field.localizedLabel(settingsLocaleTag)
                            val fieldSummary = field.localizedDescription(settingsLocaleTag)
                            when (field.type) {
                                io.github.mangi.eta.plugin.EtapSettingField.TOGGLE -> EtaSwitchPreference(
                                    title = fieldLabel,
                                    summary = fieldSummary.takeIf(String::isNotBlank),
                                    checked = value == "true",
                                    enabled = !settingsSaving,
                                    onCheckedChange = { checked ->
                                        settingsDraft = JSONObject(draft.toString()).put(field.key, checked.toString())
                                    },
                                )
                                io.github.mangi.eta.plugin.EtapSettingField.SELECT -> EtaOverlayDropdownPreference(
                                    title = fieldLabel,
                                    items = field.options,
                                    selectedIndex = field.options.indexOf(value).coerceAtLeast(0),
                                    summary = fieldSummary.takeIf(String::isNotBlank),
                                    enabled = !settingsSaving,
                                    onSelectedIndexChange = { index ->
                                        settingsDraft = JSONObject(draft.toString()).put(field.key, field.options[index])
                                    },
                                )
                                else -> {
                                    if (fieldSummary.isNotBlank()) {
                                        Text(
                                            text = fieldSummary,
                                            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                                        )
                                    }
                                    SettingsTextField(
                                        label = fieldLabel + if (field.required) " *" else "",
                                        value = value,
                                        secret = field.secret,
                                        singleLine = !field.multiline,
                                        enabled = !settingsSaving,
                                        onChange = { text ->
                                            settingsDraft = JSONObject(draft.toString()).put(field.key, text)
                                            if (field.secret && text.isNotBlank()) {
                                                settingsClearSecrets -= field.key
                                            }
                                        },
                                    )
                                    if (field.secret) {
                                        EtaSwitchPreference(
                                            title = stringResource(
                                                if (settingsSecrets[field.key] == true) R.string.plugins_settings_clear_secret
                                                else R.string.plugins_settings_no_secret,
                                            ),
                                            checked = field.key in settingsClearSecrets,
                                            enabled = !settingsSaving && settingsSecrets[field.key] == true,
                                            onCheckedChange = { clear ->
                                                settingsClearSecrets = if (clear) settingsClearSecrets + field.key
                                                    else settingsClearSecrets - field.key
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_settings_save),
                        onCancel = { if (!settingsSaving) settingsTarget = null },
                        cancelEnabled = !settingsSaving,
                        confirmEnabled = !settingsSaving && snapshot.statuses.none {
                            it.id == settingsOwner && it.state == PluginHost.PluginState.ENABLED
                        },
                        onConfirm = {
                            settingsSaving = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching {
                                        EtaKernel.pluginHost()?.saveEtapSettings(
                                            settingsOwner,
                                            JSONObject(draft.toString()),
                                            settingsClearSecrets,
                                        ) ?: error("Plugin host is unavailable")
                                    }
                                }
                                settingsSaving = false
                                result.onSuccess {
                                    settingsTarget = null
                                    settingsDraft = null
                                    settingsClearSecrets = emptySet()
                                    snapshot = readSnapshot()
                                    Toast.makeText(context, context.getString(R.string.plugins_settings_saved), Toast.LENGTH_SHORT).show()
                                }.onFailure { failure ->
                                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                                }
                            }
                        },
                    )
                }
            }
            if (marketManageSourcesDialog) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_manage_sources_title),
                    onDismissRequest = { marketManageSourcesDialog = false },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp)
                            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    ) {
                        registryIndexes.forEach { index ->
                            EtaArrowPreference(
                                title = index.name,
                                summary = if (!index.enabled) "Disabled"
                                    else if (registrySelectedUrl == index.url) stringResource(R.string.plugins_current_source)
                                    else registryIndexStatuses[index.url]?.substringBefore(" · ") ?: context.getString(R.string.plugins_status_not_loaded),
                                onClick = {
                                    marketManageSourcesDialog = false
                                    marketSourceTarget = index
                                },
                            )
                        }
                        EtaArrowPreference(
                            title = stringResource(R.string.plugins_add_index),
                            summary = stringResource(R.string.plugins_https_catalog_summary),
                            onClick = {
                                marketManageSourcesDialog = false
                                registryMirrorTarget = null
                                registryCatalogUrl = ""
                                registryMirrorUrls = ""
                                registryRemoteDialog = true
                            },
                        )
                        EtaArrowPreference(
                            title = stringResource(R.string.plugins_publisher_trust_keys),
                            summary = stringResource(
                                R.string.plugins_trust_count,
                                publisherTrustKeys.count { !it.revoked },
                                publisherTrustKeys.count { it.revoked },
                            ),
                            onClick = {
                                marketManageSourcesDialog = false
                                publisherTrustDialog = true
                            },
                        )
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_done),
                        onCancel = { marketManageSourcesDialog = false },
                        cancelEnabled = true,
                        confirmEnabled = true,
                        onConfirm = { marketManageSourcesDialog = false },
                    )
                }
            }
            if (marketSourceTarget != null) {
                EtaWindowDialog(
                    show = true,
                    title = marketSourceTarget?.name,
                    onDismissRequest = { marketSourceTarget = null },
                ) {
                    Column(modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp)
                        .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                        registryIndexes.filter { it.url == marketSourceTarget?.url }.forEach { index ->
                            EtaSwitchPreference(
                                title = index.name,
                                summary = marketIndexStatusLabel(index, registryIndexStatuses[index.url]),
                                checked = index.enabled,
                                onCheckedChange = { enabled ->
                                    scope.launch {
                                        runCatching { SettingsDataStore.setEtapMarketIndexEnabled(index.url, enabled) }
                                            .onSuccess {
                                                registryIndexes = SettingsDataStore.etapMarketIndexes()
                                                marketSourceTarget = registryIndexes.firstOrNull { it.url == index.url }
                                                if (!enabled && registrySelectedUrl == index.url) {
                                                    registrySelectedUrl = registryIndexes.firstOrNull { it.enabled }?.url.orEmpty()
                                                    registryCatalogJob?.cancel()
                                                    registryCandidates = emptyList()
                                                    registryCatalog = null
                                                }
                                            }
                                            .onFailure { failure -> Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show() }
                                    }
                                },
                            )
                            EtaArrowPreference(
                                title = stringResource(R.string.plugins_browse_source, index.name),
                                summary = index.url,
                                enabled = index.enabled && !registryRemoteLoading,
                                onClick = {
                                    registrySelectedUrl = index.url
                                    marketSourceTarget = null
                                    loadRemoteRegistry(index.url)
                                },
                            )
                            EtaArrowPreference(
                                title = stringResource(R.string.plugins_edit_mirrors),
                                summary = index.mirrorUrls.joinToString().ifBlank { stringResource(R.string.plugins_no_backup_mirrors) },
                                onClick = {
                                    registryMirrorTarget = index
                                    registryMirrorUrls = index.mirrorUrls.joinToString("\\n")
                                    marketSourceTarget = null
                                    registryRemoteDialog = true
                                },
                            )
                            EtaArrowPreference(
                                title = stringResource(R.string.plugins_remove_source, index.name),
                                summary = index.url,
                                onClick = {
                                    scope.launch {
                                        runCatching { SettingsDataStore.removeEtapMarketIndex(index.url) }
                                            .onSuccess {
                                                registryIndexes = SettingsDataStore.etapMarketIndexes()
                                                if (registrySelectedUrl == index.url) {
                                                    registrySelectedUrl = registryIndexes.firstOrNull { it.enabled }?.url.orEmpty()
                                                    registryCandidates = emptyList()
                                                    registryCatalog = null
                                                }
                                                marketSourceTarget = null
                                            }
                                            .onFailure { failure -> Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show() }
                                    }
                                },
                            )
                        }
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_done),
                        onCancel = { marketSourceTarget = null },
                        cancelEnabled = true,
                        confirmEnabled = true,
                        onConfirm = { marketSourceTarget = null },
                    )
                }
            }
            if (registryRemoteDialog) {
                val editingIndex = registryMirrorTarget
                EtaWindowDialog(
                    show = true,
                    title = if (editingIndex == null) stringResource(R.string.plugins_add_index)
                        else stringResource(R.string.plugins_edit_mirrors_title, editingIndex.name),
                    summary = stringResource(R.string.plugins_registry_transport_summary),
                    onDismissRequest = { if (!registryRemoteLoading) registryRemoteDialog = false },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (editingIndex == null) {
                            SettingsTextField(
                                label = stringResource(R.string.plugins_https_catalog_url),
                                value = registryCatalogUrl,
                                singleLine = false,
                                enabled = !registryRemoteLoading,
                                onChange = { registryCatalogUrl = it },
                            )
                        }
                        SettingsTextField(
                            label = stringResource(R.string.plugins_backup_mirrors),
                            value = registryMirrorUrls,
                            singleLine = false,
                            enabled = !registryRemoteLoading,
                            onChange = { registryMirrorUrls = it },
                        )
                    }
                    DialogActions(
                        confirmText = if (editingIndex == null) stringResource(R.string.plugins_add_index_action)
                            else stringResource(R.string.plugins_save_mirrors),
                        onCancel = {
                            registryRemoteDialog = false
                            registryMirrorTarget = null
                        },
                        cancelEnabled = !registryRemoteLoading,
                        confirmEnabled = !registryRemoteLoading && if (editingIndex == null) {
                            registryCatalogUrl.isNotBlank()
                        } else true,
                        onConfirm = {
                            if (editingIndex == null) saveRegistryIndex() else saveRegistryMirrors(editingIndex)
                        },
                    )
                }
            }
            if (publisherTrustDialog) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_publisher_trust_keys),
                    summary = stringResource(R.string.plugins_trust_keys_summary),
                    onDismissRequest = { publisherTrustDialog = false },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SettingsTextField(
                            label = stringResource(R.string.plugins_publisher_id),
                            value = publisherKeyOwner,
                            singleLine = true,
                            onChange = { publisherKeyOwner = it },
                        )
                        SettingsTextField(
                            label = stringResource(R.string.plugins_key_id),
                            value = publisherKeyId,
                            singleLine = true,
                            onChange = { publisherKeyId = it },
                        )
                        SettingsTextField(
                            label = stringResource(R.string.plugins_ed25519_public_key),
                            value = publisherPublicKey,
                            singleLine = false,
                            onChange = { publisherPublicKey = it },
                        )
                        publisherTrustKeys.forEach { key ->
                            EtaArrowPreference(
                                title = "${key.publisher} · ${key.keyId}${if (key.revoked) " · revoked" else " · trusted"}",
                                summary = if (key.revoked) stringResource(R.string.plugins_trust_revoked) else stringResource(R.string.plugins_tap_to_revoke),
                                enabled = !key.revoked,
                                onClick = { revokePublisherTrustKey(key.keyId) },
                            )
                        }
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_trust_key),
                        onCancel = { publisherTrustDialog = false },
                        cancelEnabled = true,
                        confirmEnabled = publisherKeyId.isNotBlank() && publisherKeyOwner.isNotBlank() && publisherPublicKey.isNotBlank(),
                        onConfirm = { savePublisherTrustKey() },
                    )
                }
            }
            if (compositionDialog) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_builtin_composition),
                    summary = stringResource(R.string.plugins_builtin_composition_summary),
                    onDismissRequest = { if (!compositionSaving) compositionDialog = false },
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SettingsTextField(
                            label = stringResource(R.string.plugins_composition_json),
                            value = compositionDraft,
                            singleLine = false,
                            enabled = !compositionSaving,
                            onChange = { compositionDraft = it },
                        )
                        DialogActions(
                            confirmText = stringResource(R.string.plugins_save_for_restart),
                            onCancel = { compositionDialog = false },
                            cancelEnabled = !compositionSaving,
                            confirmEnabled = !compositionSaving,
                            onConfirm = {
                                compositionSaving = true
                                scope.launch {
                                    val failure = withContext(Dispatchers.IO) {
                                        runCatching { EtaKernel.saveBuiltinComposition(compositionDraft) }.exceptionOrNull()
                                    }
                                    compositionSaving = false
                                    if (failure == null) {
                                        compositionDialog = false
                                        builtinCatalog = runCatching { EtaKernel.builtinPluginCatalog() }.getOrDefault(emptyList())
                                        Toast.makeText(context, context.getString(R.string.plugins_composition_saved), Toast.LENGTH_SHORT).show()
                                    } else {
                                        Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                        )
                    }
                }
            }
            val selectedPackage = importTarget
            if (selectedPackage != null) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_import_confirm_title),
                    summary = stringResource(R.string.plugins_import_confirm_summary) + "\nLeave instance owner blank for the manifest ID, or enter a distinct owner ID to install another instance.",
                    onDismissRequest = { if (!importInProgress) importTarget = null },
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        SettingsTextField(
                            label = stringResource(R.string.plugins_instance_owner_optional),
                            value = importOwnerId,
                            singleLine = true,
                            enabled = !importInProgress,
                            onChange = { importOwnerId = it },
                        )
                        SettingsTextField(
                            label = stringResource(R.string.plugins_dependency_bindings_json),
                            value = importDependencyBindings,
                            singleLine = false,
                            enabled = !importInProgress,
                            onChange = { importDependencyBindings = it },
                        )
                    }
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_import_confirm_action),
                        onCancel = { importTarget = null },
                        cancelEnabled = !importInProgress,
                        confirmEnabled = !importInProgress,
                        onConfirm = { installSelectedPackage(selectedPackage) },
                    )
                }
            }
            val updateReview = replacementReview
            if (updateReview != null) {
                val preflight = updateReview.preflight
                val summary = buildString {
                    appendLine("Instance: ${updateReview.ownerId}")
                    appendLine("Implementation: ${preflight.manifestId}")
                    appendLine("Version: ${preflight.oldVersion} → ${preflight.candidateVersion} (${preflight.version.relation})")
                    appendLine("SHA-256: ${preflight.installedArchiveSha256} → ${preflight.candidateArchiveSha256}")
                    appendLine("Added capabilities: ${preflight.capabilities.added.sorted().joinToString().ifEmpty { "none" }}")
                    appendLine("Removed capabilities: ${preflight.capabilities.removed.sorted().joinToString().ifEmpty { "none" }}")
                    appendLine("Source: local file; publisher is not authenticated")
                    appendLine("Replacement clears existing grants and settings; reauthorization will be required.")
                    if (preflight.risks.isNotEmpty()) append("Risks: ${preflight.risks.joinToString()}")
                }
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_replace_title, updateReview.ownerId, preflight.manifestId),
                    summary = summary,
                    onDismissRequest = { if (!replacementInProgress) replacementReview = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_replace_action),
                        onCancel = { replacementReview = null },
                        cancelEnabled = !replacementInProgress,
                        confirmEnabled = !replacementInProgress,
                        destructive = true,
                        onConfirm = {
                            replacementInProgress = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { EtaKernel.replaceEtapPackage(updateReview, explicitlyConfirmed = true) }
                                }
                                replacementInProgress = false
                                replacementReview = null
                                result.onSuccess { manifest ->
                                    Toast.makeText(context, context.getString(R.string.plugins_replaced, manifest.id), Toast.LENGTH_LONG).show()
                                }.onFailure { failure ->
                                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                                }
                                snapshot = readSnapshot()
                            }
                        },
                    )
                }
            }
            val registryRequest = registryImportRequest
            if (registryRequest != null) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(
                        R.string.plugins_install_title,
                        registryRequest.manifest.name,
                        registryRequest.manifest.version,
                    ),
                    summary = buildString {
                        appendLine("Verified package ID: ${registryRequest.manifest.id}")
                        appendLine("Runtime: ${registryRequest.manifest.runtime} · ${registryRequest.manifest.runtimeProfile}")
                        appendLine("Capabilities: ${registryRequest.manifest.capabilities.sorted().joinToString().ifEmpty { "none" }}")
                        appendLine("Dependencies: ${registryRequest.manifest.requires.sorted().joinToString().ifEmpty { "none" }}")
                        appendLine("Runtime requirements: ${registryRequest.manifest.runtimeRequirements.joinToString { requirement ->
                            buildString {
                                append(requirement.id)
                                requirement.version?.let { append(" ").append(it) }
                                requirement.executable?.let { append(" [").append(it).append("]") }
                            }
                        }.ifEmpty { "none" }}")
                        appendLine("Catalog summary: ${registryRequest.candidate.summary.ifBlank { "No summary supplied" }}")
                        appendLine("Source: ${registryRequest.candidate.effectiveArchiveSource.reference}")
                        appendLine("Publisher claim: ${registryRequest.candidate.source.publisher}")
                        appendLine("Signature: ${registryPublisherStates[registryRequest.candidate.pluginId + "@" + registryRequest.candidate.version] ?: "Publisher not verified"}")
                        appendLine("Archive digest and manifest identity/version have been verified.")
                        append("Explicit capability grants are managed separately after installation.")
                    },
                    onDismissRequest = { if (!importInProgress) registryImportRequest = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_import_confirm_action),
                        onCancel = { registryImportRequest = null },
                        cancelEnabled = !importInProgress,
                        confirmEnabled = !importInProgress && registryInstalledConflict(registryRequest.candidate, snapshot.statuses.map { it.id }) == null,
                        onConfirm = { installRegistryRequest(registryRequest) },
                    )
                }
            }
            val reviewCandidate = registryReviewCandidate
            if (reviewCandidate != null) {
                val installedDefaultOwner = registryUpdateOwner(reviewCandidate, snapshot.statuses)
                    ?.let { ownerId -> snapshot.statuses.first { it.id == ownerId } }
                val conflict = registryInstalledConflict(reviewCandidate, snapshot.statuses.map { it.id })
                val updateAvailable = installedDefaultOwner != null
                val downloading = registryDownloadJob?.isActive == true
                val canDownload = reviewCandidate.effectiveArchiveSource.kind == "remote" ||
                    reviewCandidate.effectiveArchiveSource.kind == "npm"
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_review_title, reviewCandidate.name, reviewCandidate.version),
                    summary = buildString {
                        appendLine("ID: ${reviewCandidate.pluginId}")
                        appendLine("Summary: ${reviewCandidate.summary.ifBlank { "No summary supplied" }}")
                        appendLine("Source: ${reviewCandidate.source.kind} ${reviewCandidate.source.reference}")
                        appendLine("Publisher claim: ${reviewCandidate.source.publisher}")
                        appendLine("Signature: ${registryPublisherStates[reviewCandidate.pluginId + "@" + reviewCandidate.version] ?: "Publisher not verified"}")
                        appendLine("SHA-256: ${reviewCandidate.archiveDigest}")
                        if (updateAvailable) {
                            append("Installed default owner: ${installedDefaultOwner.id}; archive verification and compatibility preflight are required before replacement.")
                        } else if (conflict != null) {
                            append("Conflict: $conflict. Custom-owner updates must use that instance's Replace package action.")
                        } else {
                            append("The archive will be verified before a separate explicit installation confirmation.")
                        }
                    },
                    onDismissRequest = { registryReviewCandidate = null },
                ) {
                    DialogActions(
                        confirmText = when {
                            downloading -> stringResource(R.string.plugins_cancel_download)
                            canDownload && updateAvailable -> stringResource(R.string.plugins_download_update)
                            canDownload && conflict == null -> stringResource(R.string.plugins_download_install)
                            updateAvailable -> stringResource(R.string.plugins_choose_update_archive)
                            conflict == null -> stringResource(R.string.plugins_choose_archive)
                            else -> stringResource(R.string.plugins_already_installed)
                        },
                        onCancel = { registryReviewCandidate = null },
                        cancelEnabled = !downloading,
                        confirmEnabled = downloading || canDownload && (updateAvailable || conflict == null) || updateAvailable || conflict == null,
                        onConfirm = {
                            if (downloading) {
                                registryDownloadJob?.cancel()
                                registryDownloadJob = null
                                registryRequestSequence++
                                replacementInProgress = false
                            } else if (canDownload) {
                                downloadRegistryCandidate(reviewCandidate, installedDefaultOwner?.id)
                            } else {
                                registryRequestSequence++
                                registryImportRequest = null
                                registryPickerRequest = RegistryPickerRequest(
                                    reviewCandidate,
                                    registryRequestSequence,
                                    installedDefaultOwner?.id,
                                )
                                replacementInProgress = installedDefaultOwner != null
                                registryReviewCandidate = null
                                registryArchivePicker.launch(arrayOf("application/zip", "application/octet-stream"))
                            }
                        },
                    )
                }
            }
            val rollback = rollbackTarget
            if (rollback != null) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_roll_back_title, rollback.ownerId, rollback.manifestId, rollback.version),
                    summary = stringResource(R.string.plugins_rollback_summary),
                    onDismissRequest = { if (!rollbackInProgress) rollbackTarget = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_rollback_action),
                        onCancel = { rollbackTarget = null },
                        cancelEnabled = !rollbackInProgress,
                        confirmEnabled = !rollbackInProgress,
                        destructive = true,
                        onConfirm = {
                            rollbackInProgress = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { EtaKernel.rollbackEtapPackage(rollback) }
                                }
                                rollbackInProgress = false
                                rollbackTarget = null
                                result.onFailure { failure -> Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show() }
                                snapshot = readSnapshot()
                            }
                        },
                    )
                }
            }
            val target = uninstallTarget
            if (target != null) {
                EtaWindowDialog(
                    show = true,
                    title = "Uninstall ${target.ownerId} (${target.implementationId})?",
                    summary = stringResource(R.string.plugins_uninstall_confirm_summary),
                    onDismissRequest = { if (!uninstallInProgress) uninstallTarget = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_uninstall_action),
                        onCancel = { uninstallTarget = null },
                        cancelEnabled = !uninstallInProgress,
                        confirmEnabled = !uninstallInProgress,
                        destructive = true,
                        onConfirm = {
                            uninstallInProgress = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { EtaKernel.uninstallEtapPackage(target.id) }
                                }
                                uninstallInProgress = false
                                uninstallTarget = null
                                result.onSuccess { removed ->
                                    Toast.makeText(
                                        context,
                                        context.getString(
                                            if (removed) R.string.plugins_uninstalled else R.string.plugins_already_uninstalled,
                                            target.id,
                                        ),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }.onFailure { failure ->
                                    Toast.makeText(
                                        context,
                                        context.getString(
                                            R.string.plugins_uninstall_failed,
                                            failure.message ?: failure.javaClass.simpleName,
                                        ),
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                                snapshot = readSnapshot()
                            }
                        },
                    )
                }
            }
            val invalidPackageId = invalidPackageRemoveTarget
            if (invalidPackageId != null) {
                EtaWindowDialog(
                    show = true,
                    title = stringResource(R.string.plugins_remove_unreadable_title, invalidPackageId),
                    summary = "The package has a valid local SHA-256 pin but cannot be loaded. Removing it deletes the archive and pin and clears saved plugin state. This does not authenticate its publisher.",
                    onDismissRequest = { if (!invalidPackageRemoveInProgress) invalidPackageRemoveTarget = null },
                ) {
                    DialogActions(
                        confirmText = stringResource(R.string.plugins_remove_package),
                        onCancel = { invalidPackageRemoveTarget = null },
                        cancelEnabled = !invalidPackageRemoveInProgress,
                        confirmEnabled = !invalidPackageRemoveInProgress,
                        destructive = true,
                        onConfirm = {
                            invalidPackageRemoveInProgress = true
                            scope.launch {
                                val result = withContext(Dispatchers.IO) {
                                    runCatching { EtaKernel.removeInvalidUnregisteredEtapPackage(invalidPackageId) }
                                }
                                invalidPackageRemoveInProgress = false
                                invalidPackageRemoveTarget = null
                                result.onFailure { failure ->
                                    Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
                                }
                                snapshot = readSnapshot()
                            }
                        },
                    )
                }
            }
        },
    ) {
        if (mirrorPage) {
            item(key = "mirror_enable") {
                SmallTitle("下载加速")
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaSwitchPreference(
                        title = "启用下载加速",
                        summary = "GitHub 与 npm 自动优先走加速/国内镜像，DSH Market Pro 优先 jsDelivr，失败自动回退直连",
                        checked = mirrorEnabled,
                        onCheckedChange = { enabled ->
                            GitHubDownloadMirror.setEnabled(context, enabled)
                            mirrorEnabled = enabled
                        },
                    )
                }
            }
            item(key = "mirror_add") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "前缀地址",
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        SettingsTextField(
                            label = "https://",
                            value = mirrorDraft,
                            singleLine = true,
                            onChange = { mirrorDraft = it.trim() },
                        )
                        val canAdd = GitHubDownloadMirror.sanitizePrefixes(listOf(mirrorDraft)).isNotEmpty()
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (canAdd) MiuixTheme.colorScheme.secondaryContainer else MiuixTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable(enabled = canAdd) {
                                    val cleaned = GitHubDownloadMirror.sanitizePrefixes(listOf(mirrorDraft))
                                    val next = (mirrorPrefixes + cleaned).distinct()
                                    GitHubDownloadMirror.setPrefixes(context, next)
                                    mirrorPrefixes = GitHubDownloadMirror.currentPrefixes(context)
                                    mirrorDraft = ""
                                    Toast.makeText(context, "已添加镜像前缀", Toast.LENGTH_SHORT).show()
                                },
                        ) {
                            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text(
                                    text = "添加到已保存",
                                    style = MiuixTheme.textStyles.button,
                                    color = if (canAdd) MiuixTheme.colorScheme.onSecondaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }
            item(key = "mirror_common") {
                SmallTitle("常用前缀（点击添加）")
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    GitHubDownloadMirror.builtInPrefixes.forEach { prefix ->
                        val added = prefix in mirrorPrefixes
                        EtaArrowPreference(
                            title = prefix,
                            summary = if (added) "已保存" else "点击添加",
                            onClick = {
                                if (!added) {
                                    val next = (mirrorPrefixes + prefix).distinct()
                                    GitHubDownloadMirror.setPrefixes(context, next)
                                    mirrorPrefixes = GitHubDownloadMirror.currentPrefixes(context)
                                }
                            },
                        )
                    }
                }
            }
            item(key = "mirror_saved") {
                SmallTitle("已保存的前缀")
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                        if (mirrorPrefixes.isEmpty()) {
                            Text(
                                text = "暂无已保存的前缀",
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        }
                        mirrorPrefixes.forEach { prefix ->
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = prefix,
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                                EtaTextButton(
                                    text = "删除",
                                    onClick = {
                                        val next = mirrorPrefixes.filterNot { it == prefix }
                                        GitHubDownloadMirror.setPrefixes(context, next)
                                        mirrorPrefixes = GitHubDownloadMirror.currentPrefixes(context)
                                    },
                                )
                            }
                        }
                        EtaTextButton(
                            text = "恢复内置可用前缀",
                            onClick = {
                                GitHubDownloadMirror.setPrefixes(context, GitHubDownloadMirror.builtInPrefixes)
                                mirrorPrefixes = GitHubDownloadMirror.currentPrefixes(context)
                            },
                        )
                    }
                }
            }
        } else if (pluginSettingsPage) {
            item(key = "plugins_settings_node") {
                SmallTitle("运行环境")
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaArrowPreference(
                        title = "Node 兼容",
                        summary = "辅内核与 Node / Cordis 兼容运行环境",
                        onClick = onOpenNodeCompat,
                    )
                }
            }
            item(key = "plugins_settings_mirror") {
                SmallTitle("下载与镜像")
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaArrowPreference(
                        title = "下载加速",
                        summary = (if (mirrorEnabled) "已开启" else "已关闭") + " · 已保存 ${mirrorPrefixes.size} 个镜像前缀",
                        onClick = { mirrorPage = true },
                    )
                }
            }
            item(key = "plugins_guide") {
                SmallTitle(stringResource(R.string.plugin_guide_title))
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaArrowPreference(
                        title = stringResource(R.string.plugins_market_guide_entry),
                        summary = stringResource(R.string.plugins_market_guide_entry_summary),
                        onClick = { showPluginGuide = true },
                    )
                }
            }
            item(key = "plugins_builtin_catalog") {
                SmallTitle(stringResource(R.string.plugins_builtin_catalog))
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    builtinCatalog.forEach { item ->
                        EtaSwitchPreference(
                            title = item.name + " · " + item.version,
                            summary = item.description,
                            checked = item.enabled,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    val failure = withContext(Dispatchers.IO) {
                                        runCatching { EtaKernel.setBuiltinPluginEnabled(item.instanceId, enabled) }.exceptionOrNull()
                                    }
                                    builtinCatalog = runCatching { EtaKernel.builtinPluginCatalog() }.getOrDefault(emptyList())
                                    if (failure != null) {
                                        Toast.makeText(
                                            context,
                                            context.getString(R.string.plugins_builtin_catalog_failed) + ": " + (failure.message ?: failure.javaClass.simpleName),
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                                }
                            },
                        )
                    }
                }
            }
            item(key = "plugins_safe_mode") {
                SmallTitle(stringResource(R.string.plugins_safe_mode_title))
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaSwitchPreference(
                        title = stringResource(R.string.plugins_safe_mode_title),
                        summary = stringResource(R.string.plugins_safe_mode_summary),
                        checked = snapshot.safeMode,
                        onCheckedChange = { enabled ->
                            val changed = EtaKernel.setSafeMode(enabled)
                            snapshot = readSnapshot()
                            Toast.makeText(
                                context,
                                context.getString(
                                    if (!changed) R.string.plugins_safe_mode_unavailable
                                    else if (enabled) R.string.plugins_safe_mode_on
                                    else R.string.plugins_safe_mode_off,
                                ),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    )
                }
            }
            item(key = "plugins_advanced_toggle") {
                SmallTitle("高级与诊断")
                EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                    EtaArrowPreference(
                        title = "高级与诊断",
                        summary = if (settingsAdvanced) "已展开，点击收起" else "插件组合、核心链路接管、崩溃记录与贡献项",
                        onClick = { settingsAdvanced = !settingsAdvanced },
                    )
                }
            }
            if (settingsAdvanced) {
                item(key = "plugins_composition") {
                    EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                        EtaArrowPreference(
                            title = stringResource(R.string.plugins_edit_composition),
                            summary = stringResource(R.string.plugins_edit_composition_summary),
                            onClick = {
                                compositionDraft = io.github.mangi.eta.plugin.PluginCompositionCodec.encode(
                                    EtaKernel.builtinComposition(), pretty = true,
                                )
                                compositionDialog = true
                            },
                        )
                    }
                }
                item(key = "plugins_provider_hub") {
                    PluginProviderHubSection(surfaceRevision)
                }
                if (snapshot.invalidUnregisteredPackages.isNotEmpty()) {
                    item(key = "plugins_invalid_unregistered") {
                        SmallTitle(stringResource(R.string.plugins_unreadable_packages))
                        EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                            snapshot.invalidUnregisteredPackages.forEach { id ->
                                EtaArrowPreference(
                                    title = id,
                                    summary = stringResource(R.string.plugins_unreadable_summary),
                                    enabled = !invalidPackageRemoveInProgress,
                                    onClick = { invalidPackageRemoveTarget = id },
                                )
                            }
                        }
                    }
                }
                snapshot.lastCrash?.let { crash ->
                    item(key = "plugins_last_crash") {
                        SmallTitle(stringResource(R.string.plugins_last_crash))
                        Text(
                            text = crash,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
                if (snapshot.pages.isNotEmpty()) {
                    item(key = "plugins_pages") {
                        SmallTitle(stringResource(R.string.plugins_pages_title))
                        EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                            snapshot.pages.forEach { page ->
                                EtaArrowPreference(
                                    title = page.title,
                                    summary = page.id,
                                    onClick = { onOpenPage(page.id) },
                                )
                            }
                        }
                    }
                }
                if (snapshot.features.isNotEmpty()) {
                    item(key = "plugins_features") {
                        SmallTitle(stringResource(R.string.plugins_features_title))
                        EtaPreferenceGroup(modifier = Modifier.padding(horizontal = 12.dp)) {
                            snapshot.features.forEach { feature ->
                                EtaArrowPreference(
                                    title = feature.title,
                                    summary = feature.description.ifBlank { feature.id },
                                    onClick = { scope.launch { runPluginFeatureWithFeedback(context, feature.id) } },
                                )
                            }
                        }
                    }
                }
            }
        } else if (selectedPluginTab == 0) {
        item(key = "plugins_simple_installed") {
            val externalPlugins = snapshot.statuses.filter { it.isExternalUserPlugin() }
            if (externalPlugins.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 72.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MiuixTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Box(
                            modifier = Modifier.size(72.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = MiuixIcons.Glass.File,
                                contentDescription = null,
                                modifier = Modifier.size(34.dp),
                                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    Text(
                        text = "还没有安装插件",
                        style = MiuixTheme.textStyles.title3,
                        fontWeight = FontWeight.SemiBold,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "点右上角「+」导入本地插件包或远程安装，内置插件已收进右上角设置。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                val installedManifestMap = remember(snapshot, pluginDetailRefreshToken) {
                    runCatching { EtaKernel.installedEtapManifests().associateBy { it.id } }.getOrDefault(emptyMap())
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (checkingPluginUpdates) {
                        Text(
                            text = "正在检查插件更新…",
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                        )
                    }
                    externalPlugins.forEach { status ->
                        val updateInfo = installedUpdates[status.id]
                        SimpleInstalledPluginCard(
                            status = status,
                            manifest = installedManifestMap[status.id],
                            stateLabel = pluginStateLabel(status.state),
                            permissionCount = snapshot.capabilities[status.id]?.declared?.size ?: 0,
                            updateInfo = updateInfo,
                            updating = updatingPluginId == status.id,
                            onUpdate = { updateInfo?.let { updateInstalledPlugin(it) } },
                            onOpen = { pluginDetailTarget = status; pluginDetailVisible = true },
                            onToggle = { enabled ->
                                val host = EtaKernel.pluginHost() ?: return@SimpleInstalledPluginCard
                                scope.launch {
                                    val failure = withContext(Dispatchers.IO) {
                                        runCatching {
                                            if (enabled) enablePluginWithAllPermissions(host, status.id) else host.disable(status.id)
                                        }.exceptionOrNull()
                                    }
                                    failure?.let { Toast.makeText(context, it.message ?: it.javaClass.simpleName, Toast.LENGTH_LONG).show() }
                                    snapshot = readSnapshot()
                                }
                            },
                        )
                    }
                }
            }
        }

        } else {
            item(key = "plugins_market_pane") {
                Box(modifier = Modifier.fillParentMaxSize()) {
                    PluginMarketPane(
                        onInstalled = { snapshot = readSnapshot() },
                    )
                }
            }
        }
    }
}

internal data class RegistryPickerRequest(
    val candidate: EtapRegistryCandidate,
    val sequence: Long,
    val updateOwnerId: String? = null,
)

internal data class EtapRegistryImportRequest(
    val candidate: EtapRegistryCandidate,
    val archiveBytes: ByteArray,
    val manifest: io.github.mangi.eta.plugin.PluginManifest,
)

internal fun readEtapArchiveSnapshot(input: java.io.InputStream): ByteArray {
    val maxBytes = io.github.mangi.eta.plugin.EtapPackageLoader.MAX_ARCHIVE_BYTES
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        total += count
        require(total <= maxBytes) { "ETAP_ARCHIVE_SIZE_INVALID" }
        output.write(buffer, 0, count)
    }
    require(total > 0) { "ETAP_ARCHIVE_SIZE_INVALID" }
    return output.toByteArray()
}

internal fun createEtapRegistryImportRequest(
    candidate: EtapRegistryCandidate,
    archiveBytes: ByteArray,
): EtapRegistryImportRequest {
    require(archiveBytes.size.toLong() in 1..io.github.mangi.eta.plugin.EtapPackageLoader.MAX_ARCHIVE_BYTES) {
        "ETAP_ARCHIVE_SIZE_INVALID"
    }
    val actualDigest = MessageDigest.getInstance("SHA-256").digest(archiveBytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    require(actualDigest == candidate.archiveDigest) { "REGISTRY_ARCHIVE_DIGEST_MISMATCH" }
    val temp = File.createTempFile("etap-registry-verify-", ".etap")
    try {
        temp.writeBytes(archiveBytes)
        val manifest = io.github.mangi.eta.plugin.EtapPackageLoader.load(temp).manifest
        require(manifest.id == candidate.pluginId) { "REGISTRY_ARCHIVE_ID_MISMATCH" }
        require(manifest.version == candidate.version) { "REGISTRY_ARCHIVE_VERSION_MISMATCH" }
        return EtapRegistryImportRequest(candidate, archiveBytes.copyOf(), manifest)
    } finally {
        temp.delete()
    }
}

internal fun <T> confirmEtapRegistryImport(
    request: EtapRegistryImportRequest,
    activeRequest: EtapRegistryImportRequest?,
    install: (ByteArray) -> T,
): T {
    check(activeRequest === request) { "REGISTRY_IMPORT_REQUEST_STALE" }
    return install(request.archiveBytes)
}

internal fun registryInstalledConflict(candidate: EtapRegistryCandidate, installedIds: Collection<String>): String? =
    if (candidate.pluginId in installedIds) "ETAP_PACKAGE_ALREADY_INSTALLED:${candidate.pluginId}" else null

internal fun registryUpdateOwner(
    candidate: EtapRegistryCandidate,
    statuses: Collection<PluginHost.PluginStatus>,
): String? = statuses.firstOrNull {
    it.external && it.ownerId == it.implementationId && it.implementationId == candidate.pluginId
}?.ownerId

internal fun <T> installEtapRegistryCandidate(
    archiveBytes: ByteArray,
    candidate: EtapRegistryCandidate,
    install: (ByteArray) -> T,
): T {
    val request = createEtapRegistryImportRequest(candidate, archiveBytes)
    return confirmEtapRegistryImport(request, request, install)
}

internal fun registryIndexFetchOrder(primaryUrl: String, mirrorUrls: List<String>): List<String> {
    val uri = runCatching { java.net.URI(primaryUrl) }.getOrNull()
    val isSafeHttpsUrl = uri?.let {
        it.scheme.equals("https", ignoreCase = true) && it.rawUserInfo == null &&
            it.rawQuery == null && it.rawFragment == null && (it.port == -1 || it.port == 443)
    } == true
    val parts = uri?.rawPath?.split('/')?.filter(String::isNotBlank).orEmpty()
    val fallbacks = when {
        !isSafeHttpsUrl -> emptyList()
        uri?.host.equals("raw.githubusercontent.com", ignoreCase = true) && parts.size >= 4 -> {
            val cdnPath = "/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts.drop(3).joinToString("/")}"
            listOf("https://cdn.jsdelivr.net$cdnPath", "https://fastly.jsdelivr.net$cdnPath")
        }
        uri?.host.equals("cdn.jsdelivr.net", ignoreCase = true) && parts.size >= 4 && parts[0] == "gh" -> {
            val rawPath = "/${parts[1]}/${parts[2].substringBefore('@')}/${parts[2].substringAfter('@')}/${parts.drop(3).joinToString("/")}"
            listOf("https://raw.githubusercontent.com$rawPath", "https://fastly.jsdelivr.net${uri.rawPath}")
        }
        uri?.host.equals("fastly.jsdelivr.net", ignoreCase = true) && parts.size >= 4 && parts[0] == "gh" -> {
            val rawPath = "/${parts[1]}/${parts[2].substringBefore('@')}/${parts[2].substringAfter('@')}/${parts.drop(3).joinToString("/")}"
            listOf("https://cdn.jsdelivr.net${uri.rawPath}", "https://raw.githubusercontent.com$rawPath")
        }
        else -> emptyList()
    }
    return (listOf(primaryUrl) + fallbacks + mirrorUrls).distinct()
}

internal fun marketIndexStatusLabel(index: EtapMarketIndexPreference, loadStatus: String?): String =
    buildString {
        append(index.url)
        append(" · ")
        append(if (index.enabled) "Enabled" else "Disabled")
        if (index.enabled) loadStatus?.let { append(" · "); append(it) }
    }

internal fun installEtapBytes(
    bytes: ByteArray,
    ownerId: String? = null,
    dependencyBindings: Map<String, String> = emptyMap(),
) = EtaKernel.installEtapPackage(ByteArrayInputStream(bytes), ownerId, dependencyBindings)

internal data class PluginFeatureExecutionBinding(
    val ownerId: String,
    val generation: Long,
    val feature: FeatureContribution,
)

internal fun capturePluginFeatureExecutionBinding(
    host: PluginHost?,
    featureId: String,
): PluginFeatureExecutionBinding? {
    return host?.withActiveFeature(featureId) { ownerId, generation, feature ->
        PluginFeatureExecutionBinding(ownerId, generation, feature)
    }
}

internal fun isCurrentPluginFeatureExecution(
    host: PluginHost?,
    binding: PluginFeatureExecutionBinding?,
): Boolean = host != null && binding != null && host.isActiveContribution(
    binding.ownerId,
    binding.generation,
    ExtensionPoints.FEATURES,
    binding.feature,
)

internal suspend fun runPluginFeatureWithFeedback(context: Context, featureId: String) {
    val host = EtaKernel.pluginHost()
    val binding = capturePluginFeatureExecutionBinding(host, featureId)
    val outcome = try {
        withContext(Dispatchers.IO) { EtaKernel.runFeature(featureId, host) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (outcome != null && !isCurrentPluginFeatureExecution(host, binding)) return
    Toast.makeText(context, formatPluginFeatureFeedback(context, outcome), Toast.LENGTH_LONG).show()
}

internal fun formatPluginFeatureFeedback(context: Context, outcome: EtaKernel.FeatureOutcome?): String {
    val message = outcome?.message?.take(300)
    return when {
        outcome?.success == true && !message.isNullOrBlank() ->
            "${context.getString(R.string.tool_status_success)}\n$message"
        outcome != null && !message.isNullOrBlank() ->
            "${context.getString(R.string.tool_status_failed)}\n$message"
        else -> context.getString(R.string.tool_status_failed)
    }
}

/** 声明式插件页：只渲染宿主认识的 section 类型，未知类型忽略。 */
@Composable
internal fun PluginPageScreen(
    page: UiPageContribution,
    surfaceRevision: Long,
    onBack: () -> Unit,
    onRunFeature: (String) -> Unit,
) {
    if (page.kind == UiPageContribution.KIND_WEB) {
        PluginWebPanelScreen(page = page, onBack = onBack)
        return
    }
    val body = remember(page, surfaceRevision) { page.resolvedSections() }
    ScaffoldPage(
        title = page.title,
        onBack = onBack,
    ) {
        if (body.isEmpty()) {
            item(key = "plugin_page_empty") {
                Text(
                    text = stringResource(R.string.plugins_no_items),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        } else {
            body.forEachIndexed { index, section ->
                item(key = "plugin_page_section_$index") {
                    PluginPageSection(section, onRunFeature)
                }
            }
        }
    }
}

@Composable
private fun PluginPageSection(section: JSONObject?, onRunFeature: (String) -> Unit) {
    if (section == null) return
    val modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = 8.dp)
    when (section.optString("kind")) {
        "group" -> Column(modifier = modifier) {
            Text(text = section.optString("text"))
            val children = section.optJSONArray("children") ?: JSONArray()
            for (index in 0 until children.length()) PluginPageSection(children.optJSONObject(index), onRunFeature)
        }
        "text" -> Text(text = section.optString("text"), modifier = modifier)
        "list" -> Column(modifier = modifier) {
            val items: JSONArray = section.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                Text(text = "· ${items.optString(i)}")
            }
        }
        "button" -> Column(modifier = modifier) {
            val featureId = section.optString("feature")
            EtaTextButton(
                text = section.optString("label").ifBlank { featureId },
                onClick = { onRunFeature(featureId) },
            )
        }
    }
}

@Composable
private fun SimplePluginActionButton(
    text: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Surface(
        modifier = modifier
            .height(44.dp)
            .clip(shape)
            .clickable(onClick = onClick),
        shape = shape,
        color = if (primary) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceContainerHigh,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MiuixTheme.textStyles.button,
                color = if (primary) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onSurface,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun SimpleInstalledPluginCard(
    status: PluginHost.PluginStatus,
    manifest: io.github.mangi.eta.plugin.PluginManifest?,
    stateLabel: String,
    permissionCount: Int,
    updateInfo: PluginUpdateInfo?,
    updating: Boolean,
    onUpdate: () -> Unit,
    onOpen: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val version = manifest?.version?.takeIf { it.isNotBlank() }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = manifest?.name?.takeIf { it.isNotBlank() } ?: status.ownerId,
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (updateInfo != null) {
                    Text(
                        text = "${version ?: updateInfo.currentVersion} → ${updateInfo.latestVersion} · ${updateInfo.sourceTitle}",
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "$stateLabel · $permissionCount 项权限",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                    )
                } else {
                    Text(
                        text = buildString {
                            if (!version.isNullOrBlank()) append(version).append(" · ")
                            append(stateLabel).append(" · ").append(permissionCount).append(" 项权限")
                        },
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (updateInfo != null) {
                Surface(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(enabled = !updating, onClick = onUpdate),
                    shape = RoundedCornerShape(999.dp),
                    color = MiuixTheme.colorScheme.primaryContainer,
                ) {
                    Text(
                        text = if (updating) "更新中" else "更新",
                        style = MiuixTheme.textStyles.footnote1,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    )
                }
            }
            EtaSwitch(
                checked = status.state == PluginHost.PluginState.ENABLED,
                onCheckedChange = onToggle,
            )
        }
    }
}

private fun friendlyPluginInstallError(failure: Throwable): String {
    val raw = failure.message?.trim().orEmpty()
    val code = raw.substringBefore(':').trim()
    return when {
        code == "ETAP_SIDECAR_PLUGIN_SERVICE_INVALID" -> "插件清单中的服务声明不合法，无法安装"
        code == "ETAP_SIDECAR_PLUGIN_INVALID" -> "插件的 Node/Cordis 侧车声明不合法，无法安装"
        code == "ETAP_SIDECAR_PLUGIN_ENTRY_INVALID" || code == "ETAP_SIDECAR_PLUGIN_ENTRY_MISSING" -> "插件入口文件缺失或不受支持，无法安装"
        code == "ETAP_SIDECAR_PLUGIN_TIMEOUT_INVALID" || code == "ETAP_SIDECAR_PLUGIN_COMPAT_INVALID" || code == "ETAP_SIDECAR_PLUGIN_CONFIG_INVALID" -> "插件的侧车配置不合法，无法安装"
        code == "ETAP_PACKAGE_ALREADY_INSTALLED" -> "该插件已安装"
        code == "ETAP_ARCHIVE_SIZE_INVALID" || code == "ETAP_SIDECAR_PLUGIN_BUNDLE_TOO_LARGE" -> "插件包过大，无法安装"
        raw.contains("UnknownHost", true) || raw.contains("Failed to connect", true) || raw.contains("timeout", true) || raw.contains("timed out", true) -> "下载失败，请检查网络或插件链接后重试"
        raw.matches(Regex("^[A-Z][A-Z0-9_]{3,}$")) -> "安装失败（错误码：$raw）"
        raw.isNotEmpty() -> raw
        else -> "安装失败：${failure.javaClass.simpleName}"
    }
}
