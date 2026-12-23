package io.github.mangi.eta.agent.voice.tts

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelManager
import io.github.mangi.eta.agent.voice.local.LocalSpeechModelSpec
import io.github.mangi.eta.agent.voice.local.SpeechModelFamily
import io.github.mangi.eta.agent.voice.local.ttsSpec
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PLAYBACK_SAMPLE_RATE = 24_000
private const val PCM_CHUNK_FRAMES = 16_384
private const val MAX_LOCAL_GENERATION_CHARS = 160
private const val MAX_LOCAL_PCM_BYTES = 192 * 1024 * 1024L
private const val MIN_ONNX_BYTES = 1_000_000L

private val RULE_FST_NAMES = listOf(
    "date-zh.fst", "number-zh.fst", "phone-zh.fst",
    "date.fst", "number.fst", "phone.fst",
)

internal suspend fun synthesizeLocal(
    context: Context,
    settings: SpeechSettings,
    text: String,
    onAudio: (ByteArray) -> Unit,
): Unit = synthesizeLocalSession(context, settings, listOf(text), { onAudio(it) }, {}) {}

internal suspend fun synthesizeLocalSession(
    context: Context,
    settings: SpeechSettings,
    texts: List<String>,
    onAudio: suspend (ByteArray) -> Unit,
    beforeChunk: suspend () -> Unit,
    onChunkEnd: suspend () -> Unit,
) = withContext(Dispatchers.Default) {
    if (texts.isEmpty() || texts.all { it.isBlank() }) throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "没有可朗读的文字")
    val spec = ttsSpec(settings)
    val directory = LocalSpeechModelManager(context).requireTts(spec.id)
    val speakerId = localTtsSpeakerId(spec, settings.localSpeech.ttsVoice)
    // 引擎加载占试听首声的大头（真机实测 4.5s 中约 2-3s），跨次复用；串行化保证同一实例不被并发 generate。
    engineMutex.withLock {
        val tts = acquireEngine(spec, directory, settings)
        try {
            if (speakerId >= tts.numSpeakers()) {
                throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "音色编号超出本地模型范围")
            }
            for (text in texts) {
                for (part in localGenerationChunks(text)) {
                    if (part.isBlank()) continue
                    beforeChunk()
                    currentCoroutineContext().ensureActive()
                    val generated = tts.generate(part, speakerId, settings.localSpeech.ttsSpeed)
                    if (generated.samples.isEmpty() || generated.sampleRate <= 0) {
                        throw SpeechFailure(SpeechErrorCode.NO_SPEECH, "本地朗读没有生成语音")
                    }
                    currentCoroutineContext().ensureActive()
                    emitLocalPcm(generated.samples, generated.sampleRate, onAudio)
                    onChunkEnd()
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: SpeechFailure) {
            throw error
        } catch (_: Exception) {
            throw SpeechFailure(SpeechErrorCode.AUDIO, "本地朗读失败，请检查模型和文字内容")
        }
    }
}

private val engineMutex = Mutex()

private class CachedEngine(val key: String, val tts: OfflineTts)

@Volatile
private var cachedEngine: CachedEngine? = null

private fun acquireEngine(
    spec: LocalSpeechModelSpec,
    directory: File,
    settings: SpeechSettings,
): OfflineTts {
    val key = "${spec.id}|${directory.absolutePath}|${directory.lastModified()}|${settings.localSpeech.threads}"
    cachedEngine?.let { if (it.key == key) return it.tts }
    val fresh = try {
        OfflineTts(null, localTtsConfig(spec, directory, settings))
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        throw SpeechFailure(SpeechErrorCode.AUDIO, "本地朗读模型加载失败，请重新下载模型")
    }
    cachedEngine?.tts?.release()
    cachedEngine = CachedEngine(key, fresh)
    return fresh
}

internal fun localTtsSpeakerId(spec: LocalSpeechModelSpec, voice: String): Int {
    if (spec.voices <= 1) return 0
    val speaker = voice.trim().toIntOrNull()
        ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "请选择有效的本地音色")
    if (speaker !in 0 until spec.voices) {
        throw SpeechFailure(SpeechErrorCode.CONFIGURATION, "音色编号超出本地模型范围")
    }
    return speaker
}

internal fun localTtsConfig(spec: LocalSpeechModelSpec, directory: File, settings: SpeechSettings) =
    OfflineTtsConfig(
        model = OfflineTtsModelConfig(
            numThreads = settings.localSpeech.threads,
            provider = "cpu",
            kokoro = if (spec.family == SpeechModelFamily.KOKORO) OfflineTtsKokoroModelConfig(
                model = ttsPickOnnx(directory, exclude = emptyList())?.absolutePath.orEmpty(),
                voices = File(directory, "voices.bin").absolutePath,
                tokens = File(directory, "tokens.txt").absolutePath,
                dataDir = ttsOptional(directory, "espeak-ng-data"),
                lexicon = ttsOptionalFile(directory, "lexicon-zh.txt"),
                lang = "zh",
                dictDir = ttsOptional(directory, "dict"),
            ) else OfflineTtsKokoroModelConfig(),
            vits = if (spec.family == SpeechModelFamily.VITS) OfflineTtsVitsModelConfig(
                model = ttsPickOnnx(directory, exclude = VOCODER_KEYWORDS)?.absolutePath.orEmpty(),
                lexicon = ttsOptionalFile(directory, "lexicon.txt"),
                tokens = File(directory, "tokens.txt").absolutePath,
                dataDir = ttsOptional(directory, "espeak-ng-data"),
                dictDir = ttsOptional(directory, "dict"),
            ) else OfflineTtsVitsModelConfig(),
            matcha = if (spec.family == SpeechModelFamily.MATCHA) OfflineTtsMatchaModelConfig(
                acousticModel = ttsPickOnnx(directory, exclude = VOCODER_KEYWORDS)?.absolutePath.orEmpty(),
                vocoder = ttsPickVocoder(directory)?.absolutePath.orEmpty(),
                lexicon = ttsOptionalFile(directory, "lexicon.txt"),
                tokens = File(directory, "tokens.txt").absolutePath,
                dataDir = ttsOptional(directory, "espeak-ng-data"),
                dictDir = ttsOptional(directory, "dict"),
            ) else OfflineTtsMatchaModelConfig(),
        ),
        ruleFsts = localRuleFsts(directory).joinToString(",") { it.absolutePath },
        maxNumSentences = 1,
    )

private val VOCODER_KEYWORDS = listOf("vocos", "vocoder", "hifigan")

private fun localRuleFsts(directory: File): List<File> =
    RULE_FST_NAMES.map { File(directory, it) }.filter { it.isFile }

private fun ttsOptional(directory: File, name: String): String {
    val file = File(directory, name)
    return if (file.isDirectory) file.absolutePath else ""
}

private fun ttsOptionalFile(directory: File, name: String): String {
    val file = File(directory, name)
    return if (file.isFile) file.absolutePath else ""
}

private fun ttsPickVocoder(directory: File): File? =
    directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".onnx") }
        .firstOrNull { file -> VOCODER_KEYWORDS.any { file.name.contains(it, ignoreCase = true) } }

private fun ttsPickOnnx(
    directory: File,
    keyword: String = "",
    exclude: List<String> = emptyList(),
): File? {
    val files = directory.listFiles().orEmpty()
        .filter { it.isFile && it.name.endsWith(".onnx") && it.length() > MIN_ONNX_BYTES }
        .filter { exclude.none { token -> it.name.contains(token, ignoreCase = true) } }
        .filter { keyword.isEmpty() || it.name.contains(keyword, ignoreCase = true) }
    return files.filter { it.name.contains("int8") }.minByOrNull { it.name.length }
        ?: files.minByOrNull { it.name.length }
}

internal fun localGenerationChunks(text: String): List<String> =
    SpeechText.chunks(text, MAX_LOCAL_GENERATION_CHARS)

internal fun localPcm(
    samples: FloatArray,
    sourceRate: Int,
    targetRate: Int = PLAYBACK_SAMPLE_RATE,
    chunkFrames: Int = PCM_CHUNK_FRAMES,
): Sequence<ByteArray> {
    require(sourceRate > 0 && targetRate > 0 && chunkFrames > 0) { "Invalid PCM format" }
    require(samples.size.toLong() * targetRate / sourceRate * 2 <= MAX_LOCAL_PCM_BYTES) { "PCM too large" }
    if (samples.isEmpty()) return emptySequence()
    val frames = ((samples.size - 1).toLong() * targetRate / sourceRate + 1).toInt()
    return sequence {
        var chunk = ByteArray(minOf(chunkFrames, frames) * 2)
        var chunkFramesWritten = 0
        for (frame in 0 until frames) {
            val numerator = frame.toLong() * sourceRate
            val left = (numerator / targetRate).toInt()
            val fraction = (numerator % targetRate).toFloat() / targetRate
            val sample = when {
                left >= samples.lastIndex -> samples[left.coerceAtMost(samples.lastIndex)]
                else -> samples[left] + (samples[left + 1] - samples[left]) * fraction
            }.coerceIn(-1f, 1f)
            val offset = chunkFramesWritten * 2
            val value = Math.round(sample * 32_767f).toInt()
            chunk[offset] = value.toByte()
            chunk[offset + 1] = (value shr 8).toByte()
            chunkFramesWritten++
            if (chunkFramesWritten == chunkFrames || frame == frames - 1) {
                yield(if (chunkFramesWritten == chunkFrames) chunk else chunk.copyOf(chunkFramesWritten * 2))
                if (frame != frames - 1) chunk = ByteArray(chunkFrames * 2)
                chunkFramesWritten = 0
            }
        }
    }
}

private suspend fun emitLocalPcm(samples: FloatArray, sampleRate: Int, onAudio: suspend (ByteArray) -> Unit) {
    for (chunk in localPcm(samples, sampleRate)) {
        currentCoroutineContext().ensureActive()
        onAudio(chunk)
    }
}
