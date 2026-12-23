package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

/** 家居平台类型；Matter、米家、HomeKit、ESPHome 等经由 Home Assistant 进入。 */
@Serializable
enum class HomePlatform {
    TUYA,
    HOME_ASSISTANT,
    ;

    val displayName: String
        get() = when (this) {
            TUYA -> "Tuya"
            HOME_ASSISTANT -> "Home Assistant"
        }
}

@Serializable
enum class HomeDeviceCategory {
    AIR_CONDITIONER,
    CLIMATE,
    LIGHT,
    SWITCH,
    SENSOR,
    COVER,
    FAN,
    LOCK,
    VACUUM,
    MEDIA,
    CAMERA,
    OTHER,
}

@Serializable
enum class HomeCapabilityKind {
    TOGGLE,
    RANGE,
    ENUM,
    TEXT,
}

/**
 * 一台家居设备的一项归一化能力。
 *
 * [nativeKey] / [nativeType] 只用于写回平台，不展示给用户；涂鸦写命令要原始 code 和类型，
 * 归一化键（power / temperature …）只负责 UI 与 Agent 的稳定接口。
 */
@Serializable
data class HomeCapability(
    val key: String,
    val label: String = "",
    val kind: HomeCapabilityKind = HomeCapabilityKind.TEXT,
    val value: String = "",
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val unit: String = "",
    val options: List<String> = emptyList(),
    val writable: Boolean = true,
    val nativeKey: String = "",
    val nativeType: String = "",
)

@Serializable
data class HomeDevice(
    val id: String,
    val accountId: String,
    val platform: HomePlatform,
    /** 涂鸦 device_id 或 Home Assistant entity_id。 */
    val remoteId: String,
    val name: String,
    val category: HomeDeviceCategory = HomeDeviceCategory.OTHER,
    val room: String = "",
    val online: Boolean = true,
    val capabilities: List<HomeCapability> = emptyList(),
    val updatedAt: Long = 0L,
) {
    fun capability(key: String): HomeCapability? = capabilities.firstOrNull { it.key == key }
}

@Serializable
data class HomePlatformAccount(
    val id: String,
    val platform: HomePlatform,
    val name: String,
    /** 涂鸦为区域端点；Home Assistant 为实例根地址。 */
    val endpoint: String = "",
    /** 涂鸦 Access ID；Home Assistant 留空。 */
    val clientId: String = "",
    /** 涂鸦区域键 cn/us/eu/in；Home Assistant 留空。 */
    val region: String = "",
    /** Home Assistant 使用自签 HTTPS 时跳过证书校验；默认关闭。 */
    val insecureTls: Boolean = false,
    val enabled: Boolean = true,
    val lastSyncAt: Long? = null,
    val lastError: String? = null,
    val deviceCount: Int = 0,
)
