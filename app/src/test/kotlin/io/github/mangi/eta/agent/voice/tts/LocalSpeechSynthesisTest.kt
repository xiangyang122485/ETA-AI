package io.github.mangi.eta.agent.voice.tts

import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelCatalog
import io.github.mangi.eta.data.model.LocalSpeechConfig
import io.github.mangi.eta.data.model.SpeechSettings
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalSpeechSynthesisTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun localTtsConfigsSelectExactlyOneModelAndShareThreadLimit() {
        val root = temporaryFolder.root
        val settings = SpeechSettings(localSpeech = LocalSpeechConfig(threads = 4))
        val kokoro = localTtsConfig(
            LocalSpeechModelCatalog.byId("kokoro-int8-multi-lang-v1_1"),
            modelDir(
                root, "kokoro",
                "model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt",
                "date-zh.fst", "number-zh.fst", "phone-zh.fst", "dict", "espeak-ng-data",
            ),
            settings,
        )
        assertEquals(File(root, "kokoro/model.int8.onnx").absolutePath, kokoro.model.kokoro.model)
        assertEquals(File(root, "kokoro/voices.bin").absolutePath, kokoro.model.kokoro.voices)
        assertEquals(File(root, "kokoro/tokens.txt").absolutePath, kokoro.model.kokoro.tokens)
        assertEquals(File(root, "kokoro/lexicon-zh.txt").absolutePath, kokoro.model.kokoro.lexicon)
        assertEquals("zh", kokoro.model.kokoro.lang)
        assertEquals(4, kokoro.model.numThreads)
        assertEquals(File(root, "kokoro/dict").absolutePath, kokoro.model.kokoro.dictDir)
        assertEquals(File(root, "kokoro/espeak-ng-data").absolutePath, kokoro.model.kokoro.dataDir)
        assertEquals(
            listOf("date-zh.fst", "number-zh.fst", "phone-zh.fst")
                .joinToString(",") { File(root, "kokoro/$it").absolutePath },
            kokoro.ruleFsts,
        )
        assertTrue(kokoro.model.vits.model.isEmpty())
        assertTrue(kokoro.model.matcha.acousticModel.isEmpty())

        val piper = localTtsConfig(
            LocalSpeechModelCatalog.byId("vits-piper-zh_CN-xiao_ya-medium-int8"),
            modelDir(
                root, "piper",
                "zh_CN-xiao_ya-medium.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            settings,
        )
        assertEquals(File(root, "piper/zh_CN-xiao_ya-medium.onnx").absolutePath, piper.model.vits.model)
        assertEquals(File(root, "piper/lexicon.txt").absolutePath, piper.model.vits.lexicon)
        assertEquals(
            listOf("date.fst", "number.fst", "phone.fst")
                .joinToString(",") { File(root, "piper/$it").absolutePath },
            piper.ruleFsts,
        )
        assertTrue(piper.model.kokoro.model.isEmpty())
        assertTrue(piper.model.matcha.acousticModel.isEmpty())

        val matcha = localTtsConfig(
            LocalSpeechModelCatalog.byId("matcha-icefall-zh-baker"),
            modelDir(
                root, "matcha",
                "model-steps-3.onnx", "vocos-22khz-univ.onnx", "tokens.txt", "lexicon.txt", "dict",
            ),
            settings,
        )
        assertEquals(File(root, "matcha/model-steps-3.onnx").absolutePath, matcha.model.matcha.acousticModel)
        assertEquals(File(root, "matcha/vocos-22khz-univ.onnx").absolutePath, matcha.model.matcha.vocoder)
        assertEquals(File(root, "matcha/dict").absolutePath, matcha.model.matcha.dictDir)
        assertTrue(matcha.model.kokoro.model.isEmpty())
        assertTrue(matcha.model.vits.model.isEmpty())
    }

    @Test fun pcmConversionPreservesNativeRateAndResamplesToPlaybackRate() {
        assertArrayEquals(byteArrayOf(0, 0, -1, 127), localPcm(floatArrayOf(0f, 1f), 24_000).single())
        val resampled = localPcm(floatArrayOf(-1f, 0f, 1f), 24_000, targetRate = 48_000, chunkFrames = 3).toList()
        assertEquals(listOf(3, 2), resampled.map { it.size / 2 })
        assertEquals(-32_767f / 32_768f, sample(resampled[0], 0), 0.00001f)
        assertEquals(-16_383f / 32_768f, sample(resampled[0], 1), 0.00001f)
        assertEquals(0f, sample(resampled[0], 2), 0.00001f)
        assertEquals(16_384f / 32_768f, sample(resampled[1], 0), 0.00001f)
        assertEquals(32_767f / 32_768f, sample(resampled[1], 1), 0.00001f)
        assertTrue(localPcm(floatArrayOf(), 22_050).none())
    }

    @Test fun nativeGenerationIsSplitIntoBoundedChunks() {
        val text = "自然朗读".repeat(100)
        val chunks = localGenerationChunks(text)
        assertTrue(chunks.size > 1)
        assertTrue(chunks.all { it.length <= 160 })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test fun kokoroVoiceMustBeAnExplicitNonNegativeSpeakerId() {
        val kokoro = LocalSpeechModelCatalog.byId("kokoro-int8-multi-lang-v1_1")
        assertEquals(3, localTtsSpeakerId(kokoro, " 3 "))
        for (voice in listOf("", "female", "-1", "103")) {
            assertThrows(SpeechFailure::class.java) {
                localTtsSpeakerId(kokoro, voice)
            }
        }
    }

    @Test fun singleSpeakerModelsIgnoreStaleVoiceSettings() {
        assertEquals(
            0,
            localTtsSpeakerId(
                LocalSpeechModelCatalog.byId("vits-piper-zh_CN-xiao_ya-medium-int8"),
                "not-a-speaker",
            ),
        )
        assertEquals(0, localTtsSpeakerId(LocalSpeechModelCatalog.byId("matcha-icefall-zh-baker"), "99"))
    }

    @Test fun pcmConversionRejectsInvalidFormats() {
        assertThrows(IllegalArgumentException::class.java) { localPcm(floatArrayOf(0f), 0).toList() }
        assertThrows(IllegalArgumentException::class.java) { localPcm(floatArrayOf(0f), 24_000, chunkFrames = 0).toList() }
    }

    private fun modelDir(root: File, name: String, vararg entries: String): File {
        val dir = File(root, name).apply { mkdirs() }
        for (entry in entries) {
            val file = File(dir, entry)
            when {
                entry == "dict" || entry == "espeak-ng-data" -> file.mkdirs()
                entry.endsWith(".onnx") -> file.writeBytes(ByteArray(1_000_001))
                else -> file.writeBytes(ByteArray(0))
            }
        }
        return dir
    }

    private fun sample(bytes: ByteArray, index: Int): Float =
        ((bytes[index * 2].toInt() and 0xFF) or ((bytes[index * 2 + 1].toInt() and 0xFF) shl 8)).toShort() / 32768f
}
