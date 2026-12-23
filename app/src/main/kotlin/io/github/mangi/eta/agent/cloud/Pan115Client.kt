package io.github.mangi.eta.agent.cloud

import io.github.mangi.eta.data.repository.CloudDriveStore
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * 115 官方开放平台（proapi/passportapi/qrcodeapi）。
 *
 * 只发 App 自建的客户端身份：设备码授权 + 轮询 + 换令牌，全程没有网页 Cookie，也不读用户的账号密码。
 * 令牌过期用 refresh_token 换新（官方要求不要频繁刷新，所以只在 401 或临近过期时刷一次）。
 */
internal class Pan115Client(
    private val store: CloudDriveStore,
    private val http: CloudHttp = CloudHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val apiBase: String = API_BASE,
    private val authBase: String = AUTH_BASE,
    private val qrBase: String = QR_BASE,
) {

    fun connected(): Boolean = runCatching { store.load(CloudDriveProvider.Pan115)?.signedIn == true }.getOrDefault(false)

    fun loginStart(clientId: String, codeVerifier: String): QrLogin {
        val response = http.postForm(
            "$authBase/open/authDeviceCode",
            mapOf(
                "client_id" to clientId,
                "code_challenge" to Pan115Wire.codeChallenge(codeVerifier),
                "code_challenge_method" to "sha256",
            ),
        )
        return Pan115Wire.parseDeviceCode(response.json)
    }

    fun loginPoll(uid: String, time: Long, sign: String): QrLoginStatus {
        val response = http.get(
            "$qrBase/get/status/",
            query = mapOf("uid" to uid, "time" to time.toString(), "sign" to sign),
        )
        return Pan115Wire.parseQrStatus(response.json)
    }

    fun loginComplete(clientId: String, uid: String, codeVerifier: String): CloudDriveAccount {
        val response = http.postForm(
            "$authBase/open/deviceCodeToToken",
            mapOf("uid" to uid, "code_verifier" to codeVerifier),
        )
        val token = Pan115Wire.parseToken(response.json)
        store.save(
            CloudDriveCredential(
                provider = CloudDriveProvider.Pan115,
                accessToken = token.accessToken,
                refreshToken = token.refreshToken,
                clientId = clientId,
                expiresAtMillis = now() + token.expiresInSeconds * 1_000L,
            ),
        )
        return userInfo()
    }

    fun userInfo(): CloudDriveAccount = Pan115Wire.parseUserInfo(authorized { token -> userInfoCall(token) })

    fun list(cid: String, limit: Int, offset: Long): CloudDrivePage = Pan115Wire.parseFiles(
        authorized { token ->
            http.get(
                "$apiBase/open/ufile/files",
                bearer = token,
                query = mapOf(
                    "cid" to cid,
                    "limit" to limit.toString(),
                    "offset" to offset.toString(),
                    "show_dir" to "1",
                    "asc" to "1",
                    "o" to "file_name",
                ),
            )
        },
    )

    fun downloadUrl(pickCode: String): String = Pan115Wire.parseDownloadUrl(
        authorized { token ->
            http.postForm("$apiBase/open/ufile/downurl", mapOf("pick_code" to pickCode), bearer = token)
        },
        pickCode,
    )

    fun offlineAdd(urls: List<String>, dirId: String): JSONArray = Pan115Wire.parseOfflineAdd(
        authorized { token ->
            http.postForm(
                "$apiBase/open/offline/add_task_urls",
                mapOf("urls" to urls.joinToString("\n"), "wp_path_id" to dirId),
                bearer = token,
            )
        },
    )

    fun offlineList(page: Int, limit: Int = 20): List<CloudDriveOfflineTask> = Pan115Wire.parseOfflineTasks(
        authorized { token ->
            http.get(
                "$apiBase/open/offline/get_task_list",
                bearer = token,
                query = mapOf("page" to page.toString(), "limit" to limit.toString()),
            )
        },
    )

    fun disconnect() = store.clear(CloudDriveProvider.Pan115)

    private fun userInfoCall(token: String) = http.get("$apiBase/open/user/info", bearer = token)

    /**
     * 401 或"令牌过期"类返回换一次新令牌再重放；刷新失败就报会话失效，让用户去页面重连。
     * 官方注明刷新过于频繁会被限流，所以只在确实失败时走这条路，不做定时刷新。
     */
    private fun authorized(call: (String) -> CloudHttp.CloudResponse): JSONObject {
        val credential = store.load(CloudDriveProvider.Pan115)
            ?: throw CloudDriveException("CLOUD_DRIVE_NOT_CONNECTED", "115 还没有连接；先在云盘页扫码登录")
        val first = call(credential.accessToken)
        if (first.stateOk()) return first.json
        if (!Pan115Wire.isAuthFailure(first)) {
            throw Pan115Wire.apiError(first, "115")
        }
        val refreshed = refresh(credential)
        val retried = call(refreshed.accessToken)
        if (retried.stateOk()) return retried.json
        throw Pan115Wire.apiError(retried, "115")
    }

    private fun refresh(credential: CloudDriveCredential): CloudDriveCredential {
        if (credential.refreshToken.isBlank()) {
            throw CloudDriveException("CLOUD_DRIVE_SESSION_EXPIRED", "115 的登录已过期；请在云盘页重新扫码")
        }
        val response = http.postForm("$authBase/open/refreshToken", mapOf("refresh_token" to credential.refreshToken))
        val token = runCatching { Pan115Wire.parseToken(response.json) }.getOrElse {
            throw CloudDriveException("CLOUD_DRIVE_SESSION_EXPIRED", "115 的登录已过期；请在云盘页重新扫码")
        }
        val updated = credential.copy(
            accessToken = token.accessToken,
            refreshToken = token.refreshToken.ifBlank { credential.refreshToken },
            expiresAtMillis = now() + token.expiresInSeconds * 1_000L,
        )
        store.save(updated)
        return updated
    }

    private companion object {
        const val API_BASE = "https://proapi.115.com"
        const val AUTH_BASE = "https://passportapi.115.com"
        const val QR_BASE = "https://qrcodeapi.115.com"
    }
}

internal data class Pan115Token(val accessToken: String, val refreshToken: String, val expiresInSeconds: Long)

/** 纯解析层：单测只喂 JSON，不碰网络。 */
internal object Pan115Wire {

    /** 官方写法是 url_safe(base64(sha256(verifier)))，示例不带补位。 */
    fun codeChallenge(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(codeVerifier.toByteArray(Charsets.UTF_8))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun parseDeviceCode(json: JSONObject): QrLogin {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "115 没有返回二维码数据：${json.optString("message")}")
        val uid = data.optString("uid")
        val sign = data.optString("sign")
        val content = data.optString("qrcode")
        if (uid.isBlank() || sign.isBlank() || content.isBlank()) {
            // 应用无效时 115 返回 data:{}，真正原因只在 message 里（如「应用不存在」）。
            val detail = json.optString("message").ifBlank { json.optString("error") }
            throw CloudDriveException(
                "CLOUD_DRIVE_BAD_RESPONSE",
                if (detail.isBlank()) "115 返回的二维码数据不完整" else "115 拒绝生成二维码：$detail",
            )
        }
        return QrLogin(uid = uid, time = data.optLong("time"), sign = sign, content = content)
    }

    fun parseQrStatus(json: JSONObject): QrLoginStatus {
        val data = json.optJSONObject("data") ?: JSONObject()
        val status = data.optInt("status", -1)
        val message = data.optString("msg")
        // 115 的 status：0 等待扫码，1 已扫码待确认，2 已确认；过期由 msg 说明，status 不再前进。
        return when (status) {
            0 -> QrLoginStatus(QrLoginState.Waiting, message)
            1 -> QrLoginStatus(QrLoginState.Scanned, message)
            2 -> QrLoginStatus(QrLoginState.Confirmed, message)
            else -> if (message.isNotBlank()) QrLoginStatus(QrLoginState.Expired, message) else QrLoginStatus(QrLoginState.Waiting)
        }
    }

    fun parseToken(json: JSONObject): Pan115Token {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_AUTH_FAILED", "115 换取令牌失败：${json.optString("message")}")
        val access = data.optString("access_token")
        if (access.isBlank()) {
            throw CloudDriveException("CLOUD_DRIVE_AUTH_FAILED", "115 换取令牌失败：${json.optString("message")}")
        }
        return Pan115Token(
            accessToken = access,
            refreshToken = data.optString("refresh_token"),
            expiresInSeconds = data.optLong("expires_in", 7_200L),
        )
    }

    fun parseUserInfo(json: JSONObject): CloudDriveAccount {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "115 没有返回账号信息")
        val space = data.optJSONObject("rt_space_info")
        val vip = data.optJSONObject("vip_info")
        return CloudDriveAccount(
            provider = CloudDriveProvider.Pan115,
            displayName = data.optString("user_name").ifBlank { "115 用户" },
            userId = data.optLong("user_id").toString(),
            vipLevel = vip?.optString("level_name").orEmpty(),
            vipExpiresAtMillis = vip?.optLong("expire", 0L) ?: 0L,
            totalBytes = space?.optJSONObject("all_total")?.optLong("size", 0L) ?: 0L,
            usedBytes = space?.optJSONObject("all_use")?.optLong("size", 0L) ?: 0L,
            remainingBytes = space?.optJSONObject("all_remain")?.optLong("size", 0L) ?: 0L,
        )
    }

    fun parseFiles(json: JSONObject): CloudDrivePage {
        val array = json.optJSONArray("data") ?: JSONArray()
        val entries = buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("fid").ifBlank { item.optString("cid") }
                if (id.isBlank()) continue
                add(
                    CloudDriveEntry(
                        id = id,
                        name = item.optString("fn").ifBlank { item.optString("n") },
                        directory = item.optString("fc") == "0",
                        sizeBytes = item.optLong("fs", 0L),
                        pickCode = item.optString("pc"),
                        sha1 = item.optString("sha1"),
                        updatedAtMillis = item.optLong("upt", 0L) * 1_000L,
                    ),
                )
            }
        }
        val offset = json.optLong("offset", 0L)
        val count = json.optLong("count", -1L)
        val next = (offset + entries.size).takeIf { entries.isNotEmpty() && (count < 0 || offset + entries.size < count) }
        return CloudDrivePage(
            entries = entries,
            nextCursor = next?.toString(),
            total = count.takeIf { it >= 0 },
        )
    }

    fun parseDownloadUrl(json: JSONObject, pickCode: String): String {
        val data = json.optJSONObject("data")
            ?: throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "115 没有返回下载地址")
        val keys = data.keys()
        while (keys.hasNext()) {
            val item = data.optJSONObject(keys.next()) ?: continue
            if (pickCode.isBlank() || item.optString("pick_code") == pickCode) {
                val url = item.optJSONObject("url")?.optString("url").orEmpty()
                if (url.isNotBlank()) return url
            }
        }
        throw CloudDriveException("CLOUD_DRIVE_BAD_RESPONSE", "115 没有返回可用的下载地址（文件可能已被删除或仍在转码）")
    }

    fun parseOfflineAdd(json: JSONObject): JSONArray {
        val array = json.optJSONArray("data") ?: JSONArray()
        val result = JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val ok = item.optBoolean("state", false) || item.optInt("state", 0) == 1
            result.put(
                JSONObject()
                    .put("url", item.optString("url"))
                    .put("ok", ok)
                    .put("info_hash", item.optString("info_hash"))
                    .apply { if (!ok) put("message", item.optString("message")) },
            )
        }
        return result
    }

    fun parseOfflineTasks(json: JSONObject): List<CloudDriveOfflineTask> {
        val data = json.optJSONObject("data") ?: JSONObject()
        val tasks = data.optJSONArray("tasks") ?: JSONArray()
        return buildList {
            for (index in 0 until tasks.length()) {
                val item = tasks.optJSONObject(index) ?: continue
                add(
                    CloudDriveOfflineTask(
                        id = item.optString("info_hash").ifBlank { item.optString("delete_file_id") },
                        name = item.optString("name"),
                        url = item.optString("url"),
                        sizeBytes = item.optLong("size", 0L),
                        progressPercent = item.optInt("percentDone", 0),
                        status = item.optString("status"),
                        addedAtMillis = item.optLong("add_time", 0L) * 1_000L,
                    ),
                )
            }
        }
    }

    fun isAuthFailure(response: CloudHttp.CloudResponse): Boolean {
        val code = response.code()
        return code == 401 || code.toString().startsWith("401") || code == 99 ||
            response.message().contains("access_token", ignoreCase = true) ||
            response.message().contains("登录", ignoreCase = true)
    }

    fun apiError(response: CloudHttp.CloudResponse, provider: String): CloudDriveException {
        val message = response.message().ifBlank { "接口返回失败（HTTP ${response.status}）" }
        return CloudDriveException("CLOUD_DRIVE_API_ERROR", "$provider 返回：$message")
    }
}
