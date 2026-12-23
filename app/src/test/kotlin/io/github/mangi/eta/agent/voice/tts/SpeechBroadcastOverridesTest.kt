package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.data.model.EdgeVoice
import io.github.mangi.eta.data.model.SpeechBroadcastConfig
import io.github.mangi.eta.data.model.SpeechBroadcastSettings
import io.github.mangi.eta.data.model.SpeechBroadcastType
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import io.github.mangi.eta.data.model.withBroadcastConfig
import org.junit.Assert.*
import org.junit.Test

class SpeechBroadcastOverridesTest {
    private fun settings(
        type: SpeechBroadcastType = SpeechBroadcastType.REPLY,
        config: SpeechBroadcastConfig,
    ) = SpeechSettings(tts = TtsProvider.EDGE, broadcasts = SpeechBroadcastSettings(master = true))
        .withBroadcastConfig(type, config)

    @Test fun edgeOverridesMapVoiceAndSpeed() {
        val resolved = settings(
            config = SpeechBroadcastConfig(enabled = true, voice = EdgeVoice.YUNXI.apiId, speed = 0.8f),
        ).applyBroadcastOverrides(SpeechBroadcastType.REPLY)
        assertEquals(EdgeVoice.YUNXI, resolved.edgeTts.voice)
        assertEquals(0.8f, resolved.edgeTts.speed)
    }

    @Test fun blankAndNullFieldsKeepFollowingDefaults() {
        val base = SpeechSettings(tts = TtsProvider.SYSTEM)
        val resolved = base.withBroadcastConfig(
            SpeechBroadcastType.REPLY,
            SpeechBroadcastConfig(enabled = true, voice = "  ", speed = null),
        ).applyBroadcastOverrides(SpeechBroadcastType.REPLY)
        assertSame(base.systemTts, resolved.systemTts)
    }

    @Test fun localProvidersOverrideSpeakerAndSpeedTogether() {
        val resolved = settings(
            type = SpeechBroadcastType.TEAM,
            config = SpeechBroadcastConfig(enabled = true, tts = TtsProvider.LOCAL_MODEL, voice = "7", speed = 1.25f),
        ).applyBroadcastOverrides(SpeechBroadcastType.TEAM)
        assertEquals(TtsProvider.LOCAL_MODEL, resolved.tts)
        assertEquals("7", resolved.localSpeech.ttsVoice)
        assertEquals(1.25f, resolved.localSpeech.ttsSpeed)
    }

    @Test fun summaryOnlyTrimsAtSentenceBoundary() {
        val body = "补充".repeat(70) + "。" + "尾巴".repeat(30)
        val summary = SpeechText.summary(body)
        assertEquals("补充".repeat(70) + "。", summary)
        assertEquals("短句。", SpeechText.summary("短句。"))
    }

    @Test fun summaryOnlyAppliesToBody() {
        val withSummary = settings(
            config = SpeechBroadcastConfig(enabled = true, summaryOnly = true),
        )
        val head = "先看结论。\n\n" + "补充".repeat(70) + "。"
        assertEquals(head, withSummary.broadcastBody(SpeechBroadcastType.REPLY, head + "尾巴".repeat(30)))
        val full = settings(config = SpeechBroadcastConfig(enabled = true))
        assertEquals("先看结论。\n\n细节", full.broadcastBody(SpeechBroadcastType.REPLY, "先看结论。\n\n细节"))
    }

    @Test fun liveBroadcastExcludesLocalEngines() {
        assertTrue(SpeechSettings(tts = TtsProvider.EDGE).supportsLiveBroadcast())
        assertTrue(SpeechSettings(tts = TtsProvider.SYSTEM).supportsLiveBroadcast())
        for (local in listOf(TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL)) {
            assertFalse(local.name, SpeechSettings(tts = local).supportsLiveBroadcast())
        }
    }
}
