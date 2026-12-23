package io.github.mangi.eta.data.repository

import android.content.Context
import io.github.mangi.eta.agent.mcp.BuiltinQqMcp
import io.github.mangi.eta.agent.qq.QqBotGateway
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.QqBotMode
import io.github.mangi.eta.data.model.QqBotSettings
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal enum class QqTargetType { GROUP, PRIVATE, CHANNEL }

internal class QqBotException(val code: String, message: String) : Exception(message)

/**
 * QQ 机器人：官方开放平台与 OneBot v11。
 *
 * 官方模式用 AppID/AppSecret 换 access token，再走 sgroup 的群/私聊/频道消息接口；
 * OneBot 模式直接调 NapCat/Lagrange 的 HTTP API。凭据只进 Keystore。
 */
internal object QqBotRepository {
    @Volatile
    private lateinit var applicationContext: Context
    private lateinit var secretStore: DeviceSecretStore
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    fun init(context: Context) {
        applicationContext = context.applicationContext
        secretStore = DeviceSecretStore(applicationContext)
    }

    fun settingsFlow(): Flow<QqBotSettings> =
        SettingsDataStore.deviceSpaceSettingsFlow().map { it.qqBot }

    suspend fun settings(): QqBotSettings = settingsFlow().first()

    fun hasSecret(): Boolean = !secretStore.qqSecret().isNullOrBlank()

    suspend fun save(settings: QqBotSettings, secret: String?) {
        if (!secret.isNullOrBlank()) secretStore.setQqSecret(secret.trim())
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                qqBot = settings.copy(
                    appId = settings.appId.trim(),
                    oneBotBaseUrl = settings.oneBotBaseUrl.trim().trimEnd('/'),
                    lastError = null,
                ),
            ),
        )
        if (settings.enabled) {
            runCatching { BuiltinQqMcp.seedIfNeeded(applicationContext) }
        }
        QqBotGateway.restart()
    }

    suspend fun setEnabled(enabled: Boolean) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(qqBot = current.qqBot.copy(enabled = enabled)),
        )
        if (enabled) {
            runCatching { BuiltinQqMcp.seedIfNeeded(applicationContext) }
        }
        QqBotGateway.restart()
    }

    /** 供 WebSocket 网关复用已经缓存/刷新的官方令牌。 */
    suspend fun officialAccessToken(): String = withContext(Dispatchers.IO) {
        officialToken(settings())
    }

    /** 验证凭据：官方换 token，OneBot 取登录信息。 */
    suspend fun check(): String = withContext(Dispatchers.IO) {
        val settings = settings()
        try {
            val status = when (settings.mode) {
                QqBotMode.OFFICIAL -> {
                    officialToken(settings)
                    "QQ 开放平台授权成功"
                }
                QqBotMode.ONEBOT -> {
                    val info = oneBotLoginInfo(settings)
                    "OneBot 已连接：${info.optString("nickname").ifBlank { info.optString("user_id") }}"
                }
            }
            updateStatus(settings, status, null)
            status
        } catch (failure: Throwable) {
            updateStatus(settings, "", failure.message ?: failure.javaClass.simpleName)
            throw failure
        }
    }

    suspend fun send(targetType: QqTargetType, targetId: String, message: String): String =
        withContext(Dispatchers.IO) {
            val settings = settings()
            if (!settings.enabled) {
                throw QqBotException("QQ_DISABLED", "QQ 机器人未启用")
            }
            if (targetId.isBlank() || message.isBlank()) {
                throw QqBotException("INVALID_ARGUMENT", "目标与消息内容不能为空")
            }
            try {
                when (settings.mode) {
                    QqBotMode.OFFICIAL -> sendOfficial(settings, targetType, targetId, message)
                    QqBotMode.ONEBOT -> sendOneBot(settings, targetType, targetId, message)
                }
                val status = "已发送到 $targetId"
                updateStatus(settings, status, null)
                status
            } catch (failure: Throwable) {
                updateStatus(settings, "", failure.message ?: failure.javaClass.simpleName)
                throw failure
            }
        }

    // ---------------------------------------------------------------- official

    private fun officialToken(settings: QqBotSettings): String {
        val cached = secretStore.qqToken()
        if (!cached.isNullOrBlank()) {
            val json = runCatching { JSONObject(cached) }.getOrNull()
            val token = json?.optString("access_token").orEmpty()
            val expiresAt = json?.optLong("expires_at") ?: 0L
            if (token.isNotBlank() && expiresAt > System.currentTimeMillis() + 60_000) {
                return token
            }
        }
        if (settings.appId.isBlank()) {
            throw QqBotException("QQ_APP_ID_MISSING", "QQ 机器人 AppID 为空")
        }
        val secret = secretStore.qqSecret()
        if (secret.isNullOrBlank()) {
            throw QqBotException("QQ_SECRET_MISSING", "QQ 机器人 AppSecret 为空")
        }
        val body = JSONObject()
            .put("appId", settings.appId)
            .put("clientSecret", secret)
            .toString()
        val request = Request.Builder()
            .url("https://bots.qq.com/app/getAppAccessToken")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        val json = executeJson(request, "QQ_TOKEN_FAILED")
        val token = json.optString("access_token")
        if (token.isBlank()) {
            throw QqBotException(
                "QQ_TOKEN_FAILED",
                json.optString("message").ifBlank { "QQ 开放平台没有返回 access_token" },
            )
        }
        val expiresIn = json.optLong("expires_in", 7200L).coerceAtLeast(60L)
        secretStore.setQqToken(
            JSONObject()
                .put("access_token", token)
                .put("expires_at", System.currentTimeMillis() + expiresIn * 1000)
                .toString(),
        )
        return token
    }

    private fun sendOfficial(
        settings: QqBotSettings,
        targetType: QqTargetType,
        targetId: String,
        message: String,
    ) {
        val token = officialToken(settings)
        val path = when (targetType) {
            QqTargetType.GROUP -> "/v2/groups/$targetId/messages"
            QqTargetType.PRIVATE -> "/v2/users/$targetId/messages"
            QqTargetType.CHANNEL -> "/channels/$targetId/messages"
        }
        val body = JSONObject()
            .put("content", message)
            .put("msg_type", 0)
            .toString()
        val request = Request.Builder()
            .url("https://api.sgroup.qq.com$path")
            .header("Authorization", "QQBot $token")
            .post(body.toRequestBody(jsonMediaType))
            .build()
        executeJson(request, "QQ_SEND_FAILED")
    }

    // ---------------------------------------------------------------- onebot

    private fun oneBotLoginInfo(settings: QqBotSettings): JSONObject {
        val base = settings.oneBotBaseUrl
        if (base.isBlank()) {
            throw QqBotException("ONEBOT_URL_MISSING", "OneBot 地址为空")
        }
        val request = Request.Builder()
            .url("$base/get_login_info")
            .apply {
                secretStore.qqSecret()?.takeIf { it.isNotBlank() }?.let {
                    header("Authorization", "Bearer $it")
                }
            }
            .get()
            .build()
        val json = executeJson(request, "ONEBOT_CONNECT_FAILED")
        if (json.optString("status") != "ok") {
            throw QqBotException(
                "ONEBOT_CONNECT_FAILED",
                json.optString("message").ifBlank { "OneBot 返回失败" },
            )
        }
        return json.optJSONObject("data") ?: JSONObject()
    }

    private fun sendOneBot(
        settings: QqBotSettings,
        targetType: QqTargetType,
        targetId: String,
        message: String,
    ) {
        val base = settings.oneBotBaseUrl
        if (base.isBlank()) {
            throw QqBotException("ONEBOT_URL_MISSING", "OneBot 地址为空")
        }
        val path = when (targetType) {
            QqTargetType.GROUP -> "/send_group_msg"
            QqTargetType.PRIVATE -> "/send_private_msg"
            QqTargetType.CHANNEL -> throw QqBotException(
                "ONEBOT_CHANNEL_UNSUPPORTED",
                "OneBot v11 没有频道消息接口，请改用群聊或私聊",
            )
        }
        val body = JSONObject()
            .put(if (targetType == QqTargetType.GROUP) "group_id" else "user_id", targetId)
            .put("message", message)
            .toString()
        val request = Request.Builder()
            .url(base + path)
            .apply {
                secretStore.qqSecret()?.takeIf { it.isNotBlank() }?.let {
                    header("Authorization", "Bearer $it")
                }
            }
            .post(body.toRequestBody(jsonMediaType))
            .build()
        val json = executeJson(request, "ONEBOT_SEND_FAILED")
        if (json.optString("status") != "ok") {
            throw QqBotException(
                "ONEBOT_SEND_FAILED",
                json.optString("message").ifBlank { "OneBot 发送失败" },
            )
        }
    }

    // ---------------------------------------------------------------- shared

    private fun executeJson(request: Request, code: String): JSONObject {
        client.newCall(request).execute().use { response ->
            val text = response.body.string()
            val json = runCatching { JSONObject(text) }.getOrElse { JSONObject() }
            if (!response.isSuccessful) {
                throw QqBotException(
                    "${code}_HTTP_${response.code}",
                    json.optString("message").ifBlank { text.take(200) },
                )
            }
            return json
        }
    }

    private suspend fun updateStatus(settings: QqBotSettings, status: String, error: String?) {
        val current = SettingsDataStore.deviceSpaceSettings()
        SettingsDataStore.setDeviceSpaceSettings(
            current.copy(
                qqBot = current.qqBot.copy(
                    status = status,
                    lastError = error,
                    lastCheckedAt = System.currentTimeMillis(),
                ),
            ),
        )
    }
}
