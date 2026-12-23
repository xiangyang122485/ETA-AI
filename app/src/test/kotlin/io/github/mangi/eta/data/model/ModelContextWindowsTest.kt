package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelContextWindowsTest {

    @Test
    fun guessesKnownFamilies() {
        assertEquals(200_000, ModelContextWindows.guess("claude-sonnet-4"))
        assertEquals(1_048_576, ModelContextWindows.guess("gemini-2.5-pro"))
        assertEquals(128_000, ModelContextWindows.guess("deepseek-chat"))
        assertEquals(262_144, ModelContextWindows.guess("Qwen/Qwen3-27B"))
        assertEquals(131_072, ModelContextWindows.guess("qwen2.5-72b-instruct"))
        assertEquals(262_144, ModelContextWindows.guess("kimi-k2-0905"))
        assertEquals(200_000, ModelContextWindows.guess("glm-4.6"))
        assertEquals(400_000, ModelContextWindows.guess("gpt-5.1"))
        assertEquals(1_047_576, ModelContextWindows.guess("gpt-4.1-mini"))
    }

    @Test
    fun stripsVendorAndFreeSuffix() {
        assertEquals(262_144, ModelContextWindows.guess("qwen/qwen3-27b:free"))
        assertEquals(200_000, ModelContextWindows.guess("anthropic/claude-haiku"))
    }

    @Test
    fun unknownModelsStayUnknown() {
        assertNull(ModelContextWindows.guess("my-private-model"))
        assertNull(ModelContextWindows.guess(""))
    }

    @Test
    fun effectiveContextWindowFallsBackToGuessedValue() {
        val model = Model(
            id = "1",
            modelId = "deepseek-chat",
            displayName = "DeepSeek",
        )
        assertEquals(128_000, model.effectiveContextWindow)
    }
}
