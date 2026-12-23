package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mangi.eta.agent.cloud.CloudDriveCredential
import io.github.mangi.eta.agent.cloud.CloudDriveProvider
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * 云盘凭据与 MCP 凭据同一条纪律：整块 JSON 只以 Android Keystore 密文保存在 App 私有偏好里。
 *
 * App Secret、refresh_token 这类材料不进数据库、不进日志、不回显；[describe] 只报"哪家连上了"。
 */
internal class CloudDriveStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    @Synchronized
    fun load(provider: CloudDriveProvider): CloudDriveCredential? {
        val json = decode(preferences.getString(key(provider), null)) ?: return null
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return null
        return CloudDriveCredential(
            provider = provider,
            accessToken = obj.optString("access_token"),
            refreshToken = obj.optString("refresh_token"),
            clientId = obj.optString("client_id"),
            clientSecret = obj.optString("client_secret"),
            expiresAtMillis = obj.optLong("expires_at"),
        )
    }

    @Synchronized
    fun save(credential: CloudDriveCredential) {
        val payload = JSONObject()
            .put("access_token", credential.accessToken)
            .put("refresh_token", credential.refreshToken)
            .put("client_id", credential.clientId)
            .put("client_secret", credential.clientSecret)
            .put("expires_at", credential.expiresAtMillis)
            .toString()
        check(
            preferences.edit().putString(key(credential.provider), encode(payload)).commit()
        ) { "云盘凭据保存失败" }
    }

    @Synchronized
    fun clear(provider: CloudDriveProvider) {
        check(preferences.edit().remove(key(provider)).commit()) { "云盘凭据删除失败" }
    }

    private fun key(provider: CloudDriveProvider): String = "credential_${provider.id}"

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
            cipher.doFinal(payload, GCM_IV_BYTES, payload.size - GCM_IV_BYTES).toString(Charsets.UTF_8)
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

    companion object {
        private const val PREFERENCES_NAME = "eta_cloud_drive_secrets"
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "eta_cloud_drive_credentials_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128

        /** 目录投影每轮都要问一次；解不开就按"没连"处理，不拿异常打断对话。 */
        fun connected(context: Context, provider: CloudDriveProvider): Boolean =
            runCatching { CloudDriveStore(context).load(provider)?.signedIn == true }.getOrDefault(false)

        fun connected(context: Context): Set<String> =
            CloudDriveProvider.entries.filter { connected(context, it) }.mapTo(mutableSetOf()) { it.id }
    }
}
