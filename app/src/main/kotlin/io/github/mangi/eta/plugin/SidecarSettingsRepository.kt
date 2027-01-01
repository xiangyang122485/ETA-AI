package io.github.mangi.eta.plugin

import android.content.Context
import android.content.SharedPreferences
import io.github.mangi.eta.agent.terminal.EtaLinuxSidecarHost
import io.github.mangi.eta.agent.terminal.EtaLinuxSidecarHostState
import io.github.mangi.eta.data.provider.DshSidecarModelSync
import io.github.mangi.eta.data.repository.McpSecretStore
import io.github.mangi.eta.kernel.EtaNodeSidecarKernel
import io.github.mangi.eta.kernel.EtaSidecarConfig
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.kernel.EtaSidecarMode
import java.security.SecureRandom
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking

/**
 * 辅内核设置持久化与生命周期入口。
 * 普通配置存私有偏好，访问令牌复用 Keystore 加密存储；内置模式由 Eta Linux 宿主负责启动/停止 Node 进程，
 * 外部模式仍只连接用户手动启动的回环侧车。
 */
internal object SidecarSettingsRepository {
    private const val PREFS = "eta_sidecar"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_MODE = "mode"
    private const val KEY_ENDPOINT = "endpoint"
    private const val KEY_TIMEOUT = "timeout_ms"
    private const val KEY_ALLOW_EVAL = "allow_script_eval"
    private const val TOKEN_ID = "__eta_node_sidecar__"

    private val _config = MutableStateFlow(EtaSidecarConfig())
    val config: StateFlow<EtaSidecarConfig> = _config.asStateFlow()

    private val _hostState = MutableStateFlow(EtaLinuxSidecarHostState())
    val hostState: StateFlow<EtaLinuxSidecarHostState> = _hostState.asStateFlow()

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()
    private val pendingChecks = java.util.concurrent.atomic.AtomicInteger(0)
    private val pendingPluginRefresh = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile private var preferences: SharedPreferences? = null
    @Volatile private var appContextRef: Context? = null
    @Volatile private var configuredToken: String = ""
    private var builtinTokenCache: String = ""

    private val healthExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "eta-sidecar-health").apply { isDaemon = true }
    }

    fun init(context: Context) {
        if (preferences != null) return
        synchronized(this) {
            if (preferences != null) return
            val appContext = context.applicationContext
            appContextRef = appContext
            val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val config = read(prefs)
            _config.value = config
            preferences = prefs
            val initialToken = if (config.mode == EtaSidecarMode.ETA_LINUX && config.enabled) {
                ensureBuiltinTokenLocked(appContext)
            } else {
                token(appContext)
            }
            configuredToken = initialToken
            EtaSidecarManager.configure(config, initialToken)
            refreshHealthAsync()
        }
    }

    /** 保存并应用配置与令牌；外部模式下令牌为 null 表示保持已有令牌，空串表示清除。 */
    fun save(context: Context, config: EtaSidecarConfig, token: String? = null): Boolean {
        init(context)
        val appContext = context.applicationContext
        val builtinMode = config.mode == EtaSidecarMode.ETA_LINUX
        val normalized = config.copy(
            endpoint = if (builtinMode) {
                EtaSidecarConfig.DEFAULT_ENDPOINT
            } else {
                config.endpoint.trim().ifBlank { EtaSidecarConfig.DEFAULT_ENDPOINT }
            },
        )
        if (!builtinMode && normalized.enabled && validateEndpoint(normalized.endpoint) != null) return false
        var effectiveToken = ""
        synchronized(this) {
            if (!builtinMode) {
                token?.let {
                    saveToken(appContext, it)
                    builtinTokenCache = this.token(appContext)
                }
            }
            requireNotNull(preferences).edit()
                .putBoolean(KEY_ENABLED, normalized.enabled)
                .putString(KEY_MODE, normalized.mode.wireName)
                .putString(KEY_ENDPOINT, normalized.endpoint)
                .putInt(KEY_TIMEOUT, normalized.timeoutMs)
                .putBoolean(KEY_ALLOW_EVAL, normalized.allowScriptEval)
                .apply()
            _config.value = normalized
            effectiveToken = if (builtinMode) ensureBuiltinTokenLocked(appContext) else token(appContext)
            configuredToken = effectiveToken
        }
        val registered = EtaSidecarManager.configure(normalized, effectiveToken)
        if (builtinMode) {
            // 先把磁盘上的 Linux/Node 安装状态同步到界面，启动与探活放到后台队列。
            runCatching { EtaLinuxSidecarHost.inspect(appContext) }.getOrNull()?.let { _hostState.value = it }
        }
        refreshHealthAsync()
        return registered
    }

    /** 设置页“重新检测”或安装 Node 完成后调用，重新走一遍内置宿主的启动与探活。 */
    fun retry(context: Context) {
        init(context)
        refreshHealthAsync()
    }

    /**
     * 同步重新部署内置侧车（配置覆盖变化时调用）：重新写入插件清单、比较摘要并按需重建进程。
     * 外部回环模式只做一次探活，不改动用户自行维护的侧车目录。
     */
    fun redeployBuiltin(context: Context): EtaLinuxSidecarHostState {
        init(context)
        refreshHealthNow(context.applicationContext)
        return _hostState.value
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
        val app = appContextRef ?: return
        if (pendingChecks.getAndIncrement() == 0) _checking.value = true
        healthExecutor.execute {
            try {
                refreshHealthNow(app)
            } finally {
                if (pendingChecks.decrementAndGet() == 0) _checking.value = false
            }
        }
    }

    /**
     * 侧车类插件启停后调用：合并短时间内的多次变化，重新核对插件摘要并热重载侧车插件，
     * 让 DSH 插件在 ctx.agentPresets.register() 中注册的预设立刻回传到宿主的面板。
     */
    fun schedulePluginRefresh() {
        if (appContextRef == null) return
        if (!pendingPluginRefresh.compareAndSet(false, true)) return
        healthExecutor.execute {
            try {
                Thread.sleep(300L)
                refreshHealthAsync()
            } finally {
                pendingPluginRefresh.set(false)
            }
        }
    }

    private fun refreshHealthNow(app: Context) {
        val current = _config.value
        if (!current.enabled) {
            runCatching { EtaLinuxSidecarHost.stop(app) }
            _hostState.value = EtaLinuxSidecarHost.inspect(app)
            return
        }
        if (current.mode == EtaSidecarMode.EXTERNAL) {
            runCatching { EtaLinuxSidecarHost.stop(app) }
            _hostState.value = EtaLinuxSidecarHost.inspect(app)
            runCatching { EtaSidecarManager.health() }
                .onSuccess { if (it.available) syncDshPluginModels() }
            return
        }
        val effectiveToken = ensureBuiltinToken(app)
        if (configuredToken != effectiveToken) {
            configuredToken = effectiveToken
            EtaSidecarManager.configure(current, effectiveToken)
        }
        val host = runCatching {
            EtaLinuxSidecarHost.ensureStarted(app, current.endpoint, effectiveToken)
        }.getOrElse { failure ->
            EtaLinuxSidecarHost.inspect(app).copy(
                error = "START_FAILED",
                detail = failure.message?.take(160) ?: failure.javaClass.simpleName,
            )
        }
        _hostState.value = host
        runCatching { EtaSidecarManager.health() }
            .onSuccess { if (it.available) syncDshPluginModels() }
    }

    private fun syncDshPluginModels() {
        runCatching { runBlocking { DshSidecarModelSync.syncIfStale() } }
    }

    private fun ensureBuiltinToken(app: Context): String = synchronized(this) {
        ensureBuiltinTokenLocked(app)
    }

    private fun ensureBuiltinTokenLocked(app: Context): String {
        if (builtinTokenCache.isNotBlank()) return builtinTokenCache
        val existing = token(app)
        if (existing.isNotBlank()) {
            builtinTokenCache = existing
            return existing
        }
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val fresh = bytes.joinToString("") { byte -> "%02x".format(byte) }
        runCatching { saveToken(app, fresh) }
        builtinTokenCache = fresh
        return fresh
    }

    private fun read(prefs: SharedPreferences): EtaSidecarConfig {
        val defaults = EtaSidecarConfig()
        val timeout = prefs.getInt(KEY_TIMEOUT, defaults.timeoutMs)
            .coerceIn(EtaSidecarConfig.MIN_TIMEOUT_MS, EtaSidecarConfig.MAX_TIMEOUT_MS)
        // r19 已有 prefs 但没有 mode：视为原来的外部回环配置，避免升级后突然连接不到原地址。
        val mode = prefs.getString(KEY_MODE, null)?.let(EtaSidecarMode::fromWire)
            ?: if (prefs.contains(KEY_ENABLED)) EtaSidecarMode.EXTERNAL else defaults.mode
        return EtaSidecarConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, defaults.enabled),
            mode = mode,
            endpoint = prefs.getString(KEY_ENDPOINT, defaults.endpoint)?.takeIf(String::isNotBlank) ?: defaults.endpoint,
            timeoutMs = timeout,
            allowScriptEval = prefs.getBoolean(KEY_ALLOW_EVAL, defaults.allowScriptEval),
        )
    }
}
