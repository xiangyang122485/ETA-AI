package io.github.mangi.eta.ui.screens.browser

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.BrowserPagePool
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 页签条：只在有两页以上时出现，单页时界面与原来完全一致。
 *
 * 代理页放在最前面且没有关闭键——它由对话生命周期管理；用户页可以逐个关掉。
 */
@Composable
internal fun BrowserTabStrip(
    pages: List<BrowserPagePool.Page>,
    activeKey: String,
    onSelect: (String) -> Unit,
    onClose: (String) -> Unit,
    onNewTab: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val untitled = stringResource(R.string.browser_new_tab)
    val agentBadge = stringResource(R.string.browser_tab_agent)
    Row(
        modifier = modifier.fillMaxWidth().height(44.dp).padding(start = 6.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            pages.forEach { page ->
                val session = remember(page.key) { BrowserSessionRegistry.get(page.key) }
                val snapshot by session.snapshots.collectAsState()
                BrowserTabChip(
                    label = snapshot.title.ifBlank { snapshot.host }.ifBlank { untitled },
                    badge = if (page.isAgentPage) agentBadge else null,
                    selected = page.key == activeKey,
                    closable = !page.isAgentPage,
                    onSelect = { onSelect(page.key) },
                    onClose = { onClose(page.key) },
                )
            }
        }
        IconButton(
            onClick = onNewTab,
            minWidth = 40.dp,
            minHeight = 40.dp,
            modifier = Modifier.semantics { contentDescription = untitled },
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MiuixTheme.colorScheme.onSurface,
            )
        }
    }
}

@Composable
private fun BrowserTabChip(
    label: String,
    badge: String?,
    selected: Boolean,
    closable: Boolean,
    onSelect: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val closeDescription = stringResource(R.string.browser_close_tab)
    Row(
        modifier = Modifier
            .padding(horizontal = 3.dp)
            .height(34.dp)
            .squircleSurface(
                color = if (selected) colors.surfaceContainerHigh else Color.Transparent,
                cornerRadius = 17.dp,
            )
            .clickable(onClick = onSelect)
            .padding(start = 12.dp, end = if (closable) 2.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (badge != null) {
            Text(
                text = badge,
                style = MiuixTheme.textStyles.footnote1,
                color = colors.primary,
                maxLines = 1,
            )
        }
        Text(
            text = label,
            style = MiuixTheme.textStyles.body2,
            color = if (selected) colors.onSurface else colors.onSurfaceVariantSummary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 150.dp),
        )
        if (closable) {
            IconButton(
                onClick = onClose,
                minWidth = 48.dp,
                minHeight = 48.dp,
                modifier = Modifier.semantics { contentDescription = closeDescription },
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}
