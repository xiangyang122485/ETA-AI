package io.github.mangi.eta.agent.voice.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeechModelImportDetectorTest {
    private fun detect(vararg paths: String): SpeechModelImportDetection? {
        val entries = paths.map { path ->
            ImportEntry(path.trimEnd('/'), path.endsWith('/'))
        }
        return SpeechModelImportDetector.detect(entries)
    }

    @Test fun whisperUsesEncoderDecoderAndTokens() {
        val detected = detect("tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt")
        assertEquals(SpeechModelKind.ASR, detected?.kind)
        assertEquals(listOf(SpeechModelFamily.WHISPER), detected?.families)
        assertEquals(
            listOf("tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt"),
            detected?.files,
        )
    }

    @Test fun moonshineIsNotMistakenForWhisper() {
        val detected = detect("encoder_model.onnx", "decoder_model.onnx", "tokens.txt")
        assertEquals(listOf(SpeechModelFamily.MOONSHINE), detected?.families)
    }

    @Test fun kokoroKeepsVoicesAndLexicon() {
        val detected = detect(
            "model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt", "espeak-ng-data/",
        )
        assertEquals(SpeechModelKind.TTS, detected?.kind)
        assertEquals(listOf(SpeechModelFamily.KOKORO), detected?.families)
        assertEquals(103, detected?.voices)
        assertTrue(detected!!.files.contains("lexicon-zh.txt"))
        assertEquals(listOf("espeak-ng-data"), detected.dirs)
    }

    @Test fun matchaNeedsVocoderAndStepsModel() {
        val detected = detect(
            "model-steps-3.onnx", "tokens.txt", "lexicon.txt", "vocos-22khz-univ.onnx", "dict/",
        )
        assertEquals(listOf(SpeechModelFamily.MATCHA), detected?.families)
        assertTrue(detected!!.files.contains("vocos-22khz-univ.onnx"))
        assertEquals(listOf("dict"), detected.dirs)
    }

    @Test fun vitsIsIdentifiedByLexicon() {
        val detected = detect("model.onnx", "tokens.txt", "lexicon.txt", "espeak-ng-data/")
        assertEquals(listOf(SpeechModelFamily.VITS), detected?.families)
        assertEquals(1, detected?.voices)
    }

    @Test fun ctcAsrWithoutMarkerStaysAmbiguous() {
        val detected = detect("model.int8.onnx", "tokens.txt")
        assertEquals(SpeechModelKind.ASR, detected?.kind)
        assertEquals(
            listOf(
                SpeechModelFamily.SENSEVOICE,
                SpeechModelFamily.PARAFORMER,
                SpeechModelFamily.ZIPFORMER,
            ),
            detected?.families,
        )
        assertTrue(detected!!.ambiguous)
        assertEquals(listOf("model.int8.onnx", "tokens.txt"), detected.files)
    }

    @Test fun familyNameInPathDecidesCtcVariant() {
        val detected = detect("zipformer-ctc/model.int8.onnx", "zipformer-ctc/tokens.txt")
        assertEquals(listOf(SpeechModelFamily.ZIPFORMER), detected?.families)
    }

    @Test fun unrecognizedContentsAreRejected() {
        assertNull(detect("readme.txt", "notes/"))
        assertNull(detect("model.onnx"))
    }

    @Test fun registryRoundTrips() {
        val root = Files.createTempDirectory("eta-user-models").toFile()
        try {
            val entry = UserSpeechModelEntry(
                id = "user-abc123",
                name = "测试模型",
                kind = SpeechModelKind.TTS,
                family = SpeechModelFamily.MATCHA,
                files = listOf("model-steps-3.onnx", "tokens.txt"),
                dirs = listOf("dict"),
            )
            UserSpeechModelRegistry.save(root, listOf(entry))
            assertEquals(listOf(entry), UserSpeechModelRegistry.load(root))
            assertEquals("本地导入", entry.toSpec().detail)
            assertTrue(entry.toSpec().imported)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun missingRegistryFileReadsEmpty() {
        val root = File(Files.createTempDirectory("eta-user-models-empty").toFile(), "absent")
        assertTrue(UserSpeechModelRegistry.load(root).isEmpty())
    }
}
