package io.github.mangi.eta.ui.screens.voice

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.data.model.TtsProvider

internal data class SpeechVoicePreset(
    val id: String,
    @param:StringRes val name: Int,
    @param:StringRes val summary: Int? = null,
)

internal object SpeechVoicePresets {
    private val qwen = listOf(
        SpeechVoicePreset("Cherry", R.string.speech_voice_qwen_cherry, R.string.speech_voice_female),
        SpeechVoicePreset("Serena", R.string.speech_voice_qwen_serena, R.string.speech_voice_female),
        SpeechVoicePreset("Ethan", R.string.speech_voice_qwen_ethan, R.string.speech_voice_male),
        SpeechVoicePreset("Chelsie", R.string.speech_voice_qwen_chelsie, R.string.speech_voice_female),
        SpeechVoicePreset("Momo", R.string.speech_voice_qwen_momo, R.string.speech_voice_female),
        SpeechVoicePreset("Vivian", R.string.speech_voice_qwen_vivian, R.string.speech_voice_female),
        SpeechVoicePreset("Moon", R.string.speech_voice_qwen_moon, R.string.speech_voice_male),
        SpeechVoicePreset("Maia", R.string.speech_voice_qwen_maia, R.string.speech_voice_female),
        SpeechVoicePreset("Kai", R.string.speech_voice_qwen_kai, R.string.speech_voice_male),
        SpeechVoicePreset("Nofish", R.string.speech_voice_qwen_nofish, R.string.speech_voice_male),
        SpeechVoicePreset("Bella", R.string.speech_voice_qwen_bella, R.string.speech_voice_female),
        SpeechVoicePreset("Katerina", R.string.speech_voice_qwen_katerina, R.string.speech_voice_female),
        SpeechVoicePreset("Vincent", R.string.speech_voice_qwen_vincent, R.string.speech_voice_male),
        SpeechVoicePreset("Neil", R.string.speech_voice_qwen_neil, R.string.speech_voice_male),
        SpeechVoicePreset("Dylan", R.string.speech_voice_qwen_dylan, R.string.speech_voice_beijing_male),
        SpeechVoicePreset("Jada", R.string.speech_voice_qwen_jada, R.string.speech_voice_shanghai_female),
    )

    private val doubao = listOf(
        SpeechVoicePreset("zh_female_vv_uranus_bigtts", R.string.speech_voice_doubao_vv, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_xiaohe_uranus_bigtts", R.string.speech_voice_doubao_xiaohe, R.string.speech_voice_female),
        SpeechVoicePreset("zh_male_m191_uranus_bigtts", R.string.speech_voice_doubao_yunzhou, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_taocheng_uranus_bigtts", R.string.speech_voice_doubao_xiaotian, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_liufei_uranus_bigtts", R.string.speech_voice_doubao_liufei, R.string.speech_voice_male),
        SpeechVoicePreset("zh_female_qingxinnvsheng_uranus_bigtts", R.string.speech_voice_doubao_qingxin, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_cancan_uranus_bigtts", R.string.speech_voice_doubao_cancan, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_tianmeixiaoyuan_uranus_bigtts", R.string.speech_voice_doubao_xiaoyuan, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_tianmeitaozi_uranus_bigtts", R.string.speech_voice_doubao_taozi, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_shuangkuaisisi_uranus_bigtts", R.string.speech_voice_doubao_sisi, R.string.speech_voice_female),
        SpeechVoicePreset("zh_female_linjianvhai_uranus_bigtts", R.string.speech_voice_doubao_linjia, R.string.speech_voice_female),
        SpeechVoicePreset("zh_male_shaonianzixin_uranus_bigtts", R.string.speech_voice_doubao_zixin, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_wennuanahu_uranus_bigtts", R.string.speech_voice_doubao_ahu, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_ruyayichen_uranus_bigtts", R.string.speech_voice_doubao_yichen, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_jieshuoxiaoming_uranus_bigtts", R.string.speech_voice_doubao_xiaoming, R.string.speech_voice_male),
        SpeechVoicePreset("zh_male_shenyeboke_uranus_bigtts", R.string.speech_voice_doubao_podcast, R.string.speech_voice_male),
    )

    private val gemini = listOf(
        SpeechVoicePreset("Kore", R.string.speech_voice_gemini_kore, R.string.speech_voice_firm),
        SpeechVoicePreset("Puck", R.string.speech_voice_gemini_puck, R.string.speech_voice_upbeat),
        SpeechVoicePreset("Charon", R.string.speech_voice_gemini_charon, R.string.speech_voice_informative),
        SpeechVoicePreset("Aoede", R.string.speech_voice_gemini_aoede, R.string.speech_voice_breezy),
        SpeechVoicePreset("Zephyr", R.string.speech_voice_gemini_zephyr, R.string.speech_voice_bright),
        SpeechVoicePreset("Leda", R.string.speech_voice_gemini_leda, R.string.speech_voice_youthful),
        SpeechVoicePreset("Sulafat", R.string.speech_voice_gemini_sulafat, R.string.speech_voice_warm),
        SpeechVoicePreset("Achernar", R.string.speech_voice_gemini_achernar, R.string.speech_voice_soft),
    )

    private val minimax = listOf(
        SpeechVoicePreset("female-chengshu", R.string.speech_voice_minimax_mature, R.string.speech_voice_female),
        SpeechVoicePreset("female-tianmei", R.string.speech_voice_minimax_sweet, R.string.speech_voice_female),
        SpeechVoicePreset("female-shaonv", R.string.speech_voice_minimax_girl, R.string.speech_voice_female),
        SpeechVoicePreset("female-yujie", R.string.speech_voice_minimax_yujie, R.string.speech_voice_female),
        SpeechVoicePreset("male-qn-qingse", R.string.speech_voice_minimax_young, R.string.speech_voice_male),
        SpeechVoicePreset("male-qn-jingying", R.string.speech_voice_minimax_elite, R.string.speech_voice_male),
        SpeechVoicePreset("Chinese (Mandarin)_Reliable_Executive", R.string.speech_voice_minimax_executive, R.string.speech_voice_male),
        SpeechVoicePreset("Chinese (Mandarin)_News_Anchor", R.string.speech_voice_minimax_news, R.string.speech_voice_female),
    )

    private val mimo = listOf(
        SpeechVoicePreset("mimo_default", R.string.speech_voice_mimo_default),
        SpeechVoicePreset("冰糖", R.string.speech_voice_mimo_bingtang, R.string.speech_voice_chinese_female),
        SpeechVoicePreset("茉莉", R.string.speech_voice_mimo_moli, R.string.speech_voice_chinese_female),
        SpeechVoicePreset("苏打", R.string.speech_voice_mimo_suda, R.string.speech_voice_chinese_male),
        SpeechVoicePreset("白桦", R.string.speech_voice_mimo_baihua, R.string.speech_voice_chinese_male),
        SpeechVoicePreset("Mia", R.string.speech_voice_mimo_mia, R.string.speech_voice_english_female),
        SpeechVoicePreset("Chloe", R.string.speech_voice_mimo_chloe, R.string.speech_voice_english_female),
        SpeechVoicePreset("Milo", R.string.speech_voice_mimo_milo, R.string.speech_voice_english_male),
        SpeechVoicePreset("Dean", R.string.speech_voice_mimo_dean, R.string.speech_voice_english_male),
    )

    private val deepseek = listOf(
        SpeechVoicePreset("stella", R.string.speech_voice_deepseek_stella, R.string.speech_voice_female),
        SpeechVoicePreset("tide", R.string.speech_voice_deepseek_tide, R.string.speech_voice_male),
    )

    private val edge = listOf(
        SpeechVoicePreset("zh-CN-XiaoxiaoNeural", R.string.speech_voice_edge_xiaoxiao, R.string.speech_voice_female),
        SpeechVoicePreset("zh-CN-XiaoyiNeural", R.string.speech_voice_edge_xiaoyi, R.string.speech_voice_female),
        SpeechVoicePreset("zh-CN-YunxiNeural", R.string.speech_voice_edge_yunxi, R.string.speech_voice_male),
        SpeechVoicePreset("zh-CN-YunjianNeural", R.string.speech_voice_edge_yunjian, R.string.speech_voice_male),
        SpeechVoicePreset("zh-CN-XiaomengNeural", R.string.speech_voice_edge_xiaomeng, R.string.speech_voice_female),
    )

    val kokoroVoices = listOf(
        "af_maple", "af_sol", "bf_vale",
        "zf_001", "zf_002", "zf_003", "zf_004", "zf_005", "zf_006", "zf_007",
        "zf_008", "zf_017", "zf_018", "zf_019", "zf_021", "zf_022", "zf_023",
        "zf_024", "zf_026", "zf_027", "zf_028", "zf_032", "zf_036", "zf_038",
        "zf_039", "zf_040", "zf_042", "zf_043", "zf_044", "zf_046", "zf_047",
        "zf_048", "zf_049", "zf_051", "zf_059", "zf_060", "zf_067", "zf_070",
        "zf_071", "zf_072", "zf_073", "zf_074", "zf_075", "zf_076", "zf_077",
        "zf_078", "zf_079", "zf_083", "zf_084", "zf_085", "zf_086", "zf_087",
        "zf_088", "zf_090", "zf_092", "zf_093", "zf_094", "zf_099",
        "zm_009", "zm_010", "zm_011", "zm_012", "zm_013", "zm_014", "zm_015",
        "zm_016", "zm_020", "zm_025", "zm_029", "zm_030", "zm_031", "zm_033",
        "zm_034", "zm_035", "zm_037", "zm_041", "zm_045", "zm_050", "zm_052",
        "zm_053", "zm_054", "zm_055", "zm_056", "zm_057", "zm_058", "zm_061",
        "zm_062", "zm_063", "zm_064", "zm_065", "zm_066", "zm_068", "zm_069",
        "zm_080", "zm_081", "zm_082", "zm_089", "zm_091", "zm_095", "zm_096",
        "zm_097", "zm_098", "zm_100",
    )

    fun forProvider(provider: TtsProvider): List<SpeechVoicePreset> = when (provider) {
        TtsProvider.EDGE -> edge
        TtsProvider.KOKORO, TtsProvider.PIPER, TtsProvider.MATCHA, TtsProvider.LOCAL_MODEL -> emptyList()
        TtsProvider.QWEN -> qwen
        TtsProvider.DOUBAO -> doubao
        TtsProvider.GEMINI -> gemini
        TtsProvider.MINIMAX -> minimax
        TtsProvider.MIMO -> mimo
        TtsProvider.DEEPSEEK -> deepseek
        TtsProvider.OPENAI_COMPATIBLE, TtsProvider.NONE, TtsProvider.SYSTEM -> emptyList()
    }
}
