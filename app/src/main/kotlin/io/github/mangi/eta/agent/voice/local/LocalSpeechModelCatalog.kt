package io.github.mangi.eta.agent.voice.local

import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import io.github.mangi.eta.data.model.AsrProvider
import io.github.mangi.eta.data.model.LocalAsrModel
import io.github.mangi.eta.data.model.LocalTtsModel
import io.github.mangi.eta.data.model.SpeechSettings
import io.github.mangi.eta.data.model.TtsProvider
import java.io.File
import kotlinx.serialization.Serializable

internal data class LocalSpeechArtifact(
    val archive: VerifiedArtifact,
    val extraFile: VerifiedArtifact? = null,
)

@Serializable
internal enum class SpeechModelKind { ASR, TTS }

@Serializable
internal enum class SpeechModelFamily { SENSEVOICE, WHISPER, PARAFORMER, MOONSHINE, ZIPFORMER, KOKORO, VITS, MATCHA }

internal data class LocalSpeechModelSpec(
    val id: String,
    val name: String,
    val detail: String,
    val kind: SpeechModelKind,
    val family: SpeechModelFamily,
    val voices: Int = 1,
    val files: List<String>,
    val dirs: List<String> = emptyList(),
    val artifact: LocalSpeechArtifact? = null,
) {
    val imported: Boolean get() = artifact == null
    val downloadBytes: Long
        get() = artifact?.let { it.archive.sizeBytes + (it.extraFile?.sizeBytes ?: 0L) } ?: 0L
}

internal object LocalSpeechModelCatalog {
    private const val ASR_RELEASE = "asr-models"
    private const val TTS_RELEASE = "tts-models"

    val asr: List<LocalSpeechModelSpec> = listOf(
        LocalSpeechModelSpec(
            id = "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09",
            name = "SenseVoice",
            detail = "中英日韩粤 · 快",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.SENSEVOICE,
            files = listOf("model.int8.onnx", "tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "sensevoice-int8", "2025-09-09", ASR_RELEASE,
                "sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09.tar.bz2",
                "7305f7905bfcf77fa0b39388a313f3da35c68d971661a65475b56fb2162c8e63", 165_783_878,
            )),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-whisper-tiny",
            name = "Whisper Tiny",
            detail = "多语言 · 最省电",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.WHISPER,
            files = listOf("tiny-encoder.int8.onnx", "tiny-decoder.int8.onnx", "tiny-tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "whisper-tiny-int8", "", ASR_RELEASE, "sherpa-onnx-whisper-tiny.tar.bz2",
                "c46116994e539aa165266d96b325252728429c12535eb9d8b6a2b10f129e66b1", 116_204_861,
            )),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-whisper-base",
            name = "Whisper Base",
            detail = "多语言 · 均衡",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.WHISPER,
            files = listOf("base-encoder.int8.onnx", "base-decoder.int8.onnx", "base-tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "whisper-base-int8", "", ASR_RELEASE, "sherpa-onnx-whisper-base.tar.bz2",
                "911b2083efd7c0dca2ac3b358b75222660dc09fb716d64fbfc417ba6c99ff3de", 207_557_382,
            )),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-whisper-small",
            name = "Whisper Small",
            detail = "多语言 · 高精度",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.WHISPER,
            files = listOf("small-encoder.int8.onnx", "small-decoder.int8.onnx", "small-tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "whisper-small-int8", "", ASR_RELEASE, "sherpa-onnx-whisper-small.tar.bz2",
                "486a46afbb7ba798507190ffe02fea2dd726049af212e774537efac6afb210a6", 639_387_718,
            )),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-paraformer-zh-int8-2025-10-07",
            name = "Paraformer",
            detail = "中文 · 轻快",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.PARAFORMER,
            files = listOf("model.int8.onnx", "tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "paraformer-zh-int8", "2025-10-07", ASR_RELEASE, "sherpa-onnx-paraformer-zh-int8-2025-10-07.tar.bz2",
                "a071ee5419e14adb34d7f970ab98105a45e6608018b168f023ca2e4810744abe", 228_262_632,
            )),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16",
            name = "Zipformer CTC",
            detail = "中文 · 小模型",
            kind = SpeechModelKind.ASR,
            family = SpeechModelFamily.ZIPFORMER,
            files = listOf("model.int8.onnx", "tokens.txt"),
            artifact = LocalSpeechArtifact(artifact(
                "zipformer-ctc-small-zh-int8", "2025-07-16", ASR_RELEASE,
                "sherpa-onnx-zipformer-ctc-small-zh-int8-2025-07-16.tar.bz2",
                "6a71c0cc442ba85ac1455ca23e4561e2a1ef18e55269a184a649d54e9cd0524c", 50_536_402,
            )),
        ),
    )

    val tts: List<LocalSpeechModelSpec> = listOf(
        LocalSpeechModelSpec(
            id = "kokoro-int8-multi-lang-v1_1",
            name = "Kokoro v1.1",
            detail = "多语言 · 音色丰富",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.KOKORO,
            voices = 103,
            files = listOf(
                "model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-zh.txt",
                "date-zh.fst", "number-zh.fst", "phone-zh.fst",
            ),
            dirs = listOf("dict", "espeak-ng-data"),
            artifact = LocalSpeechArtifact(artifact(
                "kokoro-multilingual-int8", "v1_1", TTS_RELEASE, "kokoro-int8-multi-lang-v1_1.tar.bz2",
                "259c9c8bc906d6078e4e0570421885dabb68b539c2f970fcbb890a58eeaf3e9c", 147_052_523,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-piper-zh_CN-xiao_ya-medium-int8",
            name = "小雅（Piper）",
            detail = "中文女声 · 轻量",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            files = listOf(
                "zh_CN-xiao_ya-medium.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            artifact = LocalSpeechArtifact(artifact(
                "piper-xiaoya-int8", "", TTS_RELEASE, "vits-piper-zh_CN-xiao_ya-medium-int8.tar.bz2",
                "eab027e194e70289233cf12308373611fa4e2e96ef2d97354ef433ab663d831f", 14_016_124,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-piper-zh_CN-chaowen-medium-int8",
            name = "超文（Piper）",
            detail = "中文男声 · 轻量",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            files = listOf(
                "zh_CN-chaowen-medium.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            artifact = LocalSpeechArtifact(artifact(
                "piper-chaowen-int8", "", TTS_RELEASE, "vits-piper-zh_CN-chaowen-medium-int8.tar.bz2",
                "f5f7c8628427fbb259ea4b7ec1a9a822a0c04e3f267071f0abfa0610371d9e0c", 14_011_298,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-piper-zh_CN-huayan-medium",
            name = "花燕（Piper）",
            detail = "中文女声 · 流畅",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            files = listOf("zh_CN-huayan-medium.onnx", "tokens.txt"),
            dirs = listOf("espeak-ng-data"),
            artifact = LocalSpeechArtifact(artifact(
                "piper-huayan", "", TTS_RELEASE, "vits-piper-zh_CN-huayan-medium.tar.bz2",
                "dbdfec42b91d9cee31cce9ff4b3e9c305eb6fbf60546d071f7e46273554cce6b", 67_255_926,
            )),
        ),
        LocalSpeechModelSpec(
            id = "matcha-icefall-zh-baker",
            name = "Matcha 女声",
            detail = "中文 · 高品质",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.MATCHA,
            files = listOf(
                "model-steps-3.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst", "vocos-22khz-univ.onnx",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(
                archive = artifact(
                    "matcha-zh-baker", "", TTS_RELEASE, "matcha-icefall-zh-baker.tar.bz2",
                    "ae70096b19c6e283ea351a26b8a718ce6427c8bde8c1da22eb46a5478d39a69b", 75_455_267,
                ),
                extraFile = artifact(
                    "vocos-22khz", "", "vocoder-models", "vocos-22khz-univ.onnx",
                    "0574a135aa1db2de6e181050db2ec528496cacd4a4701fc5d7faf9f9804c0081", 53_884_024,
                ),
            ),
        ),
        LocalSpeechModelSpec(
            id = "vits-zh-aishell3",
            name = "AISHELL3",
            detail = "中文 · 174 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 174,
            files = listOf(
                "vits-aishell3.int8.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            artifact = LocalSpeechArtifact(artifact(
                "vits-zh-aishell3", "", TTS_RELEASE, "vits-zh-aishell3.tar.bz2",
                "c476bd76d7a25171014bdc1e3a38422f5af2045f43852d90dc4df67660482e20", 146_922_607,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-icefall-zh-aishell3",
            name = "AISHELL3（Icefall）",
            detail = "中文 · 174 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 174,
            files = listOf(
                "model.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            artifact = LocalSpeechArtifact(artifact(
                "vits-icefall-zh-aishell3", "", TTS_RELEASE, "vits-icefall-zh-aishell3.tar.bz2",
                "ab468db3a3308cdd861495e0db2f25d79418a0c00639f74944c7cdf5dd8c6ec1", 31_559_701,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-zh-hf-fanchen-C",
            name = "Fanchen-C",
            detail = "中文 · 187 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 187,
            files = listOf(
                "vits-zh-hf-fanchen-C.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(artifact(
                "vits-zh-hf-fanchen-C", "", TTS_RELEASE, "vits-zh-hf-fanchen-C.tar.bz2",
                "523aae3e6cf1bef3c05e2b0105d1ee15d53987a3bb559f78ba84fb7c4f990bd6", 119_326_431,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-zh-hf-keqing",
            name = "Keqing",
            detail = "中文 · 804 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 804,
            files = listOf(
                "keqing.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(artifact(
                "vits-zh-hf-keqing", "", TTS_RELEASE, "vits-zh-hf-keqing.tar.bz2",
                "1254af0201d730f8d3b94abe421902b3acd7507bd670030149ecb9c6f1a4af38", 120_592_220,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-zh-hf-theresa",
            name = "Theresa",
            detail = "中文 · 804 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 804,
            files = listOf(
                "theresa.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(artifact(
                "vits-zh-hf-theresa", "", TTS_RELEASE, "vits-zh-hf-theresa.tar.bz2",
                "f337638c49689e1d87135c4e224daa1aacc0109e784b1cf78eafb1b14a1d9e92", 120_596_617,
            )),
        ),
        LocalSpeechModelSpec(
            id = "vits-melo-tts-zh_en",
            name = "Melo 中英",
            detail = "中英双语 · 女声",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            files = listOf(
                "model.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(artifact(
                "vits-melo-tts-zh_en", "", TTS_RELEASE, "vits-melo-tts-zh_en.tar.bz2",
                "e58351ed7149f290a54534538badd4077cdbe6fddc964b24d0bee870415d1514", 167_006_755,
            )),
        ),
        LocalSpeechModelSpec(
            id = "matcha-icefall-zh-en",
            name = "Matcha 中英",
            detail = "中英双语 · 女声",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.MATCHA,
            files = listOf(
                "model-steps-3.onnx", "tokens.txt", "lexicon.txt",
                "date-zh.fst", "number-zh.fst", "phone-zh.fst", "vocos-16khz-univ.onnx",
            ),
            dirs = listOf("espeak-ng-data"),
            artifact = LocalSpeechArtifact(
                archive = artifact(
                    "matcha-zh-en", "", TTS_RELEASE, "matcha-icefall-zh-en.tar.bz2",
                    "271b804af570400d3bcdcb53bf6e53cc9f75180ee763b9f13eb5eaf2b0d086ef", 79_033_838,
                ),
                extraFile = artifact(
                    "vocos-16khz", "", "vocoder-models", "vocos-16khz-univ.onnx",
                    "b599142a1fb8ff03de3e84ac35ff537c619e56f4267a6fe894851a42844acf9e", 53_882_848,
                ),
            ),
        ),
        LocalSpeechModelSpec(
            id = "sherpa-onnx-vits-zh-ll",
            name = "VITS 多角色",
            detail = "中文 · 5 音色",
            kind = SpeechModelKind.TTS,
            family = SpeechModelFamily.VITS,
            voices = 5,
            files = listOf(
                "model.onnx", "tokens.txt", "lexicon.txt",
                "date.fst", "number.fst", "phone.fst",
            ),
            dirs = listOf("dict"),
            artifact = LocalSpeechArtifact(artifact(
                "sherpa-onnx-vits-zh-ll", "", TTS_RELEASE, "sherpa-onnx-vits-zh-ll.tar.bz2",
                "f7393d1bbc59709d5f52ea76cd5bceeec62f6a29f9c1f79ff64b4c15ec841f3a", 118_810_709,
            )),
        ),
    )

    val all: List<LocalSpeechModelSpec> = asr + tts

    /** 用户从本地导入的模型；只在 [loadUserModels] 后才可见。 */
    @Volatile
    private var userModels: List<LocalSpeechModelSpec> = emptyList()
    @Volatile
    private var userModelsLoaded = false

    fun userSpecs(kind: SpeechModelKind? = null): List<LocalSpeechModelSpec> =
        if (kind == null) userModels else userModels.filter { it.kind == kind }

    /** 读取 user_models.json；每个进程只读一次，导入或删除后由调用方强制 [reloadUserModels]。 */
    fun loadUserModels(root: File) {
        if (userModelsLoaded) return
        reloadUserModels(root)
    }

    fun reloadUserModels(root: File) {
        userModelsLoaded = true
        userModels = UserSpeechModelRegistry.load(root)
            .filter { entry -> File(root, entry.id).isDirectory }
            .map { it.toSpec() }
    }

    fun spec(id: String): LocalSpeechModelSpec? =
        (all + userModels).firstOrNull { it.id == id }

    fun spec(id: String, kind: SpeechModelKind): LocalSpeechModelSpec? =
        (all + userModels).firstOrNull { it.id == id && it.kind == kind }

    fun byId(id: String): LocalSpeechModelSpec = spec(id) ?: error("Unknown local speech model: $id")

    private fun artifact(id: String, version: String, release: String, name: String, sha256: String, size: Long) =
        VerifiedArtifact(
            id = id,
            version = version,
            fileName = name,
            url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/$release/$name",
            sha256 = sha256,
            sizeBytes = size,
            preferredUrls = listOf("https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/$release/$name"),
        )
}

internal fun asrSpec(settings: SpeechSettings): LocalSpeechModelSpec {
    LocalSpeechModelCatalog.spec(settings.localSpeech.asrModelId, SpeechModelKind.ASR)?.let { return it }
    val legacy = when (settings.asr) {
        AsrProvider.LOCAL_SENSEVOICE -> LocalAsrModel.SENSEVOICE_INT8
        else -> settings.localSpeech.asr
    }
    return LocalSpeechModelCatalog.byId(legacy.modelId)
}

internal fun ttsSpec(settings: SpeechSettings): LocalSpeechModelSpec {
    LocalSpeechModelCatalog.spec(settings.localSpeech.ttsModelId, SpeechModelKind.TTS)?.let { return it }
    val legacy = when (settings.tts) {
        TtsProvider.KOKORO -> LocalTtsModel.KOKORO_ZH
        TtsProvider.PIPER -> LocalTtsModel.PIPER_ZH
        TtsProvider.MATCHA -> LocalTtsModel.MATCHA_ZH
        else -> settings.localSpeech.tts
    }
    return LocalSpeechModelCatalog.byId(legacy.modelId)
}
