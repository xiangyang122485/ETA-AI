package io.github.mangi.eta.agent.voice.asr

import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelCatalog
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.SpeechSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalSpeechRecognitionTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Test fun recordedWavDecodesLittleEndianSamples() {
        val wav = pcmToWav(byteArrayOf(0, -128, -1, 127))
        val samples = wavSamples(wav)
        assertEquals(2, samples.size)
        assertEquals(-1f, samples[0], 0.00001f)
        assertEquals(32767f / 32768f, samples[1], 0.00001f)
    }

    @Test fun malformedWavIsRejectedExplicitly() {
        assertThrows(SpeechFailure::class.java) { wavSamples(ByteArray(44)) }
        val wav = pcmToWav(byteArrayOf(0, 0))
        wav[24] = 8
        assertThrows(SpeechFailure::class.java) { wavSamples(wav) }
    }

    @Test fun localModelConfigsUseSelectedArchiveFilesAndCpuThreads() {
        val root = temporaryFolder.root
        val settings = SpeechSettings(localSpeech = SpeechSettings().localSpeech.copy(threads = 3))
        val sense = localAsrModelConfig(
            LocalSpeechModelCatalog.byId("sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09"),
            modelDir(root, "sense", "model.int8.onnx", "tokens.txt"),
            settings,
            3,
        )
        assertEquals(File(root, "sense/model.int8.onnx").absolutePath, sense.senseVoice.model)
        assertEquals(File(root, "sense/tokens.txt").absolutePath, sense.tokens)
        assertEquals(3, sense.numThreads)
        assertEquals("cpu", sense.provider)
        assertTrue(sense.whisper.encoder.isEmpty())

        val tiny = localAsrModelConfig(
            LocalSpeechModelCatalog.byId("sherpa-onnx-whisper-tiny"),
            modelDir(root, "tiny", "tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt"),
            SpeechSettings(asr = AsrProvider.LOCAL_MODEL, language = "zh-CN"),
            1,
        )
        assertEquals(File(root, "tiny/tiny-encoder.int8.onnx").absolutePath, tiny.whisper.encoder)
        assertEquals(File(root, "tiny/tiny-decoder.int8.onnx").absolutePath, tiny.whisper.decoder)
        assertEquals(File(root, "tiny/tiny-tokens.txt").absolutePath, tiny.tokens)
        assertEquals("zh", tiny.whisper.language)
        assertEquals("transcribe", tiny.whisper.task)
        assertTrue(tiny.senseVoice.model.isEmpty())

        val base = localAsrModelConfig(
            LocalSpeechModelCatalog.byId("sherpa-onnx-whisper-base"),
            modelDir(root, "base", "base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-tokens.txt"),
            SpeechSettings(language = "zh-CN"),
            2,
        )
        assertEquals(File(root, "base/base-encoder.int8.onnx").absolutePath, base.whisper.encoder)
        assertEquals(File(root, "base/base-decoder.int8.onnx").absolutePath, base.whisper.decoder)
        assertEquals("zh", base.whisper.language)
        assertEquals("transcribe", base.whisper.task)
    }

    private fun modelDir(root: File, name: String, vararg files: String): File {
        val dir = File(root, name).apply { mkdirs() }
        for (file in files) {
            File(dir, file).writeBytes(if (file.endsWith(".onnx")) ByteArray(1_000_001) else ByteArray(0))
        }
        return dir
    }

    private fun pcmToWav(pcm: ByteArray): ByteArray {
        val wav = ByteArray(44 + pcm.size)
        ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcm.size)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(16_000)
            putInt(32_000)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcm.size)
        }
        pcm.copyInto(wav, 44)
        return wav
    }
}
