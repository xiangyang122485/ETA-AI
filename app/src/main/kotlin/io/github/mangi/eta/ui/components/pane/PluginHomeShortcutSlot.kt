package io.github.mangi.eta.ui.components.pane

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.ChevronForward
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * Static host-rendered entry for an Agent Home plugin shortcut.
 * External packages supply data only: never Compose content, links, actions, or message data.
 */
data class PluginHomeShortcut(
    val ownerId: String,
    val ownerGeneration: Long,
    val pageId: String,
    val id: String,
    val title: String,
    val summary: String? = null,
)

internal fun activePluginHomeShortcuts(
    shortcuts: List<PluginHomeShortcut>,
    isOwnerGenerationCurrent: (ownerId: String, generation: Long) -> Boolean,
): List<PluginHomeShortcut> {
    val seenIds = mutableSetOf<String>()
    return shortcuts.filter { shortcut ->
        shortcut.ownerId.matches(PLUGIN_SHORTCUT_ID) &&
            shortcut.pageId.matches(PLUGIN_SHORTCUT_ID) &&
            shortcut.id.matches(PLUGIN_SHORTCUT_ID) &&
            shortcut.ownerGeneration > 0 &&
            shortcut.title.isNotBlank() && shortcut.title.length <= MAX_PLUGIN_SHORTCUT_TEXT &&
            (shortcut.summary == null || shortcut.summary.length <= MAX_PLUGIN_SHORTCUT_TEXT) &&
            isOwnerGenerationCurrent(shortcut.ownerId, shortcut.ownerGeneration) &&
            seenIds.add("${shortcut.ownerId}:${shortcut.id}")
    }
}

/** Host-only Agent Home consumer. Route opening must revalidate owner/generation at dispatch time. */
@Composable
internal fun PluginHomeShortcutSlot(
    shortcuts: List<PluginHomeShortcut>,
    isOwnerGenerationCurrent: (ownerId: String, generation: Long) -> Boolean,
    onOpenPage: (ownerId: String, pageId: String, generation: Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activeShortcuts = activePluginHomeShortcuts(shortcuts, isOwnerGenerationCurrent)
    if (activeShortcuts.isEmpty()) return

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ConversationPanelMetrics.PaneHorizontalPadding),
        colors = CardDefaults.defaultColors(color = conversationPaneCardColor()),
    ) {
        activeShortcuts.forEachIndexed { index, shortcut ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(role = Role.Button) {
                        if (isOwnerGenerationCurrent(shortcut.ownerId, shortcut.ownerGeneration)) {
                            onOpenPage(shortcut.ownerId, shortcut.pageId, shortcut.ownerGeneration)
                        }
                    }
                    .padding(horizontal = ConversationPanelMetrics.WorkbenchRowHorizontalPadding, vertical = 11.dp),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
            ) {
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = shortcut.title,
                        style = MiuixTheme.textStyles.body1.copy(fontSize = 15.sp),
                        color = MiuixTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    shortcut.summary?.takeIf(String::isNotBlank)?.let { summary ->
                        Text(
                            text = summary,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                androidx.compose.foundation.layout.Spacer(Modifier.width(8.dp))
                top.yukonga.miuix.kmp.basic.Icon(
                    imageVector = MiuixIcons.Glass.ChevronForward,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onSurfaceVariantActions,
                )
            }
            if (index < activeShortcuts.lastIndex) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = ConversationPanelMetrics.WorkbenchRowHorizontalPadding),
                    thickness = 0.5.dp,
                    color = MiuixTheme.colorScheme.dividerLine.copy(alpha = 0.45f),
                )
            }
        }
    }
}

private val PLUGIN_SHORTCUT_ID = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")
private const val MAX_PLUGIN_SHORTCUT_TEXT = 120
