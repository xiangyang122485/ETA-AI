package io.github.mangi.eta.ui.screens.plugins

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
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
import io.github.mangi.eta.plugin.DshGoNativeBridge
import io.github.mangi.eta.plugin.DshGoPreparedInstall
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaArrowPreference
import io.github.mangi.eta.ui.components.EtaOverlayDropdownPreference
import io.github.mangi.eta.ui.components.EtaPreferenceGroup
import io.github.mangi.eta.ui.components.EtaSwitchPreference
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.components.EtaWindowDialog
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsTextField
import java.io.File
import org.json.JSONObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text

private data class DshGoInstallConfirm(
    val entry: DshGoMarketEntry,
    val prepared: DshGoPreparedInstall,
    val ownerId: String?,
)

private fun dshGoVisibleLabels(entry: DshGoMarketEntry): List<String> =
    entry.labels.map { it.id }.filterNot { it.startsWith("stars-") || it == "npm" || it == "git" }

private fun dshGoRiskLabel(risk: DshGoMarketRisk): String = when (risk) {
    DshGoMarketRisk.LOW -> "低风险"
    DshGoMarketRisk.MEDIUM -> "中风险"
    DshGoMarketRisk.HIGH -> "高风险"
}

/**
 * DSH Go 市场：format 1 索引 + dsh-go.json 附属信息 + 社区目录，一条安装链路走 Eta 的
 * ETAP 转换与侧车部署。页面只在打开时拉取，复用磁盘缓存，不占用常驻进程或轮询。
 */
@Composable
internal fun DshGoMarketScreen(
    onBack: () -> Unit,
    onOpenEtapRegistry: () -> Unit,
    onInstalled: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val client = remember {
        DshGoMarketClient(AgentHttpClient.client, File(context.filesDir, "dsh-go-market-cache"))
    }
    val installer = remember { DshGoMarketInstaller(AgentHttpClient.client) }

    var viewIndex by rememberSaveable { mutableStateOf(0) }
    var communityId by rememberSaveable { mutableStateOf(DshGoCommunitySource.DSH_MARKET_PRO.id) }
    var reloadToken by remember { mutableStateOf(0) }
    var installedToken by remember { mutableStateOf(0) }
    var official by remember { mutableStateOf<DshGoMarketCatalog?>(null) }
    var community by remember { mutableStateOf<DshGoMarketCatalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var scopeIndex by rememberSaveable { mutableStateOf(0) }
    var showWebOnly by rememberSaveable { mutableStateOf(true) }
    var selectedTags by remember { mutableStateOf(emptySet<String>()) }
    var showCount by remember { mutableStateOf(80) }
    var tagDialog by remember { mutableStateOf(false) }
    var selectedEntry by remember { mutableStateOf<DshGoMarketEntry?>(null) }
    var nativePanel by remember { mutableStateOf<Triple<String, String, String>?>(null) }
    var clientPluginId by remember { mutableStateOf<String?>(null) }
    var confirmInstall by remember { mutableStateOf<DshGoInstallConfirm?>(null) }
    var installing by remember { mutableStateOf(false) }
    var statuses by remember { mutableStateOf(EtaKernel.pluginHost()?.status().orEmpty()) }
    var installedVersions by remember { mutableStateOf(EtaKernel.installedEtapManifests().associate { it.id to it.version }) }

    val communitySource = DshGoCommunitySource.presets.firstOrNull { it.id == communityId }
        ?: DshGoCommunitySource.DSH_MARKET_PRO

    LaunchedEffect(viewIndex, communityId, reloadToken) {
        val force = reloadToken > 0
        loading = true
        loadError = null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                var nextOfficial = official
                var nextCommunity = community
                if (nextOfficial == null || (force && viewIndex == 0)) {
                    nextOfficial = client.loadOfficial(refresh = force)
                }
                if (viewIndex == 1) {
                    nextCommunity = client.loadCommunity(communitySource, refresh = force)
                }
                nextOfficial to nextCommunity
            }
        }
        loading = false
        result.onSuccess { (nextOfficial, nextCommunity) ->
            official = nextOfficial
            community = nextCommunity
        }.onFailure { failure ->
            loadError = failure.message ?: failure.javaClass.simpleName
        }
    }

    LaunchedEffect(installedToken, selectedEntry) {
        statuses = EtaKernel.pluginHost()?.status().orEmpty()
        installedVersions = EtaKernel.installedEtapManifests().associate { it.id to it.version }
    }

    val activeCatalog: DshGoMarketCatalog? = if (viewIndex == 0) {
        official
    } else {
        when {
            community == null -> null
            official == null -> community
            else -> DshGoMarketParser.mergeCommunityWithOfficial(community!!, official!!)
        }
    }
    val marketScope = when (scopeIndex) {
        1 -> DshGoMarketScope.OFFICIAL
        2 -> DshGoMarketScope.ADAPTED
        else -> DshGoMarketScope.ALL
    }
    val filter = DshGoMarketFilter(
        query = query,
        category = categoryId,
        tags = selectedTags,
        scope = if (viewIndex == 0) marketScope else DshGoMarketScope.ALL,
        showWebOnly = showWebOnly,
    )
    val filtered = remember(activeCatalog, filter) {
        activeCatalog?.let { DshGoMarketParser.filter(it, filter) }.orEmpty()
    }
    val categories = remember(activeCatalog) {
        activeCatalog?.categoriesFor().orEmpty()
    }
    val labels = remember(activeCatalog) {
        activeCatalog?.labelsFor().orEmpty()
            .filterNot { it.id.startsWith("stars-") || it.id == "npm" || it.id == "git" }
    }
    val selectedOwnerForPlugin: (String) -> String? = { pluginId ->
        statuses.firstOrNull { it.implementationId == pluginId }?.ownerId
    }

    fun runInstall(confirm: DshGoInstallConfirm) {
        if (installing) return
        installing = true
        confirmInstall = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val host = EtaKernel.pluginHost()
                    val wasEnabled = confirm.ownerId != null && host?.status()?.any {
                        it.ownerId == confirm.ownerId && it.state == PluginHost.PluginState.ENABLED
                    } == true
                    val manifest = if (confirm.ownerId == null) {
                        installer.install(confirm.prepared)
                    } else {
                        val review = installer.preflightUpdate(confirm.ownerId, confirm.prepared)
                        EtaKernel.replaceEtapPackage(review, explicitlyConfirmed = true)
                    }
                    recordPluginInstallSource(context, manifest.id, "DSH Go 市场 · " + confirm.prepared.sourceLabel)
                    // 市场安装完成后直接启用：否则插件默认保持停用，贡献的 Agent 预设不会出现在面板。
                    val shouldEnable = confirm.ownerId == null || wasEnabled ||
                        PluginCapability.AGENT_PRESETS in manifest.capabilities
                    val enableError = if (shouldEnable) runCatching {
                        if (host == null) throw IllegalStateException("插件内核尚未就绪")
                        enablePluginWithAllPermissions(host, confirm.ownerId ?: manifest.id)
                    }.exceptionOrNull() else null
                    Triple(manifest, enableError, confirm.ownerId != null)
                }
            }
            installing = false
            result.onSuccess { (manifest, enableError, wasUpdate) ->
                val message = when {
                    enableError == null && !wasUpdate -> "已安装并启用 ${manifest.name} ${manifest.version}"
                    enableError == null -> "已更新 ${manifest.name} ${manifest.version}"
                    wasUpdate -> "已更新 ${manifest.name} ${manifest.version}，但重新启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                    else -> "已安装 ${manifest.name} ${manifest.version}，但自动启用失败：${enableError.message ?: enableError.javaClass.simpleName}"
                }
                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                installedToken += 1
                onInstalled()
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    fun prepareInstall(entry: DshGoMarketEntry) {
        if (installing) return
        installing = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val prepared = installer.prepare(entry, entry.listing)
                    val ownerId = selectedOwnerForPlugin(prepared.pluginId)
                    DshGoInstallConfirm(entry, prepared, ownerId)
                }
            }
            installing = false
            result.onSuccess { confirm ->
                if (confirm.ownerId == null && entry.risk == DshGoMarketRisk.LOW) {
                    runInstall(confirm)
                } else {
                    confirmInstall = confirm
                }
            }.onFailure { failure ->
                Toast.makeText(context, failure.message ?: failure.javaClass.simpleName, Toast.LENGTH_LONG).show()
            }
        }
    }

    ScaffoldPage(
        title = "插件市场",
        onBack = onBack,
        itemSpacing = 12.dp,
        actions = {
            EtaTextButton(text = if (loading) "加载中…" else "刷新", onClick = {
                if (!loading) {
                    reloadToken += 1
                }
            })
            EtaTextButton(text = "ETAP 索引", onClick = onOpenEtapRegistry)
        },
    ) {
        item(key = "dshgo_market_view") {
            EtaPreferenceGroup {
                EtaOverlayDropdownPreference(
                    title = "市场视图",
                    items = listOf("DSH Go 市场", "社区目录"),
                    selectedIndex = viewIndex,
                    summary = if (viewIndex == 0) "官方索引 · format 1 + dsh-go.json"
                    else "社区目录 · ${communitySource.title}",
                    onSelectedIndexChange = {
                        viewIndex = it
                        categoryId = null
                        selectedTags = emptySet()
                        showCount = 80
                    },
                )
                if (viewIndex == 1) {
                    EtaOverlayDropdownPreference(
                        title = "社区索引源",
                        items = DshGoCommunitySource.presets.map { it.title },
                        selectedIndex = DshGoCommunitySource.presets.indexOfFirst { it.id == communityId }.coerceAtLeast(0),
                        onSelectedIndexChange = {
                            communityId = DshGoCommunitySource.presets.getOrNull(it)?.id ?: communityId
                            community = null
                            categoryId = null
                            selectedTags = emptySet()
                            showCount = 80
                        },
                    )
                }
            }
        }

        item(key = "dshgo_market_search") {
            EtaPreferenceGroup {
                SettingsTextField(
                    label = "搜索插件、作者、标签或功能",
                    value = query,
                    onChange = {
                        query = it
                        showCount = 80
                    },
                )
                EtaOverlayDropdownPreference(
                    title = "分类",
                    items = listOf("全部分类") + categories.map { it.title.resolve("zh") },
                    selectedIndex = categoryId?.let { id -> categories.indexOfFirst { it.id == id } + 1 }?.takeIf { it > 0 } ?: 0,
                    onSelectedIndexChange = { index ->
                        categoryId = if (index == 0) null else categories.getOrNull(index - 1)?.id
                        showCount = 80
                    },
                )
                if (viewIndex == 0) {
                    EtaOverlayDropdownPreference(
                        title = "范围",
                        items = listOf("全部插件", "官方", "适配 DSH Go"),
                        selectedIndex = scopeIndex,
                        onSelectedIndexChange = {
                            scopeIndex = it
                            showCount = 80
                        },
                    )
                }
                EtaArrowPreference(
                    title = "标签筛选",
                    summary = if (selectedTags.isEmpty()) "未选择" else "${selectedTags.size} 个标签",
                    onClick = { tagDialog = true },
                )
                EtaArrowPreference(
                    title = "清空筛选",
                    summary = "保留当前索引与搜索词以外的条件",
                    onClick = {
                        categoryId = null
                        scopeIndex = 0
                        selectedTags = emptySet()
                        showWebOnly = true
                        query = ""
                        showCount = 80
                    },
                )
            }
        }

        item(key = "dshgo_market_count") {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(
                    text = when {
                        loading && activeCatalog == null -> "正在加载 DSH Go 市场…"
                        loadError != null -> "加载失败：$loadError"
                        activeCatalog != null -> "共 ${activeCatalog.entries.size} 个插件，匹配 ${filtered.size} 个" +
                            if (installedVersions.isNotEmpty()) " · 已安装 ${installedVersions.size} 个插件包" else ""
                        else -> ""
                    },
                )
            }
        }

        val visible = filtered.take(showCount)
        visible.chunked(12).forEachIndexed { chunkIndex, chunk ->
            item(key = "dshgo_market_chunk_$chunkIndex") {
                EtaPreferenceGroup {
                    chunk.forEach { entry ->
                        val pluginId = io.github.mangi.eta.plugin.DshPackageCompat.pluginIdForPackageName(entry.name)
                        val installedVersion = installedVersions[pluginId]
                        val ownerId = selectedOwnerForPlugin(pluginId)
                        val summary = buildString {
                            append(entry.latest.version)
                            entry.listing?.tier?.takeIf { it == "official" }?.let { append(" · 官方") }
                            if (entry.isAdapted) append(" · 适配 DSH Go")
                            if (entry.risk != DshGoMarketRisk.LOW) append(" · ").append(dshGoRiskLabel(entry.risk))
                            if (entry.listing?.features?.isNotEmpty() == true) {
                                append(" · ").append(entry.listing!!.features.joinToString("/"))
                            }
                            entry.plugin.author?.let { append(" · ").append(it) }
                        }
                        EtaArrowPreference(
                            title = entry.title(),
                            summary = summary,
                            endActions = {
                                EtaTextButton(
                                    text = when {
                                        installing -> "处理中"
                                        ownerId == null -> "安装"
                                        installedVersion == entry.latest.version -> "已安装"
                                        else -> "更新"
                                    },
                                    enabled = !installing,
                                    onClick = { prepareInstall(entry) },
                                )
                            },
                            onClick = { selectedEntry = entry },
                        )
                    }
                }
            }
        }

        if (filtered.size > showCount) {
            item(key = "dshgo_market_more") {
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                    EtaTextButton(
                        text = "显示更多（剩余 ${filtered.size - showCount} 个）",
                        onClick = { showCount += 80 },
                    )
                }
            }
        }
    }

    selectedEntry?.let { entry ->
        DshGoMarketDetailDialog(
            entry = entry,
            installedVersion = installedVersions[
                io.github.mangi.eta.plugin.DshPackageCompat.pluginIdForPackageName(entry.name)
            ],
            installing = installing,
            onDismiss = { selectedEntry = null },
            onInstall = { prepareInstall(entry) },
            onOpenNativePanel = { pluginId, panelId, title ->
                selectedEntry = null
                nativePanel = Triple(pluginId, panelId, title)
            },
            onOpenClientUi = { pluginId ->
                selectedEntry = null
                clientPluginId = pluginId
            },
        )
    }

    clientPluginId?.let { pluginId ->
        EtaWindowDialog(
            show = true,
            title = "DSH 客户端插件界面",
            summary = "通用 Web 微容器（按需加载）",
            onDismissRequest = { clientPluginId = null },
        ) {
            DshGoClientPluginView(
                ownerId = "dshgo-market-ui",
                pluginId = pluginId,
                onOpenPanel = { targetPlugin, panelId ->
                    clientPluginId = null
                    nativePanel = Triple(targetPlugin, panelId, "插件面板")
                },
            )
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { clientPluginId = null },
                    onConfirm = { clientPluginId = null },
                )
            }
        }
    }

    nativePanel?.let { panel ->
        val (pluginId, panelId, title) = panel
        EtaWindowDialog(
            show = true,
            title = title,
            summary = "DSH Go 原生插件界面",
            onDismissRequest = { nativePanel = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
            ) {
                DshGoPanelView(
                    ownerId = "dshgo-market-ui",
                    pluginId = pluginId,
                    panelId = panelId,
                    onEffect = { effect ->
                        if (io.github.mangi.eta.plugin.DshGoMediaPlayer.handleEffect(context, "dshgo-market-ui", pluginId, effect)) return@DshGoPanelView
                        when (effect.optString("type")) {
                            "toast", "insert" -> Toast.makeText(
                                context,
                                effect.optString("text").take(120),
                                Toast.LENGTH_SHORT,
                            ).show()
                            "copy" -> {
                                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Eta 插件", effect.optString("text")))
                                Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
                            }
                            "link" -> {
                                val url = effect.optString("url")
                                if (url.startsWith("https://")) {
                                    runCatching {
                                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                                    }.onFailure { Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show() }
                                }
                            }
                        }
                    },
                )
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "关闭",
                    onCancel = { nativePanel = null },
                    onConfirm = { nativePanel = null },
                )
            }
        }
    }

    confirmInstall?.let { confirm ->
        val entry = confirm.entry
        val isUpdate = confirm.ownerId != null
        EtaWindowDialog(
            show = true,
            title = if (isUpdate) "确认更新 ${entry.title()}" else "确认安装 ${entry.title()}",
            summary = "${entry.name} ${entry.latest.version} · ${dshGoRiskLabel(entry.risk)}",
            onDismissRequest = { if (!installing) confirmInstall = null },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = buildString {
                        if (isUpdate) append("将替换已安装的 DSH 插件包。")
                        else append("将通过 Eta 的 DSH 包兼容层安装到可选侧车，启用后生效。")
                        if (entry.listing?.flags?.isNotEmpty() == true) {
                            append("\n风险标记：").append(entry.listing!!.flags.joinToString("、"))
                        }
                        entry.listing?.integrity?.let { append("\n完整性：").append(it.take(28)).append("…") }
                        append("\n来源：").append(entry.latest.source.label)
                    },
                )
                DialogActions(
                    confirmText = if (isUpdate) "确认更新" else "确认安装",
                    onCancel = { if (!installing) confirmInstall = null },
                    cancelEnabled = !installing,
                    confirmEnabled = !installing,
                    onConfirm = { runInstall(confirm) },
                )
            }
        }
    }

    if (tagDialog) {
        EtaWindowDialog(
            show = true,
            title = "按标签筛选",
            summary = "可多选，需同时匹配所有已选标签",
            onDismissRequest = { tagDialog = false },
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
            ) {
                EtaPreferenceGroup {
                    if (viewIndex == 1) {
                        EtaSwitchPreference(
                            title = "包含仅 Web 界面的插件",
                            summary = "关闭后隐藏主要依赖 Web UI 的社区条目",
                            checked = showWebOnly,
                            onCheckedChange = {
                                showWebOnly = it
                                showCount = 80
                            },
                        )
                    }
                    val available = (labels.map { it.id } + selectedTags).distinct()
                    if (available.isEmpty()) {
                        Text(text = "当前索引没有标签", modifier = Modifier.padding(16.dp))
                    }
                    available.take(48).forEach { id ->
                        val title = labels.firstOrNull { it.id == id }?.title?.resolve("zh") ?: id
                        EtaSwitchPreference(
                            title = title,
                            summary = id,
                            checked = id in selectedTags,
                            onCheckedChange = { checked ->
                                selectedTags = if (checked) selectedTags + id else selectedTags - id
                                showCount = 80
                            },
                        )
                    }
                }
            }
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                DialogActions(
                    confirmText = "完成",
                    onCancel = { tagDialog = false },
                    onConfirm = { tagDialog = false },
                )
            }
        }
    }
}

@Composable
private fun DshGoMarketDetailDialog(
    entry: DshGoMarketEntry,
    installedVersion: String?,
    installing: Boolean,
    onDismiss: () -> Unit,
    onInstall: () -> Unit,
    onOpenNativePanel: (String, String, String) -> Unit = { _, _, _ -> },
    onOpenClientUi: (String) -> Unit = {},
) {
    val alreadyInstalled = installedVersion == entry.latest.version
    var nativePanels by remember(entry.name, installedVersion) { mutableStateOf<List<Triple<String, String, String>>>(emptyList()) }
    var clientPlugin by remember(entry.name, installedVersion) { mutableStateOf<Pair<String, Boolean>?>(null) }
    LaunchedEffect(entry.name, installedVersion) {
        nativePanels = if (installedVersion == null) emptyList() else withContext(Dispatchers.IO) {
            runCatching {
                val root = DshGoNativeBridge.contributions("dshgo-market-ui")
                val plugins = root.optJSONArray("plugins") ?: return@runCatching emptyList()
                val found = mutableListOf<Triple<String, String, String>>()
                for (index in 0 until plugins.length()) {
                    val plugin = plugins.optJSONObject(index) ?: continue
                    val pkg = plugin.optString("pkg")
                    val pluginId = plugin.optString("pluginId")
                    if (pkg != entry.name && pluginId != entry.name && !pluginId.startsWith(entry.name + ".")) continue
                    if (clientPlugin == null) {
                        val info = runCatching { DshGoNativeBridge.client("dshgo-market-ui", pluginId) }.getOrNull()
                        if (info != null) clientPlugin = pluginId to info.optBoolean("hasClient", false)
                    }
                    val panels = plugin.optJSONObject("contributes")?.optJSONArray("panels") ?: continue
                    for (panelIndex in 0 until panels.length()) {
                        val panel = panels.optJSONObject(panelIndex) ?: continue
                        val panelId = panel.optString("id").takeIf { it.isNotBlank() } ?: continue
                        val rawTitle = panel.opt("title")
                        val title = when (rawTitle) {
                            is JSONObject -> rawTitle.optString("zh").ifBlank { rawTitle.optString("en") }.ifBlank {
                                rawTitle.keys().let { if (it.hasNext()) rawTitle.optString(it.next()) else panelId }
                            }
                            is String -> rawTitle.ifBlank { panelId }
                            else -> panelId
                        }
                        found.add(Triple(pluginId, panelId, title))
                    }
                }
                found
            }.getOrDefault(emptyList())
        }
    }
    EtaWindowDialog(
        show = true,
        title = entry.title(),
        summary = "${entry.name} · ${entry.latest.version}",
        onDismissRequest = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().heightIn(max = 440.dp)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text = entry.summary().ifBlank { "暂无简介" })
            Text(text = "包名：${entry.name}")
            Text(text = "最新版本：${entry.latest.version}")
            Text(text = "安装来源：${entry.latest.source.label}")
            entry.latest.enginesDsh?.let { Text(text = "DSH 版本范围：$it") }
            entry.category?.let { Text(text = "分类：${it.title.resolve("zh")}") }
            entry.plugin.author?.let { Text(text = "作者：$it") }
            if (dshGoVisibleLabels(entry).isNotEmpty()) {
                Text(text = "标签：${dshGoVisibleLabels(entry).joinToString("、")}")
            }
            entry.listing?.let { listing ->
                Text(text = "层级：${if (listing.tier == "official") "官方" else "社区"} · 风险：${dshGoRiskLabel(listing.risk)}")
                if (listing.features.isNotEmpty()) {
                    Text(text = "DSH Go 原生能力：${listing.features.joinToString("、")}")
                }
                if (listing.flags.isNotEmpty()) Text(text = "风险标记：${listing.flags.joinToString("、")}")
                if (listing.blockedVersions.isNotEmpty()) {
                    Text(text = "已撤回版本：${listing.blockedVersions.joinToString("、")}")
                }
                if (installedVersion != null && installedVersion != entry.latest.version) {
                    Text(text = "已安装版本：$installedVersion，可更新到 ${entry.latest.version}")
                }
            }
            if (installedVersion != null && installedVersion == entry.latest.version) {
                Text(text = "当前已安装此版本")
            }
            entry.plugin.homepage?.let { Text(text = "主页：$it") }
            if (installedVersion != null) {
                val client = clientPlugin
                if (client != null && client.second) {
                    Text(text = "Web 客户端界面（通用微容器）")
                    EtaTextButton(text = "打开客户端界面", onClick = { onOpenClientUi(client.first) })
                } else if (client == null) {
                    // 安装记录没有对应 DSH Go 宿主插件时，也允许尝试直接读取客户端入口。
                    EtaTextButton(text = "尝试打开客户端界面", onClick = { onOpenClientUi(entry.name) })
                }
            }
            if (nativePanels.isNotEmpty()) {
                Text(text = "原生界面（通用 DSH Go 协议）")
                nativePanels.forEach { (pluginId, panelId, title) ->
                    EtaTextButton(text = "打开 $title", onClick = { onOpenNativePanel(pluginId, panelId, title) })
                }
            }
        }
        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            DialogActions(
                confirmText = when {
                    installing -> "正在准备…"
                    alreadyInstalled -> "重新安装"
                    installedVersion != null -> "更新到 ${entry.latest.version}"
                    else -> "安装 ${entry.latest.version}"
                },
                onCancel = onDismiss,
                confirmEnabled = !installing,
                onConfirm = onInstall,
            )
        }
    }
}
