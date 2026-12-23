package io.github.mangi.eta.ui.components.pane

import androidx.compose.ui.util.fastCoerceIn
internal data class ConversationPaneMotion(
    val progress: Float,
    val foregroundOffset: Float,
    val leftPanelOffset: Float,
    val rightPanelOffset: Float,
)

internal fun conversationPaneMotion(
    offset: Float,
    paneWidth: Float,
    containerWidth: Float = paneWidth,
): ConversationPaneMotion {
    val width = paneWidth.takeIf { it.isFinite() && it > 0f } ?: 0f
    val container = containerWidth.takeIf { it.isFinite() && it > 0f } ?: 0f
    val displacement = if (offset.isFinite()) offset.fastCoerceIn(-width, width) else 0f
    return ConversationPaneMotion(
        progress = if (width > 0f) kotlin.math.abs(displacement) / width else 0f,
        foregroundOffset = displacement,
        leftPanelOffset = displacement - width,
        rightPanelOffset = displacement + container,
    )
}
