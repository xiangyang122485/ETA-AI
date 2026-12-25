package io.github.mangi.eta.ui.screens.multimodal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.data.repository.AudioGenSettingsRepository
import io.github.mangi.eta.data.repository.ImageGenSettingsRepository
import io.github.mangi.eta.data.repository.VideoGenSettingsRepository
import io.github.mangi.eta.ui.components.PageScaffold
import io.github.mangi.eta.ui.components.StatusSuccess
import io.github.mangi.eta.ui.screens.audiogen.AudioGenSettingsScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenSettingsScreen
import io.github.mangi.eta.ui.screens.imagegen.displayName
import io.github.mangi.eta.ui.screens.videogen.VideoGenSettingsScreen
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 多模态生成统一入口：图片、视频、音频共用一套设置页与工具开关。 */
@Composable
internal fun MultimodalSettingsScreen(
    onBack: () -> Unit,
    onOpenGallery: () -> Unit,
    initialTab: Int = 0,
) {
    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab.coerceIn(0, 2)) }
    val tabs = listOf(
        stringResource(R.string.multimodal_tab_image),
        stringResource(R.string.multimodal_tab_video),
        stringResource(R.string.multimodal_tab_audio),
    )
    val imageFlow = remember { ImageGenSettingsRepository.settingsFlow() }
    val videoFlow = remember { VideoGenSettingsRepository.settingsFlow() }
    val audioFlow = remember { AudioGenSettingsRepository.settingsFlow() }
    val imageSettings by imageFlow.collectAsState(initial = null)
    val videoSettings by videoFlow.collectAsState(initial = null)
    val audioSettings by audioFlow.collectAsState(initial = null)
    val states = listOf(imageSettings?.enabled, videoSettings?.enabled, audioSettings?.enabled)

    val imageBackend = imageSettings?.backend
    val imageProvider = if (imageBackend != null) imageBackend.displayName() else ""
    val details = listOf(
        listOf(imageProvider, imageSettings?.currentModel().orEmpty())
            .filter { it.isNotBlank() }.joinToString(" · "),
        listOf(
            videoSettings?.backend?.displayName.orEmpty(),
            videoSettings?.currentModel().orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" · "),
        listOf(
            audioSettings?.backend?.displayName.orEmpty(),
            audioSettings?.currentModel().orEmpty(),
        ).filter { it.isNotBlank() }.joinToString(" · "),
    )

    PageScaffold(
        title = stringResource(R.string.multimodal_settings_title),
        onBack = onBack,
        topBarBottomContent = { backdrop ->
            GlassSegmentedTabRow(
                tabs = tabs,
                selectedIndex = selectedTab,
                onSelect = { selectedTab = it },
                backdrop = backdrop ?: rememberLayerBackdrop(),
                surfaceAlpha = 0f,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 6.dp, bottom = 8.dp),
            )
        },
    ) { paddingValues, _, _ ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = paddingValues.calculateTopPadding()),
        ) {
            MultimodalCapabilityOverview(
                tabs = tabs,
                states = states,
                details = details,
                selectedTab = selectedTab,
                onSelectTab = { selectedTab = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .padding(top = 2.dp, bottom = 6.dp),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                when (selectedTab) {
                    0 -> ImageGenSettingsScreen(
                        onBack = onBack,
                        embedded = true,
                        onOpenGallery = onOpenGallery,
                    )
                    1 -> VideoGenSettingsScreen(onBack = onBack, embedded = true)
                    else -> AudioGenSettingsScreen(onBack = onBack, embedded = true)
                }
            }
        }
    }
}

/**
 * 统一页顶部的三模态能力总览：实时订阅各设置开关，无需进入子页即可看出哪些能力已启用，
 * 点按任一卡片直接切换到对应配置。
 */
@Composable
private fun MultimodalCapabilityOverview(
    tabs: List<String>,
    states: List<Boolean?>,
    details: List<String>,
    selectedTab: Int,
    onSelectTab: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEachIndexed { index, label ->
            val state = states.getOrNull(index)
            val selected = index == selectedTab
            val dotColor = when (state) {
                true -> StatusSuccess
                false -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.55f)
                null -> MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.35f)
            }
            val statusText = when (state) {
                true -> stringResource(R.string.status_enabled)
                false -> stringResource(R.string.status_disabled)
                null -> stringResource(R.string.multimodal_status_loading)
            }
            val shape = RoundedCornerShape(14.dp)
            val containerColor = if (selected) {
                MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
            } else {
                MiuixTheme.colorScheme.surfaceContainer
            }
            val borderColor = if (selected) {
                MiuixTheme.colorScheme.primary.copy(alpha = 0.28f)
            } else {
                MiuixTheme.colorScheme.outline.copy(alpha = 0.16f)
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(containerColor)
                    .border(0.6.dp, borderColor, shape)
                    .clickable { onSelectTab(index) }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(dotColor),
                    )
                    Text(
                        text = label,
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                }
                Text(
                    text = statusText,
                    style = MiuixTheme.textStyles.footnote2,
                    color = if (state == true) StatusSuccess else MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
                Text(
                    text = details.getOrNull(index)?.takeIf { it.isNotBlank() } ?: "—",
                    style = MiuixTheme.textStyles.footnote2.copy(fontSize = 10.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.82f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
