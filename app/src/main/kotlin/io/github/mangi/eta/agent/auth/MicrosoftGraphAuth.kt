package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.mcp.McpOAuthCredential
import io.github.mangi.eta.agent.mcp.McpOAuthException
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.IOException
import okhttp3.Request
import org.json.JSONObject

/** 设备代码流开始后，界面需要展示给用户的那几项。 */
internal data class MicrosoftDeviceCode(
    val deviceCode: String,
    val userCode: String,
    /** 优先 `verification_uri_complete`：带着验证码，用户打开后不用再手输。 */
    val verificationUri: String,
    val expiresInSeconds: Long,
    val intervalSeconds: Long,
)

internal data class MicrosoftAccount(
    val address: String,
    val displayName: String,
)

/**
 * Microsoft 登录只用到两个动作：表单 POST（devicecode / token）和带 Bearer 的 GET（/me）。
 * 抽成接口是为了单测能完整跑通轮询状态机，而不真的连微软。
 */
internal interface MicrosoftAuthHttp {
    fun postForm(
        url: String,
        form: Map<String, String>,
        controller: AgentRunController,
    ): OAuthHttpResponse

    fun get(
        url: String,
        bearerToken: String,
        controller: AgentRunController,
    ): OAuthHttpResponse
}

/**
 * 微软账户的 OAuth2 设备代码登录。
 *
 * 与 [io.github.mangi.eta.agent.mcp.McpOAuth] 分开：MCP 动态注册要回调地址，
 * 而 Entra 这里是用户自己登记好的公共客户端，只需要 device code + 轮询。
 * 凭据仍按 [McpOAuthCredential] 存进 Keystore，刷新由 [refresh] 负责。
 */
internal object MicrosoftGraphAuth {
    const val CLIENT_ID = "1aca7b50-1ce7-4510-97da-0b41b3527ff1"

    /**
     * 设备代码流要求租户明确：`common` / `organizations` 会直接回 AADSTS50059。
     * 这是 Entra 里「Eta」应用所在的目录（概述页的「目录(租户) ID」），不是对象 ID。
     */
    /**
     * 用 `common` 而不是固定租户：个人 Outlook 邮箱走的是个人帐户目录，
     * 填租户 ID 会让 QQ/外部地址变成访客（`#EXT#`），访客在 Graph 里没有邮箱。
     */
    const val TENANT = "common"
    const val GRAPH_RESOURCE = "https://graph.microsoft.com"
    const val SCOPE = "offline_access https://graph.microsoft.com/User.Read " +
        "https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/Mail.Send"

    const val DEVICE_CODE_ENDPOINT =
        "https://login.microsoftonline.com/$TENANT/oauth2/v2.0/devicecode"
    const val TOKEN_ENDPOINT = "https://login.microsoftonline.com/$TENANT/oauth2/v2.0/token"
    const val ISSUER = "https://login.microsoftonline.com/$TENANT/v2.0"
    const val ME_ENDPOINT =
        "https://graph.microsoft.com/v1.0/me?\$select=displayName,mail,userPrincipalName"

    private const val DEFAULT_EXPIRES_SECONDS = 900L
    private const val DEFAULT_INTERVAL_SECONDS = 5L
    private const val MAX_EXPIRES_SECONDS = 3_600L
    private const val MAX_INTERVAL_SECONDS = 120L

    fun startDeviceCode(
        controller: AgentRunController,
        http: MicrosoftAuthHttp = DefaultMicrosoftAuthHttp,
    ): MicrosoftDeviceCode {
        controller.throwIfCancelled()
        val response = http.postForm(
            DEVICE_CODE_ENDPOINT,
            mapOf("client_id" to CLIENT_ID, "scope" to SCOPE),
            controller,
        )
        val json = response.json
        if (!response.successful) {
            val detail = json.text("error_description").ifBlank { json.text("error") }
            throw McpOAuthException(
                "oauth_request_failed",
                buildString {
                    append("无法开始 Microsoft 登录（HTTP ${response.status}）")
                    if (detail.isNotBlank()) append("：").append(detail.take(200))
                },
            )
        }
        val deviceCode = json.text("device_code")
        val userCode = json.text("user_code")
        val verificationUri = json.text("verification_uri_complete")
            .ifBlank { json.text("verification_uri") }
        if (deviceCode.isBlank() || userCode.isBlank() || verificationUri.isBlank()) {
            throw McpOAuthException("oauth_invalid_response", "Microsoft 返回的登录信息不完整")
        }
        return MicrosoftDeviceCode(
            deviceCode = deviceCode,
            userCode = userCode,
            verificationUri = verificationUri,
            expiresInSeconds = json.optLong("expires_in", DEFAULT_EXPIRES_SECONDS)
                .coerceIn(60L, MAX_EXPIRES_SECONDS),
            intervalSeconds = json.optLong("interval", DEFAULT_INTERVAL_SECONDS)
                .coerceIn(1L, MAX_INTERVAL_SECONDS),
        )
    }

    /**
     * 轮询直到用户在浏览器里完成授权。
     *
     * [waitMillis] 与 [nowNanos] 可注入：单测不需要真的等 5 秒，也不必依赖真实时钟。
     */
    fun pollForToken(
        device: MicrosoftDeviceCode,
        controller: AgentRunController,
        http: MicrosoftAuthHttp = DefaultMicrosoftAuthHttp,
        waitMillis: (Long) -> Unit = { controller.awaitRetryDelay(it) },
        nowNanos: () -> Long = System::nanoTime,
    ): McpOAuthCredential {
        var intervalSeconds = device.intervalSeconds.coerceAtLeast(1L)
        val deadline = nowNanos() + device.expiresInSeconds * 1_000_000_000L
        while (true) {
            val remainingMs = (deadline - nowNanos()) / 1_000_000L
            if (remainingMs <= 0L) throw expired()
            waitMillis(minOf(intervalSeconds * 1_000L, remainingMs))
            controller.throwIfCancelled()
            if (nowNanos() >= deadline) throw expired()
            val response = try {
                http.postForm(
                    TOKEN_ENDPOINT,
                    mapOf(
                        "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
                        "client_id" to CLIENT_ID,
                        "device_code" to device.deviceCode,
                    ),
                    controller,
                )
            } catch (failure: McpOAuthException) {
                if (failure.code != "oauth_network_error") throw failure
                intervalSeconds = maxOf(intervalSeconds, (intervalSeconds * 2).coerceAtMost(120L))
                continue
            }
            if (response.successful) {
                return credentialFromToken(response.json, device)
            }
            when (response.json.text("error")) {
                "authorization_pending" -> Unit
                "slow_down" -> intervalSeconds += 5L
                "access_denied", "authorization_declined" ->
                    throw McpOAuthException("oauth_access_denied", "登录未获授权")
                "expired_token", "code_expired" -> throw expired()
                else -> {
                    val detail = response.json.text("error_description")
                        .ifBlank { response.json.text("error") }
                    throw McpOAuthException(
                        "oauth_request_failed",
                        buildString {
                            append("Microsoft 登录失败（HTTP ${response.status}）")
                            if (detail.isNotBlank()) append("：").append(detail.take(200))
                        },
                    )
                }
            }
        }
    }

    fun refresh(
        credential: McpOAuthCredential,
        controller: AgentRunController = AgentRunController(),
        http: MicrosoftAuthHttp = DefaultMicrosoftAuthHttp,
    ): McpOAuthCredential {
        val refreshToken = credential.refreshToken?.takeIf { it.isNotBlank() }
            ?: throw McpOAuthException("oauth_session_expired", "登录已失效，请重新登录")
        val response = http.postForm(
            credential.tokenEndpoint.ifBlank { TOKEN_ENDPOINT },
            mapOf(
                "grant_type" to "refresh_token",
                "client_id" to credential.clientId.ifBlank { CLIENT_ID },
                "refresh_token" to refreshToken,
            ),
            controller,
        )
        if (!response.successful) {
            val error = response.json.text("error")
            throw if (error in SESSION_EXPIRED_ERRORS) {
                McpOAuthException("oauth_session_expired", "登录已失效，请重新登录")
            } else {
                McpOAuthException(
                    "oauth_request_failed",
                    "刷新 Microsoft 登录失败（HTTP ${response.status}），请稍后重试",
                )
            }
        }
        val json = response.json
        val accessToken = json.text("access_token")
        if (accessToken.isBlank()) {
            throw McpOAuthException("oauth_invalid_response", "Microsoft 返回的登录凭据不完整")
        }
        return credential.copy(
            accessToken = accessToken,
            refreshToken = json.text("refresh_token").takeIf { it.isNotBlank() }
                ?: refreshToken,
            expiresAt = json.expiresAt(),
            scope = json.text("scope").takeIf { it.isNotBlank() } ?: credential.scope,
        )
    }

    fun fetchAccount(
        accessToken: String,
        controller: AgentRunController,
        http: MicrosoftAuthHttp = DefaultMicrosoftAuthHttp,
    ): MicrosoftAccount {
        val response = http.get(ME_ENDPOINT, accessToken, controller)
        if (!response.successful) {
            val detail = response.json
                .optJSONObject("error")
                ?.text("message")
                .orEmpty()
            throw McpOAuthException(
                if (response.status == 403) "oauth_scope_missing" else "oauth_request_failed",
                buildString {
                    append("无法读取 Microsoft 账户信息（HTTP ${response.status}）")
                    if (response.status == 403) {
                        append("；请确认已授予 User.Read 并完成管理员同意")
                    } else if (detail.isNotBlank()) {
                        append("：").append(detail.take(200))
                    }
                },
            )
        }
        val json = response.json
        val address = json.text("mail").ifBlank { json.text("userPrincipalName") }
        return MicrosoftAccount(
            address = address,
            displayName = json.text("displayName"),
        )
    }

    private fun credentialFromToken(
        json: JSONObject,
        device: MicrosoftDeviceCode,
    ): McpOAuthCredential {
        val accessToken = json.text("access_token")
        if (accessToken.isBlank()) {
            throw McpOAuthException("oauth_invalid_response", "Microsoft 返回的登录凭据不完整")
        }
        val tokenType = json.text("token_type")
        if (tokenType.isNotBlank() && !tokenType.equals("Bearer", ignoreCase = true)) {
            throw McpOAuthException("oauth_invalid_response", "Microsoft 返回了不支持的令牌类型")
        }
        return McpOAuthCredential(
            accessToken = accessToken,
            refreshToken = json.text("refresh_token").takeIf { it.isNotBlank() },
            expiresAt = json.expiresAt(),
            clientId = CLIENT_ID,
            clientSecret = null,
            tokenEndpoint = TOKEN_ENDPOINT,
            authorizationEndpoint = device.verificationUri,
            issuer = ISSUER,
            scope = json.text("scope").takeIf { it.isNotBlank() } ?: SCOPE,
            resource = GRAPH_RESOURCE,
            tokenEndpointAuthMethod = "none",
        )
    }

    private fun expired() = McpOAuthException("oauth_login_expired", "验证码已过期，请重新登录")

    private fun JSONObject.text(key: String): String =
        optString(key).takeUnless { it == "null" }.orEmpty().trim()

    private fun JSONObject.expiresAt(): Long? {
        val seconds = optLong("expires_in", -1L)
        if (seconds <= 0L) return null
        return System.currentTimeMillis() + seconds.coerceAtMost(31_536_000L) * 1_000L
    }

    private val SESSION_EXPIRED_ERRORS = setOf(
        "invalid_grant",
        "invalid_refresh_token",
        "expired_token",
        "interaction_required",
    )
}

/** 默认实现：表单走 [OAuthHttpClient]，GET 走通用客户端并同样登记取消。 */
private object DefaultMicrosoftAuthHttp : MicrosoftAuthHttp {
    private val forms = OAuthHttpClient()

    override fun postForm(
        url: String,
        form: Map<String, String>,
        controller: AgentRunController,
    ): OAuthHttpResponse = try {
        forms.post(url, form, controller)
    } catch (failure: ProviderAuthException) {
        throw McpOAuthException(
            failure.code,
            failure.message ?: "无法连接 Microsoft 登录服务，请检查网络后重试",
        )
    }

    override fun get(
        url: String,
        bearerToken: String,
        controller: AgentRunController,
    ): OAuthHttpResponse {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Authorization", "Bearer $bearerToken")
            .get()
            .build()
        val call = AgentHttpClient.client.newCall(request)
        val binding = controller.register(call::cancel)
        try {
            controller.throwIfCancelled()
            return call.execute().use { response ->
                controller.throwIfCancelled()
                val body = response.body.source()
                body.request(MAX_BYTES + 1L)
                if (body.buffer.size > MAX_BYTES) {
                    throw McpOAuthException("oauth_response_too_large", "Microsoft 返回的数据过大")
                }
                OAuthHttpResponse(
                    response.code,
                    runCatching { JSONObject(body.readUtf8().ifBlank { "{}" }) }.getOrElse {
                        throw McpOAuthException(
                            "oauth_invalid_response",
                            "Microsoft 返回了无效响应（HTTP ${response.code}）",
                        )
                    },
                )
            }
        } catch (failure: McpOAuthException) {
            throw failure
        } catch (failure: IOException) {
            controller.throwIfCancelled()
            throw McpOAuthException("oauth_network_error", "无法连接 Microsoft Graph，请检查网络后重试")
        } finally {
            binding.close()
        }
    }

    private const val MAX_BYTES = 262_144L
}