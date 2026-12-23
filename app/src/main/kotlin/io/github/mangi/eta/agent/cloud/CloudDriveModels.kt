package io.github.mangi.eta.agent.cloud

/** 接入的是官方开放平台，不碰网页 Cookie：115 走设备码授权，123 走开发者凭证换令牌。 */
internal enum class CloudDriveProvider(val id: String) {
    Pan115("115"),
    Pan123("123"),
    ;

    companion object {
        fun fromId(raw: String?): CloudDriveProvider? =
            raw?.trim()?.let { id -> entries.firstOrNull { it.id == id } }
    }
}

internal class CloudDriveException(val code: String, message: String) : Exception(message)

/** 一份账号的连接材料；令牌字段只在 Keystore 密文里落盘，界面与工具结果都不回显。 */
internal data class CloudDriveCredential(
    val provider: CloudDriveProvider,
    val accessToken: String = "",
    val refreshToken: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val expiresAtMillis: Long = 0L,
) {
    val signedIn: Boolean get() = accessToken.isNotBlank()
}

/** 列表里的一条；`id` 是各家用来的文件标识，`pickCode` 只有 115 下载地址接口需要。 */
internal data class CloudDriveEntry(
    val id: String,
    val name: String,
    val directory: Boolean,
    val sizeBytes: Long,
    val pickCode: String = "",
    val sha1: String = "",
    val updatedAtMillis: Long = 0L,
)

/** 游标口径：115 是 offset 数字，123 是上一页的 lastFileId；`nextCursor` 为空表示到底了。 */
internal data class CloudDrivePage(
    val entries: List<CloudDriveEntry>,
    val nextCursor: String? = null,
    val total: Long? = null,
)

internal data class CloudDriveAccount(
    val provider: CloudDriveProvider,
    val displayName: String,
    val userId: String = "",
    val vipLevel: String = "",
    val vipExpiresAtMillis: Long = 0L,
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val remainingBytes: Long = 0L,
)

internal data class CloudDriveOfflineTask(
    val id: String,
    val name: String,
    val url: String = "",
    val sizeBytes: Long = 0L,
    val progressPercent: Int = 0,
    val status: String = "",
    val addedAtMillis: Long = 0L,
)

internal data class QrLogin(
    val uid: String,
    val time: Long,
    val sign: String,
    val content: String,
)

internal enum class QrLoginState { Waiting, Scanned, Confirmed, Expired }

internal data class QrLoginStatus(val state: QrLoginState, val message: String = "")
