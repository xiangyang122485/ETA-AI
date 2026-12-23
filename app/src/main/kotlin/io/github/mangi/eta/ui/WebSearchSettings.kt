package io.github.mangi.eta.ui

import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.components.LinkBrowserPref
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SettingsGroupCard
import io.github.mangi.eta.ui.screens.tools.rememberWebToolsSettingsStore
import io.github.mangi.eta.ui.screens.tools.webToolsSettingsItems
import top.yukonga.miuix.kmp.basic.SmallTitle

/**
 * 联网与搜索：点开链接落到哪儿，以及网页搜索、读取走哪条通道。
 *
 * 链接落点与网页工具配置都只由 App 自己裁决，读写都在本地配置里，不依赖 LSPosed 是否连接。
 * 网页工具配置直接并在本页——它原本另占一个「网页搜索与读取」入口，点进来还是同一套东西。
 */
@Composable
internal fun WebSearchSettingsScreen(onBack: () -> Unit) {
    val agentPrefs = remember { Prefs.localAgentPreferences() }
    val webToolsStore = rememberWebToolsSettingsStore()

    ScaffoldPage(
        title = stringResource(R.string.web_search_settings_title),
        onBack = onBack,
        modifier = Modifier.imePadding(),
    ) {
        item(key = "web_search_link") {
            SmallTitle(stringResource(R.string.web_search_group_link))
            SettingsGroupCard {
                LinkBrowserPref(prefs = agentPrefs)
            }
        }
        webToolsSettingsItems(webToolsStore)
    }
}
