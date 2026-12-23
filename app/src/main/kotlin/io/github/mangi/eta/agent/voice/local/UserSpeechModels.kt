package io.github.mangi.eta.agent.voice.local

import java.io.File
import kotlinx.serialization.json.Json

/** user_models.json 里的一条记录：只记录识别所需的形状，模型文件本身放在 speech_models/<id>/。 */
@kotlinx.serialization.Serializable
internal data class UserSpeechModelEntry(
    val id: String,
    val name: String,
    val kind: SpeechModelKind,
    val family: SpeechModelFamily,
    val voices: Int = 1,
    val files: List<String>,
    val dirs: List<String> = emptyList(),
)

internal fun UserSpeechModelEntry.toSpec(): LocalSpeechModelSpec = LocalSpeechModelSpec(
    id = id,
    name = name,
    detail = "本地导入",
    kind = kind,
    family = family,
    voices = voices,
    files = files,
    dirs = dirs,
    artifact = null,
)

internal object UserSpeechModelRegistry {
    const val FILE_NAME = "user_models.json"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun load(root: File): List<UserSpeechModelEntry> {
        val file = File(root, FILE_NAME)
        if (!file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<UserSpeechModelEntry>>(file.readText())
        }.getOrDefault(emptyList())
    }

    fun save(root: File, entries: List<UserSpeechModelEntry>) {
        root.mkdirs()
        File(root, FILE_NAME).writeText(json.encodeToString(entries))
    }
}

internal data class ImportEntry(val path: String, val isDirectory: Boolean)

/** 一次导入的自动识别结果；ASR 文件形状相近时 [families] 会有多个候选，由用户挑一个。 */
internal data class SpeechModelImportDetection(
    val kind: SpeechModelKind,
    val families: List<SpeechModelFamily>,
    val files: List<String>,
    val dirs: List<String> = emptyList(),
    val voices: Int = 1,
) {
    val family: SpeechModelFamily get() = families.first()
    val ambiguous: Boolean get() = families.size > 1
}

/**
 * 只根据文件名和目录形状判断模型家族，不读文件内容。
 * sherpa-onnx 的 Whisper/Moonshine/Kokoro/Matcha 都有固定文件组合；
 * SenseVoice/Paraformer/Zipformer 的 CTC 模型都是 model.onnx + tokens.txt，只能并列候选。
 */
internal object SpeechModelImportDetector {
    fun detect(entries: List<ImportEntry>): SpeechModelImportDetection? {
        val files = entries.filterNot { it.isDirectory }.map { it.path }
        if (files.isEmpty()) return null
        val dirs = entries.filter { it.isDirectory }.map { it.path }
        val lowerPaths = files.joinToString("\n") { it.lowercase() }
        fun name(path: String) = path.substringAfterLast('/').lowercase()
        fun byName(predicate: (String) -> Boolean): String? = files.firstOrNull { predicate(name(it)) }
        val onnx = files.filter { name(it).endsWith(".onnx") }
        val tokens = byName { it == "tokens.txt" || it.endsWith("tokens.txt") }
        val voices = byName { it == "voices.bin" }
        val lexicon = byName { it == "lexicon.txt" }
        val espeakDirs = dirs.filter { it.substringAfterLast('/') == "espeak-ng-data" }
        val dictDirs = dirs.filter { it.substringAfterLast('/') == "dict" }

        if (voices != null && tokens != null && onnx.isNotEmpty()) {
            return SpeechModelImportDetection(
                kind = SpeechModelKind.TTS,
                families = listOf(SpeechModelFamily.KOKORO),
                files = listOfNotNull(primaryOnnx(onnx), voices, tokens, byName { it == "lexicon-zh.txt" }),
                dirs = espeakDirs + dictDirs,
                voices = KOKORO_VOICES,
            )
        }
        val vocoder = onnx.firstOrNull { name(it).contains("vocos") }
        val matchaModel = onnx.firstOrNull { name(it).contains("model-steps") }
        if (vocoder != null && matchaModel != null && tokens != null) {
            return SpeechModelImportDetection(
                kind = SpeechModelKind.TTS,
                families = listOf(SpeechModelFamily.MATCHA),
                files = listOfNotNull(matchaModel, tokens, lexicon, vocoder),
                dirs = espeakDirs + dictDirs,
            )
        }
        if (lexicon != null && tokens != null && onnx.isNotEmpty()) {
            return SpeechModelImportDetection(
                kind = SpeechModelKind.TTS,
                families = listOf(SpeechModelFamily.VITS),
                files = listOfNotNull(
                    onnx.firstOrNull { it != vocoder },
                    tokens,
                    lexicon,
                ),
                dirs = espeakDirs + dictDirs,
            )
        }

        val encoder = onnx.firstOrNull { name(it).contains("encoder") }
        val decoder = onnx.firstOrNull { name(it).contains("decoder") }
        val moonshine = "moonshine" in lowerPaths ||
            onnx.any {
                val file = name(it)
                file == "encoder_model.onnx" || file.startsWith("preprocessor") ||
                    file.contains("uncached") || file.contains("cached_decoder")
            }
        if (moonshine && tokens != null) {
            return SpeechModelImportDetection(
                kind = SpeechModelKind.ASR,
                families = listOf(SpeechModelFamily.MOONSHINE),
                files = listOfNotNull(encoder, tokens),
            )
        }
        if (encoder != null && decoder != null && tokens != null) {
            return SpeechModelImportDetection(
                kind = SpeechModelKind.ASR,
                families = listOf(SpeechModelFamily.WHISPER),
                files = listOf(encoder, decoder, tokens),
            )
        }
        if (onnx.isEmpty() || tokens == null) return null
        val marked = when {
            "sense" in lowerPaths -> SpeechModelFamily.SENSEVOICE
            "paraformer" in lowerPaths -> SpeechModelFamily.PARAFORMER
            "zipformer" in lowerPaths -> SpeechModelFamily.ZIPFORMER
            else -> null
        }
        return SpeechModelImportDetection(
            kind = SpeechModelKind.ASR,
            families = marked?.let { listOf(it) }
                ?: listOf(
                    SpeechModelFamily.SENSEVOICE,
                    SpeechModelFamily.PARAFORMER,
                    SpeechModelFamily.ZIPFORMER,
                ),
            files = listOfNotNull(primaryOnnx(onnx), tokens),
        )
    }

    private fun primaryOnnx(onnx: List<String>): String? {
        fun name(path: String) = path.substringAfterLast('/').lowercase()
        return onnx.firstOrNull { name(it) == "model.int8.onnx" }
            ?: onnx.firstOrNull { name(it) == "model.onnx" }
            ?: onnx.first()
    }

    private const val KOKORO_VOICES = 103
}
