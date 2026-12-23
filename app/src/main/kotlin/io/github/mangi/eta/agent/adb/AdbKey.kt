package io.github.mangi.eta.agent.adb

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.security.Key
import java.security.KeyPair
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/**
 * adb 私钥在手机上的存放处：KeyStore 里的 AES-256/GCM 包一层 PKCS#8，再落 SharedPreferences。
 *
 * 私钥不能直接放进 AndroidKeyStore——adbd 的认证签名是"裸 RSA/ECB/NoPadding 套
 * PKCS#1 v1.5 前缀"，KeyStore 拒绝暴露这种原始操作；所以只把*包装密钥*交给 KeyStore，
 * 密码学本身归 [AdbIdentity]。
 */
internal class AdbKey(context: Context) {

    private val appContext = context.applicationContext

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    private val encryptionKey: Key = getOrCreateEncryptionKey()
        ?: throw AdbException(
            "无法在 AndroidKeyStore 中建立 adb 私钥的包装密钥",
            AdbException.CODE_NO_KEY,
        )

    val identity: AdbIdentity = AdbIdentity(getOrCreateKeyPair())

    fun saveEndpoint(host: String, port: Int, alias: String) = synchronized(preferences) {
        writeEndpoints(readEndpoints().filterNot { it.host == host && it.port == port } + Endpoint(host, port, alias))
    }

    fun endpoints(): List<Endpoint> = readEndpoints()

    fun forgetEndpoint(host: String, port: Int) = synchronized(preferences) {
        writeEndpoints(readEndpoints().filterNot { it.host == host && it.port == port })
    }

    private fun writeEndpoints(endpoints: List<Endpoint>) {
        val array = org.json.JSONArray()
        endpoints.forEach { array.put(org.json.JSONObject().put("host", it.host).put("port", it.port).put("alias", it.alias)) }
        preferences.edit().putString(KEY_ENDPOINTS, array.toString()).apply()
    }

    private fun readEndpoints(): List<Endpoint> = runCatching {
        val raw = preferences.getString(KEY_ENDPOINTS, null) ?: return emptyList()
        val array = org.json.JSONArray(raw)
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.let { json ->
                val host = json.optString("host")
                if (host.isEmpty()) null else Endpoint(host, json.optInt("port"), json.optString("alias"))
            }
        }
    }.getOrDefault(emptyList())

    private fun getOrCreateEncryptionKey(): Key? {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        keyStore.getKey(ENCRYPTION_ALIAS, null)?.let { return it }
        return runCatching {
            val spec = KeyGenParameterSpec.Builder(ENCRYPTION_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                .apply { init(spec) }
                .generateKey()
        }.getOrElse {
            AndroidAgentLogger.warn("AdbKey encryptionKey outcome=generate_failed error=${it::class.java.simpleName}")
            null
        }
    }

    private fun getOrCreateKeyPair(): KeyPair {
        val aad = KEY_AAD
        importedKeyPair(aad)?.let { return it }
        preferences.getString(KEY_WRAPPED_PRIVATE, null)?.let { stored ->
            runCatching {
                return AdbIdentity.keyPairFromPkcs8(unwrap(Base64.getDecoder().decode(stored), aad))
            }.onFailure {
                AndroidAgentLogger.warn("AdbKey privateKey outcome=load_failed error=${it::class.java.simpleName}")
            }
        }

        val generated = AdbIdentity.generate()
        val wrapped = wrap(generated.private.encoded, aad)
            ?: throw AdbException("adb 私钥包装失败", AdbException.CODE_NO_KEY)
        preferences.edit().putString(KEY_WRAPPED_PRIVATE, Base64.getEncoder().encodeToString(wrapped)).apply()
        return generated
    }

    /**
     * 只在 debug 构建生效的密钥导入：把 files/adbkey_import.pem 里的 PKCS#8 私钥当成本机身份。
     *
     * 无 Root 的机器上 adbd 在 TLS 阶段就拒陌生 key（SSLV3_ALERT_CERTIFICATE_UNKNOWN），
     * 而写入系统信任列表需要系统权限；这个口子用来借用一台已授权电脑的 adbkey 验证整条链路。
     * 导入后立刻删除源文件，私钥只以 KeyStore 包装后的形态留下。
     */
    private fun importedKeyPair(aad: ByteArray): KeyPair? {
        if (!BuildConfig.DEBUG) return null
        val source = File(appContext.filesDir, IMPORT_FILE)
        if (!source.isFile) return null
        return runCatching {
            // MIME 解码器只忽略换行，PEM 头尾里的字母会被当成 base64 数据，必须先剥离。
            val body = source.readText().lineSequence().filterNot { it.startsWith("-") }.joinToString("")
            val pkcs8 = Base64.getMimeDecoder().decode(body)
            val imported = AdbIdentity.keyPairFromPkcs8(pkcs8)
            val wrapped = wrap(imported.private.encoded, aad) ?: return@runCatching null
            preferences.edit().putString(KEY_WRAPPED_PRIVATE, Base64.getEncoder().encodeToString(wrapped)).commit()
            AndroidAgentLogger.warn("AdbKey privateKey outcome=debug_imported source=${source.name} derBytes=${pkcs8.size}")
            imported
        }.onFailure {
            AndroidAgentLogger.warn("AdbKey privateKey outcome=import_failed error=${it::class.java.simpleName}")
        }.also {
            runCatching { source.delete() }
        }.getOrNull()
    }

    private fun wrap(plaintext: ByteArray, aad: ByteArray): ByteArray? = runCatching {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey)
        cipher.updateAAD(aad)
        val encrypted = cipher.doFinal(plaintext)
        // GCM 的 IV 每次随机，必须跟着密钥一起存；tag 由 doFinal 追加在尾部。
        cipher.iv + encrypted
    }.getOrNull()

    private fun unwrap(ciphertext: ByteArray, aad: ByteArray): ByteArray {
        if (ciphertext.size < IV_LENGTH + TAG_LENGTH) {
            throw AdbException("包装后的 adb 私钥长度异常", AdbException.CODE_NO_KEY)
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, encryptionKey, GCMParameterSpec(TAG_LENGTH * 8, ciphertext, 0, IV_LENGTH))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext, IV_LENGTH, ciphertext.size - IV_LENGTH)
    }

    data class Endpoint(val host: String, val port: Int, val alias: String)

    companion object {
        private const val PREFERENCES = "eta_adb_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ENCRYPTION_ALIAS = "eta_adb_key_aes"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LENGTH = 12
        private const val TAG_LENGTH = 16
        private const val KEY_WRAPPED_PRIVATE = "wrapped_private_key"
        private const val KEY_ENDPOINTS = "endpoints"
        private const val IMPORT_FILE = "adbkey_import.pem"

        private val KEY_AAD = "eta-adbkey".toByteArray()
    }
}
