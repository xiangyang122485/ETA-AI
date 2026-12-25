package io.github.mangi.eta.plugin

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.eta.data.repository.McpSecretStore
import io.github.mangi.eta.kernel.EtaNodeSidecarKernel
import io.github.mangi.eta.kernel.EtaSidecarConfig
import io.github.mangi.eta.kernel.EtaSidecarManager
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 辅内核设置持久化：普通配置存私有偏好，访问令牌复用 Keystore 加密存储。
 * 只保存本机回环地址；不会自动拉起外部 Node 进程。
 */
internal object SidecarSettingsRepository {
    private const val PREFS = "eta_sidecar"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_TIMEOUT = "timeout_ms"
    private const val KEY_ALLOW_EVAL = "allow_script_eval"
    private const val TOKEN_ID = "__eta_node_sidecar__"

    private val _config = MutableStateFlow(EtaSidecarConfig())
    val config: StateFlow<EtaSidecarConfig> = _config.asStateFlow()

    @Volatile private var preferences: SharedPreferences? = null
    private val healthExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-sidecar-health").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (preferences != null) return
        synchronized(this) {
            if (preferences != null) return
            val appContext = context.applicationContext
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val config = read(prefs)
            _config.value = config
            preferences = prefs
            EtaSidecarManager.configure(config, token(appContext))
            if (config.enabled && config.endpoint.isNotBlank()) refreshHealthAsync()
        }
    }

    /** 保存并应用配置与令牌；令牌为 null 表示保持已有令牌，空串表示清除。 */
    fun save(context: Context, config: EtaSidecarConfig, token: String? = null): Boolean {
        init(context)
        val appContext = context.applicationContext
        val normalized = config.copy(endpoint = config.endpoint.trim())
        if (normalized.enabled && validateEndpoint(normalized.endpoint) != null) return false
        synchronized(this) {
            token?.let { saveToken(appContext, it) }
            requireNotNull(preferences).edit()
                .putBoolean(KEY_ENABLED, normalized.enabled)
                .putString(KEY_ENDPOINT, normalized.endpoint)
                .putInt(KEY_TIMEOUT, normalized.timeoutMs)
                .putBoolean(KEY_ALLOW_EVAL, normalized.allowScriptEval)
                .apply()
            _config.value = normalized
        }
        val registered = EtaSidecarManager.configure(normalized, token(appContext))
        if (registered && normalized.enabled) refreshHealthAsync()
        return registered
    }

    fun token(context: Context): String =
        runCatching { McpSecretStore(context.applicationContext).bearerToken(TOKEN_ID) }.getOrNull().orEmpty()

    fun saveToken(context: Context, token: String) {
        val store = McpSecretStore(context.applicationContext)
        val normalized = token.trim()
        if (normalized.isBlank()) store.clearToken(TOKEN_ID) else store.setBearerToken(TOKEN_ID, normalized)
    }

    /** 仅校验地址格式；返回 null 表示合法。 */
    fun validateEndpoint(endpoint: String): String? = runCatching {
        EtaNodeSidecarKernel.normalizeEndpoint(endpoint)
    }.exceptionOrNull()?.message

    fun refreshHealthAsync() {
        healthExecutor.execute {
            runCatching { EtaSidecarManager.health() }
        }
    }

    private fun read(prefs: SharedPreferences): EtaSidecarConfig {
        val defaults = EtaSidecarConfig()
        val timeout = prefs.getInt(KEY_TIMEOUT, defaults.timeoutMs)
            .coerceIn(EtaSidecarConfig.MIN_TIMEOUT_MS, EtaSidecarConfig.MAX_TIMEOUT_MS)
        return EtaSidecarConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, defaults.enabled),
            endpoint = prefs.getString(KEY_ENDPOINT, defaults.endpoint)?.takeIf(String::isNotBlank) ?: defaults.endpoint,
            timeoutMs = timeout,
            allowScriptEval = prefs.getBoolean(KEY_ALLOW_EVAL, defaults.allowScriptEval),
        )
    }
}
