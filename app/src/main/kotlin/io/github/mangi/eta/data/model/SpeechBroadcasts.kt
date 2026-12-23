package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/** 播报内容的来源类型；每类可独立启停，并可覆盖语音服务、音色、语速与摘要。 */
@Serializable
enum class SpeechBroadcastType {
    /** 聊天页一轮回答结束后朗读最终回答。 */
    REPLY,

    /** 生成过程中按句子增量朗读。 */
    INCREMENTAL,

    /** 系统通知上的「朗读」动作：运行进展、定时任务、待批复。 */
    NOTIFICATION,

    /** 手动朗读剪贴板内容。 */
    CLIPBOARD,

    /** 手动朗读当前屏幕上的文字。 */
    SCREEN,

    /** 多智能体协作中各角色的发言。 */
    TEAM,
}

@Serializable
data class SpeechBroadcastConfig(
    val enabled: Boolean = false,
    /** 只播摘要（首段，跳过代码与表格）。 */
    val summaryOnly: Boolean = false,
    /** 覆盖播报服务；null 表示跟随语音设置里的默认服务。 */
    val tts: TtsProvider? = null,
    /** 覆盖音色；空串表示跟随该服务当前音色。 */
    val voice: String = "",
    /** 覆盖语速；null 表示跟随。 */
    val speed: Float? = null,
)

@Serializable
data class SpeechBroadcastSettings(
    val master: Boolean = false,
    val types: Map<SpeechBroadcastType, SpeechBroadcastConfig> = emptyMap(),
)

/** 总开关；旧版本没写过 [SpeechSettings.broadcasts] 时沿用两个旧开关，不改写旧字段。 */
val SpeechSettings.broadcastMaster: Boolean
    get() = broadcasts?.master ?: (autoSpeak || chatAutoSpeak)

fun SpeechSettings.broadcastFor(type: SpeechBroadcastType): SpeechBroadcastConfig =
    broadcasts?.types?.get(type)
        // 迁移前「聊天自动朗读」就是唯一的播报类型，默认给回复类型打开。
        ?: SpeechBroadcastConfig(enabled = type == SpeechBroadcastType.REPLY)

fun SpeechSettings.broadcastActive(type: SpeechBroadcastType): Boolean {
    val config = broadcastFor(type)
    return broadcastMaster && config.enabled && (config.tts ?: tts) != TtsProvider.NONE
}

fun SpeechSettings.withBroadcastMaster(enabled: Boolean): SpeechSettings =
    copy(broadcasts = (broadcasts ?: SpeechBroadcastSettings()).copy(master = enabled))

fun SpeechSettings.withBroadcastConfig(
    type: SpeechBroadcastType,
    config: SpeechBroadcastConfig,
): SpeechSettings {
    val current = broadcasts ?: SpeechBroadcastSettings()
    return copy(broadcasts = current.copy(types = current.types + (type to config)))
}

/** 把旧版两个开关并进新总开关后清掉旧字段，只在用户显式保存播报设置时调用。 */
fun SpeechSettings.migrateLegacyBroadcasts(): SpeechSettings =
    if (broadcasts != null) this
    else copy(
        autoSpeak = false,
        chatAutoSpeak = false,
        broadcasts = SpeechBroadcastSettings(master = autoSpeak || chatAutoSpeak),
    )
