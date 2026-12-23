package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 设备空间的访问令牌只以 Android Keystore 密文保存在 App 私有偏好中。 */
internal class DeviceSecretStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun token(deviceId: String): String? =
        decode(preferences.getString(tokenKey(deviceId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setToken(deviceId: String, token: String) {
        val normalized = token.trim()
        if (normalized.isBlank()) {
            check(preferences.edit().remove(tokenKey(deviceId)).commit()) { "设备令牌删除失败" }
            return
        }
        check(
            preferences.edit()
                .putString(tokenKey(deviceId), encode(normalized))
                .commit()
        ) { "设备令牌保存失败" }
    }

    @Synchronized
    fun privateKey(deviceId: String): String? =
        decode(preferences.getString(privateKeyKey(deviceId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setPrivateKey(deviceId: String, pem: String) {
        check(
            preferences.edit()
                .putString(privateKeyKey(deviceId), encode(pem))
                .commit()
        ) { "设备 SSH 私钥保存失败" }
    }

    @Synchronized
    fun sshPassword(hostId: String): String? =
        decode(preferences.getString(passwordKey(hostId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setSshPassword(hostId: String, password: String) {
        check(
            preferences.edit()
                .putString(passwordKey(hostId), encode(password))
                .commit()
        ) { "SSH 密码保存失败" }
    }

    /**
     * 家居平台账号的第二段凭据：涂鸦的 Access Secret、Home Assistant 的长期访问令牌。
     * 与设备令牌一样只以 Keystore 密文存放在 App 私有偏好里。
     */
    @Synchronized
    fun homeSecret(accountId: String): String? =
        decode(preferences.getString(homeSecretKey(accountId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setHomeSecret(accountId: String, value: String) {
        check(
            preferences.edit()
                .putString(homeSecretKey(accountId), encode(value))
                .commit()
        ) { "家居平台密钥保存失败" }
    }

    /** 涂鸦的 access/refresh token 与过期时间打包成 JSON 存放；Home Assistant 不用。 */
    @Synchronized
    fun homeToken(accountId: String): String? =
        decode(preferences.getString(homeTokenKey(accountId), null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setHomeToken(accountId: String, value: String) {
        check(
            preferences.edit()
                .putString(homeTokenKey(accountId), encode(value))
                .commit()
        ) { "家居平台令牌保存失败" }
    }

    /** QQ 机器人凭据：官方 AppSecret 或 OneBot Access Token。 */
    @Synchronized
    fun qqSecret(): String? =
        decode(preferences.getString(QQ_SECRET_KEY, null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setQqSecret(value: String) {
        check(preferences.edit().putString(QQ_SECRET_KEY, encode(value)).commit()) {
            "QQ 机器人密钥保存失败"
        }
    }

    /** QQ 开放平台的 access token 缓存，JSON 内含过期时间。 */
    @Synchronized
    fun qqToken(): String? =
        decode(preferences.getString(QQ_TOKEN_KEY, null))?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setQqToken(value: String) {
        check(preferences.edit().putString(QQ_TOKEN_KEY, encode(value)).commit()) {
            "QQ 机器人令牌保存失败"
        }
    }

    @Synchronized
    fun clearHome(accountId: String) {
        check(
            preferences.edit()
                .remove(homeSecretKey(accountId))
                .remove(homeTokenKey(accountId))
                .commit()
        ) { "家居平台密钥删除失败" }
    }

    @Synchronized
    fun clear(deviceId: String) {
        check(
            preferences.edit()
                .remove(tokenKey(deviceId))
                .remove(privateKeyKey(deviceId))
                .remove(passwordKey(deviceId))
                .commit()
        ) { "设备密钥删除失败" }
    }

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

    private fun tokenKey(deviceId: String): String = "token_$deviceId"

    private fun privateKeyKey(deviceId: String): String = "ssh_key_$deviceId"

    private fun passwordKey(hostId: String): String = "ssh_password_$hostId"

    private fun homeSecretKey(accountId: String): String = "home_secret_$accountId"

    private fun homeTokenKey(accountId: String): String = "home_token_$accountId"

    private companion object {
        const val PREFERENCES_NAME = "eta_device_secrets"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val KEY_ALIAS = "eta_device_tokens_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val QQ_SECRET_KEY = "qq_bot_secret"
        const val QQ_TOKEN_KEY = "qq_bot_token"
    }
}
