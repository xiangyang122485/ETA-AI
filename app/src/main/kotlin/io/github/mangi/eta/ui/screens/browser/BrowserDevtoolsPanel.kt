package io.github.mangi.eta.ui.screens.browser

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.BrowserConsoleLog
import io.github.mangi.eta.agent.browser.BrowserSessionSnapshot
import io.github.mangi.eta.ui.components.EtaTextButton
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 人类侧的开发者工具：控制台、失败资源、页面状态。
 *
 * 这是给用户看的 F12，不是代理的入口——控制台内容不进任何工具回包；
 * 用户在这里执行表达式用的是自己的页面和登录态，和桌面浏览器按 F12 是一回事。
 */
@Composable
internal fun BrowserDevtoolsPanel(
    snapshot: BrowserSessionSnapshot,
    console: List<BrowserConsoleLog.Entry>,
    networkFailures: List<String>,
    onRun: (String) -> Unit,
    onClear: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(DevtoolsTab.Console) }
    BackHandler { onClose() }
    Card(
        modifier = modifier
            .fillMaxSize()
            // 面板盖住网页时，空白处也不该把手指漏给下面的 WebView。
            .pointerInput(Unit) { detectTapGestures { } },
    ) {
        Column(modifier = Modifier.fillMaxSize().imePadding()) {
            DevtoolsHeader(tab = tab, onClear = onClear, onClose = onClose)
            DevtoolsTabs(selected = tab, onSelect = { tab = it })
            when (tab) {
                DevtoolsTab.Console -> ConsoleTab(
                    entries = console,
                    onRun = onRun,
                    modifier = Modifier.weight(1f),
                )
                DevtoolsTab.Network -> NetworkTab(
                    failures = networkFailures,
                    modifier = Modifier.weight(1f),
                )
                DevtoolsTab.Page -> PageTab(
                    snapshot = snapshot,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private enum class DevtoolsTab { Console, Network, Page }

@Composable
private fun DevtoolsHeader(tab: DevtoolsTab, onClear: () -> Unit, onClose: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.browser_devtools_title),
            style = MiuixTheme.textStyles.title2,
            modifier = Modifier.weight(1f),
        )
        if (tab == DevtoolsTab.Console) {
            EtaTextButton(
                text = stringResource(R.string.browser_devtools_clear),
                onClick = onClear,
            )
        }
        IconButton(onClick = onClose) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.browser_devtools_close),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun DevtoolsTabs(selected: DevtoolsTab, onSelect: (DevtoolsTab) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        DevtoolsTab.entries.forEach { tab ->
            val label = stringResource(
                when (tab) {
                    DevtoolsTab.Console -> R.string.browser_devtools_tab_console
                    DevtoolsTab.Network -> R.string.browser_devtools_tab_network
                    DevtoolsTab.Page -> R.string.browser_devtools_tab_page
                },
            )
            EtaTextButton(
                text = label,
                onClick = { onSelect(tab) },
                colors = if (tab == selected) {
                    ButtonDefaults.textButtonColorsPrimary()
                } else {
                    ButtonDefaults.textButtonColors()
                },
            )
        }
    }
}

@Composable
private fun ConsoleTab(
    entries: List<BrowserConsoleLog.Entry>,
    onRun: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var draft by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(entries.size) {
        if (entries.isNotEmpty()) listState.scrollToItem(entries.lastIndex)
    }
    Column(modifier = modifier.fillMaxWidth()) {
        if (entries.isEmpty()) {
            Text(
                text = stringResource(R.string.browser_devtools_console_empty),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    horizontal = 16.dp,
                    vertical = 8.dp,
                ),
            ) {
                items(entries.size) { index ->
                    ConsoleEntryRow(entries[index])
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextField(
                value = draft,
                onValueChange = { draft = it },
                label = stringResource(R.string.browser_devtools_console_hint),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            EtaTextButton(
                text = stringResource(R.string.browser_devtools_run),
                onClick = {
                    if (draft.isNotBlank()) {
                        onRun(draft)
                        draft = ""
                    }
                },
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

@Composable
private fun ConsoleEntryRow(entry: BrowserConsoleLog.Entry) {
    val colors = MiuixTheme.colorScheme
    val hintColor = colors.onSurfaceVariantSummary
    val bodyColor = when (entry.level) {
        "error" -> colors.error
        "warning" -> colors.onSurface
        "input" -> colors.primary
        else -> colors.onSurface
    }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        val mono = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace)
        when (entry.level) {
            "navigation" -> Text(
                text = "── ${entry.message}",
                style = mono,
                color = hintColor,
            )
            "input" -> Text(
                text = "> ${entry.message}",
                style = mono,
                color = bodyColor,
            )
            else -> Text(
                text = entry.message,
                style = mono,
                color = bodyColor,
            )
        }
        if (entry.source.isNotBlank()) {
            Text(
                text = "${entry.source}:${entry.line}",
                style = MiuixTheme.textStyles.footnote1,
                color = hintColor,
            )
        }
    }
}

@Composable
private fun NetworkTab(failures: List<String>, modifier: Modifier = Modifier) {
    if (failures.isEmpty()) {
        Text(
            text = stringResource(R.string.browser_devtools_network_empty),
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        )
        return
    }
    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            horizontal = 16.dp,
            vertical = 8.dp,
        ),
    ) {
        items(failures.size) { index ->
            Text(
                text = failures[index],
                style = MiuixTheme.textStyles.footnote1.copy(fontFamily = FontFamily.Monospace),
                color = MiuixTheme.colorScheme.error,
                modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
            )
        }
    }
}

@Composable
private fun PageTab(snapshot: BrowserSessionSnapshot, modifier: Modifier = Modifier) {
    val yes = stringResource(R.string.browser_devtools_yes)
    val no = stringResource(R.string.browser_devtools_no)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        PageRow(stringResource(R.string.browser_devtools_page_url), snapshot.displayUrl.ifBlank { snapshot.url })
        PageRow(stringResource(R.string.browser_devtools_page_title), snapshot.title.ifBlank { "—" })
        PageRow(
            stringResource(R.string.browser_devtools_page_progress),
            "${snapshot.progress}%",
        )
        PageRow(
            stringResource(R.string.browser_devtools_page_visible),
            if (snapshot.isPageVisible) yes else no,
        )
        PageRow(
            stringResource(R.string.browser_devtools_page_back),
            if (snapshot.canGoBack) yes else no,
        )
        PageRow(
            stringResource(R.string.browser_devtools_page_forward),
            if (snapshot.canGoForward) yes else no,
        )
        snapshot.error?.takeIf { it.isNotBlank() }?.let {
            PageRow(stringResource(R.string.browser_devtools_page_error), it)
        }
    }
}

@Composable
private fun PageRow(label: String, value: String) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = value,
            style = MiuixTheme.textStyles.body2,
            color = MiuixTheme.colorScheme.onSurface,
        )
    }
}
