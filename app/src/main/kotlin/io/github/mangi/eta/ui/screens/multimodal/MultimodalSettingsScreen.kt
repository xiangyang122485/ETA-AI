package io.github.mangi.eta.ui.screens.multimodal

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.PageScaffold
import io.github.mangi.eta.ui.screens.audiogen.AudioGenSettingsScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenSettingsScreen
import io.github.mangi.eta.ui.screens.videogen.VideoGenSettingsScreen
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow

/** 多模态生成统一入口：图片、视频、音频共用一套设置页与工具开关，保持页面克制、干净。 */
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
                    2 -> AudioGenSettingsScreen(onBack = onBack, embedded = true)
                }
            }
        }
    }
}
