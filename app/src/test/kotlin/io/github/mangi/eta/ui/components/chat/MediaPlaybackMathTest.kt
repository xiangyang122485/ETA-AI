package io.github.mangi.eta.ui.components.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaPlaybackMathTest {
    @Test
    fun formatsMinutesAndSecondsWithPadding() {
        assertEquals("0:05 / 0:30", formatPlaybackTime(5_200, 30_000))
        assertEquals("1:05 / 2:03", formatPlaybackTime(65_000, 123_000))
    }

    @Test
    fun clampsPositionIntoTrackBounds() {
        assertEquals("0:30 / 0:30", formatPlaybackTime(99_000, 30_000))
        assertEquals("0:00 / 0:30", formatPlaybackTime(-500, 30_000))
    }

    @Test
    fun unknownDurationStillRendersSafeClock() {
        assertEquals("0:00 / 0:00", formatPlaybackTime(0, 0))
        assertEquals("0:03 / 0:00", formatPlaybackTime(3_500, -1))
    }

    @Test
    fun seekFractionIsClampedAndHandlesZeroWidth() {
        assertEquals(0f, seekFractionAt(10f, 0))
        assertEquals(0f, seekFractionAt(-20f, 200))
        assertEquals(0.5f, seekFractionAt(100f, 200))
        assertEquals(1f, seekFractionAt(260f, 200))
    }

    @Test
    fun seekTargetMapsFractionToMillis() {
        assertEquals(0, seekTargetMs(0f, 30_000))
        assertEquals(15_000, seekTargetMs(0.5f, 30_000))
        assertEquals(30_000, seekTargetMs(1.2f, 30_000))
        assertEquals(0, seekTargetMs(0.7f, 0))
    }

    @Test
    fun playbackSpeedCyclesThroughSupportedRates() {
        assertEquals(1.5f, nextVideoPlaybackSpeed(1f))
        assertEquals(2f, nextVideoPlaybackSpeed(1.5f))
        assertEquals(1f, nextVideoPlaybackSpeed(2f))
        assertEquals(1f, nextVideoPlaybackSpeed(0.75f))
    }

    @Test
    fun formatsPlaybackSpeedForControlLabel() {
        assertEquals("1x", formatVideoPlaybackSpeed(1f))
        assertEquals("1.5x", formatVideoPlaybackSpeed(1.5001f))
        assertEquals("2x", formatVideoPlaybackSpeed(2f))
        assertEquals("3x", formatVideoPlaybackSpeed(3f))
    }
}
