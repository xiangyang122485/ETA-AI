package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** MCP 凭据只以 Android Keystore 密文保存在 App 私有偏好中。 */
internal class McpSecretStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun bearerToken(serverId: String): String? =
        decode(preferences.getString(tokenKey(serverId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setBearerToken(serverId: String, token: String) {
        val normalized = token.trim()
        if (normalized.isBlank()) {
            clear(serverId)
            return
        }
        check(
            preferences.edit()
            .putString(tokenKey(serverId), encode(normalized))
            .commit()
        ) { "MCP 凭据保存失败" }
    }

    /** stdio 服务器的工作环境与凭据同性质：整块密文落偏好，数据库里不留任何值。 */
    @Synchronized
    fun environment(serverId: String): Map<String, String> = decodeMap(envKey(serverId))

    @Synchronized
    fun setEnvironment(serverId: String, environment: Map<String, String>) {
        if (environment.isEmpty()) {
            clearEnvironment(serverId)
            return
        }
        val payload = JSONObject().apply {
            environment.forEach { (key, value) -> put(key, value) }
        }.toString()
        check(
            preferences.edit()
            .putString(envKey(serverId), encode(payload))
            .commit()
        ) { "MCP 环境变量保存失败" }
    }

    @Synchronized
    fun clearEnvironment(serverId: String) {
        check(preferences.edit().remove(envKey(serverId)).commit()) { "MCP 环境变量删除失败" }
    }

    /** HTTP 服务器的自定义请求头；头名在数据库里，头值只在这里的密文里。 */
    @Synchronized
    fun headers(serverId: String): Map<String, String> = decodeMap(headersKey(serverId))

    @Synchronized
    fun setHeaders(serverId: String, headers: Map<String, String>) {
        if (headers.isEmpty()) {
            clearHeaders(serverId)
            return
        }
        check(
            preferences.edit()
            .putString(headersKey(serverId), encode(encodeMap(headers)))
            .commit()
        ) { "MCP 请求头保存失败" }
    }

    @Synchronized
    fun clearHeaders(serverId: String) {
        check(preferences.edit().remove(headersKey(serverId)).commit()) { "MCP 请求头删除失败" }
    }

    @Synchronized
    fun clearToken(serverId: String) {
        check(preferences.edit().remove(tokenKey(serverId)).commit()) { "MCP 凭据删除失败" }
    }

    /** URL 查询参数里的密钥（高德 key、百度 ak 这类）；参数名在数据库，值只在这里。 */
    @Synchronized
    fun urlKey(serverId: String): String? =
        decode(preferences.getString(urlKeyKey(serverId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setUrlKey(serverId: String, value: String) {
        val normalized = value.trim()
        if (normalized.isBlank()) {
            clearUrlKey(serverId)
            return
        }
        check(
            preferences.edit()
            .putString(urlKeyKey(serverId), encode(normalized))
            .commit()
        ) { "MCP URL 参数密钥保存失败" }
    }

    @Synchronized
    fun clearUrlKey(serverId: String) {
        check(preferences.edit().remove(urlKeyKey(serverId)).commit()) { "MCP URL 参数密钥删除失败" }
    }

    /** 浏览器授权换到的会话令牌；整块 JSON 只在这里的密文里，数据库不落任何字段。 */
    @Synchronized
    fun oauth(serverId: String): String? =
        decode(preferences.getString(oauthKey(serverId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setOAuth(serverId: String, payload: String) {
        check(
            preferences.edit()
            .putString(oauthKey(serverId), encode(payload))
            .commit()
        ) { "MCP 登录凭据保存失败" }
    }

    @Synchronized
    fun clearOAuth(serverId: String) {
        check(preferences.edit().remove(oauthKey(serverId)).commit()) { "MCP 登录凭据删除失败" }
    }

    @Synchronized
    fun clear(serverId: String) {
        check(
            preferences.edit()
            .remove(tokenKey(serverId))
            .remove(headersKey(serverId))
            .remove(oauthKey(serverId))
            .remove(urlKeyKey(serverId))
            .commit()
        ) { "MCP 凭据删除失败" }
    }

    private fun decodeMap(key: String): Map<String, String> {
        val json = decode(preferences.getString(key, null)) ?: return emptyMap()
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return emptyMap()
        return obj.keys().asSequence().associateWith { obj.optString(it) }
    }

    private fun encodeMap(values: Map<String, String>): String =
        JSONObject().apply {
            values.forEach { (key, value) -> put(key, value) }
        }.toString()

    private fun encode(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decode(encoded: String?): String? {
        if (encoded.isNullOrBlank()) return null
        return runCatching {
            val payload = Base64.decode(encoded, Base64.NO_WRAP)
            require(payload.size > GCM_IV_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(GCM_TAG_BITS, payload, 0, GCM_IV_BYTES),
            )
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES)
                .toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER).run {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
            )
            generateKey()
        }
    }

    private fun tokenKey(serverId: String): String = "bearer_$serverId"

    private fun envKey(serverId: String): String = "env_$serverId"

    private fun headersKey(serverId: String): String = "headers_$serverId"

    private fun oauthKey(serverId: String): String = "oauth_$serverId"

    private fun urlKeyKey(serverId: String): String = "urlkey_$serverId"

    private companion object {
        const val PREFERENCES_NAME = "eta_mcp_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "eta_mcp_credentials_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
    }
}
