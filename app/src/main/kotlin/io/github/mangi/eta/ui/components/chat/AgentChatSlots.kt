package io.github.mangi.eta.ui.components.chat

import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlots
import io.github.mangi.eta.kernel.EtaUiTextStyle
import io.github.mangi.eta.kernel.EtaUiTone
import io.github.mangi.eta.plugin.ChatSlotContribution
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.squircle.squircleSurface
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 渲染某个聊天展示位上的插件贡献。
 *
 * 插件只提供声明式节点；这里统一映射成 Miuix 原生组件，动作只把 actionId 交回宿主。
 */
@Composable
internal fun AgentChatSlotHost(
    slotId: String,
    entries: List<Pair<String, ChatSlotContribution>>,
    onAction: (String) -> Unit,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = true,
) {
    val visible = remember(entries, slotId) {
        entries.filter { it.second.slotId == slotId && it.second.nodes.isNotEmpty() }
            .sortedWith(compareByDescending<Pair<String, ChatSlotContribution>> { it.second.priority })
    }
    if (visible.isEmpty()) return
    Column(
        modifier = if (fillWidth) modifier.fillMaxWidth() else modifier,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        visible.forEach { (ownerId, contribution) ->
            key(ownerId, contribution.id) {
                Box(
                    modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                        .squircleSurface(
                            color = MiuixTheme.colorScheme.surfaceContainer,
                            cornerRadius = 18.dp,
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        contribution.nodes.forEach { node ->
                            EtaSlotNode(node = node, onAction = onAction, fillWidth = fillWidth)
                        }
                    }
                }
            }
        }
    }
}

/** 消息级槽位按消息 id 与角色过滤；未指定角色时默认只挂到助手消息。 */
internal fun ChatSlotContribution.matchesMessageSlot(messageId: String, role: String): Boolean {
    if (slotId != EtaUiSlots.CHAT_MESSAGE_FOOTER.id && slotId != EtaUiSlots.CHAT_MESSAGE_OVERLAY.id) return false
    if (this.messageId != null && this.messageId != messageId) return false
    val target = messageRole ?: "assistant"
    return target == "any" || target == role
}

@Composable
private fun EtaSlotNode(node: EtaUiNode, onAction: (String) -> Unit, fillWidth: Boolean = true) {
    when (node) {
        is EtaUiNode.Row -> Row(
            modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            horizontalArrangement = Arrangement.spacedBy(node.gapDp.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            node.children.forEach { child -> EtaSlotNode(child, onAction, fillWidth) }
        }

        is EtaUiNode.Column -> Column(
            modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            verticalArrangement = Arrangement.spacedBy(node.gapDp.dp),
        ) {
            node.children.forEach { child -> EtaSlotNode(child, onAction, fillWidth) }
        }

        is EtaUiNode.Text -> Text(
            text = node.text,
            style = slotTextStyle(node.style),
            color = MiuixTheme.colorScheme.onSurface,
            maxLines = node.maxLines,
            overflow = TextOverflow.Ellipsis,
        )

        is EtaUiNode.Badge -> Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(slotToneColor(node.tone).copy(alpha = 0.14f))
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text(
                text = node.text,
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp, lineHeight = 14.sp),
                color = slotToneColor(node.tone),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        is EtaUiNode.Button -> Box(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(slotToneColor(node.tone))
                .clickable(role = Role.Button) { onAction(node.actionId) }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(
                text = node.label,
                style = MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium),
                color = MiuixTheme.colorScheme.onPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        is EtaUiNode.Icon -> Icon(
            imageVector = slotIcon(node.name),
            contentDescription = node.contentDescription,
            modifier = Modifier.size(18.dp),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )

        is EtaUiNode.Spacer -> Spacer(modifier = Modifier.height(node.heightDp.dp))

        is EtaUiNode.Image -> EtaSlotImage(node, fillWidth)

        is EtaUiNode.WebViewIsland -> EtaSlotWebViewIsland(node, fillWidth)
    }
}

@Composable
private fun EtaSlotImage(node: EtaUiNode.Image, fillWidth: Boolean = true) {
    val bitmap = rememberChatImageBitmap(node.url, maxDimensionPx = 1024)
    val shape = RoundedCornerShape(node.cornerRadiusDp.dp)
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = node.contentDescription,
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(160.dp))
                .height(node.heightDp.dp)
                .clip(shape),
            contentScale = ContentScale.Crop,
        )
    } else {
        Box(
            modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(160.dp))
                .height(node.heightDp.dp)
                .clip(shape)
                .background(MiuixTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = node.contentDescription.orEmpty(),
                style = MiuixTheme.textStyles.footnote2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun EtaSlotWebViewIsland(node: EtaUiNode.WebViewIsland, fillWidth: Boolean = true) {
    val context = LocalContext.current
    val webView = remember(node.url) {
        WebView(context).apply {
            settings.javaScriptEnabled = false
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            webViewClient = WebViewClient()
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            loadUrl(node.url)
        }
    }
    DisposableEffect(webView) {
        onDispose {
            runCatching {
                webView.stopLoading()
                webView.destroy()
            }
        }
    }
    AndroidView(
        factory = { webView },
        modifier = (if (fillWidth) Modifier.fillMaxWidth() else Modifier.width(220.dp))
            .height(node.heightDp.dp)
            .clip(RoundedCornerShape(12.dp)),
    )
}

@Composable
private fun slotTextStyle(style: EtaUiTextStyle): androidx.compose.ui.text.TextStyle = when (style) {
    EtaUiTextStyle.TITLE -> MiuixTheme.textStyles.title4
    EtaUiTextStyle.BODY -> MiuixTheme.textStyles.body2
    EtaUiTextStyle.CAPTION -> MiuixTheme.textStyles.footnote1
    EtaUiTextStyle.LABEL -> MiuixTheme.textStyles.footnote1.copy(fontWeight = FontWeight.Medium)
}

@Composable
private fun slotToneColor(tone: EtaUiTone): Color = when (tone) {
    EtaUiTone.NEUTRAL -> MiuixTheme.colorScheme.onSurfaceVariantSummary
    EtaUiTone.ACCENT -> MiuixTheme.colorScheme.primary
    EtaUiTone.SUCCESS -> Color(0xFF2E9D5B)
    EtaUiTone.WARNING -> Color(0xFFD9822B)
    EtaUiTone.DANGER -> MiuixTheme.colorScheme.error
}

private fun slotIcon(name: String): ImageVector = when (name) {
    "sparkles", "auto_awesome" -> Icons.Rounded.AutoAwesome
    "check", "check_circle" -> Icons.Rounded.CheckCircle
    "close" -> Icons.Rounded.Close
    "info" -> Icons.Rounded.Info
    "lock" -> Icons.Rounded.Lock
    "play" -> Icons.Rounded.PlayArrow
    "settings", "tune" -> Icons.Rounded.Settings
    "warning" -> Icons.Rounded.Warning
    else -> Icons.Rounded.Extension
}
