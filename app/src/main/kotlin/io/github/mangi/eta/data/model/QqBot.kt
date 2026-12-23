package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

@Serializable
enum class QqBotMode {
    /** QQ 开放平台官方机器人：AppID + AppSecret，消息走 api.sgroup.qq.com。 */
    OFFICIAL,

    /** OneBot v11（NapCat / Lagrange 等）：HTTP 地址 + Access Token。 */
    ONEBOT,
}

@Serializable
data class QqBotSettings(
    val enabled: Boolean = false,
    val mode: QqBotMode = QqBotMode.OFFICIAL,
    val appId: String = "",
    /** OneBot 的 HTTP API 根地址，例如 http://192.168.1.10:3000。 */
    val oneBotBaseUrl: String = "",
    val status: String = "",
    val lastError: String? = null,
    val lastCheckedAt: Long? = null,
    /** 三类接入目标各存一份，切换类型不会互相覆盖。 */
    val groupTargetId: String = "",
    val privateTargetId: String = "",
    val channelTargetId: String = "",
)
