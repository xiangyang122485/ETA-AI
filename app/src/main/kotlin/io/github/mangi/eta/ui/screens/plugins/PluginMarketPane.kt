package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.plugin.DshGoCommunitySource
import io.github.mangi.eta.plugin.DshGoMarketCatalog
import io.github.mangi.eta.plugin.DshGoMarketClient
import io.github.mangi.eta.plugin.DshGoMarketEntry
import io.github.mangi.eta.plugin.DshGoMarketFilter
import io.github.mangi.eta.plugin.DshGoMarketInstaller
import io.github.mangi.eta.plugin.DshGoMarketParser
import io.github.mangi.eta.plugin.DshGoMarketRisk
import io.github.mangi.eta.plugin.DshGoMarketScope
import io.github.mangi.eta.plugin.DshGoSemver
import io.github.mangi.eta.plugin.EtapSourceProvenance
import io.github.mangi.eta.plugin.DshGoPreparedInstall
import io.github.mangi.eta.plugin.DshPackageCompat
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalog
import io.github.mangi.eta.plugin.EtapRegistryCatalogCache
import io.github.mangi.eta.plugin.EtapRegistrySource
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.components.TopLayer
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayFieldBackgroundColor
import io.github.mangi.eta.ui.screens.mcp.McpConnectorAuth
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCatalog
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCategory
import io.github.mangi.eta.ui.screens.mcp.McpConnectorEntry
import io.github.mangi.eta.ui.screens.mcp.displayCategory
import io.github.mangi.eta.ui.screens.mcp.displayDescription
import io.github.mangi.eta.ui.screens.mcp.displayName
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.glass.GlassDropdownPopup
import top.yukonga.miuix.kmp.glass.GlassPopupDefaults
import top.yukonga.miuix.kmp.glass.GlassPopupItem
import top.yukonga.miuix.kmp.glass.GlassPopupSizing
import top.yukonga.miuix.kmp.glass.glassPopupAnchorRow
import top.yukonga.miuix.kmp.glass.glassPopupAnchorValue
import top.yukonga.miuix.kmp.glass.rememberGlassPopupAnchor
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

internal const val MARKET_SOURCE_PREFS = "eta_plugin_market_source"
private const val KEY_SELECTED_SOURCE = "selected_source"
private const val KEY_SELECTED_SKILL_SOURCE = "selected_skill_source"
internal const val KEY_CUSTOM_SOURCES = "custom_sources"
private const val KEY_CUSTOM_SKILL_SOURCES = "custom_skill_sources"

private val CardAccentColors = listOf(
    Color(0xFFDCE8FF),
    Color(0xFFE7E0F5),
    Color(0xFFFCE4E4),
    Color(0xFFE1F1E6),
    Color(0xFFFCEFD9),
)

internal data class PluginMarketSource(
    val id: String,
    val title: String,
    val summary: String,
    val url: String? = null,
    val kind: String,
)

private fun builtinMarketSources(): List<PluginMarketSource> = listOf(
    PluginMarketSource(
        id = "eta",
        title = "Eta 插件市场",
        summary = "内置精选插件，支持离线安装",
        kind = "eta",
    ),
    PluginMarketSource(
        id = "dshgo",
        title = "DSH Go 市场",
        summary = "官方索引 + 社区目录，自动选择可用镜像",
        kind = "dshgo",
    ),
    PluginMarketSource(
        id = DshGoCommunitySource.DSH_MARKET_PRO.id,
        title = "DSH Market Pro",
        summary = DshGoCommunitySource.DSH_MARKET_PRO.urls.first(),
        url = DshGoCommunitySource.DSH_MARKET_PRO.urls.first(),
        kind = "community",
    ),
    PluginMarketSource(
        id = DshGoCommunitySource.DSHFIND.id,
        title = "DSHFind",
        summary = DshGoCommunitySource.DSHFIND.urls.first(),
        url = DshGoCommunitySource.DSHFIND.urls.first(),
        kind = "community",
    ),
)

private fun readSelectedSourceId(context: Context): String =
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_SELECTED_SOURCE, "eta") ?: "eta"

private fun saveSelectedSourceId(context: Context, id: String) {
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SELECTED_SOURCE, id).apply()
}

private fun readSelectedSkillSourceId(context: Context): String =
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_SELECTED_SKILL_SOURCE, SkillMarketSources.ETA_OFFICIAL.id)
        ?: SkillMarketSources.ETA_OFFICIAL.id

private fun saveSelectedSkillSourceId(context: Context, id: String) {
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_SELECTED_SKILL_SOURCE, id).apply()
}

internal fun readCustomSources(context: Context): List<PluginMarketSource> {
    val raw = context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_CUSTOM_SOURCES, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                val title = item.optString("title")
                val url = item.optString("url")
                if (id.isNotBlank() && title.isNotBlank() && url.startsWith("https://")) {
                    add(PluginMarketSource(id, title, url, url, "custom"))
                }
            }
        }
    }.getOrDefault(emptyList())
}

private fun saveCustomSources(context: Context, sources: List<PluginMarketSource>) {
    val array = JSONArray()
    sources.forEach { source ->
        array.put(JSONObject().put("id", source.id).put("title", source.title).put("url", source.url))
    }
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_CUSTOM_SOURCES, array.toString()).apply()
}

internal fun readCustomSkillSources(context: Context): List<SkillMarketSource> {
    val raw = context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .getString(KEY_CUSTOM_SKILL_SOURCES, null) ?: return emptyList()
    return runCatching {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                val title = item.optString("title")
                val url = item.optString("url")
                if (id.isNotBlank() && title.isNotBlank() && url.startsWith("https://")) {
                    add(SkillMarketSources.custom(id, title, url))
                }
            }
        }
    }.getOrDefault(emptyList())
}

private fun saveCustomSkillSources(context: Context, sources: List<SkillMarketSource>) {
    val array = JSONArray()
    sources.forEach { source ->
        array.put(
            JSONObject()
                .put("id", source.id)
                .put("title", source.title)
                .put("url", source.indexUrl ?: source.url),
        )
    }
    context.applicationContext.getSharedPreferences(MARKET_SOURCE_PREFS, Context.MODE_PRIVATE)
        .edit().putString(KEY_CUSTOM_SKILL_SOURCES, array.toString()).apply()
}

private fun riskLabel(risk: DshGoMarketRisk): String = when (risk) {
    DshGoMarketRisk.LOW -> "低风险"
    DshGoMarketRisk.MEDIUM -> "中风险"
    DshGoMarketRisk.HIGH -> "高风险"
}

private fun accentFor(name: String): Color =
    CardAccentColors[(name.hashCode() and Int.MAX_VALUE) % CardAccentColors.size]

private fun etaSummary(candidate: EtapRegistryCandidate): String {
    val lines = candidate.summary.lines().map { it.trim() }.filter { it.isNotEmpty() }
    return lines.firstOrNull { !it.startsWith("·") && !it.startsWith("-") }
        ?: lines.firstOrNull().orEmpty()
        ?: candidate.pluginId
}

private fun etaFeatureLines(candidate: EtapRegistryCandidate, guide: EtaPluginMarketDefaults.MarketGuide): List<String> {
    if (guide.highlights.isNotEmpty()) return guide.highlights
    return candidate.summary.lines()
        .map { it.trim() }
        .drop(1)
        .filter { it.startsWith("·") || it.startsWith("-") }
        .map { it.removePrefix("·").removePrefix("-").trim() }
        .filter { it.isNotEmpty() }
}

private fun formatMarketDate(epochSeconds: Long): String {
    if (epochSeconds <= 0L) return "未知"
    return runCatching {
        SimpleDateFormat("M月d日", Locale.CHINA).format(Date(epochSeconds * 1000L))
    }.getOrDefault("未知")
}

/**
 * 插件市场页签：来源行 + 搜索 + 分类胶囊 + 可点击卡片；点卡片弹出原生插件详情面板，
 * 安装前展示介绍、自动检查结果和将申请的权限，底部蓝色按钮安装，安装后变成启用。
 */
@Composable
internal fun PluginMarketPane(
    onInstalled: () -> Unit,
    modifier: Modifier = Modifier,
    initialMarketKind: String = "plugin",
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember {
        DshGoMarketClient(
            AgentHttpClient.client,
            java.io.File(context.filesDir, "dsh-go-market-cache"),
            callTimeoutSeconds = 180,
        )
    }
    val installer = remember { DshGoMarketInstaller(AgentHttpClient.client) }

    var selectedSourceId by rememberSaveable { mutableStateOf(readSelectedSourceId(context)) }
    var customSources by remember { mutableStateOf(readCustomSources(context)) }
    var installedToken by remember { mutableStateOf(0) }
    var reloadToken by remember { mutableStateOf(0) }
    val pluginSources = remember(installedToken, reloadToken) {
        EtaKernel.marketSourceContributions().map { (ownerId, contribution) ->
            PluginMarketSource(
                id = "plugin:$ownerId:${contribution.id}",
                title = contribution.title,
                summary = contribution.summary.ifBlank { "由插件 $ownerId 提供" },
                url = contribution.url,
                kind = "plugin_registry",
            )
        }
    }
    val sources = remember(customSources, pluginSources) { builtinMarketSources() + pluginSources + customSources }
    val selectedSource = sources.firstOrNull { it.id == selectedSourceId } ?: sources.first()
    val isRegistrySource = selectedSource.kind == "eta" || selectedSource.kind == "plugin_registry"
    var selectedSkillSourceId by rememberSaveable { mutableStateOf(readSelectedSkillSourceId(context)) }
    var customSkillSources by remember { mutableStateOf(readCustomSkillSources(context)) }
    val allSkillSources = remember(customSkillSources) { SkillMarketSources.ALL + customSkillSources }
    val selectedSkillSource = remember(selectedSkillSourceId, allSkillSources) {
        allSkillSources.firstOrNull { it.id == selectedSkillSourceId } ?: SkillMarketSources.ETA_OFFICIAL
    }

    var sourceSheet by remember { mutableStateOf(false) }
    var skillSourceSheet by remember { mutableStateOf(false) }
    var addSourceDialog by remember { mutableStateOf(false) }
    var addSkillSourceDialog by remember { mutableStateOf(false) }
    var dshDetailVisible by remember { mutableStateOf(false) }
    var etaDetailVisible by remember { mutableStateOf(false) }
    var newSourceName by remember { mutableStateOf("") }
    var newSourceUrl by remember { mutableStateOf("") }
    var newSkillSourceName by remember { mutableStateOf("") }
    var newSkillSourceUrl by remember { mutableStateOf("") }
    var dshCatalog by remember { mutableStateOf<DshGoMarketCatalog?>(null) }
    var etaCatalog by remember { mutableStateOf<EtapRegistryCatalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var loadWarning by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var enablingId by remember { mutableStateOf<String?>(null) }
    var installedManifests by remember { mutableStateOf(EtaKernel.installedEtapManifests().associateBy { it.id }) }
    var hostStatuses by remember { mutableStateOf(EtaKernel.pluginHost()?.status().orEmpty()) }
    var showCount by remember { mutableStateOf(80) }
    // 市场类型：插件 / Skill。搜索栏右侧的锚点形变选择器读写它。
    var marketKindKey by rememberSaveable {
        mutableStateOf(initialMarketKind.lowercase().takeIf { it == MarketKind.SKILL.key } ?: MarketKind.PLUGIN.key)
    }
    val marketKind = marketKindKey.lowercase().let { key ->
        when (key) {
            "skill" -> MarketKind.SKILL
            else -> MarketKind.PLUGIN
        }
    }
    var skillCatalog by remember { mutableStateOf<SkillMarketCatalog?>(null) }
    var skillLoading by remember { mutableStateOf(false) }
    var skillError by remember { mutableStateOf<String?>(null) }
    var skillWarning by remember { mutableStateOf<String?>(null) }
    var skillReloadToken by remember { mutableStateOf(0) }
    var installedSkillKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    var skillInstallingId by remember { mutableStateOf<String?>(null) }
    var selectedSkillItem by remember { mutableStateOf<SkillMarketItem?>(null) }
    var skillDetailVisible by remember { mutableStateOf(false) }
    var mcpEntries by remember { mutableStateOf<List<McpConnectorEntry>>(emptyList()) }
    var mcpLoading by remember { mutableStateOf(false) }
    var mcpError by remember { mutableStateOf<String?>(null) }
    var mcpWarning by remember { mutableStateOf<String?>(null) }
    var mcpReloadToken by remember { mutableStateOf(0) }
    var mcpConnectedEndpoints by remember { mutableStateOf<Set<String>>(emptySet()) }
    var mcpAddingId by remember { mutableStateOf<String?>(null) }
    var mcpAuthEntry by remember { mutableStateOf<McpConnectorEntry?>(null) }
    var mcpAuthSecret by remember { mutableStateOf("") }
    var mcpDetailEntry by remember { mutableStateOf<McpConnectorEntry?>(null) }
    var mcpDetailMessage by remember { mutableStateOf("") }

    // 选中的市场条目
    var selectedEntry by remember { mutableStateOf<DshGoMarketEntry?>(null) }
    var selectedCandidate by remember { mutableStateOf<EtapRegistryCandidate?>(null) }

    val dshPreparedCache = remember { mutableStateMapOf<String, DshGoPreparedInstall>() }
    val etaArchiveCache = remember { mutableStateMapOf<String, ByteArray>() }
    var dshInspection by remember { mutableStateOf<EtapReviewInspection?>(null) }
    var dshInspectError by remember { mutableStateOf<String?>(null) }
    var dshInspecting by remember { mutableStateOf(false) }
    var etaInspection by remember { mutableStateOf<EtapReviewInspection?>(null) }
    var etaInspectError by remember { mutableStateOf<String?>(null) }
    var etaInspecting by remember { mutableStateOf(false) }

    fun refreshInstalled() {
        installedManifests = EtaKernel.installedEtapManifests().associateBy { it.id }
        hostStatuses = EtaKernel.pluginHost()?.status().orEmpty()
        installedToken += 1
    }

    LaunchedEffect(marketKind, selectedSource.id, reloadToken) {
        if (marketKind != MarketKind.PLUGIN) return@LaunchedEffect
        loading = true
        loadError = null
        loadWarning = null
        val force = reloadToken > 0
        var pendingWarning: String? = null
        val result: Result<Pair<DshGoMarketCatalog?, EtapRegistryCatalog?>> = withContext(Dispatchers.IO) {
            runCatching {
                when (selectedSource.kind) {
                    "eta" -> {
                        val cache = EtapRegistryCatalogCache(File(context.filesDir, "eta-plugin-market-cache"))
                        val remoteClient = EtapMarketplaceRemoteClient(AgentHttpClient.client, callTimeoutSeconds = 20)
                        val cached = cache.read(EtaPluginMarketDefaults.CATALOG_URL)
                        val catalog = runCatching {
                            EtaPluginMarketDefaults.loadRemoteCatalog(remoteClient, cache).catalog
                        }.getOrElse { failure ->
                            if (cached == null) throw failure
                            pendingWarning = "远程索引拉取失败，正在使用离线缓存：${failure.message ?: "网络异常"}"
                            cached
                        }
                        null to catalog
                    }
                    "plugin_registry" -> {
                        val url = selectedSource.url ?: error("插件市场源地址无效")
                        val cache = EtapRegistryCatalogCache(File(context.filesDir, "eta-plugin-market-cache"))
                        val remoteClient = EtapMarketplaceRemoteClient(AgentHttpClient.client, callTimeoutSeconds = 20)
                        val cached = cache.read(url)
                        val source = EtapRegistrySource("remote", url, selectedSource.title)
                        val document = runCatching {
                            remoteClient.fetchCatalogDocument(source, url)
                        }.getOrElse { failure ->
                            if (cached == null) throw IllegalArgumentException("插件市场加载失败：${failure.message ?: "请检查网络"}")
                            pendingWarning = "插件市场拉取失败，正在使用离线缓存：${failure.message ?: "网络异常"}"
                            null
                        }
                        if (document != null) runCatching { cache.write(url, document) }
                        null to (document?.catalog ?: cached)
                    }
                    "dshgo" -> {
                        // DSH Go 市场只展示官方精选索引，不再合并 DSH Market Pro，避免两个来源内容一模一样。
                        runCatching { client.loadOfficial(refresh = force) }
                            .getOrElse { error("DSH Go 官方市场加载失败：${it.message ?: "请检查网络后重试"}") } to null
                    }
                    "community" -> {
                        val preset = DshGoCommunitySource.presets.firstOrNull { it.id == selectedSource.id }
                            ?: DshGoCommunitySource(selectedSource.id, selectedSource.title, listOfNotNull(selectedSource.url))
                        client.loadCommunity(preset, refresh = force) to null
                    }
                    "custom" -> {
                        val custom = DshGoCommunitySource(
                            selectedSource.id,
                            selectedSource.title,
                            listOfNotNull(selectedSource.url),
                        )
                        client.loadCommunity(custom, refresh = true) to null
                    }
                    else -> error("未知的插件市场来源")
                }
            }
        }
        loading = false
        loadWarning = pendingWarning
        result.onSuccess { (dsh, eta) ->
            dshCatalog = dsh
            etaCatalog = eta
        }.onFailure { loadError = it.message ?: it.javaClass.simpleName }
    }

    LaunchedEffect(marketKind, selectedSkillSource.id, skillReloadToken) {
        if (marketKind != MarketKind.SKILL) return@LaunchedEffect
        skillError = null
        skillWarning = null
        val force = skillReloadToken > 0
        // 先读本地缓存秒开列表，网络索引在后台刷新；首次进入无缓存时才显示加载中。
        val cached = withContext(Dispatchers.IO) {
            SkillMarketRepository.loadCached(context, selectedSkillSource)
        }
        if (cached != null) {
            skillCatalog = cached
            skillLoading = false
        } else {
            skillCatalog = null
            skillLoading = true
        }
        val installed = withContext(Dispatchers.IO) {
            runCatching {
                SkillRuntime.createIndexService(context).listSkillsForManagement(forceRefresh = false)
                    .filter { it.installed }
                    .flatMap { listOf(it.id, it.name) }
                    .map { it.lowercase() }
                    .toSet()
            }.getOrDefault(emptySet())
        }
        installedSkillKeys = installed
        val result = SkillMarketRepository.load(
            context = context,
            source = selectedSkillSource,
            force = force,
        )
        skillLoading = false
        result.onSuccess { (catalog, warning) ->
            skillCatalog = catalog
            skillWarning = warning
        }.onFailure { failure ->
            val message = failure.message ?: failure.javaClass.simpleName
            if (skillCatalog != null) {
                skillWarning = "远程索引刷新失败，已显示本地缓存：$message"
            } else {
                skillError = message
            }
        }
    }

    // 打开详情面板时预取并静态审查插件包，不执行任何代码
    LaunchedEffect(selectedEntry?.name, selectedEntry?.latest?.version) {
        val entry = selectedEntry ?: return@LaunchedEffect
        dshInspection = null
        dshInspectError = null
        dshInspecting = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val key = entry.name + "@" + entry.latest.version
                val prepared = dshPreparedCache[key] ?: installer.prepare(entry, entry.listing).also {
                    dshPreparedCache[key] = it
                }
                inspectEtapArchive(prepared.etapeBytes)
            }
        }
        dshInspecting = false
        result.onSuccess { dshInspection = it }.onFailure {
            dshInspectError = it.message ?: it.javaClass.simpleName
        }
    }
    LaunchedEffect(selectedCandidate?.pluginId, selectedCandidate?.version) {
        val candidate = selectedCandidate ?: return@LaunchedEffect
        etaInspection = null
        etaInspectError = null
        etaInspecting = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val key = candidate.pluginId + "@" + candidate.version
                val bytes = etaArchiveCache[key] ?: EtaPluginMarketDefaults.loadCandidateArchive(
                    candidate,
                    EtapMarketplaceRemoteClient(AgentHttpClient.client),
                ).also { etaArchiveCache[key] = it }
                inspectEtapArchive(bytes)
            }
        }
        etaInspecting = false
        result.onSuccess { etaInspection = it }.onFailure {
            etaInspectError = it.message ?: it.javaClass.simpleName
        }
    }

    fun installDsh(entry: DshGoMarketEntry) {
        if (installingId != null) return
        installingId = entry.name
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val key = entry.name + "@" + entry.latest.version
                    val prepared = dshPreparedCache[key] ?: installer.prepare(entry, entry.listing).also {
                        dshPreparedCache[key] = it
                    }
                    val host = EtaKernel.pluginHost()
                    val existing = host?.status()?.firstOrNull {
                        it.implementationId == prepared.pluginId || it.id == prepared.pluginId
                    }
                    val wasEnabled = existing?.state == PluginHost.PluginState.ENABLED
                    val manifest = if (existing != null) {
                        val review = installer.preflightUpdate(existing.ownerId, prepared)
                        EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                    } else {
                        installer.install(prepared)
                    }
                    recordPluginInstallSource(context, manifest.id, "DSH Go 市场 · " + entry.latest.source.label)
                    // 安装即启用：新鲜安装不再停留在“已安装但未启用”，否则插件贡献的 Agent 预设、
                    // 工具与技能永远不会出现在界面里。更新时保留原有启用态，预设包强制恢复启用。
                    val shouldEnable = existing == null || wasEnabled ||
                        PluginCapability.AGENT_PRESETS in manifest.capabilities
                    val enableError = if (shouldEnable) runCatching {
                        enablePluginWithAllPermissions(host ?: error("插件内核尚未就绪"), existing?.ownerId ?: manifest.id)
                    }.exceptionOrNull() else null
                    Triple(manifest, enableError, existing != null)
                }
            }
            installingId = null
            result.onSuccess { (manifest, enableError, wasUpdate) ->
                val message = when {
                    enableError == null && !wasUpdate -> "已安装并启用 ${manifest.name} ${manifest.version}"
                    enableError == null -> "已更新 ${manifest.name} ${manifest.version}"
                    wasUpdate -> "已更新 ${manifest.name} ${manifest.version}，但重新启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                    else -> "已安装 ${manifest.name} ${manifest.version}，但自动启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                PluginUpdateChecker.invalidate()
                refreshInstalled()
                onInstalled()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun installEta(candidate: EtapRegistryCandidate) {
        if (installingId != null) return
        installingId = candidate.pluginId
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val key = candidate.pluginId + "@" + candidate.version
                    val archive = etaArchiveCache[key] ?: EtaPluginMarketDefaults.loadCandidateArchive(
                        candidate,
                        EtapMarketplaceRemoteClient(AgentHttpClient.client),
                    ).also { etaArchiveCache[key] = it }
                    val host = EtaKernel.pluginHost()
                    val existing = host?.status()?.firstOrNull {
                        it.implementationId == candidate.pluginId || it.id == candidate.pluginId
                    }
                    val wasEnabled = existing?.state == PluginHost.PluginState.ENABLED
                    val manifest = if (existing != null) {
                        val review = EtaKernel.preflightEtapReplacement(
                            existing.ownerId,
                            archive,
                            EtapSourceProvenance("registry:${candidate.effectiveArchiveSource.reference}"),
                        )
                        EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                    } else {
                        EtaKernel.installEtapPackage(java.io.ByteArrayInputStream(archive))
                    }
                    recordPluginInstallSource(context, manifest.id, "Eta 插件市场")
                    val shouldEnable = existing == null || wasEnabled ||
                        PluginCapability.AGENT_PRESETS in manifest.capabilities
                    val enableError = if (shouldEnable) runCatching {
                        enablePluginWithAllPermissions(host ?: error("插件内核尚未就绪"), existing?.ownerId ?: manifest.id)
                    }.exceptionOrNull() else null
                    Triple(manifest, enableError, existing != null)
                }
            }
            installingId = null
            result.onSuccess { (manifest, enableError, wasUpdate) ->
                val message = when {
                    enableError == null && !wasUpdate -> "已安装并启用 ${manifest.name} ${manifest.version}"
                    enableError == null -> "已更新 ${manifest.name} ${manifest.version}"
                    wasUpdate -> "已更新 ${manifest.name} ${manifest.version}，但重新启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                    else -> "已安装 ${manifest.name} ${manifest.version}，但自动启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                PluginUpdateChecker.invalidate()
                refreshInstalled()
                onInstalled()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun enableInstalled(pluginId: String) {
        if (enablingId != null) return
        enablingId = pluginId
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val host = EtaKernel.pluginHost() ?: error("插件内核尚未就绪")
                    enablePluginWithAllPermissions(host, pluginId)
                }
            }
            enablingId = null
            result.onSuccess {
                Toast.makeText(context, "已启用", Toast.LENGTH_SHORT).show()
                refreshInstalled()
                onInstalled()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun refreshInstalledSkills() {
        scope.launch {
            val keys = withContext(Dispatchers.IO) {
                runCatching {
                    SkillRuntime.createIndexService(context).listSkillsForManagement(forceRefresh = true)
                        .filter { it.installed }
                        .flatMap { listOf(it.id, it.name) }
                        .map { it.lowercase() }
                        .toSet()
                }.getOrDefault(emptySet())
            }
            installedSkillKeys = keys
        }
    }

    fun skillItemInstalled(item: SkillMarketItem): Boolean {
        val candidates = listOf(item.skill, item.slug, item.name).map { it.lowercase() }
        return candidates.any { it in installedSkillKeys }
    }

    fun installSkill(item: SkillMarketItem) {
        if (skillInstallingId != null) return
        skillInstallingId = item.id
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                SkillMarketRepository.install(context, selectedSkillSource, item)
            }
            skillInstallingId = null
            result.onSuccess { name ->
                Toast.makeText(context, "已安装 Skill：$name", Toast.LENGTH_LONG).show()
                refreshInstalledSkills()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun connectMcp(entry: McpConnectorEntry, secret: String = "") {
        if (mcpAddingId != null) return
        mcpAddingId = entry.id
        val token = secret.trim()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val authorization = when (entry.auth) {
                        McpConnectorAuth.BEARER -> McpAuthorizationType.BEARER
                        McpConnectorAuth.URL_KEY -> McpAuthorizationType.URL_KEY
                        else -> McpAuthorizationType.NONE
                    }
                    val draft = McpServerSetting(
                        id = "",
                        name = entry.name.ifBlank { entry.id },
                        url = entry.endpoint,
                        authorizationType = authorization,
                        urlKeyParam = if (entry.auth == McpConnectorAuth.URL_KEY) entry.keyParam else "",
                    )
                    val discovered = McpServerManager.discover(
                        draft,
                        bearerToken = if (entry.auth == McpConnectorAuth.BEARER) token else "",
                        urlKeyValue = if (entry.auth == McpConnectorAuth.URL_KEY) token else null,
                    )
                    McpServerRepository.add(
                        discovered,
                        bearerToken = if (entry.auth == McpConnectorAuth.BEARER) token else "",
                        urlKey = if (entry.auth == McpConnectorAuth.URL_KEY) token else "",
                    )
                }
            }
            mcpAddingId = null
            result.onSuccess { added ->
                mcpAuthEntry = null
                mcpAuthSecret = ""
                mcpConnectedEndpoints = runCatching {
                    McpConnectorCatalog.normalizedEndpoints(McpServerRepository.servers().map { it.url })
                }.getOrDefault(mcpConnectedEndpoints)
                Toast.makeText(context, "已连接 ${added.name}（${added.tools.size} 个工具）", Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    val filter = DshGoMarketFilter(
        query = query,
        category = categoryId,
        scope = DshGoMarketScope.ALL,
        showWebOnly = true,
    )
    val dshFiltered = remember(dshCatalog, filter) {
        dshCatalog?.let { DshGoMarketParser.filter(it, filter) }.orEmpty()
    }
    val dshCategories = remember(dshCatalog) {
        dshCatalog?.categoriesFor(dshFiltered.ifEmpty { dshCatalog?.entries.orEmpty() }).orEmpty()
    }
    val etaCategory = categoryId ?: "全部"
    val etaFiltered = remember(etaCatalog, query, etaCategory, isRegistrySource) {
        if (isRegistrySource) {
            EtaPluginMarketDefaults.filterCandidates(etaCatalog, query, etaCategory)
        } else {
            emptyList()
        }
    }
    val skillFiltered = remember(skillCatalog, query, categoryId) {
        val needle = query.trim()
        skillCatalog?.items.orEmpty().filter { item ->
            (categoryId == null || item.scenario == categoryId) &&
                (needle.isEmpty() ||
                    item.name.contains(needle, ignoreCase = true) ||
                    item.description.contains(needle, ignoreCase = true) ||
                    item.author.contains(needle, ignoreCase = true) ||
                    item.tags.any { it.contains(needle, ignoreCase = true) })
        }
    }
    val skillScenarioOptions = remember(skillCatalog, skillFiltered) {
        val declared = skillCatalog?.scenarios.orEmpty()
        if (declared.isNotEmpty()) declared else skillFiltered.map { it.scenario }.distinct()
    }
    val mcpFiltered = remember(mcpEntries, query, categoryId) {
        val needle = query.trim()
        mcpEntries.filter { entry ->
            (categoryId == null || entry.category.name == categoryId) &&
                (needle.isEmpty() ||
                    entry.displayName(context).contains(needle, ignoreCase = true) ||
                    entry.displayDescription(context).contains(needle, ignoreCase = true) ||
                    entry.id.contains(needle, ignoreCase = true) ||
                    entry.keywords.any { it.contains(needle, ignoreCase = true) })
        }
    }
    val mcpCategoryOptions = remember(mcpEntries) {
        mcpEntries.map { it.category }.distinct()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "market_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PluginInputField(
                    value = query,
                    onValueChange = {
                        query = it
                        showCount = 80
                    },
                    placeholder = if (marketKind == MarketKind.PLUGIN) "搜索插件" else "搜索 Skill",
                    modifier = Modifier.weight(1f),
                    compact = true,
                )
                MarketKindSelector(
                    selected = marketKind,
                    onSelect = { kind ->
                        if (kind != marketKind) {
                            marketKindKey = kind.key
                            categoryId = null
                            query = ""
                            showCount = 80
                        }
                    },
                )
                Surface(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .clickable { MarketUploadBus.request(null) },
                    shape = CircleShape,
                    color = MiuixTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Rounded.FileUpload,
                            contentDescription = "上传插件或 Skill",
                            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }

        item(key = "market_source") {
            val sourceLabel = if (marketKind == MarketKind.PLUGIN) "插件索引来源" else "Skill 索引来源"
            val sourceTitle = if (marketKind == MarketKind.PLUGIN) selectedSource.title else selectedSkillSource.title
            val sourceSummary = if (marketKind == MarketKind.PLUGIN) {
                null
            } else {
                skillCatalog?.let { catalog ->
                    "${catalog.items.size} 个 Skill · ${catalog.repository} · 逐文件 SHA-256 校验"
                } ?: selectedSkillSource.summary
            }
            val sourceBusy = if (marketKind == MarketKind.PLUGIN) loading else skillLoading
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable {
                        if (marketKind == MarketKind.PLUGIN) sourceSheet = true else skillSourceSheet = true
                    },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = sourceLabel,
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = sourceTitle,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        if (sourceSummary != null) {
                            Text(
                                text = sourceSummary,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                    Text(
                        text = if (sourceBusy) "…" else "›",
                        style = MiuixTheme.textStyles.title3,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }

        item(key = "market_categories") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                MarketCategoryChip("全部分类", categoryId == null) { categoryId = null; showCount = 80 }
                if (marketKind == MarketKind.PLUGIN) {
                    if (isRegistrySource) {
                        EtaPluginMarketDefaults.categoriesFor(etaCatalog).forEach { category ->
                            val label = category.title.ifBlank { category.id }
                            MarketCategoryChip(label, categoryId == category.id) {
                                categoryId = if (categoryId == category.id) null else category.id
                                showCount = 80
                            }
                        }
                    } else {
                        dshCategories.forEach { category ->
                            val label = category.title.resolve("zh").ifBlank { category.id }
                            MarketCategoryChip(label, categoryId == category.id) {
                                categoryId = if (categoryId == category.id) null else category.id
                                showCount = 80
                            }
                        }
                    }
                } else {
                    skillScenarioOptions.forEach { scenario ->
                        MarketCategoryChip(skillScenarioLabel(scenario), categoryId == scenario) {
                            categoryId = if (categoryId == scenario) null else scenario
                            showCount = 80
                        }
                    }
                }
            }
        }

        if (marketKind == MarketKind.PLUGIN) {
            if (loading) {
                item(key = "market_loading") {
                    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = if (selectedSource.id == DshGoCommunitySource.DSHFIND.id) {
                                "正在加载 DSHFind 索引（首次约 1.8 MB，请稍候）…"
                            } else {
                                "正在加载插件市场…"
                            },
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            if (loadWarning != null && loadError == null) {
                item(key = "market_warning") {
                    Text(
                        text = loadWarning.orEmpty(),
                        style = MiuixTheme.textStyles.footnote2,
                        color = Color(0xFFC75B00),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            if (loadError != null) {
                item(key = "market_error") {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "加载失败：$loadError",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                        TextButton(
                            text = "重试",
                            onClick = { reloadToken += 1 },
                            colors = ButtonDefaults.textButtonColorsPrimary(),
                        )
                    }
                }
            }

            if (isRegistrySource) {
                val visible = etaFiltered.take(showCount)
                items(visible, key = { "eta:" + it.pluginId }) { candidate ->
                    val manifest = installedManifests[candidate.pluginId]
                    val status = hostStatuses.firstOrNull {
                        it.id == candidate.pluginId || it.implementationId == candidate.pluginId || it.ownerId == candidate.pluginId
                    }
                    val enabled = status?.state == PluginHost.PluginState.ENABLED
                    val hasUpdate = manifest != null && DshGoSemver.compare(candidate.version, manifest.version) > 0
                    val installing = installingId == candidate.pluginId
                    val enabling = enablingId == candidate.pluginId
                    val actionEnabled = installingId == null && enablingId == null && !(manifest != null && !hasUpdate && enabled)
                    MarketPluginCard(
                        title = candidate.name,
                        summary = etaSummary(candidate),
                        meta = candidate.version + " · " + EtaPluginMarketDefaults.categoryTitle(etaCatalog, candidate.category),
                        accent = accentFor(candidate.pluginId),
                        actionText = when {
                            installing -> "安装中…"
                            enabling -> "启用中…"
                            manifest == null -> "获取"
                            hasUpdate -> "更新"
                            enabled -> "已启用"
                            else -> "启用"
                        },
                        actionEnabled = actionEnabled,
                        onAction = {
                            when {
                                manifest == null || hasUpdate -> installEta(candidate)
                                !enabled -> enableInstalled(candidate.pluginId)
                            }
                        },
                        onClick = { selectedCandidate = candidate; selectedEntry = null; etaDetailVisible = true; dshDetailVisible = false },
                    )
                }
                if (etaFiltered.size > showCount) {
                    item(key = "market_more_eta") {
                        MarketMoreButton("显示更多（剩余 ${etaFiltered.size - showCount} 个）") { showCount += 80 }
                    }
                }
                if (!loading && loadError == null && etaCatalog != null && visible.isEmpty()) {
                    item(key = "market_empty_eta") { MarketEmptyHint("没有找到匹配的插件") }
                }
            } else {
                val visible = dshFiltered.take(showCount)
                items(visible, key = { "dsh:" + it.name }) { entry ->
                    val pluginId = DshPackageCompat.pluginIdForPackageName(entry.name)
                    val manifest = installedManifests[pluginId]
                    val status = hostStatuses.firstOrNull {
                        it.id == pluginId || it.implementationId == pluginId || it.ownerId == pluginId
                    }
                    val enabled = status?.state == PluginHost.PluginState.ENABLED
                    val hasUpdate = manifest != null && DshGoSemver.compare(entry.latest.version, manifest.version) > 0
                    val installing = installingId == entry.name
                    val enabling = enablingId == pluginId
                    val actionEnabled = installingId == null && enablingId == null && !(manifest != null && !hasUpdate && enabled)
                    val category = entry.category?.title?.resolve("zh").orEmpty().ifBlank { "扩展" }
                    val meta = entry.latest.version + " · " + category
                    MarketPluginCard(
                        title = entry.title(),
                        summary = entry.summary().ifBlank { entry.name },
                        meta = meta,
                        accent = accentFor(entry.name),
                        riskText = if (entry.risk != DshGoMarketRisk.LOW) riskLabel(entry.risk) else null,
                        metricsText = entry.plugin.metricsText(),
                        actionText = when {
                            installing -> "安装中…"
                            enabling -> "启用中…"
                            manifest == null -> "获取"
                            hasUpdate -> "更新"
                            enabled -> "已启用"
                            else -> "启用"
                        },
                        actionEnabled = actionEnabled,
                        onAction = {
                            when {
                                manifest == null || hasUpdate -> installDsh(entry)
                                !enabled -> enableInstalled(pluginId)
                            }
                        },
                        onClick = { selectedEntry = entry; selectedCandidate = null; dshDetailVisible = true; etaDetailVisible = false },
                    )
                }
                if (dshFiltered.size > showCount) {
                    item(key = "market_more_dsh") {
                        MarketMoreButton("显示更多（剩余 ${dshFiltered.size - showCount} 个）") { showCount += 80 }
                    }
                }
                if (!loading && loadError == null && dshCatalog != null && visible.isEmpty()) {
                    item(key = "market_empty_dsh") { MarketEmptyHint("没有找到匹配的插件") }
                }
            }
        } else {
            if (skillLoading) {
                item(key = "skill_loading") { MarketLoadingHint("正在加载 Skill 市场…") }
            }
            if (skillWarning != null && skillError == null) {
                item(key = "skill_warning") { MarketWarningText(skillWarning.orEmpty()) }
            }
            if (skillError != null) {
                item(key = "skill_error") { MarketErrorBlock("Skill 市场加载失败：${skillError.orEmpty()}") { skillReloadToken += 1 } }
            }
            val visible = skillFiltered.take(showCount)
            items(visible, key = { "skill:" + it.id }) { item ->
                val installed = skillItemInstalled(item)
                val installing = skillInstallingId == item.id
                MarketPluginCard(
                    title = item.name,
                    summary = item.description.ifBlank { item.id },
                    meta = listOfNotNull(
                        "by ${item.author}",
                        item.version.takeIf { it.isNotBlank() }?.let { "v$it" },
                        skillScenarioLabel(item.scenario),
                    ).joinToString(" · ") +
                        if (item.tags.isNotEmpty()) " · " + item.tags.take(3).joinToString(" · ") else "",
                    accent = accentFor(item.id),
                    actionText = when {
                        installing -> "安装中…"
                        installed -> "已安装"
                        else -> "获取"
                    },
                    actionEnabled = !installed && skillInstallingId == null,
                    onAction = { installSkill(item) },
                    onClick = {
                        selectedSkillItem = item
                        skillDetailVisible = true
                    },
                )
            }
            if (skillFiltered.size > showCount) {
                item(key = "skill_more") {
                    MarketMoreButton("显示更多（剩余 ${skillFiltered.size - showCount} 个）") { showCount += 80 }
                }
            }
            if (!skillLoading && skillError == null && skillCatalog != null && visible.isEmpty()) {
                item(key = "skill_empty") { MarketEmptyHint("没有找到匹配的 Skill") }
            }
        }
    }

    // ===== 插件市场详情面板（安装前审查）=====
    val dshEntry = selectedEntry
    if (dshEntry != null) {
        val pluginId = DshPackageCompat.pluginIdForPackageName(dshEntry.name)
        val installedManifest = installedManifests[pluginId]
        val status = hostStatuses.firstOrNull {
            it.id == pluginId || it.implementationId == pluginId || it.ownerId == pluginId
        }
        val sameVersion = installedManifest?.version == dshEntry.latest.version
        val enabled = status?.state == PluginHost.PluginState.ENABLED
        val busy = installingId != null || enablingId != null
        val inspecting = dshInspecting
        val inspection = dshInspection
        val permissions = buildList {
            inspection?.let { addAll(permissionItemsForCapabilities(it.capabilities)) }
            inspection?.sidecarPermissions?.forEach { finding ->
                add(PluginPermissionItem(finding, "来自插件包内 Node/Cordis 脚本的静态扫描"))
            }
        }
        val featureLines = buildList {
            val features = dshEntry.listing?.features.orEmpty()
            if (features.isNotEmpty()) addAll(features)
            inspection?.let { info ->
                if (info.skillCount > 0) add("附带 ${info.skillCount} 个 Skill 说明")
                if (info.promptCount > 0) add("附带 ${info.promptCount} 个提示词片段")
                if (info.sidecarScripts > 0) add("包含 ${info.sidecarScripts} 个 Node/Cordis 脚本文件")
            }
        }
        val model = PluginDetailModel(
            key = "dsh:" + dshEntry.name + ":" + dshEntry.latest.version,
            title = dshEntry.title(),
            subtitle = listOfNotNull(
                dshEntry.category?.title?.resolve("zh"),
                dshEntry.name,
            ).joinToString(" · "),
            badge = when {
                dshEntry.isOfficial -> "官方"
                dshEntry.isAdapted -> "适配 DSH Go"
                else -> "社区"
            },
            accent = accentFor(dshEntry.name),
            stats = listOf(
                PluginDetailStat("版本", dshEntry.latest.version),
                PluginDetailStat("层级", if (dshEntry.isOfficial) "官方" else if (dshEntry.isAdapted) "适配" else "社区"),
                PluginDetailStat("更新", formatMarketDate(dshEntry.latest.publishedEpochSeconds)),
            ),
            description = dshEntry.summary().ifBlank { "暂无简介" },
            tags = (dshEntry.labels.map { it.title.resolve("zh").ifBlank { it.id } } + dshEntry.plugin.keywords).distinct().take(6),
            checkTitle = when (dshEntry.risk) {
                DshGoMarketRisk.LOW -> "没有发现风险特征"
                DshGoMarketRisk.MEDIUM -> "发现中等风险特征"
                DshGoMarketRisk.HIGH -> "发现高风险特征"
            },
            checkSummary = buildString {
                append("自动检查发现的特征，不代表插件有恶意")
                dshEntry.listing?.checkedAt?.let { append(" · 检查于 ").append(it) }
                append(" · 安装前只读取清单与脚本，不执行代码")
            },
            checkWarning = dshEntry.risk != DshGoMarketRisk.LOW,
            features = featureLines,
            featuresTitle = "功能亮点",
            flags = dshEntry.flags,
            permissions = permissions,
            permissionsLoading = inspecting,
            securityNotices = securityNoticesForCapabilities(inspection?.capabilities.orEmpty()),
            permissionsNote = if (permissions.isEmpty() && !inspecting) {
                "声明式插件，不执行脚本，也不申请敏感能力。"
            } else if (securityNoticesForCapabilities(inspection?.capabilities.orEmpty()).isNotEmpty()) {
                "点击底部按钮即表示你已阅读并同意授予以上全部能力，敏感能力已在列表上方单独说明。"
            } else {
                "点击底部按钮启用插件并授予以上基础权限。"
            },
            infoRows = buildList {
                add("锁定版本" to dshEntry.latest.version)
                add("来源" to dshEntry.latest.source.label)
                dshEntry.latest.enginesDsh?.takeIf { it.isNotBlank() }?.let { add("需要 DSH" to it) }
                dshEntry.category?.title?.resolve("zh")?.takeIf { it.isNotBlank() }?.let { add("分类" to it) }
                dshEntry.plugin.author?.takeIf { it.isNotBlank() }?.let { add("作者" to it) }
                add("包名" to dshEntry.name)
                dshEntry.plugin.metricsText()?.takeIf { it.isNotBlank() }?.let { add("热度" to it) }
                if (dshEntry.latest.source.type == "npm") {
                    add("npm" to "https://www.npmjs.com/package/" + dshEntry.name)
                }
                dshEntry.plugin.homepage?.takeIf { it.isNotBlank() }?.let { add("主页" to it) }
                dshEntry.listing?.integrity?.takeIf { it.isNotBlank() }?.let {
                    add("完整性" to it.take(32) + (if (it.length > 32) "…" else ""))
                }
                dshEntry.listing?.checkedAt?.takeIf { it.isNotBlank() }?.let { add("检查日期" to it) }
            },
            loadError = dshInspectError,
        )
        val primaryText = when {
            installingId == dshEntry.name -> "安装中…"
            enablingId == pluginId -> "启用中…"
            sameVersion && enabled -> "已启用"
            sameVersion -> "启用"
            installedManifest != null -> "更新到 ${dshEntry.latest.version}"
            else -> "安装"
        }
        PluginDetailSheet(
            model = model,
            show = dshDetailVisible,
            onDismissFinished = { if (!dshDetailVisible) selectedEntry = null },
            onDismissRequest = { if (installingId == null && enablingId == null) dshDetailVisible = false },
            primaryText = primaryText,
            primaryEnabled = !busy && !(sameVersion && enabled),
            primaryLoading = installingId == dshEntry.name || enablingId == pluginId,
            onPrimary = {
                if (sameVersion) {
                    if (!enabled) enableInstalled(pluginId)
                } else {
                    installDsh(dshEntry)
                }
            },
        )
    }

    val etaCandidate = selectedCandidate
    if (etaCandidate != null) {
        val manifest = installedManifests[etaCandidate.pluginId]
        val status = hostStatuses.firstOrNull {
            it.id == etaCandidate.pluginId || it.implementationId == etaCandidate.pluginId || it.ownerId == etaCandidate.pluginId
        }
        val sameVersion = manifest?.version == etaCandidate.version
        val enabled = status?.state == PluginHost.PluginState.ENABLED
        val busy = installingId != null || enablingId != null
        val inspecting = etaInspecting
        val inspection = etaInspection
        val guide = EtaPluginMarketDefaults.guideFor(etaCandidate, etaCatalog)
        val permissions = inspection?.let { info ->
            buildList {
                addAll(permissionItemsForCapabilities(info.capabilities))
                info.sidecarPermissions.forEach { finding ->
                    add(PluginPermissionItem(finding, "来自插件包内脚本的静态扫描"))
                }
            }
        }.orEmpty()
        val model = PluginDetailModel(
            key = "eta:" + etaCandidate.pluginId + ":" + etaCandidate.version,
            title = etaCandidate.name,
            subtitle = etaCandidate.pluginId,
            badge = "Eta 插件市场",
            accent = accentFor(etaCandidate.pluginId),
            stats = listOf(
                PluginDetailStat("版本", etaCandidate.version),
                PluginDetailStat("分类", guide.categoryTitle),
            ),
            description = etaSummary(etaCandidate),
            tags = guide.tags,
            checkTitle = if (inspection != null && permissions.isEmpty()) "没有发现风险特征" else "安装包摘要与权限清单已核对",
            checkSummary = buildString {
                append("SHA-256 与市场目录一致")
                if (inspection != null) append(" · 已静态读取清单与脚本，未执行代码")
            },
            features = etaFeatureLines(etaCandidate, guide),
            featuresTitle = "功能亮点",
            permissions = permissions,
            permissionsLoading = inspecting,
            securityNotices = securityNoticesForCapabilities(inspection?.capabilities.orEmpty()),
            permissionsNote = if (permissions.isEmpty() && !inspecting) {
                "声明式插件，只贡献文案、界面或静态资源，不申请敏感权限。"
            } else if (securityNoticesForCapabilities(inspection?.capabilities.orEmpty()).isNotEmpty()) {
                "点击底部按钮即表示你已阅读并同意授予以上全部能力，敏感能力已在列表上方单独说明。"
            } else {
                "点击底部按钮启用插件并授予以上基础权限。"
            },
            infoRows = buildList {
                add("锁定版本" to etaCandidate.version)
                add("来源" to "Eta 插件市场")
                add("包名" to etaCandidate.pluginId)
                add("分类" to guide.categoryTitle)
                add("发布者" to etaCandidate.source.publisher.ifBlank { "Eta" })
                add("摘要" to EtaPluginMarketDefaults.shortDigest(etaCandidate.archiveDigest))
                guide.setupHint.takeIf { it.isNotBlank() }?.let { add("使用提示" to it) }
            },
            loadError = etaInspectError,
        )
        val primaryText = when {
            installingId == etaCandidate.pluginId -> "安装中…"
            enablingId == etaCandidate.pluginId -> "启用中…"
            sameVersion && enabled -> "已启用"
            sameVersion -> "启用"
            manifest != null -> "更新到 ${etaCandidate.version}"
            else -> "安装"
        }
        PluginDetailSheet(
            model = model,
            show = etaDetailVisible,
            onDismissFinished = { if (!etaDetailVisible) selectedCandidate = null },
            onDismissRequest = { if (installingId == null && enablingId == null) etaDetailVisible = false },
            primaryText = primaryText,
            primaryEnabled = !busy && !(sameVersion && enabled),
            primaryLoading = installingId == etaCandidate.pluginId || enablingId == etaCandidate.pluginId,
            onPrimary = {
                if (sameVersion) {
                    if (!enabled) enableInstalled(etaCandidate.pluginId)
                } else {
                    installEta(etaCandidate)
                }
            },
        )
    }

    // ===== Skill 详情面板（点击卡片后弹出，展示详情后再安装）=====
    val detailSkill = selectedSkillItem
    if (detailSkill != null) {
        val installed = skillItemInstalled(detailSkill)
        val installing = skillInstallingId == detailSkill.id
        val hashedFiles = detailSkill.files.count { it.sha256.isNotBlank() }
        val badge = when {
            selectedSkillSource.id == SkillMarketSources.ETA_OFFICIAL.id &&
                (detailSkill.path.startsWith("skills/github-community/") || detailSkill.path.startsWith("skills/npm-community/") || detailSkill.path.startsWith("skills/submissions/")) ->
                "Eta 官方市场 · 社区收录"
            selectedSkillSource.id == SkillMarketSources.ETA_OFFICIAL.id -> "Eta 官方 Skill 市场"
            selectedSkillSource.id == SkillMarketSources.MAPLE.id -> "Maple Skills"
            else -> "自定义索引"
        }
        val skillModel = PluginDetailModel(
            key = "skill:" + selectedSkillSource.id + ":" + detailSkill.id + ":" + installed,
            title = detailSkill.name,
            subtitle = listOf(detailSkill.author, skillScenarioLabel(detailSkill.scenario))
                .filter { it.isNotBlank() }
                .joinToString(" · "),
            badge = badge,
            accent = accentFor(detailSkill.id),
            stats = buildList {
                add(PluginDetailStat("文件", "${detailSkill.files.size} 个"))
                if (detailSkill.version.isNotBlank()) add(PluginDetailStat("版本", detailSkill.version))
                add(PluginDetailStat("语言", skillLanguageLabel(detailSkill.language)))
                add(PluginDetailStat("更新", detailSkill.updatedAt.substringBefore('T').ifBlank { "未知" }))
            },
            description = detailSkill.description.ifBlank { "暂无简介" },
            tags = (listOf(skillScenarioLabel(detailSkill.scenario)) + detailSkill.tags).distinct().take(8),
            checkTitle = if (hashedFiles > 0 && hashedFiles == detailSkill.files.size) {
                "逐文件 SHA-256 校验"
            } else {
                "Skill 包内容校验"
            },
            checkSummary = if (hashedFiles > 0) {
                "索引记录了 $hashedFiles/${detailSkill.files.size} 个文件的 SHA-256 摘要；安装时逐文件校验，通过后才写入本地，不执行远端脚本。"
            } else {
                "安装时直接读取索引登记的 Skill 文件并写入本地 Skill 目录，不执行远端脚本。"
            },
            checkWarning = false,
            permissions = detailSkill.files.map { file ->
                val detailParts = buildList {
                    add(formatSkillFileSize(file.size))
                    if (file.sha256.isNotBlank()) add("SHA-256 " + file.sha256.take(10) + "…")
                }
                PluginPermissionItem(file.path, detailParts.joinToString(" · "))
            },
            permissionsLoading = false,
            permissionsNote = "安装时逐文件校验 SHA-256，全部一致后才落盘。",
            infoRows = buildList {
                add("索引来源" to selectedSkillSource.title)
                add("作者" to detailSkill.author)
                add("标识" to detailSkill.skill)
                if (detailSkill.version.isNotBlank()) add("版本" to detailSkill.version)
                add("分类" to skillScenarioLabel(detailSkill.scenario))
                add("语言" to skillLanguageLabel(detailSkill.language))
                add("目录" to detailSkill.path)
                val repo = skillCatalog?.repository?.takeIf { it.isNotBlank() }
                    ?: selectedSkillSource.repository.takeIf { it.isNotBlank() }
                repo?.let { add("仓库" to it) }
                val indexUrl = selectedSkillSource.indexUrl
                if (!indexUrl.isNullOrBlank()) {
                    add("索引地址" to indexUrl)
                } else if (selectedSkillSource.url.isNotBlank()) {
                    add("主页" to selectedSkillSource.url)
                }
                add("文件校验" to "$hashedFiles/${detailSkill.files.size} 个文件带 SHA-256")
            },
            loadError = null,
        )
        PluginDetailSheet(
            model = skillModel,
            show = skillDetailVisible,
            sheetTitle = "Skill 详情",
            permissionsTitle = "包含文件",
            onDismissFinished = { if (!skillDetailVisible) selectedSkillItem = null },
            onDismissRequest = { if (skillInstallingId == null) skillDetailVisible = false },
            primaryText = when {
                installing -> "安装中…"
                installed -> "已安装"
                else -> "安装"
            },
            primaryEnabled = !installed && skillInstallingId == null,
            primaryLoading = installing,
            onPrimary = { installSkill(detailSkill) },
        )
    }

    // ===== 各市场独立的索引源选择（原生底部面板）=====
    MarketSourceSheet(
        show = sourceSheet,
        title = "插件索引源选择",
        sources = sources,
        selectedId = selectedSource.id,
        onSelect = { source ->
            selectedSourceId = source.id
            saveSelectedSourceId(context, source.id)
            categoryId = null
            query = ""
            showCount = 80
            sourceSheet = false
        },
        onAddSource = {
            sourceSheet = false
            newSourceName = ""
            newSourceUrl = ""
            addSourceDialog = true
        },
        onDismissRequest = { sourceSheet = false },
    )
    val skillSourceOptions = remember(allSkillSources, selectedSkillSource.id, skillCatalog) {
        allSkillSources.map { source ->
            val catalogInfo = if (source.id == selectedSkillSource.id && skillCatalog != null) {
                "当前索引 ${skillCatalog!!.items.size} 个 Skill"
            } else {
                null
            }
            PluginMarketSource(
                id = source.id,
                title = source.title,
                summary = listOfNotNull(catalogInfo, source.summary).joinToString(" · "),
                url = source.url,
                kind = "skill",
            )
        }
    }
    MarketSourceSheet(
        show = skillSourceSheet,
        title = "Skill 索引源选择",
        sources = skillSourceOptions,
        selectedId = selectedSkillSource.id,
        onSelect = { source ->
            val picked = allSkillSources.firstOrNull { it.id == source.id } ?: SkillMarketSources.ETA_OFFICIAL
            if (picked.id != selectedSkillSourceId) {
                selectedSkillSourceId = picked.id
                saveSelectedSkillSourceId(context, picked.id)
                skillCatalog = null
                skillError = null
                skillWarning = null
                categoryId = null
                query = ""
                showCount = 80
            }
            skillSourceSheet = false
        },
        onAddSource = {
            skillSourceSheet = false
            newSkillSourceName = ""
            newSkillSourceUrl = ""
            addSkillSourceDialog = true
        },
        addSourceSummary = "使用其他兼容 Eta 格式的 Skill 索引",
        onDismissRequest = { skillSourceSheet = false },
    )

    AddIndexSourceSheet(
        show = addSourceDialog,
        name = newSourceName,
        url = newSourceUrl,
        onNameChange = { newSourceName = it },
        onUrlChange = { newSourceUrl = it },
        onDismissRequest = { addSourceDialog = false },
        onConfirm = {
            val id = "custom-" + System.currentTimeMillis()
            val created = PluginMarketSource(
                id = id,
                title = newSourceName.trim(),
                summary = newSourceUrl.trim(),
                url = newSourceUrl.trim(),
                kind = "custom",
            )
            customSources = customSources + created
            saveCustomSources(context, customSources)
            selectedSourceId = id
            saveSelectedSourceId(context, id)
            categoryId = null
            query = ""
            addSourceDialog = false
        },
    )

    AddIndexSourceSheet(
        show = addSkillSourceDialog,
        name = newSkillSourceName,
        url = newSkillSourceUrl,
        title = "添加 Skill 索引源",
        description = "填写名称和 https:// 开头的 Skill 市场索引地址（index.json），添加后可直接切换。",
        urlPlaceholder = "索引地址（https://…/index.json）",
        onNameChange = { newSkillSourceName = it },
        onUrlChange = { newSkillSourceUrl = it },
        onDismissRequest = { addSkillSourceDialog = false },
        onConfirm = {
            val id = "custom-skill-" + System.currentTimeMillis()
            val created = SkillMarketSources.custom(id, newSkillSourceName.trim(), newSkillSourceUrl.trim())
            customSkillSources = customSkillSources + created
            saveCustomSkillSources(context, customSkillSources)
            selectedSkillSourceId = id
            saveSelectedSkillSourceId(context, id)
            skillCatalog = null
            skillError = null
            skillWarning = null
            categoryId = null
            query = ""
            showCount = 80
            addSkillSourceDialog = false
        },
    )

    val secretEntry = mcpAuthEntry
    if (secretEntry != null) {
        val isBearer = secretEntry.auth == McpConnectorAuth.BEARER
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = "添加 ${secretEntry.displayName(context)}",
            onDismissRequest = {
                if (mcpAddingId == null) {
                    mcpAuthEntry = null
                    mcpAuthSecret = ""
                }
            },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = secretEntry.displayDescription(context).ifBlank {
                        "填写凭证后连接远程 MCP 服务器。"
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                PluginInputField(
                    value = mcpAuthSecret,
                    onValueChange = { mcpAuthSecret = it },
                    placeholder = if (isBearer) "粘贴访问令牌" else "粘贴密钥",
                    modifier = Modifier.fillMaxWidth(),
                    enabled = mcpAddingId == null,
                    compact = true,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(
                        text = "取消",
                        onClick = {
                            if (mcpAddingId == null) {
                                mcpAuthEntry = null
                                mcpAuthSecret = ""
                            }
                        },
                        enabled = mcpAddingId == null,
                    )
                    TextButton(
                        text = if (mcpAddingId == secretEntry.id) "连接中…" else "连接",
                        onClick = { connectMcp(secretEntry, mcpAuthSecret) },
                        enabled = mcpAddingId == null && mcpAuthSecret.isNotBlank(),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }

    val detailEntry = mcpDetailEntry
    if (detailEntry != null) {
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = detailEntry.displayName(context),
            onDismissRequest = { mcpDetailEntry = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = detailEntry.displayDescription(context).ifBlank { "暂无简介" },
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Text(
                    text = "分类：${detailEntry.displayCategory(context)} · 授权：${mcpAuthLabel(detailEntry.auth)}",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                if (detailEntry.endpoint.isNotBlank()) {
                    Text(
                        text = "端点：${detailEntry.endpoint}",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                if (detailEntry.hint.isNotBlank()) {
                    Text(
                        text = detailEntry.hint,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                if (detailEntry.auth == McpConnectorAuth.OAUTH ||
                    detailEntry.auth == McpConnectorAuth.HEADERS ||
                    detailEntry.auth == McpConnectorAuth.COMMAND ||
                    detailEntry.auth == McpConnectorAuth.CLOUD_DRIVE
                ) {
                    Text(
                        text = "该服务需要${mcpAuthLabel(detailEntry.auth)}，请前往 MCP 服务器页的连接器目录完成配置。",
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.primary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        text = "关闭",
                        onClick = { mcpDetailEntry = null },
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
            }
        }
    }
}

@Composable
private fun MarketKindSelector(
    selected: MarketKind,
    onSelect: (MarketKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    // 直接复用 Miuix 原生 GlassDropdownPopup 锚点下拉与 DropdownArrowEndAction 箭头，
    // 外层只套与搜索框同款玻璃底色的紧凑胶囊，避免自绘高饱和标签破坏原生视觉。
    var expanded by remember { mutableStateOf(false) }
    val present = remember { mutableStateOf(false) }
    var shown by remember { mutableStateOf(false) }
    val anchor = rememberGlassPopupAnchor()
    var triggerBounds by remember { mutableStateOf(Rect.Zero) }
    val backdrop = currentGlassOverlayBackdrop()
    val haptics = LocalHapticFeedback.current
    val currentOnSelect by rememberUpdatedState(onSelect)
    val actionColor = MiuixTheme.colorScheme.onSurfaceVariantActions

    LaunchedEffect(expanded) {
        if (expanded) {
            // 先以收起状态组合一帧，保证形变从锚点矩形开始，不会中途卡一下。
            withFrameNanos { }
            shown = true
        } else {
            shown = false
            if (present.value) {
                delay(MarketKindPopupExitDelayMs)
                present.value = false
            }
        }
    }

    Box(modifier = modifier) {
        Row(
            modifier = Modifier
                .glassPopupAnchorRow(anchor)
                .onGloballyPositioned { triggerBounds = it.boundsInWindow() }
                .height(44.dp)
                .width(92.dp)
                .clip(CircleShape)
                .background(glassOverlayFieldBackgroundColor(), CircleShape)
                .clickable(role = Role.DropdownList) {
                    if (!expanded) present.value = true
                    expanded = !expanded
                    if (expanded) haptics.performHapticFeedback(HapticFeedbackType.ContextClick)
                }
                .padding(start = 14.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = selected.label,
                style = MiuixTheme.textStyles.body2,
                color = actionColor,
                maxLines = 1,
            )
            Row(
                modifier = Modifier.glassPopupAnchorValue(anchor),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DropdownArrowEndAction(actionColor = actionColor)
            }
        }
        if (present.value) {
            TopLayer {
                GlassDropdownPopup(
                    show = shown,
                    onDismissRequest = { expanded = false },
                    anchorBounds = triggerBounds,
                    backdrop = backdrop,
                    anchor = anchor,
                    sizing = GlassPopupSizing(
                        minWidth = 180.dp,
                        maxWidth = 240.dp,
                        maxHeight = 220.dp,
                    ),
                    visuals = GlassPopupDefaults.visuals(),
                ) {
                    MarketKind.entries.forEach { kind ->
                        GlassPopupItem(
                            text = kind.label,
                            selected = kind == selected,
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                                expanded = false
                                currentOnSelect(kind)
                            },
                        )
                    }
                }
            }
        }
    }
}

private const val MarketKindPopupExitDelayMs = 420L

@Composable
private fun MarketSourceSheet(
    show: Boolean,
    title: String,
    sources: List<PluginMarketSource>,
    selectedId: String,
    onSelect: (PluginMarketSource) -> Unit,
    onAddSource: (() -> Unit)?,
    onDismissRequest: () -> Unit,
    addSourceSummary: String = "使用其他 DSH 格式插件市场索引",
) {
    GlassBottomSheet(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = title,
        onDismissRequest = onDismissRequest,
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                shape = RoundedCornerShape(18.dp),
                color = MiuixTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    sources.forEachIndexed { index, source ->
                        if (index > 0) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp)
                                    .height(1.dp)
                                    .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.06f)),
                            )
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelect(source) }
                                .padding(horizontal = 16.dp, vertical = 13.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = source.title,
                                    style = MiuixTheme.textStyles.title4,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = if (source.id == selectedId) "当前使用 · ${source.summary}" else source.summary,
                                    style = MiuixTheme.textStyles.footnote1,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (source.id == selectedId) {
                                Text(
                                    text = "✓",
                                    style = MiuixTheme.textStyles.title3,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MiuixTheme.colorScheme.primary,
                                    modifier = Modifier.padding(start = 12.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (onAddSource != null) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    shape = RoundedCornerShape(18.dp),
                    color = MiuixTheme.colorScheme.surfaceContainerHigh,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onAddSource)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "+",
                            style = MiuixTheme.textStyles.title2,
                            color = MiuixTheme.colorScheme.onSurface,
                            modifier = Modifier.width(30.dp),
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "添加索引源",
                                style = MiuixTheme.textStyles.title4,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = addSourceSummary,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddIndexSourceSheet(
    show: Boolean,
    name: String,
    url: String,
    onNameChange: (String) -> Unit,
    onUrlChange: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onConfirm: () -> Unit,
    title: String = "添加索引源",
    description: String = "填写名称和 https:// 开头的 DSH 格式市场索引地址，添加后可直接切换。",
    urlPlaceholder: String = "索引地址（https://…/index.json）",
) {
    val valid = name.trim().isNotEmpty() && url.trim().startsWith("https://")
    GlassBottomSheet(
        show = show,
        backdrop = currentGlassOverlayBackdrop(),
        progressiveBlur = false,
        title = title,
        onDismissRequest = onDismissRequest,
        insideMargin = DpSize(0.dp, 0.dp),
    ) { _ ->
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = description,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
            )
            PluginInputField(
                value = name,
                onValueChange = onNameChange,
                placeholder = "名称",
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            PluginInputField(
                value = url,
                onValueChange = onUrlChange,
                placeholder = urlPlaceholder,
                onSearch = { if (valid) onConfirm() },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            TextButton(
                text = "添加",
                onClick = onConfirm,
                enabled = valid,
                colors = ButtonDefaults.textButtonColorsPrimary(),
                cornerRadius = 16.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(top = 4.dp)
                    .height(50.dp),
            )
        }
    }
}

internal enum class MarketKind(val key: String, val label: String) {
    PLUGIN("plugin", "插件"),
    SKILL("skill", "Skill"),
}

private fun skillLanguageLabel(language: String): String = when (language.trim().lowercase()) {
    "zh", "zh-cn", "zh-hans", "chinese" -> "中文"
    "zh-tw", "zh-hant" -> "繁体中文"
    "en", "en-us", "en-gb", "english" -> "English"
    "ja", "jp" -> "日本語"
    "ko", "kr" -> "한국어"
    "" -> "未标注"
    else -> language.trim()
}

private fun formatSkillFileSize(bytes: Long): String = when {
    bytes <= 0L -> "未知大小"
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

private fun skillScenarioLabel(scenario: String): String = when (scenario) {
    "general" -> "通用"
    "coding" -> "编程"
    "writing" -> "写作"
    "translation" -> "翻译"
    "study" -> "学习"
    "phone" -> "手机"
    "productivity" -> "效率"
    "roleplay" -> "角色扮演"
    "design" -> "设计"
    "office" -> "办公"
    "data" -> "数据"
    "research" -> "研究"
    else -> "其他"
}

private fun mcpCategoryLabel(category: McpConnectorCategory): String = when (category) {
    McpConnectorCategory.OFFICE -> "办公"
    McpConnectorCategory.EMAIL -> "邮箱"
    McpConnectorCategory.DEV -> "开发"
    McpConnectorCategory.DATA -> "数据"
    McpConnectorCategory.COLLAB -> "协作"
    McpConnectorCategory.DESIGN -> "设计"
    McpConnectorCategory.COMMERCE -> "电商"
    McpConnectorCategory.CLOUD -> "云盘"
    McpConnectorCategory.BOT -> "机器人"
    McpConnectorCategory.LOCAL -> "本地"
}

private fun mcpAuthLabel(auth: McpConnectorAuth): String = when (auth) {
    McpConnectorAuth.OAUTH -> "网页授权"
    McpConnectorAuth.HEADERS -> "请求头令牌"
    McpConnectorAuth.BEARER -> "访问令牌"
    McpConnectorAuth.URL_KEY -> "URL 密钥"
    McpConnectorAuth.PUBLIC -> "公开服务"
    McpConnectorAuth.COMMAND -> "本机命令"
    McpConnectorAuth.CLOUD_DRIVE -> "云盘登录"
    McpConnectorAuth.MANUAL -> "手动配置"
    McpConnectorAuth.CUSTOM -> "自定义"
}

@Composable
private fun MarketLoadingHint(text: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun MarketWarningText(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.footnote2,
        color = Color(0xFFC75B00),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun MarketErrorBlock(text: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        TextButton(
            text = "重试",
            onClick = onRetry,
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
    }
}

@Composable
private fun MarketCategoryChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MiuixTheme.colorScheme.primaryContainer else MiuixTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
            style = MiuixTheme.textStyles.footnote1,
            color = if (selected) MiuixTheme.colorScheme.onPrimaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            maxLines = 1,
        )
    }
}

@Composable
private fun MarketMoreButton(text: String, onClick: () -> Unit) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        TextButton(
            text = text,
            onClick = onClick,
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
    }
}

@Composable
private fun MarketEmptyHint(text: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
        Text(
            text = text,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

@Composable
private fun MarketPluginCard(
    title: String,
    summary: String,
    meta: String,
    accent: Color,
    actionText: String,
    actionEnabled: Boolean,
    onAction: () -> Unit,
    onClick: () -> Unit,
    riskText: String? = null,
    metricsText: String? = null,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accent),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = title.trim().take(1).uppercase().ifBlank { "P" },
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MiuixTheme.textStyles.title4,
                    fontWeight = FontWeight.SemiBold,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = summary,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = meta,
                    style = MiuixTheme.textStyles.footnote2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (riskText != null || metricsText != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 4.dp),
                    ) {
                        if (riskText != null) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = Color(0xFFFFE7C2),
                            ) {
                                Text(
                                    text = riskText,
                                    style = MiuixTheme.textStyles.footnote2,
                                    fontWeight = FontWeight.Medium,
                                    color = Color(0xFF9A5200),
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (metricsText != null) {
                            Text(
                                text = metricsText,
                                style = MiuixTheme.textStyles.footnote2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .clickable(enabled = actionEnabled, onClick = onAction),
                shape = RoundedCornerShape(999.dp),
                color = if (actionEnabled) {
                    MiuixTheme.colorScheme.primaryContainer
                } else {
                    MiuixTheme.colorScheme.surfaceContainerHigh
                },
            ) {
                Text(
                    text = actionText,
                    style = MiuixTheme.textStyles.footnote1,
                    fontWeight = FontWeight.Medium,
                    color = if (actionEnabled) {
                        MiuixTheme.colorScheme.onPrimaryContainer
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    },
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                )
            }
        }
    }
}
