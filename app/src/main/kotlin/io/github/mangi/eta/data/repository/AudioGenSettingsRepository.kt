package io.github.mangi.eta.data.repository

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.AudioGenCredentials
import io.github.mangi.eta.data.model.AudioGenSettings
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.GeminiProviderSetting
import io.github.mangi.eta.data.model.ProviderAuthModes
import io.github.mangi.eta.data.model.ProviderSetting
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

internal class AudioGenCredentialsUnavailable : IllegalStateException(
    AppStrings.get(R.string.audiogen_error_credentials_unavailable, "音频生成凭据暂时不可用，请重新填写并保存"),
)

internal data class AudioGenRuntimeConfig(
    val enabled: Boolean,
    val backend: AudioGenBackend,
    val providerId: String = "",
    val model: String,
    val baseUrl: String,
    val apiKey: String,
    val defaultVoice: String,
    val defaultSpeed: Float,
    val autoLinked: Boolean = false,
) {
    val isReady: Boolean get() = enabled && model.isNotBlank() && baseUrl.isNotBlank() && apiKey.isNotBlank()
}

internal object AudioGenSettingsRepository {
    private const val PREFS_NAME = "eta_audio_gen_secrets"
    private const val KEY_CREDENTIALS = "credentials"
    private const val KEYSTORE_ALIAS = "eta_audio_gen_credentials_v1"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun settingsFlow(): Flow<AudioGenSettings> = SettingsDataStore.audioGenSettingsFlow()

    suspend fun settings(): AudioGenSettings = SettingsDataStore.audioGenSettings()

    suspend fun save(settings: AudioGenSettings) = SettingsDataStore.setAudioGenSettings(settings)

    suspend fun credentials(context: Context): AudioGenCredentials = withContext(Dispatchers.IO) {
        val encoded = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CREDENTIALS, null) ?: return@withContext AudioGenCredentials()
        try {
            val bytes = Base64.getDecoder().decode(encoded)
            require(bytes.size > 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
            json.decodeFromString<AudioGenCredentials>(cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8))
        } catch (_: Exception) {
            throw AudioGenCredentialsUnavailable()
        }
    }

    suspend fun saveCredentials(context: Context, credentials: AudioGenCredentials) = withContext(Dispatchers.IO) {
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
            AppStrings.get(R.string.audiogen_error_credentials_save_failed, "音频生成凭据保存失败")
        }
    }

    suspend fun resolveRuntimeConfig(
        context: Context,
        settingsOverride: AudioGenSettings? = null,
        credentialsOverride: AudioGenCredentials? = null,
    ): AudioGenRuntimeConfig = withContext(Dispatchers.IO) {
        val settings = settingsOverride ?: runCatching { settings() }.getOrDefault(AudioGenSettings())
        val credentials = credentialsOverride ?: runCatching { credentials(context) }.getOrDefault(AudioGenCredentials())
        val providers = runCatching { ProviderRepository.allProviders() }.getOrDefault(emptyList())
        resolveRuntimeConfigPure(settings, credentials, providers).copy(providerId = settings.providerId.trim())
    }

    internal fun resolveRuntimeConfigPure(
        settings: AudioGenSettings,
        credentials: AudioGenCredentials,
        allProviders: List<ProviderSetting>,
    ): AudioGenRuntimeConfig {
        val backend = settings.backend
        val cfg = settings.provider(backend)
        val defaultCfg = AudioGenSettings.DEFAULT_PROVIDER_CONFIGS[backend] ?: cfg
        val standaloneKey = credentials.apiKey(backend)
        val linked = if (standaloneKey.isNotEmpty()) null else autoLinkedProvider(backend, allProviders)
        val apiKey = if (standaloneKey.isNotEmpty()) standaloneKey else linked?.second?.first.orEmpty()
        val linkedBase = linked?.second?.second?.takeIf { it.isNotBlank() }
        val baseUrl = cfg.baseUrl.trim().ifEmpty { linkedBase ?: defaultCfg.baseUrl }.trimEnd('/')
        val model = cfg.model.trim().ifEmpty { defaultCfg.model }
        return AudioGenRuntimeConfig(
            enabled = settings.enabled,
            backend = backend,
            model = model,
            baseUrl = baseUrl,
            apiKey = apiKey,
            defaultVoice = settings.defaultVoice.trim().ifEmpty { audioDefaultVoice(backend) },
            defaultSpeed = settings.defaultSpeed.coerceIn(0.5f, 2.0f),
            autoLinked = standaloneKey.isEmpty() && apiKey.isNotBlank(),
        )
    }

    private fun autoLinkedProvider(
        backend: AudioGenBackend,
        providers: List<ProviderSetting>,
    ): Pair<String, Pair<String, String>>? {
        val candidates = providers.filter { !ProviderAuthModes.isOAuth(it.authMode) && it.apiKey.isNotBlank() }
        return when (backend) {
            AudioGenBackend.GEMINI -> candidates
                .filterIsInstance<GeminiProviderSetting>()
                .filter { GeminiEndpointMode.normalize(it.endpointMode) != GeminiEndpointMode.VERTEX_AI }
                .let { list ->
                    val matched = list.firstOrNull { it.baseUrl.contains("generativelanguage.googleapis.com", true) }
                        ?: list.firstOrNull()
                    matched?.let { it.name to (it.apiKey.trim() to it.baseUrl.trim()) }
                }
            AudioGenBackend.OPENAI_COMPATIBLE -> candidates
                .firstOrNull { it.baseUrl.contains("api.openai.com", true) || it.name.contains("OpenAI", true) }
                ?.let { it.name to (it.apiKey.trim() to it.baseUrl.trim()) }
            AudioGenBackend.SILICONFLOW -> candidates
                .firstOrNull { it.baseUrl.contains("siliconflow", true) || it.name.contains("Silicon", true) }
                ?.let { it.name to (it.apiKey.trim() to it.baseUrl.trim()) }
        }
    }

    private fun audioDefaultVoice(backend: AudioGenBackend): String = when (backend) {
        AudioGenBackend.OPENAI_COMPATIBLE -> "alloy"
        AudioGenBackend.GEMINI -> "Kore"
        AudioGenBackend.SILICONFLOW -> "FunAudioLLM/CosyVoice2-0.5B:anna"
    }

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(
                    KEYSTORE_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            generateKey()
        }
    }
}
