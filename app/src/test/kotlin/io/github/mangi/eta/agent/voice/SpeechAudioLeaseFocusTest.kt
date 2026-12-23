package io.github.mangi.eta.agent.voice

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.voice.audio.speechFocusChangeInterrupts

/**
 * 钉住「哪一档焦点变化才该结束朗读」。
 *
 * 上游按 `change < 0` 一刀切，于是导航播报、支付提示音这类只要音量的小程序（
 * AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK）会把整篇朗读永久掐掉——结束走的是 stop，不会再起来。
 */
class SpeechAudioLeaseFocusTest {
    @Test fun duckRequestKeepsPlaybackOwner() {
        assertFalse(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK))
    }

    @Test fun permanentAndTransientLossEndPlayback() {
        assertTrue(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_LOSS))
        assertTrue(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT))
    }

    @Test fun gainChangesDoNotEndPlayback() {
        assertFalse(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_GAIN))
        assertFalse(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT))
        assertFalse(speechFocusChangeInterrupts(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK))
    }

    /** 三条负值必须互不相同，否则上面的分档判断没有意义（档位表被平台改动时要先看见）。 */
    @Test fun threeNegativeFocusChangesAreDistinct() {
        val levels = setOf(
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
        )
        assertEquals(3, levels.size)
        assertTrue(levels.all { it < 0 })
    }
}
