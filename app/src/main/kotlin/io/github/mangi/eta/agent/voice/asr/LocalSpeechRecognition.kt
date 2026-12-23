package io.github.mangi.eta.agent.voice.asr

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineMoonshineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineStream
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelManager
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelSpec
import io.github.mangi.eta.agent.voice.local.SpeechModelFamily
import io.github.mangi.eta.agent.voice.local.asrSpec
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val MIN_ONNX_BYTES = 1_000_000L

internal suspend fun recognizeLocalSpeech(context: Context, settings: SpeechSettings, wav: ByteArray): String =
    withContext(Dispatchers.Default) {
        val spec = asrSpec(settings)
        val directory = LocalSpeechModelManager(context).requireAsr(spec.id)
        val samples = wavSamples(wav)
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
            modelConfig = localAsrModelConfig(spec, directory, settings, settings.localSpeech.threads),
            decodingMethod = "greedy_search",
        )
        val recognizer = OfflineRecognizer(null, config)
        var stream: OfflineStream? = null
        try {
            stream = recognizer.createStream()
            stream.acceptWaveform(samples, 16_000)
            currentCoroutineContext().ensureActive()
            recognizer.decode(stream)
            currentCoroutineContext().ensureActive()
            recognizer.getResult(stream).text.trim()
        } finally {
            stream?.release()
            recognizer.release()
        }
    }

internal fun localAsrModelConfig(
    spec: LocalSpeechModelSpec,
    directory: File,
    settings: SpeechSettings,
    threads: Int,
): OfflineModelConfig {
    val language = settings.language.trim().substringBefore('-').lowercase().ifEmpty { "auto" }
    val tokens = File(directory, asrTokensFile(directory)).absolutePath
    return when (spec.family) {
        SpeechModelFamily.SENSEVOICE -> OfflineModelConfig(
            numThreads = threads,
            provider = "cpu",
            tokens = tokens,
            senseVoice = OfflineSenseVoiceModelConfig(
                model = asrModelFile(directory, "model.int8.onnx", "model.onnx").absolutePath,
                language = language,
                useInverseTextNormalization = true,
            ),
        )
        SpeechModelFamily.WHISPER -> {
            val encoder = asrPickOnnx(directory, "encoder")
                ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地 Whisper 模型缺少 encoder 文件")
            val decoder = asrPickOnnx(directory, "decoder")
                ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地 Whisper 模型缺少 decoder 文件")
            OfflineModelConfig(
                numThreads = threads,
                provider = "cpu",
                tokens = tokens,
                whisper = OfflineWhisperModelConfig(
                    encoder = encoder.absolutePath,
                    decoder = decoder.absolutePath,
                    language = language,
                    task = "transcribe",
                ),
            )
        }
        SpeechModelFamily.PARAFORMER -> OfflineModelConfig(
            numThreads = threads,
            provider = "cpu",
            tokens = tokens,
            paraformer = OfflineParaformerModelConfig(
                model = asrModelFile(directory, "model.int8.onnx", "model.onnx").absolutePath,
            ),
        )
        SpeechModelFamily.MOONSHINE -> OfflineModelConfig(
            numThreads = threads,
            provider = "cpu",
            tokens = tokens,
            moonshine = OfflineMoonshineModelConfig(
                preprocessor = asrPickOnnx(directory, "preprocessor")?.absolutePath.orEmpty(),
                encoder = asrPickOnnx(directory, "encoder")?.absolutePath.orEmpty(),
                uncachedDecoder = asrPickOnnx(directory, "uncached")?.absolutePath.orEmpty(),
                cachedDecoder = asrPickDecoderOnly(directory, "cached")?.absolutePath.orEmpty(),
                mergedDecoder = asrPickOnnx(directory, "merged")?.absolutePath.orEmpty(),
            ),
        )
        SpeechModelFamily.ZIPFORMER -> OfflineModelConfig(
            numThreads = threads,
            provider = "cpu",
            tokens = tokens,
            zipformerCtc = OfflineZipformerCtcModelConfig(
                model = asrModelFile(directory, "model.int8.onnx", "model.onnx").absolutePath,
            ),
        )
        else -> throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "当前本地模型不支持语音识别")
    }
}

private fun asrTokensFile(directory: File): String {
    if (File(directory, "tokens.txt").isFile) return "tokens.txt"
    return directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith("tokens.txt") }
        .minByOrNull { it.name.length }?.name ?: "tokens.txt"
}

private fun asrModelFile(directory: File, vararg candidates: String): File {
    candidates.map { File(directory, it) }
        .firstOrNull { it.isFile && it.length() > MIN_ONNX_BYTES }?.let { return it }
    return asrPickOnnx(directory, "") ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "本地模型缺少模型文件")
}

private fun asrPickOnnx(directory: File, keyword: String): File? {
    val files = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".onnx") && it.length() > MIN_ONNX_BYTES }
    val matched = files.filter { it.name.contains(keyword, ignoreCase = true) }
    return matched.filter { it.name.contains("int8") }.minByOrNull { it.name.length }
        ?: matched.filterNot { it.name.contains("fp16") }.minByOrNull { it.name.length }
        ?: matched.minByOrNull { it.name.length }
}

private fun asrPickDecoderOnly(directory: File, keyword: String): File? {
    val files = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".onnx") && it.length() > MIN_ONNX_BYTES }
    return files.filter { it.name.contains(keyword, ignoreCase = true) }
        .filterNot { it.name.contains("uncached", ignoreCase = true) }
        .filter { it.name.contains("int8") }.minByOrNull { it.name.length }
        ?: files.filter { it.name.contains(keyword, ignoreCase = true) }
            .filterNot { it.name.contains("uncached", ignoreCase = true) }
            .minByOrNull { it.name.length }
}

internal fun wavSamples(wav: ByteArray): FloatArray {
    if (wav.size < 44 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" ||
        String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") {
        throw SpeechFailure(SpeechErrorCode.AUDIO, "录音格式无效")
    }
    val header = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
    if (header.getInt(24) != 16_000 || header.getShort(34).toInt() != 16) {
        throw SpeechFailure(SpeechErrorCode.AUDIO, "录音采样率或位深无效")
    }
    val bytes = (wav.size - 44) / 2 * 2
    return FloatArray(bytes / 2) { index ->
        val offset = 44 + index * 2
        ((wav[offset].toInt() and 0xFF) or ((wav[offset + 1].toInt() and 0xFF) shl 8)).toShort() / 32768f
    }
}
