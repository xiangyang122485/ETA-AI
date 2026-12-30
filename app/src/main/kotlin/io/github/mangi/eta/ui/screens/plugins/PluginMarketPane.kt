package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.plugin.DshGoCommunitySource
import io.github.mangi.eta.plugin.DshGoMarketCatalog
import io.github.mangi.eta.plugin.DshGoMarketClient
import io.github.mangi.eta.plugin.DshGoMarketEntry
import io.github.mangi.eta.plugin.DshGoMarketFilter
import io.github.mangi.eta.plugin.DshGoMarketInstaller
import io.github.mangi.eta.plugin.DshGoMarketParser
import io.github.mangi.eta.plugin.DshGoMarketRisk
import io.github.mangi.eta.plugin.DshGoMarketScope
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.EtapMarketplaceRemoteClient
import io.github.mangi.eta.plugin.EtapRegistryCandidate
import io.github.mangi.eta.plugin.EtapRegistryCatalog
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.SettingsTextField
import java.io.ByteArrayInputStream
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val MARKET_SOURCE_PREFS = "eta_plugin_market_source"
private const val KEY_SELECTED_SOURCE = "selected_source"
private const val KEY_CUSTOM_SOURCES = "custom_sources"

private val CardAccentColors = listOf(
    Color(0xFFDCE8FF),
    Color(0xFFE7E0F5),
    Color(0xFFFCE4E4),
    Color(0xFFE1F1E6),
    Color(0xFFFCEFD9),
)

private data class PluginMarketSource(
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

private fun readCustomSources(context: Context): List<PluginMarketSource> {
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

private fun riskLabel(risk: DshGoMarketRisk): String = when (risk) {
    DshGoMarketRisk.LOW -> "低风险"
    DshGoMarketRisk.MEDIUM -> "中风险"
    DshGoMarketRisk.HIGH -> "高风险"
}

private fun accentFor(name: String): Color =
    CardAccentColors[(name.hashCode() and Int.MAX_VALUE) % CardAccentColors.size]

/**
 * 插件市场页签：支持 Eta 自有市场、DSH Go 市场、DSH Market Pro、DSHFind 以及用户自定义索引源，
 * 界面按参考图做成来源行 + 搜索 + 分类胶囊 + 大卡片安装按钮。
 */
@Composable
internal fun PluginMarketPane(
    onOpenSettings: () -> Unit,
    onInstalled: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember {
        DshGoMarketClient(AgentHttpClient.client, File(context.filesDir, "dsh-go-market-cache"))
    }
    val installer = remember { DshGoMarketInstaller(AgentHttpClient.client) }

    var selectedSourceId by rememberSaveable { mutableStateOf(readSelectedSourceId(context)) }
    var customSources by remember { mutableStateOf(readCustomSources(context)) }
    val sources = remember(customSources) { builtinMarketSources() + customSources }
    val selectedSource = sources.firstOrNull { it.id == selectedSourceId } ?: sources.first()

    var reloadToken by remember { mutableStateOf(0) }
    var sourceDialog by remember { mutableStateOf(false) }
    var addSourceDialog by remember { mutableStateOf(false) }
    var newSourceName by remember { mutableStateOf("") }
    var newSourceUrl by remember { mutableStateOf("") }
    var installedToken by remember { mutableStateOf(0) }
    var dshCatalog by remember { mutableStateOf<DshGoMarketCatalog?>(null) }
    var etaCatalog by remember { mutableStateOf<EtapRegistryCatalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var installedVersions by remember { mutableStateOf(EtaKernel.installedEtapManifests().associate { it.id to it.version }) }
    var showCount by remember { mutableStateOf(80) }

    LaunchedEffect(selectedSource.id, reloadToken) {
        loading = true
        loadError = null
        val force = reloadToken > 0
        val result: Result<Pair<DshGoMarketCatalog?, EtapRegistryCatalog?>> = withContext(Dispatchers.IO) {
            runCatching {
                when (selectedSource.kind) {
                    "eta" -> null to EtaPluginMarketDefaults.loadBundledCatalog(context)
                    "dshgo" -> {
                        val official = runCatching { client.loadOfficial(refresh = force) }.getOrNull()
                        val community = runCatching {
                            client.loadCommunity(DshGoCommunitySource.DSH_MARKET_PRO, refresh = force)
                        }.getOrNull()
                        when {
                            official != null && community != null ->
                                DshGoMarketParser.mergeCommunityWithOfficial(community, official)
                            community != null -> community
                            official != null -> official
                            else -> error("市场加载失败，请检查网络后重试")
                        } to null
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
        result.onSuccess { (dsh, eta) ->
            dshCatalog = dsh
            etaCatalog = eta
        }.onFailure { loadError = it.message ?: it.javaClass.simpleName }
    }

    LaunchedEffect(installedToken) {
        installedVersions = EtaKernel.installedEtapManifests().associate { it.id to it.version }
    }

    fun install(entry: DshGoMarketEntry) {
        if (installingId != null) return
        installingId = entry.name
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val prepared = installer.prepare(entry, entry.listing)
                    val existing = EtaKernel.pluginHost()?.status()?.firstOrNull { it.implementationId == prepared.pluginId }
                    if (existing != null) {
                        val review = installer.preflightUpdate(existing.ownerId, prepared)
                        EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                    } else {
                        val manifest = installer.install(prepared)
                        runCatching { EtaKernel.pluginHost()?.enable(manifest.id, manual = true) }
                        manifest
                    }
                }
            }
            installingId = null
            result.onSuccess { manifest ->
                Toast.makeText(context, "已安装 ${manifest.name} ${manifest.version}", Toast.LENGTH_LONG).show()
                installedToken += 1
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
                    val remote = EtapMarketplaceRemoteClient(AgentHttpClient.client)
                    val archive = EtaPluginMarketDefaults.loadCandidateArchive(context, candidate, remote)
                    val manifest = EtaKernel.installEtapPackage(ByteArrayInputStream(archive))
                    runCatching { EtaKernel.pluginHost()?.enable(manifest.id, manual = true) }
                    manifest
                }
            }
            installingId = null
            result.onSuccess { manifest ->
                Toast.makeText(context, "已安装 ${manifest.name} ${manifest.version}", Toast.LENGTH_LONG).show()
                installedToken += 1
                onInstalled()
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
    val etaFiltered = remember(etaCatalog, query, etaCategory) {
        if (selectedSource.kind == "eta") {
            EtaPluginMarketDefaults.filterCandidates(etaCatalog, query, etaCategory)
        } else {
            emptyList()
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "market_source") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { sourceDialog = true },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "市场来源",
                            style = MiuixTheme.textStyles.title4,
                            fontWeight = FontWeight.SemiBold,
                            color = MiuixTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = selectedSource.title,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    Text(
                        text = if (loading) "…" else "›",
                        style = MiuixTheme.textStyles.title3,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }

        item(key = "market_search") {
            Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                SettingsTextField(
                    label = "搜索插件",
                    value = query,
                    singleLine = true,
                    onChange = {
                        query = it
                        showCount = 80
                    },
                )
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
                if (selectedSource.kind == "eta") {
                    MarketCategoryChip("全部分类", categoryId == null) { categoryId = null; showCount = 80 }
                    EtaPluginMarketDefaults.CATEGORIES.filter { it != "全部" }.forEach { category ->
                        MarketCategoryChip(category, categoryId == category) {
                            categoryId = if (categoryId == category) null else category
                            showCount = 80
                        }
                    }
                } else {
                    MarketCategoryChip("全部分类", categoryId == null) { categoryId = null; showCount = 80 }
                    dshCategories.forEach { category ->
                        val label = category.title.resolve("zh").ifBlank { category.id }
                        MarketCategoryChip(label, categoryId == category.id) {
                            categoryId = if (categoryId == category.id) null else category.id
                            showCount = 80
                        }
                    }
                }
            }
        }

        if (loading) {
            item(key = "market_loading") {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "正在加载插件市场…",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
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
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MiuixTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable { reloadToken += 1 },
                    ) {
                        Text(
                            text = "重试",
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                            style = MiuixTheme.textStyles.button,
                            color = MiuixTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }

        if (selectedSource.kind == "eta") {
            val visible = etaFiltered.take(showCount)
            items(visible, key = { "eta:" + it.pluginId }) { candidate ->
                val installedVersion = installedVersions[candidate.pluginId]
                val busy = installingId != null
                val sameVersion = installedVersion == candidate.version
                MarketPluginCard(
                    title = candidate.name,
                    summary = candidate.summary.ifBlank { candidate.pluginId },
                    meta = candidate.version + " · " + EtaPluginMarketDefaults.categoryOf(candidate.pluginId),
                    accent = accentFor(candidate.pluginId),
                    buttonText = when {
                        installingId == candidate.pluginId -> "安装中…"
                        sameVersion -> "已安装"
                        installedVersion != null -> "更新"
                        else -> "安装"
                    },
                    buttonEnabled = !busy && !sameVersion,
                    onInstall = { installEta(candidate) },
                )
            }
            if (etaFiltered.size > showCount) {
                item(key = "market_more_eta") {
                    MarketMoreButton("显示更多（剩余 ${etaFiltered.size - showCount} 个）") { showCount += 80 }
                }
            }
            if (!loading && loadError == null && etaCatalog != null && visible.isEmpty()) {
                item(key = "market_empty_eta") {
                    MarketEmptyHint("没有找到匹配的插件")
                }
            }
        } else {
            val visible = dshFiltered.take(showCount)
            items(visible, key = { "dsh:" + it.name }) { entry ->
                val pluginId = io.github.mangi.eta.plugin.DshPackageCompat.pluginIdForPackageName(entry.name)
                val installedVersion = installedVersions[pluginId]
                val busy = installingId != null
                val sameVersion = installedVersion == entry.latest.version
                val category = entry.category?.title?.resolve("zh").orEmpty().ifBlank { "扩展" }
                val meta = buildString {
                    append(entry.latest.version)
                    append(" · ").append(category)
                    if (entry.risk != DshGoMarketRisk.LOW) append(" · ").append(riskLabel(entry.risk))
                }
                MarketPluginCard(
                    title = entry.title(),
                    summary = entry.summary().ifBlank { entry.name },
                    meta = meta,
                    accent = accentFor(entry.name),
                    buttonText = when {
                        installingId == entry.name -> "安装中…"
                        sameVersion -> "已安装"
                        installedVersion != null -> "更新"
                        else -> "安装"
                    },
                    buttonEnabled = !busy && !sameVersion,
                    onInstall = { install(entry) },
                )
            }
            if (dshFiltered.size > showCount) {
                item(key = "market_more_dsh") {
                    MarketMoreButton("显示更多（剩余 ${dshFiltered.size - showCount} 个）") { showCount += 80 }
                }
            }
            if (!loading && loadError == null && dshCatalog != null && visible.isEmpty()) {
                item(key = "market_empty_dsh") {
                    MarketEmptyHint("没有找到匹配的插件")
                }
            }
        }
    }

    if (sourceDialog) {
        EtaWindowDialog(
            show = true,
            title = "索引源选择",
            summary = "选择插件索引来源，也可以添加自己的索引源。",
            onDismissRequest = { sourceDialog = false },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                sources.forEach { source ->
                    EtaArrowPreference(
                        title = source.title,
                        summary = if (source.id == selectedSource.id) "当前使用 · ${source.summary}" else source.summary,
                        onClick = {
                            selectedSourceId = source.id
                            saveSelectedSourceId(context, source.id)
                            categoryId = null
                            query = ""
                            showCount = 80
                            sourceDialog = false
                        },
                    )
                }
                EtaArrowPreference(
                    title = "添加索引源",
                    summary = "使用其他 DSH 格式插件市场索引",
                    onClick = {
                        sourceDialog = false
                        newSourceName = ""
                        newSourceUrl = ""
                        addSourceDialog = true
                    },
                )
            }
            DialogActions(
                confirmText = "关闭",
                showCancel = false,
                onCancel = { sourceDialog = false },
                onConfirm = { sourceDialog = false },
            )
        }
    }

    if (addSourceDialog) {
        EtaWindowDialog(
            show = true,
            title = "添加索引源",
            summary = "填写名称和 https:// 开头的 DSH 格式索引地址。",
            onDismissRequest = { addSourceDialog = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                SettingsTextField(
                    label = "名称",
                    value = newSourceName,
                    singleLine = true,
                    onChange = { newSourceName = it },
                )
                SettingsTextField(
                    label = "索引地址",
                    value = newSourceUrl,
                    singleLine = true,
                    onChange = { newSourceUrl = it },
                )
            }
            DialogActions(
                confirmText = "添加",
                cancelText = "取消",
                onCancel = { addSourceDialog = false },
                confirmEnabled = newSourceName.isNotBlank() &&
                    newSourceUrl.trim().startsWith("https://"),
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
        }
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
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MiuixTheme.colorScheme.secondaryContainer,
            modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick),
        ) {
            Text(
                text = text,
                modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                style = MiuixTheme.textStyles.button,
                color = MiuixTheme.colorScheme.onSecondaryContainer,
            )
        }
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
    buttonText: String,
    buttonEnabled: Boolean,
    onInstall: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.Top) {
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
                }
            }
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (buttonEnabled) MiuixTheme.colorScheme.secondaryContainer else MiuixTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(enabled = buttonEnabled, onClick = onInstall),
            ) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = buttonText,
                        style = MiuixTheme.textStyles.button,
                        color = if (buttonEnabled) MiuixTheme.colorScheme.onSecondaryContainer else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}
