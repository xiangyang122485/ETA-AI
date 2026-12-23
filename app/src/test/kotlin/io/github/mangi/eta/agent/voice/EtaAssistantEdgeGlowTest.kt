package io.github.mangi.eta.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.voice.ui.assistantEdgeVoiceResponse

class EtaAssistantEdgeGlowTest {
    @Test
    fun silencePreservesTheOriginalGlow() {
        assertEquals(0f, assistantEdgeVoiceResponse(0f), 0f)
        assertEquals(1f, 1f + 0.6f * assistantEdgeVoiceResponse(0f), 0f)
    }

    @Test
    fun speechLevelHasIntermediateValuesAndNeverExceedsFullScale() {
        val levels = listOf(0f, 0.05f, 0.2f, 0.5f, 0.8f, 1f).map(::assistantEdgeVoiceResponse)
        levels.zipWithNext().forEach { (left, right) -> assertTrue(left < right) }
        assertEquals(1f, levels.last(), 0f)
        assertEquals(1f, assistantEdgeVoiceResponse(4f), 0f)
        assertEquals(0f, assistantEdgeVoiceResponse(-1f), 0f)
    }

    @Test
    fun InvalidRecognizerLevelsDoNotReachDrawingCoordinates() {
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY).forEach {
            assertEquals(0f, assistantEdgeVoiceResponse(it), 0f)
        }
    }
}
