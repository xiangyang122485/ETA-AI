package io.github.mangi.eta.agent.cloud

import io.github.mangi.eta.core.DeviceLocalTime
import io.github.mangi.eta.data.repository.CloudDriveStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * 123 云盘开放平台（open-api.123pan.com）。
 *
 * 身份是开发者在开放平台申请的 Client ID / Secret，换成 Bearer 令牌；没有网页 Cookie 这条路。
 * 直链与在线播放依赖账号的直链流量/VIP，离线下载依赖开放平台给开发者开的权限——界面与结果里都如实标注。
 */
internal class Pan123Client(
    private val store: CloudDriveStore,
    private val http: CloudHttp = CloudHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val apiBase: String = API_BASE,
) {

    fun connected(): Boolean = runCatching { store.load(CloudDriveProvider.Pan123)?.signedIn == true }.getOrDefault(false)

    /** 用 Client ID/Secret 换令牌；换一次就把旧令牌顶掉，开放平台同一应用最多保留 3 个令牌。 */
    fun connect(clientId: String, clientSecret: String): CloudDriveAccount {
        val token = exchange(clientId, clientSecret)
        store.save(
            CloudDriveCredential(
                provider = CloudDriveProvider.Pan123,
                accessToken = token.accessToken,
                refreshToken = "",
                clientId = clientId,
                clientSecret = clientSecret,
                expiresAtMillis = token.expiresAtMillis,
            ),
        )
        return userInfo()
    }

    fun userInfo(): CloudDriveAccount = Pan123Wire.parseUserInfo(authorized { token -> userInfoCall(token) })

    fun list(parentFileId: String, limit: Int, lastFileId: String): CloudDrivePage = Pan123Wire.parseFiles(
        authorized { token ->
            http.getJson(
                "$apiBase/api/v2/file/list",
                bearer = token,
                platform = PLATFORM,
                query = mapOf(
                    "parentFileId" to parentFileId,
                    "limit" to limit.toString(),
                    "lastFileId" to lastFileId,
                    "trashed" to "false",
                ),
            )
        },
    )

    fun downloadUrl(fileId: String): String = Pan123Wire.parseDownloadUrl(
        authorized { token -> http.getJson("$apiBase/api/v1/file/download_info", bearer = token, platform = PLATFORM, query = mapOf("fileId" to fileId)) },
    )

    /** 直链需要账号有直链流量；没有时平台直接返回错误，界面另标 VIP 前提。 */
    fun directLink(fileId: String): String = Pan123Wire.parseDirectLink(
        authorized { token -> http.getJson("$apiBase/api/v1/direct-link/url", bearer = token, platform = PLATFORM, query = mapOf("fileID" to fileId)) },
    )

    fun offlineAdd(url: String, dirId: String): String = Pan123Wire.parseOfflineAdd(
        authorized { token ->
            val body = JSONObject().put("url", url)
            dirId.toLongOrNull()?.let { body.put("dirID", it) }
            http.postJson("$apiBase/api/v1/offline/download", body, bearer = token, platform = PLATFORM)
        },
    )

    fun offlineStatus(taskId: String): Pair<Double, Int> = Pan123Wire.parseOfflineStatus(
        authorized { token ->
            http.getJson(
                "$apiBase/api/v1/offline/download/process",
                bearer = token,
                platform = PLATFORM,
                query = mapOf("taskID" to taskId),
            )
        },
    )

    fun disconnect() = store.clear(CloudDriveProvider.Pan123)

    private fun userInfoCall(token: String) = http.getJson("$apiBase/api/v1/user/info", bearer = token, platform = PLATFORM)

    private fun exchange(clientId: String, clientSecret: String): Pan123Token {
        val body = JSONObject().put("clientID", clientId).put("clientSecret", clientSecret)
        val response = http.postJson("$apiBase/api/v1/access_token", body, platform = PLATFORM)
        if (response.code() != 0) throw Pan123Wire.apiError(response)
        return Pan123Wire.parseToken(response.json, now())
    }

    private fun authorized(call: (String) -> CloudHttp.CloudResponse): JSONObject {
        val credential = store.load(CloudDriveProvider.Pan123)
            ?: throw CloudDriveException("CLOUD_DRIVE_NOT_CONNECTED", "123 云盘还没有连接；先在云盘页填入开放平台凭证")
        val first = call(credential.accessToken)
        if (first.code() == 0) return first.json
        if (first.code() != 401) throw Pan123Wire.apiError(first)
        if (credential.clientId.isBlank() || credential.clientSecret.isBlank()) {
            throw CloudDriveException("CLOUD_DRIVE_SESSION_EXPIRED", "123 云盘的令牌已失效；请在云盘页重新连接")
        }
        val token = runCatching { exchange(credential.clientId, credential.clientSecret) }.getOrElse {
            throw CloudDriveException("CLOUD_DRIVE_SESSION_EXPIRED", "123 云盘的令牌已失效；请在云盘页重新连接")
        }
        store.save(
            credential.copy(accessToken = token.accessToken, expiresAtMillis = token.expiresAtMillis),
        )
        val retried = call(token.accessToken)
        if (retried.code() != 0) throw Pan123Wire.apiError(retried)
        return retried.json
    }

    private companion object {
        const val API_BASE = "https://open-api.123pan.com"
        const val PLATFORM = "open_platform"
    }
}

internal data class Pan123Token(val accessToken: String, val expiresAtMillis: Long)

internal object Pan123Wire {

    fun parseToken(json: JSONObject, nowMillis: Long): Pan123Token {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_AUTH_FAILED", "123 云盘换取令牌失败：${json.optString("message")}")
        val access = data.optString("accessToken")
        if (access.isBlank()) {
            throw CloudDriveException("CLOUD_DRIVE_AUTH_FAILED", "123 云盘换取令牌失败：${json.optString("message")}")
        }
        // expiredAt 带时区（如 2026-12-17T10:00:00+08:00）；解析不了就当作"只在 401 时刷新"。
        val expiresAt = DeviceLocalTime.parse(data.optString("expiredAt"))?.toEpochMilli()
            ?.takeIf { it > nowMillis } ?: 0L
        return Pan123Token(access, expiresAt)
    }

    fun parseUserInfo(json: JSONObject): CloudDriveAccount {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "123 云盘没有返回账号信息")
        val nickname = data.optString("nickname").ifBlank { data.optString("passport") }
        return CloudDriveAccount(
            provider = CloudDriveProvider.Pan123,
            displayName = nickname.ifBlank { "123 用户" },
            userId = data.optLong("uid").toString(),
            vipLevel = if (data.optBoolean("vip", false)) "VIP" else "",
            totalBytes = data.optLong("spacePermanent", 0L) + data.optLong("spaceTemp", 0L),
            usedBytes = data.optLong("spaceUsed", 0L),
        )
    }

    fun parseFiles(json: JSONObject): CloudDrivePage {
        val data = json.optJSONObject("data") ?: JSONObject()
        val array = data.optJSONArray("fileList") ?: JSONArray()
        val entries = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optLong("fileId", 0L)
                if (id <= 0L) continue
                add(
                    CloudDriveEntry(
                        id = id.toString(),
                        name = item.optString("filename"),
                        directory = item.optInt("type", 0) == 1,
                        sizeBytes = item.optLong("size", 0L),
                        sha1 = item.optString("etag"),
                        updatedAtMillis = parseLocalTime(item.optString("updateAt")),
                    ),
                )
            }
        }
        val last = data.optLong("lastFileId", -1L)
        return CloudDrivePage(
            entries = entries,
            nextCursor = last.takeIf { it > 0L && entries.isNotEmpty() }?.toString(),
        )
    }

    fun parseDownloadUrl(json: JSONObject): String {
        val url = json.optJSONObject("data")?.optString("downloadUrl").orEmpty()
        if (url.isBlank()) throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "123 云盘没有返回下载地址")
        return url
    }

    fun parseDirectLink(json: JSONObject): String {
        val url = json.optJSONObject("data")?.optString("url").orEmpty()
        if (url.isBlank()) {
            throw CloudDriveException(
                "CLOUD_DRIVE_DIRECT_LINK_UNAVAILABLE",
                "123 云盘没有返回直链；直链需要账号有直链流量（通常要 VIP），也可能还没在开放平台开启",
            )
        }
        return url
    }

    fun parseOfflineAdd(json: JSONObject): String {
        val taskId = json.optJSONObject("data")?.optLong("taskID", 0L) ?: 0L
        if (taskId <= 0L) {
            throw CloudDriveException("CLOUD_DRIVE_OFFLINE_REJECTED", "123 云盘没有受理这条离线任务；开放平台需要单独的离线下载权限")
        }
        return taskId.toString()
    }

    fun parseOfflineStatus(json: JSONObject): Pair<Double, Int> {
        val data = json.optJSONObject("data") ?: JSONObject()
        return data.optDouble("process", 0.0) to data.optInt("status", -1)
    }

    fun apiError(response: CloudHttp.CloudResponse): CloudDriveException {
        val code = response.code()
        val message = response.message().ifBlank { "接口返回失败（HTTP ${response.status}）" }
        // 限流与鉴权先看 HTTP 状态：429/401 的响应体里未必带业务 code。
        return when {
            response.status == 429 || code == 429 ->
                CloudDriveException("CLOUD_DRIVE_RATE_LIMITED", "123 云盘接口请求过于频繁，请稍后再试")
            response.status == 401 || code == 401 ->
                CloudDriveException("CLOUD_DRIVE_SESSION_EXPIRED", "123 云盘的令牌已失效；请在云盘页重新连接")
            else -> CloudDriveException("CLOUD_DRIVE_API_ERROR", "123 云盘返回：$message")
        }
    }

    /** 123 的时间没有时区标记，按东八区解释，与官方文档一致；解析本身仍走统一地基。 */
    private fun parseLocalTime(raw: String): Long {
        val text = raw.trim()
        if (text.isEmpty()) return 0L
        return (DeviceLocalTime.parse(text) ?: DeviceLocalTime.parse("$text +08:00"))?.toEpochMilli() ?: 0L
    }
}
