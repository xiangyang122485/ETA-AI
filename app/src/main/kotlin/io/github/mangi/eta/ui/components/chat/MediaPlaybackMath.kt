package io.github.mangi.eta.ui.components.chat

/** 音视频卡片共用的时间标签与进度拖动换算。 */
internal fun formatPlaybackTime(positionMs: Int, durationMs: Int): String {
    val safeDuration = durationMs.coerceAtLeast(0)
    val safePosition = if (safeDuration > 0) {
        positionMs.coerceIn(0, safeDuration)
    } else {
        positionMs.coerceAtLeast(0)
    }
    fun clock(ms: Int): String {
        val totalSeconds = ms / 1000
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }
    return "${clock(safePosition)} / ${clock(safeDuration)}"
}

internal fun seekFractionAt(positionX: Float, width: Int): Float =
    if (width <= 0) 0f else (positionX / width.toFloat()).coerceIn(0f, 1f)

internal fun seekTargetMs(fraction: Float, durationMs: Int): Int =
    (fraction.coerceIn(0f, 1f) * durationMs.coerceAtLeast(0)).toInt()

internal val VideoPlaybackSpeeds: List<Float> = listOf(1f, 1.5f, 2f)

internal fun nextVideoPlaybackSpeed(current: Float): Float {
    val index = VideoPlaybackSpeeds.indexOfFirst { kotlin.math.abs(it - current) < 0.01f }
    return VideoPlaybackSpeeds[(index + 1) % VideoPlaybackSpeeds.size]
}

internal fun formatVideoPlaybackSpeed(speed: Float): String = when {
    kotlin.math.abs(speed - 1f) < 0.01f -> "1x"
    kotlin.math.abs(speed - 1.5f) < 0.01f -> "1.5x"
    kotlin.math.abs(speed - 2f) < 0.01f -> "2x"
    else -> if (kotlin.math.abs(speed - speed.toInt()) < 0.01f) "${speed.toInt()}x" else "${speed}x"
}
