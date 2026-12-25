package io.github.mangi.eta.ui.screens.multimodal

import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.AudioGenSettings
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.ImageGenSettings
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class MultimodalCapabilityModelsTest {
    @Test
    fun imageSummaryFollowsSelectedBackend() {
        val defaults = ImageGenSettings()
        assertEquals(defaults.gemini.model, defaults.currentModel())

        val doubao = defaults.copy(
            backend = ImageGenBackend.DOUBAO,
            doubao = defaults.doubao.copy(model = "doubao-seedream-custom"),
        )
        assertEquals("doubao-seedream-custom", doubao.currentModel())

        val silicon = defaults.copy(
            backend = ImageGenBackend.SILICONFLOW,
            siliconFlow = defaults.siliconFlow.copy(model = "Qwen/Qwen-Image"),
        )
        assertEquals("Qwen/Qwen-Image", silicon.currentModel())
    }

    @Test
    fun videoSummaryFollowsSelectedBackend() {
        val defaults = VideoGenSettings()
        assertEquals(defaults.veo.model, defaults.currentModel())

        val kling = defaults.copy(
            backend = VideoGenBackend.KLING,
            kling = defaults.kling.copy(model = "kling-video-v9"),
        )
        assertEquals("kling-video-v9", kling.currentModel())
    }

    @Test
    fun audioSummaryFollowsSelectedBackendAndTrimsWhitespace() {
        val defaults = AudioGenSettings()
        assertEquals(defaults.openAi.model, defaults.currentModel())

        val gemini = defaults.copy(
            backend = AudioGenBackend.GEMINI,
            gemini = defaults.gemini.copy(model = "  gemini-tts-test  "),
        )
        assertEquals("gemini-tts-test", gemini.currentModel())
    }
}
