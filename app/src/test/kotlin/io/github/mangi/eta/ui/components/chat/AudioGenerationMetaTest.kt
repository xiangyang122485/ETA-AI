package io.github.mangi.eta.ui.components.chat

import io.github.mangi.eta.agent.audiogen.GeneratedAudioActivityPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AudioGenerationMetaTest {
    @Test
    fun formatsNonDefaultSpeedOnly() {
        assertNull(formatAudioSpeed(1.0f))
        assertNull(formatAudioSpeed(1.004f))
        assertEquals("1.5x", formatAudioSpeed(1.5f))
        assertEquals("0.5x", formatAudioSpeed(0.5f))
        assertNull(formatAudioSpeed(Float.NaN))
    }

    @Test
    fun metaJoinsVoiceSpeedAndModel() {
        val payload = GeneratedAudioActivityPayload(
            voice = "alloy",
            speed = 1.2f,
            model = "gpt-4o-mini-tts",
        )
        assertEquals("alloy · 1.2x · gpt-4o-mini-tts", audioGenerationMeta(payload))
    }

    @Test
    fun metaSkipsBlankFieldsAndDefaultSpeed() {
        val payload = GeneratedAudioActivityPayload(
            voice = "  ",
            speed = 1.0f,
            model = " gemini-tts ",
        )
        assertEquals("gemini-tts", audioGenerationMeta(payload))
        assertEquals("", audioGenerationMeta(null))
    }
}
