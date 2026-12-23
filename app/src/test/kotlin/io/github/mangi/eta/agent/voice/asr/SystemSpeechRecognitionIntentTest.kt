package io.github.mangi.eta.agent.voice.asr

import android.content.ComponentName
import android.speech.RecognizerIntent
import io.github.mangi.eta.data.model.SpeechSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SystemSpeechRecognitionIntentTest {
    @Test fun systemRecognitionUsesConfiguredLanguageWithoutForcingOffline() {
        val intent = systemRecognitionIntent(SpeechSettings(language = "zh-CN"), holdToTalk = false)
        assertEquals(RecognizerIntent.ACTION_RECOGNIZE_SPEECH, intent.action)
        assertEquals("zh-CN", intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE))
        assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE))
        assertFalse(intent.hasExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS))
    }

    @Test fun holdModeRequestsLongEndpointSilenceWithinSessionTimeout() {
        val intent = systemRecognitionIntent(SpeechSettings(language = "en-US"), holdToTalk = true)
        assertEquals(85_000L, intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 0))
        assertEquals(85_000L, intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 0))
        assertEquals(85_000L, intent.getLongExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 0))
    }

    @Test fun systemRecognitionSkipsEtaEvenWhenResolverSelectsItFirst() {
        val eta = ComponentName("io.github.mangi.eta.dev", ".agent.voice.EtaRecognitionService")
        val vivo = ComponentName("com.vivo.ai.copilot", ".framework.wakeup.CopilotRecognitionService")
        assertEquals(
            vivo,
            selectRecognitionService(eta.packageName, eta, listOf(eta, vivo, vivo), setOf(vivo.packageName)),
        )
    }

    @Test fun systemRecognitionUsesExternalDefaultWhenAvailable() {
        val default = ComponentName("com.vivo.ai.copilot", ".framework.wakeup.CopilotRecognitionService")
        val other = ComponentName("com.example.speech", ".SpeechService")
        assertEquals(default, selectRecognitionService("io.github.mangi.eta.dev", default, listOf(other), setOf(default.packageName)))
    }

    @Test fun systemRecognitionRejectsSelfOnlyResolver() {
        val eta = ComponentName("io.github.mangi.eta.dev", ".agent.voice.EtaRecognitionService")
        assertNull(selectRecognitionService(eta.packageName, eta, listOf(eta), emptySet()))
    }

    @Test fun systemRecognitionPrefersOemServiceOverThirdPartyAssistantDefault() {
        val assistant = ComponentName("io.homeassistant.companion.android", ".assist.service.AssistRecognitionService")
        val vivo = ComponentName("com.vivo.ai.copilot", ".framework.wakeup.CopilotRecognitionService")
        assertEquals(
            vivo,
            selectRecognitionService("io.github.mangi.eta.dev", assistant, listOf(assistant, vivo), setOf(vivo.packageName)),
        )
    }

    @Test fun systemRecognitionRejectsEmptyVivoService() {
        val vivoStub = ComponentName(
            "com.vivo.ai.copilot",
            "com.vivo.ai.copilot.framework.wakeup.CopilotRecognitionService",
        )
        assertTrue(isVivoRecognitionStub(vivoStub))
        assertFalse(isVivoRecognitionStub(ComponentName(
            "com.vivo.ai.copilot",
            ".framework.wakeup.RealRecognitionService",
        )))
    }

    @Test fun systemRecognitionFallsBackToDefaultWhenNoSystemServiceExists() {
        val assistant = ComponentName("io.homeassistant.companion.android", ".assist.service.AssistRecognitionService")
        val other = ComponentName("com.example.speech", ".SpeechService")
        assertEquals(assistant, selectRecognitionService("io.github.mangi.eta.dev", assistant, listOf(other), emptySet()))
    }

    @Test fun systemRecognitionSkipsOtherInstalledEtaVariants() {
        val eta = ComponentName("io.github.mangi.eta", ".agent.voice.EtaRecognitionService")
        val vivo = ComponentName("com.vivo.ai.copilot", ".framework.wakeup.CopilotRecognitionService")
        assertEquals(
            vivo,
            selectRecognitionService("io.github.mangi.eta.dev", eta, listOf(eta, vivo), setOf(vivo.packageName)),
        )
    }
}
