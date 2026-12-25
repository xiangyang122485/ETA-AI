package io.github.mangi.eta.ui.components.chat

import org.junit.Assert.assertEquals
import org.junit.Test

class VideoPlaybackTimeTest {
    @Test
    fun formatsMinutesAndSecondsWithPadding() {
        assertEquals("0:05 / 0:30", formatVideoPlaybackTime(5_200, 30_000))
        assertEquals("1:05 / 2:03", formatVideoPlaybackTime(65_000, 123_000))
    }

    @Test
    fun clampsPositionIntoTrackBounds() {
        assertEquals("0:30 / 0:30", formatVideoPlaybackTime(99_000, 30_000))
        assertEquals("0:00 / 0:30", formatVideoPlaybackTime(-500, 30_000))
    }

    @Test
    fun unknownDurationStillRendersSafeClock() {
        assertEquals("0:00 / 0:00", formatVideoPlaybackTime(0, 0))
        assertEquals("0:03 / 0:00", formatVideoPlaybackTime(3_500, -1))
    }

    @Test
    fun seekFractionIsClampedAndHandlesZeroWidth() {
        assertEquals(0f, videoSeekFraction(10f, 0))
        assertEquals(0f, videoSeekFraction(-20f, 200))
        assertEquals(0.5f, videoSeekFraction(100f, 200))
        assertEquals(1f, videoSeekFraction(260f, 200))
    }

    @Test
    fun seekTargetMapsFractionToMillis() {
        assertEquals(0, videoSeekTargetMs(0f, 30_000))
        assertEquals(15_000, videoSeekTargetMs(0.5f, 30_000))
        assertEquals(30_000, videoSeekTargetMs(1.2f, 30_000))
        assertEquals(0, videoSeekTargetMs(0.7f, 0))
    }
}
