package io.github.mangi.eta.ui.screens.mcp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.CatalogBrandTile
import io.github.mangi.eta.ui.components.CatalogChip
import io.github.mangi.eta.ui.components.CatalogListRow
import io.github.mangi.eta.ui.components.CatalogRowAccessory
import io.github.mangi.eta.ui.components.PreferenceGroupItem
import io.github.mangi.eta.ui.components.ScaffoldPage
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 连接器目录：一屏列出可接的服务，点右侧 `+` 按该服务的凭证形态进入登录或填表。
 *
 * 这一页只负责挑选；真正的连接动作留在 MCP 设置页，复用同一套发现与保存逻辑，
 * 避免两处对"什么算连接成功"给出不同答案。
 *
 * 逐行懒加载而不是整段 Column：条目接近百条时，一次排布的滚动内容过高，
 * 底部那些行的点击命中会失效（顶部正常、底部无涟漪无回调），而且首屏要为全部行做渐变与文字测量。
 */
@Composable
internal fun McpConnectorCatalogPage(
    connectedEndpoints: Set<String>,
    onPick: (McpConnectorEntry) -> Unit,
    onBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var category by remember { mutableStateOf<McpConnectorCategory?>(null) }
    var domesticOnly by remember { mutableStateOf(false) }

    val rows = McpConnectorCatalog.ALL.map { entry ->
        CatalogRowData(
            entry = entry,
            name = entry.nameRes?.let { stringResource(it) } ?: entry.name,
            description = entry.descriptionRes?.let { stringResource(it) } ?: entry.description,
        )
    }
    val needle = query.trim()
    val matched = rows.filter { row ->
        (category == null || row.entry.category == category) &&
            (!domesticOnly || row.entry.domestic) &&
            (needle.isEmpty() ||
                row.name.contains(needle, ignoreCase = true) ||
                row.description.contains(needle, ignoreCase = true) ||
                row.entry.id.contains(needle, ignoreCase = true))
    }
    // 不过滤时国内服务排在最前；sortedByDescending 是稳定排序，组内次序不变。
    val filtered = if (category == null && !domesticOnly) {
        matched.sortedByDescending { it.entry.domestic }
    } else {
        matched
    }
    val groupTitle = if (domesticOnly) {
        stringResource(R.string.mcp_catalog_category_china)
    } else {
        stringResource(category?.labelRes ?: R.string.mcp_catalog_all)
    }

    val header: @Composable () -> Unit = {
        Column(
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        ) {
            TextField(
                value = query,
                onValueChange = { query = it },
                label = stringResource(R.string.mcp_catalog_search),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            ) {
                CatalogChip(
                    label = stringResource(R.string.mcp_catalog_all),
                    selected = category == null && !domesticOnly,
                    onClick = {
                        category = null
                        domesticOnly = false
                    },
                )
                CatalogChip(
                    label = stringResource(R.string.mcp_catalog_category_china),
                    selected = domesticOnly,
                    onClick = {
                        category = null
                        domesticOnly = !domesticOnly
                    },
                )
                McpConnectorCategory.entries.forEach { item ->
                    CatalogChip(
                        label = stringResource(item.labelRes),
                        selected = category == item,
                        onClick = {
                            domesticOnly = false
                            category = if (category == item) null else item
                        },
                    )
                }
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.mcp_catalog_title),
        onBack = onBack,
    ) {
        item(key = "header") { header() }
        if (filtered.isEmpty()) {
            item(key = "empty") {
                Text(
                    text = stringResource(R.string.mcp_catalog_empty),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(24.dp),
                )
            }
        } else {
            item(key = "group-title") {
                Text(
                    text = groupTitle,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(start = 28.dp, top = 14.dp, bottom = 6.dp),
                )
            }
            itemsIndexed(
                items = filtered,
                key = { _, data -> data.entry.id },
            ) { index, data ->
                PreferenceGroupItem(
                    isFirst = index == 0,
                    isLast = index == filtered.lastIndex,
                ) {
                    ConnectorRow(
                        data = data,
                        connected = McpConnectorCatalog.isConnected(data.entry, connectedEndpoints),
                        onClick = { onPick(data.entry) },
                    )
                }
            }
        }
    }
}

private data class CatalogRowData(
    val entry: McpConnectorEntry,
    val name: String,
    val description: String,
)

@Composable
private fun ConnectorRow(data: CatalogRowData, connected: Boolean, onClick: () -> Unit) {
    CatalogListRow(
        title = data.name,
        subtitle = data.description,
        trailing = stringResource(McpConnectorCatalog.authLabel(data.entry.auth)),
        accessory = if (connected) CatalogRowAccessory.CHECK else CatalogRowAccessory.ADD,
        startAction = { CatalogBrandTile(data.entry.monogram, Color(data.entry.color)) },
        onClick = onClick,
    )
}
