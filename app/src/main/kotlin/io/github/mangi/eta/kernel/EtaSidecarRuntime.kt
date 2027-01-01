package io.github.mangi.eta.kernel

import io.github.mangi.eta.plugin.AgentPresetContribution
import io.github.mangi.eta.plugin.AgentPromptSegmentIds
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class EtaSidecarMode(val wireName: String) {
    /** 在 Eta 自己的 Linux（Alpine/Debian）环境里由主内核托管 Node 进程。 */
    ETA_LINUX("eta_linux"),
    /** 连接用户自行启动在回环地址的侧车（Termux、桌面桥接等）。 */
    EXTERNAL("external"),
    ;

    companion object {
        fun fromWire(value: String?): EtaSidecarMode =
            entries.firstOrNull { it.wireName == value?.trim()?.lowercase() } ?: ETA_LINUX
    }
}

data class EtaSidecarConfig(
    val enabled: Boolean = false,
    val mode: EtaSidecarMode = EtaSidecarMode.ETA_LINUX,
    val endpoint: String = DEFAULT_ENDPOINT,
    val timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    /** 默认关闭；只有显式开启且插件获授 SIDECAR 能力时才允许调用 js.eval。 */
    val allowScriptEval: Boolean = false,
) {
    init {
        require(timeoutMs in MIN_TIMEOUT_MS..MAX_TIMEOUT_MS) { "invalid sidecar timeout" }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "http://127.0.0.1:17890"
        const val DEFAULT_TIMEOUT_MS = 15000
        const val MIN_TIMEOUT_MS = 500
        const val MAX_TIMEOUT_MS = 60000
    }
}

/** 侧车插件动态贡献的系统提示段；只有所属 ETAP 包仍启用并获授 sidecar_plugin 时才会进入 Agent 提示。 */
data class EtaSidecarPromptSection(
    val ownerId: String,
    val pluginId: String,
    val name: String,
    val order: Int,
    val text: String,
    val complete: Boolean = false,
)

/** 侧车插件运行时注册的工具；由 plugins.list / plugins.reload 快照缓存，供宿主按权限生成 Agent 工具绑定。 */
data class EtaSidecarTool(
    val ownerId: String,
    val pluginId: String,
    val name: String,
    val description: String,
    val parametersJson: String,
)

/** 侧车插件运行时通过 agentPresets.register 注册的 Agent 预设；由宿主强制并入加号 → Agent 模式面板。 */
data class EtaSidecarAgentPreset(
    val ownerId: String,
    val pluginId: String,
    val contribution: AgentPresetContribution,
)

data class EtaSidecarStatus(
    val enabled: Boolean = false,
    val configured: Boolean = false,
    val available: Boolean = false,
    val version: String? = null,
    val protocol: Int? = null,
    val capabilities: Set<String> = emptySet(),
    val lastError: String? = null,
    val circuitOpen: Boolean = false,
)

/**
 * 可选辅内核的运行时控制面：负责注册/撤销、健康探测、调用配额和熔断。
 * 主内核始终是唯一权威；辅内核不可用时调用失败关闭，不影响主流程。
 */
class EtaSidecarRuntime(
    private val registry: EtaSidecarRegistry = EtaCoreKernel.sidecars,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private var config = EtaSidecarConfig()
    private var kernel: EtaSidecarKernel? = null
    private var consecutiveFailures = 0
    private var circuitOpenUntil = 0L
    private var pluginPromptSections: List<EtaSidecarPromptSection> = emptyList()
    private var pluginRuntimeTools: List<EtaSidecarTool> = emptyList()
    private var pluginAgentPresets: List<EtaSidecarAgentPreset> = emptyList()
    private val rateWindows = HashMap<String, ArrayDeque<Long>>()
    private val _status = MutableStateFlow(EtaSidecarStatus())
    val status: StateFlow<EtaSidecarStatus> = _status.asStateFlow()
    private val _presetRevision = MutableStateFlow(0L)
    val presetRevision: StateFlow<Long> = _presetRevision.asStateFlow()

    /** 应用配置；返回 false 表示配置无效或注册失败，此时不会留下半注册状态。 */
    fun configure(
        config: EtaSidecarConfig,
        token: String?,
        factory: ((EtaSidecarConfig, String?) -> EtaSidecarKernel)? = null,
    ): Boolean = synchronized(lock) {
        deregisterLocked()
        this.config = config
        consecutiveFailures = 0
        circuitOpenUntil = 0L
        pluginPromptSections = emptyList()
        pluginRuntimeTools = emptyList()
        resetPluginAgentPresetsLocked()
        rateWindows.clear()
        if (!config.enabled) {
            _status.value = EtaSidecarStatus(enabled = false)
            return true
        }
        val provider = factory ?: { nextConfig, nextToken ->
            EtaNodeSidecarKernel(
                id = KERNEL_ID,
                endpoint = nextConfig.endpoint,
                token = nextToken,
                timeoutMs = nextConfig.timeoutMs,
            )
        }
        val created = try {
            provider(config, token?.takeIf(String::isNotBlank))
        } catch (failure: Throwable) {
            _status.value = EtaSidecarStatus(
                enabled = true,
                configured = false,
                lastError = if (failure is IllegalArgumentException) "SIDECAR_ENDPOINT_INVALID" else "SIDECAR_CONFIG_INVALID",
            )
            return false
        }
        if (!registry.register(created)) {
            _status.value = EtaSidecarStatus(
                enabled = true,
                configured = false,
                lastError = "SIDECAR_REGISTRATION_FAILED",
            )
            return false
        }
        kernel = created
        _status.value = EtaSidecarStatus(enabled = true, configured = true)
        true
    }

    /** 当前注册的辅内核（供宿主 RPC 在探活/调用前确认存在）。 */
    fun activeKernel(): EtaSidecarKernel? = synchronized(lock) { kernel }

    fun currentConfig(): EtaSidecarConfig = synchronized(lock) { config }

    /** 同步探活；UI 与 RPC 调用方必须在工作线程执行。 */
    fun health(): EtaSidecarHealth {
        val active: EtaSidecarKernel?
        val enabled: Boolean
        synchronized(lock) {
            active = kernel
            enabled = config.enabled
        }
        if (active == null) {
            return EtaSidecarHealth(false, detail = if (enabled) "SIDECAR_CONFIG_INVALID" else "SIDECAR_DISABLED")
        }
        val health = runCatching { active.health() }.getOrElse {
            EtaSidecarHealth(false, detail = "SIDECAR_UNAVAILABLE")
        }
        val snapshot = if (health.available && "plugins.list" in health.capabilities) {
            runCatching { active.call("plugins.list", "{}") }.getOrNull()
        } else null
        synchronized(lock) {
            if (kernel !== active) return health
            if (health.available) {
                consecutiveFailures = 0
                circuitOpenUntil = 0L
                if (snapshot != null) updatePromptSnapshotLocked(snapshot)
            } else {
                recordFailureLocked()
                pluginPromptSections = emptyList()
                pluginRuntimeTools = emptyList()
                resetPluginAgentPresetsLocked()
            }
            _status.value = statusFromHealthLocked(health)
        }
        return health
    }

    fun setInitialHealth(health: EtaSidecarHealth) {
        synchronized(lock) {
            if (kernel != null) {
                _status.value = statusFromHealthLocked(health)
            }
        }
    }

    /** 受控调用；仅允许白名单内方法，并做每 owner 滑动窗口限流与连续失败熔断。 */
    fun call(ownerId: String, method: String, paramsJson: String): String {
        val now = clock()
        val active: EtaSidecarKernel
        synchronized(lock) {
            active = kernel ?: throw EtaSidecarException(
                if (config.enabled) "SIDECAR_CONFIG_INVALID" else "SIDECAR_DISABLED",
                "node sidecar is not active",
            )
            if (circuitOpenUntil > now) {
                throw EtaSidecarException("SIDECAR_CIRCUIT_OPEN", "sidecar is temporarily unavailable after repeated failures")
            }
            if (circuitOpenUntil != 0L && circuitOpenUntil <= now) {
                circuitOpenUntil = 0L
                consecutiveFailures = 0
            }
            if (!methodAllowedLocked(method)) {
                throw EtaSidecarException("SIDECAR_METHOD_NOT_ALLOWED", "sidecar method is not allowed: $method")
            }
            if (!allowRateLocked(ownerId, now)) {
                throw EtaSidecarException("SIDECAR_RATE_LIMITED", "sidecar call quota exceeded; retry later")
            }
        }
        return try {
            val result = active.call(method, paramsJson)
            synchronized(lock) {
                consecutiveFailures = 0
                circuitOpenUntil = 0L
                if (method == "plugins.list" || method == "plugins.reload") {
                    updatePromptSnapshotLocked(result)
                }
                _status.value = _status.value.copy(circuitOpen = false, lastError = null)
            }
            result
        } catch (failure: Throwable) {
            val error = if (failure is EtaSidecarException) failure else {
                EtaSidecarException("SIDECAR_CALL_FAILED", failure.message?.take(160) ?: "sidecar call failed")
            }
            synchronized(lock) {
                recordFailureLocked()
                _status.value = _status.value.copy(
                    available = false,
                    circuitOpen = circuitOpenUntil > clock(),
                    lastError = error.code,
                )
            }
            throw error
        }
    }

    /** 模型流式调用：与普通调用共用白名单、限流和熔断；只把侧车异常计入熔断。 */
    fun stream(ownerId: String, method: String, paramsJson: String, onLine: (String) -> Unit) {
        val now = clock()
        val active: EtaSidecarKernel
        synchronized(lock) {
            active = kernel ?: throw EtaSidecarException(
                if (config.enabled) "SIDECAR_CONFIG_INVALID" else "SIDECAR_DISABLED",
                "node sidecar is not active",
            )
            if (circuitOpenUntil > now) {
                throw EtaSidecarException("SIDECAR_CIRCUIT_OPEN", "sidecar is temporarily unavailable after repeated failures")
            }
            if (circuitOpenUntil != 0L && circuitOpenUntil <= now) {
                circuitOpenUntil = 0L
                consecutiveFailures = 0
            }
            if (!methodAllowedLocked(method)) {
                throw EtaSidecarException("SIDECAR_METHOD_NOT_ALLOWED", "sidecar method is not allowed: $method")
            }
            if (!allowRateLocked(ownerId, now)) {
                throw EtaSidecarException("SIDECAR_RATE_LIMITED", "sidecar call quota exceeded; retry later")
            }
        }
        try {
            active.stream(method, paramsJson, onLine)
            synchronized(lock) {
                consecutiveFailures = 0
                circuitOpenUntil = 0L
                _status.value = _status.value.copy(circuitOpen = false, lastError = null)
            }
        } catch (failure: Throwable) {
            val sidecarFailure = failure as? EtaSidecarException ?: throw failure
            synchronized(lock) {
                recordFailureLocked()
                _status.value = _status.value.copy(
                    available = false,
                    circuitOpen = circuitOpenUntil > clock(),
                    lastError = sidecarFailure.code,
                )
            }
            throw sidecarFailure
        }
    }

    private fun methodAllowedLocked(method: String): Boolean {
        if (method == "js.eval") return config.allowScriptEval
        return method in PUBLIC_METHODS
    }

    private fun allowRateLocked(ownerId: String, now: Long): Boolean {
        val window = rateWindows.getOrPut(ownerId) { ArrayDeque() }
        while (window.isNotEmpty() && now - window.first() >= RATE_LIMIT_WINDOW_MS) window.removeFirst()
        if (window.size >= RATE_LIMIT_MAX) return false
        window.addLast(now)
        return true
    }

    /** 当前缓存的侧车插件提示段；由 health() 与 plugins.list/reload 的返回结果刷新。 */
    fun promptSections(): List<EtaSidecarPromptSection> = synchronized(lock) { pluginPromptSections }

    fun runtimeTools(): List<EtaSidecarTool> = synchronized(lock) { pluginRuntimeTools }

    fun agentPresets(): List<EtaSidecarAgentPreset> = synchronized(lock) { pluginAgentPresets }

    private fun resetPluginAgentPresetsLocked() {
        if (pluginAgentPresets.isNotEmpty()) {
            pluginAgentPresets = emptyList()
            _presetRevision.value += 1L
        }
    }

    private fun updatePromptSnapshotLocked(raw: String) {
        val snapshot = runCatching { parsePluginSnapshot(raw) }.getOrNull()
        pluginPromptSections = snapshot?.first ?: emptyList()
        pluginRuntimeTools = snapshot?.second ?: emptyList()
        val nextPresets = snapshot?.third ?: emptyList()
        if (nextPresets != pluginAgentPresets) {
            pluginAgentPresets = nextPresets
            _presetRevision.value += 1L
        }
    }

    private fun parsePluginSnapshot(raw: String): Triple<List<EtaSidecarPromptSection>, List<EtaSidecarTool>, List<EtaSidecarAgentPreset>> {
        val root = JSONObject(raw.trim())
        val payload = root.optJSONObject("result") ?: root
        val plugins = payload.optJSONArray("plugins") ?: return Triple(emptyList(), emptyList(), emptyList())
        val sections = ArrayList<EtaSidecarPromptSection>()
        val tools = ArrayList<EtaSidecarTool>()
        val presets = ArrayList<EtaSidecarAgentPreset>()
        for (index in 0 until plugins.length()) {
            val plugin = plugins.optJSONObject(index) ?: continue
            if (plugin.optString("state") != "loaded") continue
            val ownerId = plugin.optString("owner").trim()
            val pluginId = plugin.optString("id").trim()
            if (ownerId.isEmpty() || pluginId.isEmpty()) continue
            val promptArray = plugin.optJSONArray("promptSections")
            if (promptArray != null) {
                for (sectionIndex in 0 until promptArray.length()) {
                    val section = promptArray.optJSONObject(sectionIndex) ?: continue
                    val text = section.optString("text").trim().take(32_000)
                    if (text.isEmpty()) continue
                    sections += EtaSidecarPromptSection(
                        ownerId = ownerId,
                        pluginId = pluginId,
                        name = section.optString("name").trim().ifEmpty { "section" },
                        order = section.optInt("order", 0).coerceIn(-100_000, 100_000),
                        text = text,
                        complete = section.optBoolean("complete", false),
                    )
                }
            }
            val toolArray = plugin.optJSONArray("tools") ?: continue
            for (toolIndex in 0 until toolArray.length()) {
                if (tools.size >= MAX_SIDECAR_RUNTIME_TOOLS) break
                val tool = toolArray.optJSONObject(toolIndex) ?: continue
                val name = tool.optString("name").trim()
                if (!SIDECAR_TOOL_NAME_PATTERN.matches(name)) continue
                val parameters = tool.optJSONObject("parameters") ?: JSONObject().put("type", "object").put("properties", JSONObject())
                val parametersJson = parameters.toString()
                if (parametersJson.toByteArray(Charsets.UTF_8).size > MAX_SIDECAR_TOOL_PARAMS_BYTES) continue
                tools += EtaSidecarTool(
                    ownerId = ownerId,
                    pluginId = pluginId,
                    name = name,
                    description = tool.optString("description").trim().take(2_000),
                    parametersJson = parametersJson,
                )
            }
        }
        // 兼容两种 DSH 预报名单结构：旧版直接返回数组；最新版 remoteExportList() 返回
        // { presets: [...], legacyIds, legacyEnabled, unavailable } 对象。
        val presetValue = payload.opt("agentPresets")
        val presetArray = presetValue as? org.json.JSONArray ?: (presetValue as? JSONObject)?.optJSONArray("presets")
        val presetLegacyEnabled = (presetValue as? JSONObject)?.optBoolean("legacyEnabled", false) ?: false
        if (presetArray != null) {
            for (index in 0 until presetArray.length()) {
                if (presets.size >= MAX_SIDECAR_AGENT_PRESETS) break
                val descriptor = presetArray.optJSONObject(index) ?: continue
                val availability = descriptor.optString("availability")
                if (availability == "hidden" || (availability == "legacy" && !presetLegacyEnabled)) continue
                val ownerId = descriptor.optString("owner").trim().takeIf { it.isNotEmpty() && it != "null" } ?: continue
                val pluginId = descriptor.optString("pluginId").trim().takeIf { it.isNotEmpty() && it != "null" } ?: continue
                val rawId = descriptor.optString("id").trim().ifEmpty { "preset$index" }
                var normalizedId = rawId.lowercase().replace(Regex("[^a-z0-9._-]+"), "-")
                    .trim('.', '-', '_').take(56).trim('.', '-', '_')
                if (normalizedId.length < 2) normalizedId = "preset$index"
                if (!normalizedId.first().isLetterOrDigit()) normalizedId = "p$normalizedId"
                val name = descriptor.optString("name").trim()
                    .ifEmpty { descriptor.optString("title").trim() }
                    .ifEmpty { normalizedId }
                    .take(64)
                val description = descriptor.optString("description").trim().take(512)
                val order = descriptor.optInt("order", 100).coerceIn(0, 10_000)
                fun triState(key: String): Boolean? =
                    if (descriptor.has(key) && !descriptor.isNull(key)) descriptor.optBoolean(key) else null
                val explicitSystemPrompt = listOf("systemPrompt", "fullSystemPrompt")
                    .firstNotNullOfOrNull { key -> descriptor.optString(key).trim().takeIf { it.isNotEmpty() } }
                val persona = descriptor.optJSONObject("persona")
                val personaPrefix = persona?.optString("prefix").orEmpty().trim()
                val personaSuffix = persona?.optString("suffix").orEmpty().trim()
                val personaComplete = persona?.optBoolean("complete", false) == true ||
                    descriptor.optBoolean("complete", false)
                val systemPrompt = explicitSystemPrompt
                    ?: personaPrefix.takeIf { personaComplete }.orEmpty()
                val guidance = listOf("promptGuidance", "prompt", "guidance")
                    .firstNotNullOfOrNull { key -> descriptor.optString(key).trim().takeIf { it.isNotEmpty() } }
                    .orEmpty()
                val overrides = LinkedHashMap<String, String>()
                descriptor.optJSONObject("promptOverrides")?.let { raw ->
                    for (key in raw.keys()) {
                        val segment = AgentPromptSegmentIds.resolve(key) ?: continue
                        val value = raw.opt(key) as? String ?: continue
                        overrides[segment] = value.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH)
                    }
                }
                if (explicitSystemPrompt == null && !personaComplete) {
                    if (personaPrefix.isNotEmpty() && AgentPromptSegmentIds.PERSONA_PREFIX !in overrides) {
                        overrides[AgentPromptSegmentIds.PERSONA_PREFIX] =
                            personaPrefix.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH)
                    }
                    if (personaSuffix.isNotEmpty() && AgentPromptSegmentIds.PERSONA_SUFFIX !in overrides) {
                        overrides[AgentPromptSegmentIds.PERSONA_SUFFIX] =
                            personaSuffix.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH)
                    }
                }
                val contribution = runCatching {
                    AgentPresetContribution(
                        id = normalizedId,
                        name = name,
                        description = description,
                        order = order,
                        terminalTools = triState("terminalTools"),
                        browserTools = triState("browserTools"),
                        deviceDirectTools = triState("deviceDirectTools"),
                        deviceSensitiveReadTools = triState("deviceSensitiveReadTools"),
                        deviceSensitiveActionTools = triState("deviceSensitiveActionTools"),
                        subagentTools = triState("subagentTools"),
                        promptGuidance = guidance.take(16_000),
                        systemPrompt = systemPrompt.take(AgentPresetContribution.MAX_SYSTEM_PROMPT_LENGTH),
                        promptOverrides = overrides,
                    )
                }.getOrNull() ?: continue
                presets += EtaSidecarAgentPreset(ownerId, pluginId, contribution)
            }
        }
        val orderedSections = sections
            .sortedWith(compareBy<EtaSidecarPromptSection> { it.ownerId }.thenBy { it.pluginId }.thenBy { it.order })
            .take(MAX_SIDECAR_PROMPT_SECTIONS)
        val orderedTools = tools
            .sortedWith(compareBy<EtaSidecarTool> { it.ownerId }.thenBy { it.pluginId }.thenBy { it.name })
            .take(MAX_SIDECAR_RUNTIME_TOOLS)
        val orderedPresets = presets
            .distinctBy { it.ownerId to it.contribution.id }
            .sortedWith(compareBy<EtaSidecarAgentPreset> { it.ownerId }.thenBy { it.contribution.order }.thenBy { it.contribution.id })
            .take(MAX_SIDECAR_AGENT_PRESETS)
        return Triple(orderedSections, orderedTools, orderedPresets)
    }

    private fun recordFailureLocked() {
        consecutiveFailures += 1
        if (consecutiveFailures >= FAILURE_THRESHOLD) {
            circuitOpenUntil = clock() + CIRCUIT_COOLDOWN_MS
        }
    }

    private fun statusFromHealthLocked(health: EtaSidecarHealth): EtaSidecarStatus = EtaSidecarStatus(
        enabled = true,
        configured = true,
        available = health.available,
        version = health.version,
        protocol = health.protocol,
        capabilities = health.capabilities,
        lastError = health.detail.takeIf { !health.available },
        circuitOpen = circuitOpenUntil > clock(),
    )

    private fun deregisterLocked() {
        val previous = kernel
        if (previous != null && registry.get(previous.id) === previous) {
            registry.unregister(previous.id)
        }
        kernel = null
    }

    companion object {
        const val KERNEL_ID = "node.sidecar"
        const val FAILURE_THRESHOLD = 3
        const val CIRCUIT_COOLDOWN_MS = 30_000L
        const val RATE_LIMIT_WINDOW_MS = 60_000L
        const val RATE_LIMIT_MAX = 240
        const val MAX_SIDECAR_PROMPT_SECTIONS = 64
        const val MAX_SIDECAR_RUNTIME_TOOLS = 128
        const val MAX_SIDECAR_AGENT_PRESETS = 64
        private const val MAX_SIDECAR_TOOL_PARAMS_BYTES = 32 * 1024
        private val SIDECAR_TOOL_NAME_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9_.-]{1,63}$")
        val PUBLIC_METHODS = setOf("node.info", "node.diagnostics", "node.logs", "sidecar.echo", "plugins.list", "plugins.invoke", "plugins.invokeTool", "plugins.reload", "llm.providers", "llm.models", "llm.stream", "dshgo.contributions", "dshgo.view", "dshgo.invoke", "dshgo.hooks", "dshgo.data", "dshgo.pending", "dshgo.client", "dshgo.media", "dshgo.mcpServers")
    }
}

/** 进程级辅内核管理器；配置存储与 UI 通过它注册、探活和调用。 */
object EtaSidecarManager {
    internal val runtime: EtaSidecarRuntime = EtaSidecarRuntime()

    val status: StateFlow<EtaSidecarStatus> = runtime.status
    val presetRevision: StateFlow<Long> = runtime.presetRevision

    fun currentConfig(): EtaSidecarConfig = runtime.currentConfig()

    fun configure(
        config: EtaSidecarConfig,
        token: String?,
        factory: ((EtaSidecarConfig, String?) -> EtaSidecarKernel)? = null,
    ): Boolean = runtime.configure(config, token, factory)

    fun health(): EtaSidecarHealth = runtime.health()

    fun call(ownerId: String, method: String, paramsJson: String): String = runtime.call(ownerId, method, paramsJson)
    fun stream(ownerId: String, method: String, paramsJson: String, onLine: (String) -> Unit) = runtime.stream(ownerId, method, paramsJson, onLine)

    fun promptSections(): List<EtaSidecarPromptSection> = runtime.promptSections()

    fun runtimeTools(): List<EtaSidecarTool> = runtime.runtimeTools()

    fun agentPresets(): List<EtaSidecarAgentPreset> = runtime.agentPresets()
}
