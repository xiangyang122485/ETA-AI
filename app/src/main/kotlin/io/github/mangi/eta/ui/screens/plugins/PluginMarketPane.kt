package io.github.mangi.eta.ui.screens.plugins

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import io.github.mangi.eta.ui.components.SettingsTextField
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Surface
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private val CardAccentColors = listOf(
    Color(0xFFDCE8FF),
    Color(0xFFE7E0F5),
    Color(0xFFFCE4E4),
    Color(0xFFE1F1E6),
    Color(0xFFFCEFD9),
)

private fun riskLabel(risk: DshGoMarketRisk): String = when (risk) {
    DshGoMarketRisk.LOW -> "低风险"
    DshGoMarketRisk.MEDIUM -> "中风险"
    DshGoMarketRisk.HIGH -> "高风险"
}

/**
 * 插件市场页签：直接复用 DSH Go 索引与包转换安装链路，界面按参考图做成来源行 + 搜索 +
 * 分类胶囊 + 大卡片安装按钮，不把高级筛选堆到首屏。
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

    var reloadToken by remember { mutableStateOf(0) }
    var installedToken by remember { mutableStateOf(0) }
    var catalog by remember { mutableStateOf<DshGoMarketCatalog?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var categoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var installingId by remember { mutableStateOf<String?>(null) }
    var installedVersions by remember { mutableStateOf(EtaKernel.installedEtapManifests().associate { it.id to it.version }) }
    var showCount by remember { mutableStateOf(80) }

    LaunchedEffect(reloadToken) {
        loading = true
        loadError = null
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val official = runCatching { client.loadOfficial(refresh = reloadToken > 0) }.getOrNull()
                val community = runCatching {
                    client.loadCommunity(DshGoCommunitySource.DSH_MARKET_PRO, refresh = reloadToken > 0)
                }.getOrNull()
                when {
                    official != null && community != null -> DshGoMarketParser.mergeCommunityWithOfficial(community, official)
                    community != null -> community
                    official != null -> official
                    else -> error("市场加载失败，请检查网络后重试")
                }
            }
        }
        loading = false
        result.onSuccess { catalog = it }
            .onFailure { loadError = it.message ?: it.javaClass.simpleName }
    }

    LaunchedEffect(installedToken) {
        installedVersions = EtaKernel.installedEtapManifests().associate { it.id to it.version }
    }

    val filter = DshGoMarketFilter(
        query = query,
        category = categoryId,
        scope = DshGoMarketScope.ALL,
        showWebOnly = true,
    )
    val filtered = remember(catalog, filter) {
        catalog?.let { DshGoMarketParser.filter(it, filter) }.orEmpty()
    }
    val categories = remember(catalog) {
        catalog?.categoriesFor(filtered.ifEmpty { catalog?.entries.orEmpty() }).orEmpty()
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

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "market_source") {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { onOpenSettings() },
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
                            text = "DSH Go 市场",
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
                MarketCategoryChip("全部分类", categoryId == null) { categoryId = null; showCount = 80 }
                categories.forEach { category ->
                    val label = category.title.resolve("zh").ifBlank { category.id }
                    MarketCategoryChip(label, categoryId == category.id) {
                        categoryId = if (categoryId == category.id) null else category.id
                        showCount = 80
                    }
                }
            }
        }

        if (loading && catalog == null) {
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

        val visible = filtered.take(showCount)
        items(visible, key = { it.name }) { entry ->
            val pluginId = io.github.mangi.eta.plugin.DshPackageCompat.pluginIdForPackageName(entry.name)
            val installedVersion = installedVersions[pluginId]
            val busy = installingId != null
            val sameVersion = installedVersion == entry.latest.version
            MarketPluginCard(
                entry = entry,
                installedVersion = installedVersion,
                installing = installingId == entry.name,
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

        if (filtered.size > showCount) {
            item(key = "market_more") {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MiuixTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).clickable { showCount += 80 },
                    ) {
                        Text(
                            text = "显示更多（剩余 ${filtered.size - showCount} 个）",
                            modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                            style = MiuixTheme.textStyles.button,
                            color = MiuixTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                }
            }
        }
        if (!loading && loadError == null && catalog != null && visible.isEmpty()) {
            item(key = "market_empty") {
                Box(modifier = Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "没有找到匹配的插件",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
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
private fun MarketPluginCard(
    entry: DshGoMarketEntry,
    installedVersion: String?,
    installing: Boolean,
    buttonText: String,
    buttonEnabled: Boolean,
    onInstall: () -> Unit,
) {
    val title = entry.title()
    val summary = entry.summary().ifBlank { entry.name }
    val category = entry.category?.title?.resolve("zh").orEmpty().ifBlank { "扩展" }
    val accent = CardAccentColors[(entry.name.hashCode() and Int.MAX_VALUE) % CardAccentColors.size]
    val meta = buildString {
        append(entry.latest.version)
        append(" · ").append(category)
        if (entry.risk != DshGoMarketRisk.LOW) append(" · ").append(riskLabel(entry.risk))
    }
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
