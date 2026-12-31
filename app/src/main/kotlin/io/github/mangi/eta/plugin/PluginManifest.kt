package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaActivationPolicy
import io.github.mangi.eta.kernel.EtaPluginDescriptor
import org.json.JSONArray
import org.json.JSONObject

/** 插件可申请的能力。宿主只授予集合内的能力，未授予的能力在插件侧不可见。 */
object PluginCapability {
    const val NETWORK = "network"
    const val FILES = "files"
    const val TERMINAL = "terminal"
    const val MCP = "mcp"
    const val MODEL = "model"
    /** 受控调用宿主当前配置的大模型；安装前必须向用户明确提示 Token 费用与数据发送范围。 */
    const val HOST_MODEL = "host_model"
    const val SECRETS = "secrets"
    const val UI_AUTOMATION = "ui_automation"
    const val DEVICE = "device"
    /** 统一多模态生成：插件工具可返回 image/video/audio 生成结果并由宿主落盘展示。 */
    const val MULTIMODAL_GENERATION = "multimodal_generation"
    /** 兼容旧清单里的 image_generation 声明；解析与授权时统一归并到 [MULTIMODAL_GENERATION]。 */
    const val IMAGE_GENERATION = MULTIMODAL_GENERATION
    const val STORAGE = "storage"
    const val UI = "ui"
    const val PROMPT = "prompt"
    const val PROMPT_OVERRIDE = "prompt_override"
    /** 外部/内置插件声明会话级 Agent 预设（模式）：名称、说明、工具策略与提示词指导。 */
    const val AGENT_PRESETS = "agent_presets"
    /** 外部/内置插件向 Agent 模式页贡献可切换的控制项（如计划模式、目标模式、省 Token）。 */
    const val AGENT_CONTROLS = "agent_controls"
    const val SKILLS = "skills"
    const val SERVICES = "services"
    const val SCHEDULER = "scheduler"
    /** 可选辅内核调用能力；需单独授予，默认关闭。 */
    const val SIDECAR = "sidecar"
    /** 向可选辅内核提交可执行插件模块的能力；代码在侧车进程中运行，需单独授予。 */
    const val SIDECAR_PLUGIN = "sidecar_plugin"

    /**
     * 后台事件订阅能力。与 [SCHEDULER] 相互独立；外部 ETAP 事件回调还必须声明并获授 [EVENT]。
     */
    const val BACKGROUND_EVENTS = "background_events"
    /** 兼容旧清单里的 event 声明；解析与授权时统一归并到 [BACKGROUND_EVENTS]。 */
    const val EVENT = BACKGROUND_EVENTS
    const val TTS = "tts"
    /** 外部插件向核心 web_search 提供搜索服务；必须与 network 配对声明。 */
    const val WEB_SEARCH = "web_search"
    /** 外部插件向核心 fetch_url 提供网页读取服务；必须与 network 配对声明。 */
    const val WEB_FETCH = "web_fetch"
    /** 外部插件向核心语音输入提供语音识别服务；必须与 network 配对声明。 */
    const val ASR = "asr"
    /** 外部插件接管知识库文件解析；必须与 network 配对声明。 */
    const val KNOWLEDGE = "knowledge"
    /** 外部插件接管档案记忆工具；必须与 network 配对声明。 */
    const val MEMORY = "memory"
    /** 外部插件动态提供/接管连接器目录；必须与 network 配对声明。 */
    const val CONNECTORS = "connectors"
    /** 外部插件接管上下文压缩摘要生成；可选择搭配 network 调用外部摘要服务。 */
    const val COMPACTION = "compaction"
    /** Static, package-embedded text context sources; they receive no user/session data. */
    const val CONTEXT = "context"
    const val AGENT_TOOLS = "agent_tools"
    const val AGENT_HOOKS = "agent_hooks"
    const val AGENT_OBSERVER = "agent_observer"
    /** Per-round workflow advisor; it can return host-validated guidance, never tool calls. */
    const val AGENT_WORKFLOW = "agent_workflow"
    const val EXECUTION_ENVIRONMENT = "execution_environment"
    const val EXECUTION_BACKEND = "execution_backend"
    /** 向 Linux 运行时市场贡献第三方运行时 family；安装会下载并执行包作者钉死的 aarch64 制品。 */
    const val RUNTIME_FAMILIES = "runtime_families"

    val agentToolRequirements: Set<String> = setOf(FILES, TERMINAL, NETWORK, DEVICE, UI_AUTOMATION, IMAGE_GENERATION, MULTIMODAL_GENERATION)

    val all: Set<String> = setOf(
        NETWORK, FILES, TERMINAL, MCP, MODEL, HOST_MODEL, UI_AUTOMATION, DEVICE, IMAGE_GENERATION, MULTIMODAL_GENERATION, STORAGE, UI, PROMPT, PROMPT_OVERRIDE, AGENT_PRESETS, AGENT_CONTROLS, SKILLS, SERVICES,
        AGENT_TOOLS, AGENT_HOOKS, AGENT_OBSERVER, AGENT_WORKFLOW, EXECUTION_ENVIRONMENT, SCHEDULER, EVENT, BACKGROUND_EVENTS, CONTEXT,
        TTS, WEB_SEARCH, WEB_FETCH, ASR, KNOWLEDGE, MEMORY, CONNECTORS, COMPACTION, EXECUTION_BACKEND, SECRETS, SIDECAR, SIDECAR_PLUGIN, RUNTIME_FAMILIES,
    )

    /** 旧版清单名称到统一能力名的映射；只在解析入口做一次归一化，运行时只认统一名称。 */
    private val legacyAliases: Map<String, String> = mapOf(
        "image_generation" to MULTIMODAL_GENERATION,
        "event" to BACKGROUND_EVENTS,
    )

    /**
     * 外部 .etap 包可声明的全部能力白名单（唯一来源）。
     * 加载器和宿主注册都必须引用这一份，避免两处清单漂移导致「加载通过、注册被拒」。
     */
    val etapExternal: Set<String> = setOf(
        TTS, WEB_SEARCH, WEB_FETCH, ASR, KNOWLEDGE, MEMORY, CONNECTORS, COMPACTION,
        EXECUTION_BACKEND, AGENT_TOOLS, AGENT_OBSERVER, AGENT_WORKFLOW, AGENT_HOOKS,
        SKILLS, PROMPT, PROMPT_OVERRIDE, AGENT_PRESETS, AGENT_CONTROLS, UI, MCP, MODEL, HOST_MODEL,
        NETWORK, SECRETS, CONTEXT, SCHEDULER, BACKGROUND_EVENTS, EXECUTION_ENVIRONMENT,
        TERMINAL, STORAGE, FILES, DEVICE, UI_AUTOMATION, MULTIMODAL_GENERATION,
        SIDECAR_PLUGIN, SERVICES, RUNTIME_FAMILIES,
    )

    fun normalize(raw: String): String = legacyAliases[raw] ?: raw

    fun normalizeAll(raw: Iterable<String>): Set<String> = raw.mapTo(LinkedHashSet()) { normalize(it) }
}

/**
 * 插件清单。`.etap` 包内的 manifest.json 解析后与内置插件的声明同构，
 * 宿主只根据清单决定是否能装、能启用什么，不读取包内其它文件来决定权限。
 */
enum class PluginRuntimeRequirementState {
    SATISFIED,
    MISSING,
    VERSION_MISMATCH,
    PLATFORM_MISMATCH,
    REMOTE_UNAVAILABLE,
    BUNDLE_INVALID,
}

data class PluginRuntimeAvailability(
    val id: String,
    val version: String?,
    val executable: String?,
    val platform: String? = null,
    val architecture: String? = null,
)

data class PluginRuntimeRequirementResult(
    val requirement: PluginRuntimeRequirement,
    val state: PluginRuntimeRequirementState,
    val available: PluginRuntimeAvailability? = null,
)

data class PluginRuntimeRequirement(
    val id: String,
    val version: String? = null,
    val executable: String? = null,
    val source: String = "host",
    val bundlePath: String? = null,
    val terminalProfileId: String? = null,
    val platform: String? = null,
    val architecture: String? = null,
    val sha256: String? = null,
) {
    init {
        require(Regex("^[a-z][a-z0-9._-]{1,63}$").matches(id)) { "invalid runtime requirement id: $id" }
        require(version == null || version.length <= 128) { "runtime requirement version is too long" }
        require(source in setOf("host", "bundled", "eta_runtime", "external", "remote")) {
            "invalid runtime requirement source"
        }
        require(executable == null || Regex("^[a-zA-Z0-9._+-]{1,128}$").matches(executable)) {
            "invalid runtime requirement executable"
        }
        require(bundlePath == null || Regex("^[A-Za-z0-9._/-]{1,256}$").matches(bundlePath) &&
            !bundlePath.split('/').any { it == "." || it == ".." }) { "invalid runtime bundle path" }
        require(terminalProfileId == null || Regex("^[a-z][a-z0-9._-]{1,63}$").matches(terminalProfileId)) {
            "invalid runtime terminal profile id"
        }
        require(terminalProfileId == null || source == "eta_runtime") {
            "terminal profile id requires eta_runtime source"
        }
        require(platform == null || Regex("^[a-z0-9._-]{1,32}$").matches(platform)) { "invalid runtime platform" }
        require(architecture == null || Regex("^[a-z0-9._-]{1,32}$").matches(architecture)) { "invalid runtime architecture" }
        require(sha256 == null || Regex("^[0-9a-f]{64}$").matches(sha256)) { "invalid runtime digest" }
    }
}

data class PluginManifest(
    val id: String,
    val name: String,
    val version: String,
    val runtime: PluginRuntime,
    val entry: String? = null,
    val defaultEnabled: Boolean = false,
    val essential: Boolean = false,
    val capabilities: Set<String> = emptySet(),
    val requires: Set<String> = emptySet(),
    val runtimeRequirements: List<PluginRuntimeRequirement> = emptyList(),
    /** 同一插件累计崩溃达到该次数就自动停用；1 表示一次崩溃即停用。 */
    val maxCrashes: Int = DEFAULT_MAX_CRASHES,
    /** ETAP v2 声明面；未声明的旧插件保持 null，不参与静态描述符装配校验。 */
    val descriptor: EtaPluginDescriptor? = null,
    /** 执行运行时档位：v8 纯沙箱、node 走 Node 侧车、linux-python 走 Linux 环境 Python。 */
    val runtimeProfile: String = "v8",
) {
    init {
        require(ID_PATTERN.matches(id)) { "invalid plugin id: $id" }
        require(version.isNotBlank()) { "plugin $id: version is blank" }
        require(maxCrashes >= 1) { "plugin $id: maxCrashes must be >= 1" }
        require(runtimeProfile in setOf("v8", "node", "linux-python")) { "plugin $id: invalid runtimeProfile $runtimeProfile" }
        val unknown = capabilities - PluginCapability.all
        require(unknown.isEmpty()) { "plugin $id: unknown capabilities $unknown" }
        require(id !in requires) { "plugin $id: requires itself" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("version", version)
        .put("runtime", runtime.name)
        .put("runtimeProfile", runtimeProfile)
        .put("entry", entry)
        .put("defaultEnabled", defaultEnabled)
        .put("essential", essential)
        .put("capabilities", JSONArray(capabilities.sorted()))
        .put("requires", JSONArray(requires.sorted()))
        .put("runtimeRequirements", JSONArray(runtimeRequirements.map { requirement ->
            JSONObject()
                .put("id", requirement.id)
                .put("version", requirement.version)
                .put("executable", requirement.executable)
                .put("source", requirement.source)
                .put("bundlePath", requirement.bundlePath)
                .put("terminalProfileId", requirement.terminalProfileId)
                .put("platform", requirement.platform)
                .put("architecture", requirement.architecture)
                .put("sha256", requirement.sha256)
        }))
        .put("maxCrashes", maxCrashes)
        .also { json ->
            descriptor?.let { json.put("descriptor", it.toJsonObject()) }
        }

    companion object {
        const val DEFAULT_MAX_CRASHES: Int = 1
        const val EXTERNAL_MAX_CRASHES: Int = 1
        private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9._-]{1,63}$")

        fun fromJson(json: JSONObject): PluginManifest {
            val runtimeName = json.optString("runtime", "")
            val runtime = PluginRuntime.entries.firstOrNull { it.name == runtimeName }
                ?: throw IllegalArgumentException("unknown runtime: $runtimeName")
            fun stringSet(key: String): Set<String> {
                val array = json.optJSONArray(key) ?: return emptySet()
                return PluginCapability.normalizeAll((0 until array.length()).mapNotNull { index ->
                    array.optString(index).takeIf { it.isNotBlank() }
                })
            }
            val runtimeRequirements = (0 until (json.optJSONArray("runtimeRequirements")?.length() ?: 0)).map { index ->
                val item = json.getJSONArray("runtimeRequirements").getJSONObject(index)
                PluginRuntimeRequirement(
                    id = item.getString("id"),
                    version = item.optString("version").takeIf { it.isNotBlank() },
                    executable = item.optString("executable").takeIf { it.isNotBlank() },
                    source = item.optString("source", "host"),
                    bundlePath = item.optString("bundlePath").takeIf { it.isNotBlank() },
                    terminalProfileId = item.optString("terminalProfileId").takeIf { it.isNotBlank() },
                    platform = item.optString("platform").takeIf { it.isNotBlank() },
                    architecture = item.optString("architecture").takeIf { it.isNotBlank() },
                    sha256 = item.optString("sha256").takeIf { it.isNotBlank() },
                )
            }
            require(runtimeRequirements.map { it.id }.distinct().size == runtimeRequirements.size) {
                "duplicate runtime requirement"
            }
            return PluginManifest(
                id = json.optString("id"),
                name = json.optString("name", json.optString("id")),
                version = json.optString("version", "0.0.0"),
                runtime = runtime,
                entry = json.optString("entry").takeIf { it.isNotBlank() },
                defaultEnabled = json.optBoolean("defaultEnabled", false),
                essential = json.optBoolean("essential", false),
                capabilities = stringSet("capabilities"),
                requires = stringSet("requires"),
                runtimeRequirements = runtimeRequirements,
                maxCrashes = json.optInt("maxCrashes", DEFAULT_MAX_CRASHES),
                descriptor = json.optJSONObject("descriptor")?.let(::descriptorFromJson),
                runtimeProfile = json.optString("runtimeProfile", "v8").ifBlank { "v8" },
            )
        }
    }
}

private fun EtaPluginDescriptor.toJsonObject(): JSONObject = JSONObject()
    .put("requiredServices", JSONArray(requiredServices.sorted()))
    .put("optionalServices", JSONArray(optionalServices.sorted()))
    .put("providedServices", JSONArray(providedServices.sorted()))
    .put("ownedHooks", JSONArray(ownedHooks.sorted()))
    .put("observedHooks", JSONArray(observedHooks.sorted()))
    .put("wrappedHooks", JSONArray(wrappedHooks.sorted()))
    .put("emittedEvents", JSONArray(emittedEvents.sorted()))
    .put("configType", configType)
    .put("activation", activation.name)
    .put("activationEventPrefixes", JSONArray(activationEventPrefixes.sorted()))

private fun descriptorFromJson(json: JSONObject): EtaPluginDescriptor {
    fun stringSet(key: String): Set<String> {
        val array = json.optJSONArray(key) ?: return emptySet()
        return (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotBlank() }
        }.toSet()
    }
    val activationName = json.optString("activation", "LAZY").uppercase()
    val activation = EtaActivationPolicy.entries.firstOrNull { it.name == activationName }
        ?: throw IllegalArgumentException("unknown plugin activation policy: $activationName")
    return EtaPluginDescriptor(
        requiredServices = stringSet("requiredServices"),
        optionalServices = stringSet("optionalServices"),
        providedServices = stringSet("providedServices"),
        ownedHooks = stringSet("ownedHooks"),
        observedHooks = stringSet("observedHooks"),
        wrappedHooks = stringSet("wrappedHooks"),
        emittedEvents = stringSet("emittedEvents"),
        configType = json.optString("configType").takeIf { it.isNotBlank() },
        activation = activation,
        activationEventPrefixes = stringSet("activationEventPrefixes"),
    )
}
