package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.runtime.AgentRunController
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/** OpenRouter 浏览器授权换到的是一把普通 API Key，不是可刷新的会话令牌，所以走 API Key 通道。 */
internal class OpenRouterBrowserKeyLogin(
    private val http: OAuthHttpClient = OAuthHttpClient(),
    private val callbackReceiver: () -> LoopbackAuthorizationReceiver = { LoopbackAuthorizationReceiver(port = 0) },
) {
    fun login(controller: AgentRunController, onPrompt: (ProviderLoginPrompt) -> Unit): String {
        val state = randomValue()
        val verifier = randomValue()
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )
        val receiver = try { callbackReceiver() } catch (_: java.io.IOException) {
            throw ProviderAuthException("oauth_callback_unavailable", "无法启动 OpenRouter 登录回调，请重试")
        }
        return receiver.use {
            val url = AUTHORIZE_URL.toHttpUrl().newBuilder()
                .addQueryParameter("callback_url", receiver.redirectUri)
                .addQueryParameter("code_challenge", challenge)
                .addQueryParameter("code_challenge_method", "S256")
                .addQueryParameter("state", state)
                .addQueryParameter("key_label", KEY_LABEL)
                .build()
            controller.throwIfCancelled()
            onPrompt(ProviderLoginPrompt(url.toString()))
            val code = receiver.awaitCode(state, controller)
            controller.throwIfCancelled()
            val response = http.postJson(EXCHANGE_URL, JSONObject()
                .put("code", code)
                .put("code_verifier", verifier)
                .put("code_challenge_method", "S256"), controller)
            if (!response.successful) {
                if (response.status == 403) {
                    throw ProviderAuthException("oauth_code_rejected", "授权码无效或已过期，请重新登录")
                }
                throw ProviderAuthException(
                    "oauth_request_failed",
                    "换取 OpenRouter API Key 失败（HTTP ${response.status}），请稍后重试",
                )
            }
            response.json.optString("key")
                .takeIf { it.length in 16..512 && it.startsWith("sk-or-") && it.none(Char::isWhitespace) }
                ?: throw ProviderAuthException("oauth_invalid_response", "授权服务返回的数据不完整")
        }
    }

    private fun randomValue(): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

    internal companion object {
        const val AUTHORIZE_URL = "https://openrouter.ai/auth"
        const val EXCHANGE_URL = "https://openrouter.ai/api/v1/auth/keys"
        const val KEY_LABEL = "Eta"
    }
}