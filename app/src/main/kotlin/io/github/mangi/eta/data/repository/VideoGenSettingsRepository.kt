package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.CustomProviderSetting
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.OpenAiCompatibleProviderSetting
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.data.model.VideoGenCredentials
import io.github.mangi.eta.data.model.VideoGenSettings
import io.github.mangi.eta.data.provider.ProviderSourceRegistry
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

internal class VideoGenCredentialsUnavailable : IllegalStateException(
    AppStrings.get(
        R.string.videogen_error_credentials_unavailable,
        "AI 视频生成凭据暂时不可用，请重新填写并保存",
    ),
)

internal data class VideoGenRuntimeConfig(
    val enabled: Boolean,
    val backend: VideoGenBackend,
    val providerId: String = "",
    val model: String,
    val baseUrl: String,
    val apiKey: String,
    val defaultAspectRatio: String,
    val defaultDurationSeconds: Int,
    val defaultResolution: String,
    val autoLinked: Boolean = false,
) {
    val isReady: Boolean
        get() = enabled && model.isNotBlank() && baseUrl.isNotBlank() && apiKey.isNotBlank()
}

internal object VideoGenSettingsRepository {
    private const val PREFS_NAME = "eta_video_gen_secrets"
    private const val KEY_CREDENTIALS = "credentials"
    private const val KEYSTORE_ALIAS = "eta_video_gen_credentials_v1"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun settingsFlow(): Flow<VideoGenSettings> = SettingsDataStore.videoGenSettingsFlow()

    suspend fun settings(): VideoGenSettings = SettingsDataStore.videoGenSettings()

    suspend fun save(settings: VideoGenSettings) = SettingsDataStore.setVideoGenSettings(settings)

    suspend fun credentials(context: Context): VideoGenCredentials = withContext(Dispatchers.IO) {
        val encoded = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CREDENTIALS, null) ?: return@withContext VideoGenCredentials()
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
            json.decodeFromString<VideoGenCredentials>(
                cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8),
            )
        } catch (_: Exception) {
            throw VideoGenCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: VideoGenCredentials) = withContext(Dispatchers.IO) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val encrypted = cipher.iv + cipher.doFinal(json.encodeToString(credentials).toByteArray(Charsets.UTF_8))
        check(
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_CREDENTIALS, Base64.getEncoder().encodeToString(encrypted))
                .commit(),
        ) {
            AppStrings.get(R.string.videogen_error_credentials_save_failed, "AI 视频生成凭据保存失败")
        }
    }

    suspend fun resolveRuntimeConfig(
        context: Context,
        settingsOverride: VideoGenSettings? = null,
        credentialsOverride: VideoGenCredentials? = null,
    ): VideoGenRuntimeConfig = withContext(Dispatchers.IO) {
        val settings = settingsOverride ?: runCatching { settings() }.getOrDefault(VideoGenSettings())
        val credentials = credentialsOverride ?: runCatching { credentials(context) }.getOrDefault(VideoGenCredentials())
        val allProviders = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        resolveRuntimeConfigPure(settings, credentials, allProviders).copy(providerId = settings.providerId.trim())
    }

    internal fun resolveRuntimeConfigPure(
        settings: VideoGenSettings,
        credentials: VideoGenCredentials,
        allProviders: List<ProviderSetting>,
    ): VideoGenRuntimeConfig {
        val backend = settings.backend
        val cfg = settings.provider(backend)
        val defaultCfg = VideoGenSettings.DEFAULT_PROVIDER_CONFIGS[backend] ?: cfg
        val standaloneKey = credentials.apiKey(backend)
        val linked = if (standaloneKey.isNotEmpty()) null else autoLinkedProviderKey(backend, allProviders)
        val apiKey = if (standaloneKey.isNotEmpty()) standaloneKey else linked?.apiKey.orEmpty()
        val linkedBase = linked?.baseUrl.orEmpty().takeIf { base ->
            base.isNotBlank() && isCompatibleLinkedBase(backend, base)
        }
        val baseUrl = cfg.baseUrl.trim().ifEmpty { linkedBase ?: defaultCfg.baseUrl }.trimEnd('/')
        val model = cfg.model.trim().ifEmpty { defaultCfg.model }
        return VideoGenRuntimeConfig(
            enabled = settings.enabled,
            backend = backend,
            model = model,
            baseUrl = baseUrl,
            apiKey = apiKey,
            defaultAspectRatio = settings.defaultAspectRatio.wireValue.takeIf {
                settings.defaultAspectRatio.wireValue != "auto"
            } ?: "16:9",
            defaultDurationSeconds = normalizeDuration(backend, settings.defaultDurationSeconds),
            defaultResolution = settings.defaultResolution.trim().ifEmpty { "720p" },
            autoLinked = standaloneKey.isEmpty() && apiKey.isNotBlank(),
        )
    }

    private data class LinkedSecret(val apiKey: String, val baseUrl: String)

    private fun autoLinkedProviderKey(
        backend: VideoGenBackend,
        providers: List<ProviderSetting>,
    ): LinkedSecret? {
        val candidates = providers.filter { !ProviderAuthModes.isOAuth(it.authMode) && it.apiKey.isNotBlank() }
        return when (backend) {
            VideoGenBackend.GEMINI_VEO -> candidates
                .filterIsInstance<GeminiProviderSetting>()
                .filter { GeminiEndpointMode.normalize(it.endpointMode) != GeminiEndpointMode.VERTEX_AI }
                .let { list ->
                    val matched = list.firstOrNull { it.baseUrl.contains("generativelanguage.googleapis.com", true) }
                        ?: list.firstOrNull()
                    matched?.let { LinkedSecret(it.apiKey.trim(), it.baseUrl.trim()) }
                }
            VideoGenBackend.OPENAI_COMPATIBLE -> candidates
                .filter { it.baseUrl.contains("api.openai.com", true) || it.name.contains("OpenAI", true) }
                .firstOrNull()
                ?.let { LinkedSecret(it.apiKey.trim(), it.baseUrl.trim()) }
            VideoGenBackend.DOUBAO_ARK -> candidates
                .filter {
                    it.baseUrl.contains("volces.com", true) ||
                        it.name.contains("火山", true) || it.name.contains("豆包", true)
                }
                .firstOrNull()
                ?.let { LinkedSecret(it.apiKey.trim(), it.baseUrl.trim()) }
            VideoGenBackend.KLING -> candidates
                .filter { it.baseUrl.contains("klingai.com", true) || it.name.contains("可灵", true) }
                .firstOrNull()
                ?.let { LinkedSecret(it.apiKey.trim(), it.baseUrl.trim()) }
            VideoGenBackend.ALIYUN_BAILIAN_WAN -> candidates
                .filter {
                    ProviderSourceRegistry.resolve(it) == ProviderSourceTypes.BAILIAN ||
                        it.baseUrl.contains("dashscope", true) ||
                        it.baseUrl.contains("maas.aliyuncs.com", true)
                }
                .firstOrNull()
                ?.let { LinkedSecret(it.apiKey.trim(), it.baseUrl.trim()) }
        }
    }

    private fun isCompatibleLinkedBase(backend: VideoGenBackend, base: String): Boolean = when (backend) {
        VideoGenBackend.GEMINI_VEO -> base.contains("generativelanguage.googleapis.com", true)
        VideoGenBackend.OPENAI_COMPATIBLE -> base.contains("api.openai.com", true)
        VideoGenBackend.DOUBAO_ARK -> base.contains("volces.com", true)
        VideoGenBackend.KLING -> base.contains("klingai.com", true)
        VideoGenBackend.ALIYUN_BAILIAN_WAN -> base.contains("dashscope", true)
    }

    private fun normalizeDuration(backend: VideoGenBackend, requested: Int): Int {
        val options = io.github.mangi.eta.data.model.videoGenDurationOptions(backend)
        return options.firstOrNull { it == requested }
            ?: options.minByOrNull { kotlin.math.abs(it - requested) }
            ?: requested.coerceAtLeast(2)
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEYSTORE_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }
}