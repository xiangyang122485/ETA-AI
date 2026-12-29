package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.multimodal.MultimodalHttpBroker
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaHostRpc
import io.github.mangi.eta.kernel.EtaHostServices
import io.github.mangi.eta.kernel.EtaMiddlewareOutcome
import io.github.mangi.eta.kernel.EtaMiddlewareRequest
import io.github.mangi.eta.kernel.EtaMiddlewareValidationException
import io.github.mangi.eta.kernel.EtaPluginAssemblyValidator
import io.github.mangi.eta.kernel.EtaPluginServiceDescriptor
import io.github.mangi.eta.kernel.EtaServiceConflictException
import io.github.mangi.eta.kernel.EtaServiceRegistry
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** 插件内核拒绝启用时的错误码；[code] 面向诊断与界面，不面向模型。 */
class PluginException(val code: String, message: String, cause: Throwable? = null) : RuntimeException(message, cause)

internal data class EtapToolReviewResult(
    val argumentsJson: String,
    val rejectionJson: String? = null,
)

/** 暴露给崩溃处理器的线程归属：插件在自己的线程里崩溃时也能归因到具体插件。 */
internal object PluginCrashGuard {
    private val active = InheritableThreadLocal<String?>()

    fun <T> run(pluginId: String, block: () -> T): T {
        val previous = active.get()
        active.set(pluginId)
        try {
            return block()
        } finally {
            active.set(previous)
        }
    }

    fun current(): String? = active.get()
}

/**
 * 插件内核：注册、依赖解析、能力授予、崩溃隔离与安全模式。
 *
 * 三条硬规则：
 * 1. 任何插件回调抛异常都只归因到该插件；达到 [PluginManifest.maxCrashes] 就自动停用并持久化。
 * 2. 安全模式跳过全部插件，宿主回落到内置默认实现，行为与没有插件时完全一致。
 * 3. 未就绪的运行时（V8/PROCESS/WEB 在加载器落地前）明确拒绝启用，不静默降级。
 */
private const val MAX_EXTERNAL_SERVICE_CALL_DEPTH = 4

private data class ExternalServiceTarget(val providerId: String, val generation: Long, val script: String)
private data class AudioUploadGrant(val ownerId: String, val generation: Long, val bytes: ByteArray)
private data class DocumentUploadGrant(val ownerId: String, val generation: Long, val bytes: ByteArray)

class PluginHost internal constructor(
    private val store: PluginStateStore,
    private val grantedCapabilities: Set<String> = emptySet(),
    private val logger: (String) -> Unit = {},
    private val builtInCapabilityGrants: Map<String, Set<String>> = emptyMap(),
    private val requireExplicitCapabilityGrants: Boolean = false,
    private val pluginFilesDir: File? = null,
    private val isolatedScriptExecutor: ((String, Long, String, String, () -> Boolean) -> String)? = null,
    private val pluginTaskSchedulerFactory: ((String, Long, () -> Set<String>, () -> Boolean) -> PluginTaskScheduler)? = null,
    private val pluginBackgroundEventsFactory: ((String, Long, () -> Set<String>, () -> Boolean) -> PluginBackgroundEvents)? = null,
    private val ttsContributionFactory: ((String, String, Long, String) -> PluginTtsProviderContribution)? = null,
    private val webSearchContributionFactory: ((String, String, String, String, Long) -> WebSearchProviderContribution)? = null,
    private val webFetchContributionFactory: ((String, String, String, String, Long) -> WebFetchProviderContribution)? = null,
    private val asrContributionFactory: ((String, String, String, String, Long) -> AsrProviderContribution)? = null,
    private val knowledgeContributionFactory: ((String, String, String, String, Long) -> KnowledgeParserContribution)? = null,
    private val memoryContributionFactory: ((String, String, String, String, Long) -> MemoryProviderContribution)? = null,
    private val connectorCatalogContributionFactory: ((String, String, String, String, Long) -> ConnectorCatalogProviderContribution)? = null,
    private val compactionContributionFactory: ((String, String, String, String, Long) -> CompactionProviderContribution)? = null,
    private val multimodalProviderContributionFactory: ((String, Long, EtapMultimodalProviderDefinition) -> List<MultimodalProviderContribution>)? = null,
    private val executionBackendBroker: EtapExecutionBackendBroker = EtapExecutionBackendBroker(),
    private val executionBackendExecutorFactory: ((String, Long, EtapExecutionBackendDeclaration) -> EtapExecutionBackendExecutor)? = null,
    private val runtimeResolutionContextProvider: (() -> PluginRuntimeResolutionContext)? = null,
    private val secretStore: EtapPluginSecretStore = MemoryEtapPluginSecretStore(),
    private val networkRequestBroker: ((String, () -> Boolean, (String) -> ByteArray?) -> String)? = null,
    private val isolatedModuleScriptExecutor: ((String, Long, String, String, Map<String, String>, () -> Boolean) -> String)? = null,
) {
    private val audioUploads = java.util.concurrent.ConcurrentHashMap<String, AudioUploadGrant>()
    private val documentUploads = java.util.concurrent.ConcurrentHashMap<String, DocumentUploadGrant>()
    enum class PluginState { REGISTERED, ENABLED, DISABLED, CRASHED, UNAVAILABLE }
    enum class ExternalPackageUninstallResult { UNINSTALLED, NOT_INSTALLED }

    data class PluginStatus(
        val id: String,
        val state: PluginState,
        val crashCount: Int,
        val external: Boolean = false,
        val ownerId: String = id,
        val implementationId: String = id,
    )

    class ServiceBinding<T : Any> internal constructor(
        val ownerId: String,
        val activationGeneration: Long,
        val instance: T,
        internal val serviceType: Class<T>,
    )

    data class StartupReport(
        val safeMode: Boolean,
        val enabled: List<String>,
        val failed: Map<String, String>,
        val skipped: Map<String, String>,
    )

    private class Entry(
        val identity: PluginInstanceIdentity,
        val dependencyOwners: Map<String, String> = emptyMap(),
        val ownerId: String = identity.ownerId,
        val implementationId: String = identity.implementationId,
        val manifest: PluginManifest,
        val plugin: EtaPlugin,
        val external: Boolean = false,
        val runtimeRequired: Boolean = true,
        val externalUiGrantEligible: Boolean = false,
        val defaultConfigJson: String = "{}",
        val externalDefinition: LoadedEtapPackage? = null,
        @Volatile var state: PluginState = PluginState.REGISTERED,
        @Volatile var enablingGeneration: Long? = null,
        var crashCount: Int = 0,
        @Volatile var activationGeneration: Long = 0,
        var activation: ActivationScope? = null,
    )

    private class ActivationScope(val generation: Long) {
        var accepting = true
        val resources = linkedSetOf<OwnedResource>()
    }

    private class OwnedResource(val value: AutoCloseable)

    private val entries = LinkedHashMap<String, Entry>()
    private val blockedExternalReplacements = HashSet<String>()
    private val externalReplacementSecrets = HashMap<String, Map<String, String>>()
    private val externalReplacementSecretKeys = HashMap<String, Set<String>>()
    private val restoredExternalReplacements = HashSet<String>()
    private val services = EtaServiceRegistry()
    private val schedulerLeases = LinkedHashMap<String, MutableMap<Long, PluginTaskSchedulerLease>>()
    private val backgroundEventLeases = LinkedHashMap<String, MutableMap<Long, PluginBackgroundEventLease>>()
    private val contributions = LinkedHashMap<ExtensionPoint<*>, MutableList<Pair<String, Any>>>()
    private var booted = false
    private var sessionCrashes = 0
    private val mutableSurfaceRevision = MutableStateFlow(0L)
    val surfaceRevision: StateFlow<Long> = mutableSurfaceRevision.asStateFlow()

    var safeModeActive: Boolean = false
        private set

    /** 打开安全模式立即停用全部插件（不改写各自的启用状态），下次启动也不再加载。 */
    @Synchronized
    fun setSafeMode(enabled: Boolean) {
        store.setSafeMode(enabled)
        safeModeActive = enabled
        if (!enabled) return
        entries.values.forEach { entry ->
            val id = entry.ownerId
            if (entry.state == PluginState.ENABLED) {
                tearDown(entry, revokeActivation = true)
                entry.state = PluginState.DISABLED
            } else {
                revokePersistentLeases(id, entry.activationGeneration)
                val wasResumable = store.activationResumable(id)
                if (wasResumable) {
                    entry.activationGeneration = store.revokeActivation(id, disablePreference = false)
                }
                val generationCutoff = store.profileGeneration(id) + if (wasResumable) 0L else 1L
                revokeTerminalProfileProcesses(
                    id,
                    generationCutoff,
                    includeHostStopSurvivors = true,
                )
                clearOwnedResources(id)
            }
        }
        mutableSurfaceRevision.value += 1L
    }

    @Synchronized
    fun register(
        manifest: PluginManifest,
        plugin: EtaPlugin,
        defaultConfig: Map<String, Any?> = emptyMap(),
    ) = register(
        PluginInstanceIdentity(manifest.id, manifest.id),
        manifest,
        plugin,
        defaultConfig,
    )

    @Synchronized
    fun register(
        identity: PluginInstanceIdentity,
        manifest: PluginManifest,
        plugin: EtaPlugin,
        defaultConfig: Map<String, Any?> = emptyMap(),
    ) = register(identity, manifest, plugin, defaultConfig, emptyMap())

    @Synchronized
    fun register(
        identity: PluginInstanceIdentity,
        manifest: PluginManifest,
        plugin: EtaPlugin,
        defaultConfig: Map<String, Any?>,
        dependencyOwners: Map<String, String>,
    ) {
        check(!booted) { "plugins must be registered before startAll()" }
        require(identity.implementationId == manifest.id) { "PLUGIN_IMPLEMENTATION_ID_MISMATCH" }
        registerPlan(
            PluginRegistrationPlan(
                identity = identity,
                manifest = manifest,
                plugin = plugin,
                defaultConfig = defaultConfig,
                dependencyOwners = dependencyOwners,
            ),
        )
    }

    @Synchronized
    internal fun registerPlan(plan: PluginRegistrationPlan) {
        registerEntry(plan)
    }

    @Synchronized
    fun register(
        compositionEntry: PluginCompositionEntry,
        plugin: EtaPlugin,
        defaultConfig: Map<String, Any?> = compositionEntry.config,
    ) {
        register(
            compositionEntry.identity,
            compositionEntry.manifest,
            plugin,
            defaultConfig,
            compositionEntry.dependencyBindings.mapValues { it.value.value },
        )
    }

    @Synchronized
    internal fun registerInstalledPackage(
        packageDefinition: LoadedEtapPackage,
        imported: Boolean = false,
        ownerId: String = packageDefinition.manifest.id,
        dependencyBindings: Map<String, String> = emptyMap(),
    ) = registerInstalledInstances(
        listOf(EtapRegistrationCandidate(
            packageDefinition,
            PluginInstanceIdentity(ownerId, packageDefinition.manifest.id),
            imported,
        )),
        dependencyBindingsByOwner = mapOf(ownerId to dependencyBindings),
    )

    @Synchronized
    internal fun registerInstalledPackages(
        packageDefinitions: List<LoadedEtapPackage>,
        importedIds: Set<String> = emptySet(),
        allowBlockedIds: Set<String> = emptySet(),
        ownerIds: Map<String, String> = emptyMap(),
        dependencyBindingsByOwner: Map<String, Map<String, String>> = emptyMap(),
    ) {
        registerInstalledInstances(
            packageDefinitions.map { definition ->
                val ownerId = ownerIds[definition.manifest.id] ?: definition.manifest.id
                EtapRegistrationCandidate(
                    packageDefinition = definition,
                    identity = PluginInstanceIdentity(ownerId, definition.manifest.id),
                    imported = ownerId in importedIds,
                )
            },
            allowBlockedIds,
            dependencyBindingsByOwner,
        )
    }

    @Synchronized
    internal fun registerInstalledInstances(
        candidates: List<EtapRegistrationCandidate>,
        allowBlockedIds: Set<String> = emptySet(),
        dependencyBindingsByOwner: Map<String, Map<String, String>> = emptyMap(),
    ) {
        candidates.forEach { candidate ->
            require(candidate.identity.implementationId == candidate.packageDefinition.manifest.id) {
                "PLUGIN_IMPLEMENTATION_ID_MISMATCH"
            }
            if (candidate.identity.ownerId !in allowBlockedIds) requireReplacementResolved(candidate.identity.ownerId)
        }
        val plans = candidates.map { candidate ->
            val definition = candidate.packageDefinition
            externalRegistrationPlan(definition).copy(identity = candidate.identity)
        }
        require(plans.map { it.identity.ownerId }.distinct().size == plans.size) {
            "PLUGIN_DUPLICATE"
        }
        plans.forEach { candidate ->
            check(entries.none { it.key == candidate.identity.ownerId }) {
                "PLUGIN_DUPLICATE: plugin ${candidate.identity.ownerId} is already registered"
            }
        }
        val conflictingImplementation = plans.firstNotNullOfOrNull { candidate ->
            val existing = entries.values.firstOrNull { it.implementationId == candidate.identity.implementationId }
            candidate.identity.implementationId.takeIf {
                existing != null &&
                    (candidate.identity.ownerId == candidate.identity.implementationId ||
                        !candidate.external || !existing.external)
            }
        }
        if (conflictingImplementation != null) {
            throw PluginException(
                "PLUGIN_IMPLEMENTATION_DUPLICATE",
                "PLUGIN_IMPLEMENTATION_DUPLICATE: implementation $conflictingImplementation is already registered",
            )
        }
        val compositionEntries = entries.values.map { entry ->
            PluginCompositionEntry(
                instanceId = PluginCompositionId(entry.ownerId),
                implementationId = entry.implementationId,
                manifest = entry.manifest,
                enabled = true,
                dependencyBindings = store.dependencyOwners(entry.ownerId)
                    .mapValues { PluginCompositionId(it.value) },
            )
        } + plans.map { plan ->
            PluginCompositionEntry(
                instanceId = PluginCompositionId(plan.identity.ownerId),
                implementationId = plan.identity.implementationId,
                manifest = plan.manifest,
                enabled = true,
                dependencyBindings = (
                    dependencyBindingsByOwner[plan.identity.ownerId]
                        ?: store.dependencyOwners(plan.identity.ownerId)
                    ).mapValues { PluginCompositionId(it.value) },
            )
        }
        val implementations = compositionEntries.associate { it.implementationId to it.manifest }
        val resolved = PluginComposition.requireValid(PluginCompositionSpec(compositionEntries), implementations)
        val resolvedByOwner = resolved.associateBy { it.instanceId.value }
        val planned = plans.map { plan ->
            val compositionEntry = resolvedByOwner.getValue(plan.identity.ownerId)
            val dependencyOwners = plan.manifest.requires.associateWith { implementationId ->
                compositionEntry.dependencyBindings[implementationId]?.value
                    ?: resolved.single { it.implementationId == implementationId }.instanceId.value
            }
            plan.copy(dependencyOwners = dependencyOwners)
        }
        validateDescriptorAssembly(
            entries.values.map { it.ownerId to it.manifest } +
                planned.map { it.identity.ownerId to it.manifest },
        )
        candidates.filter { it.imported }.forEach { candidate ->
            prepareExternalPackageInstall(candidate.identity.ownerId)
        }
        planned.forEach { plan ->
            store.setDependencyOwners(plan.identity.ownerId, plan.dependencyOwners)
            registerPlan(plan)
        }
    }

    private fun validateDescriptorAssembly(manifests: List<Pair<String, PluginManifest>>) {
        val descriptors = manifests.mapNotNull { (ownerId, manifest) ->
            manifest.descriptor?.let { ownerId to it }
        }.toMap()
        if (descriptors.isEmpty()) return
        try {
            EtaPluginAssemblyValidator.validate(
                descriptors = descriptors,
                hostProvidedServices = EtaHostServices.all,
            )
        } catch (failure: io.github.mangi.eta.kernel.EtaDescriptorValidationException) {
            throw PluginException(failure.code, failure.message ?: failure.code, failure)
        }
    }

    private fun externalRegistrationPlan(packageDefinition: LoadedEtapPackage): PluginRegistrationPlan {
        EtapPackageLoader.validateLoadedPackage(packageDefinition)
        val manifest = packageDefinition.manifest
        require(!manifest.defaultEnabled && manifest.runtime == PluginRuntime.V8 &&
            manifest.maxCrashes == 1
        ) {
            "ETAP_PACKAGE_POLICY_INVALID"
        }
        val packageCapabilities = setOf(
            PluginCapability.AGENT_TOOLS,
            PluginCapability.AGENT_OBSERVER,
            PluginCapability.AGENT_WORKFLOW,
            PluginCapability.AGENT_HOOKS,
            PluginCapability.SKILLS,
            PluginCapability.PROMPT,
            PluginCapability.PROMPT_OVERRIDE,
            PluginCapability.AGENT_PRESETS,
            PluginCapability.AGENT_CONTROLS,
            PluginCapability.UI,
            PluginCapability.MCP,
            PluginCapability.MODEL,
            PluginCapability.NETWORK,
            PluginCapability.CONTEXT,
            PluginCapability.SCHEDULER,
            PluginCapability.EVENT,
            PluginCapability.BACKGROUND_EVENTS,
            PluginCapability.EXECUTION_ENVIRONMENT,
            PluginCapability.TERMINAL,
            PluginCapability.STORAGE,
            PluginCapability.FILES,
            PluginCapability.DEVICE,
            PluginCapability.UI_AUTOMATION,
            PluginCapability.IMAGE_GENERATION,
            PluginCapability.MULTIMODAL_GENERATION,
            PluginCapability.TTS,
            PluginCapability.WEB_SEARCH,
            PluginCapability.WEB_FETCH,
            PluginCapability.ASR,
            PluginCapability.KNOWLEDGE,
            PluginCapability.MEMORY,
            PluginCapability.CONNECTORS,
            PluginCapability.COMPACTION,
            PluginCapability.EXECUTION_BACKEND,
            PluginCapability.SECRETS,
            PluginCapability.SIDECAR_PLUGIN,
            PluginCapability.SERVICES,
            PluginCapability.RUNTIME_FAMILIES,
        )
        require(packageDefinition.v8Modules.size <= EtapPackageLoader.MAX_V8_MODULES &&
            packageDefinition.v8Modules.values.sumOf { it.toByteArray(Charsets.UTF_8).size } <=
            EtapPackageLoader.MAX_V8_MODULES_TOTAL_BYTES
        ) { "ETAP_V8_MODULES_INVALID" }
        require(manifest.capabilities.isNotEmpty() && manifest.capabilities.all { it in packageCapabilities } &&
            (PluginCapability.TERMINAL !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities ||
                packageDefinition.tools.any { PluginCapability.TERMINAL in it.requiredCapabilities } ||
                packageDefinition.executionBackends.any { it.command }) &&
            (PluginCapability.STORAGE !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities)
        ) { "ETAP_CAPABILITY_SET_INVALID" }
        require(PluginCapability.MCP !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
            "ETAP_MCP_CAPABILITY_PAIR_INVALID"
        }
        require(PluginCapability.MODEL !in manifest.capabilities || PluginCapability.NETWORK in manifest.capabilities) {
            "ETAP_MODEL_CAPABILITY_PAIR_INVALID"
        }
        require(PluginCapability.EXECUTION_ENVIRONMENT !in manifest.capabilities ||
            PluginCapability.TERMINAL in manifest.capabilities
        ) { "ETAP_EXECUTION_ENVIRONMENT_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.NETWORK !in manifest.capabilities ||
            PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities ||
                PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                PluginCapability.WEB_SEARCH in manifest.capabilities ||
                PluginCapability.WEB_FETCH in manifest.capabilities ||
                PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities ||
                PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities ||
                PluginCapability.COMPACTION in manifest.capabilities
        ) { "ETAP_NETWORK_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.MULTIMODAL_GENERATION !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.WEB_SEARCH !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_WEB_SEARCH_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.WEB_FETCH !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_WEB_FETCH_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.ASR !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_ASR_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.KNOWLEDGE !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_KNOWLEDGE_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.MEMORY !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_MEMORY_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.CONNECTORS !in manifest.capabilities ||
            PluginCapability.NETWORK in manifest.capabilities
        ) { "ETAP_CONNECTORS_CAPABILITY_PAIR_INVALID" }
        require(PluginCapability.STORAGE !in manifest.capabilities ||
            packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_SET_INVALID" }
        require(packageDefinition.serviceProviders.isEmpty() || PluginCapability.SERVICES in manifest.capabilities) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require(packageDefinition.runtimeFamilies.isEmpty() || PluginCapability.RUNTIME_FAMILIES in manifest.capabilities) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require((PluginCapability.MCP in manifest.capabilities) ==
            (packageDefinition.mcpServers.isNotEmpty() || packageDefinition.connectorCatalog.isNotEmpty()) &&
            (PluginCapability.CONNECTORS in manifest.capabilities) == packageDefinition.connectorCatalogProviders.isNotEmpty() &&
            (PluginCapability.COMPACTION in manifest.capabilities) == packageDefinition.compactionProviders.isNotEmpty() &&
            (PluginCapability.MODEL in manifest.capabilities) == packageDefinition.providerAdapters.isNotEmpty() &&
            (PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities) == packageDefinition.executionEnvironments.isNotEmpty() &&
            (PluginCapability.STORAGE in manifest.capabilities) ==
                packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        require(!manifest.essential && manifest.entry == null) {
            "ETAP_MANIFEST_POLICY_INVALID"
        }
        require((PluginCapability.SKILLS in manifest.capabilities) ==
            (packageDefinition.skills.isNotEmpty() || packageDefinition.skillProviders.isNotEmpty())
        ) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require((PluginCapability.PROMPT in manifest.capabilities) == packageDefinition.promptSegments.isNotEmpty() &&
            (PluginCapability.PROMPT_OVERRIDE in manifest.capabilities) == packageDefinition.promptPresets.isNotEmpty() &&
            (PluginCapability.AGENT_PRESETS in manifest.capabilities) == packageDefinition.agentPresets.isNotEmpty() &&
            (PluginCapability.AGENT_CONTROLS in manifest.capabilities) == packageDefinition.agentControls.isNotEmpty()
        ) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require((PluginCapability.AGENT_HOOKS in manifest.capabilities) ==
            (packageDefinition.hooks.isNotEmpty() || packageDefinition.toolReviews.isNotEmpty() || packageDefinition.middleware.isNotEmpty()) &&
            (PluginCapability.CONTEXT in manifest.capabilities) == packageDefinition.contextSources.isNotEmpty() &&
            (PluginCapability.SCHEDULER in manifest.capabilities) == packageDefinition.schedulerTasks.isNotEmpty() &&
            (PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
            (PluginCapability.EVENT in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
            (PluginCapability.AGENT_WORKFLOW in manifest.capabilities) == packageDefinition.workflows.isNotEmpty() &&
            packageDefinition.providerAdapters.size <= EtapPackageLoader.MAX_PROVIDER_ADAPTERS
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        require(
            packageDefinition.uiPages.isEmpty() && packageDefinition.features.isEmpty() && packageDefinition.composerMenu.isEmpty() && packageDefinition.browserUi.isEmpty() &&
                packageDefinition.chatSlots.isEmpty() && packageDefinition.chatSuggestions.isEmpty() &&
                packageDefinition.webRoutes.isEmpty() && packageDefinition.themes.isEmpty() && packageDefinition.startupAnimations.isEmpty() ||
                PluginCapability.UI in manifest.capabilities,
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        return PluginRegistrationPlan(
            identity = PluginInstanceIdentity(manifest.id, manifest.id),
            manifest = manifest,
            plugin = packageDefinition.asPlugin(),
            external = true,
            externalDefinition = packageDefinition,
            defaultConfig = packageDefinition.settingsSchema?.defaults?.let { defaults ->
                buildMap { defaults.keys().forEach { key -> put(key, defaults.getString(key)) } }
            }.orEmpty(),
            runtimeRequired = packageDefinition.tools.any { it.script != null } || packageDefinition.hooks.isNotEmpty() ||
                packageDefinition.workflows.isNotEmpty() || packageDefinition.toolReviews.isNotEmpty() ||
                packageDefinition.middleware.isNotEmpty() || packageDefinition.skillProviders.isNotEmpty() ||
                packageDefinition.webRoutes.isNotEmpty() ||
                packageDefinition.providerAdapters.isNotEmpty() || packageDefinition.browserSessionProviders.isNotEmpty() ||
                packageDefinition.serviceProviders.isNotEmpty() || packageDefinition.runtimeFamilies.isNotEmpty() ||
                packageDefinition.ttsProviders.isNotEmpty() || packageDefinition.webSearchProviders.isNotEmpty() ||
                packageDefinition.webFetchProviders.isNotEmpty() || packageDefinition.asrProviders.isNotEmpty() ||
                packageDefinition.knowledgeParsers.isNotEmpty() || packageDefinition.memoryProviders.isNotEmpty() ||
                packageDefinition.connectorCatalogProviders.isNotEmpty() || packageDefinition.compactionProviders.isNotEmpty(),
            externalUiGrantEligible = packageDefinition.uiPages.isNotEmpty() ||
                packageDefinition.features.isNotEmpty() || packageDefinition.composerMenu.isNotEmpty() || packageDefinition.browserUi.isNotEmpty() ||
                packageDefinition.chatSlots.isNotEmpty() || packageDefinition.chatSuggestions.isNotEmpty() ||
                packageDefinition.webRoutes.isNotEmpty() || packageDefinition.themes.isNotEmpty() ||
                packageDefinition.startupAnimations.isNotEmpty(),
        )
    }

    @Synchronized
    internal fun prepareExternalPackageInstall(ownerId: String) {
        requireReplacementResolved(ownerId)
        check(!entries.containsKey(ownerId)) { "PLUGIN_DUPLICATE: plugin $ownerId is already registered" }
        store.clearPluginState(ownerId)
        secretStore.clearOwner(ownerId)
        store.revokeActivation(ownerId, disablePreference = true)
    }

    @Synchronized
    internal fun rejectInterruptedReplacement(id: String) {
        store.clearPluginState(id)
        secretStore.clearOwner(id)
        store.revokeActivation(id, disablePreference = true)
        store.setEnabled(id, false)
    }

    @Synchronized
    internal fun rejectQuarantinedPackage(id: String) {
        store.clearPluginState(id)
        secretStore.clearOwner(id)
        store.revokeActivation(id, disablePreference = true)
        store.setEnabled(id, false)
    }

    @Synchronized
    fun runtimeRequirementResults(id: String): List<PluginRuntimeRequirementResult> {
        val entry = entries[id] ?: return emptyList()
        val requirements = entry.manifest.runtimeRequirements
        if (requirements.isEmpty()) return emptyList()
        val context = runtimeResolutionContextProvider?.invoke()
            ?: return requirements.map { PluginRuntimeRequirementResult(it, PluginRuntimeRequirementState.MISSING) }
        return PluginRuntimeRequirements.evaluate(requirements, context)
    }

    @Synchronized
    internal fun runtimeAvailability(): List<PluginRuntimeAvailability> =
        contributions[ExtensionPoints.EXECUTION_ENVIRONMENTS]
            ?.mapNotNull { (ownerId, value) ->
                val entry = entries[ownerId] ?: return@mapNotNull null
                if (entry.state != PluginState.ENABLED ||
                    PluginCapability.EXECUTION_ENVIRONMENT !in effectiveGrants(ownerId)
                ) return@mapNotNull null
                val environment = value as ExecutionEnvironmentContribution
                PluginRuntimeAvailability(environment.id, null, null)
            }
            .orEmpty()

    @Synchronized
    fun declaredCapabilities(id: String): Set<String> = entries[id]?.manifest?.capabilities.orEmpty()

    @Synchronized
    fun canGrantCapability(id: String, capability: String): Boolean {
        val entry = entries[id] ?: return false
        val hostGranted = capability in grantedCapabilities ||
            capability == PluginCapability.UI && entry.external && entry.externalUiGrantEligible
        return hostGranted && capability in entry.manifest.capabilities
    }

    private fun registerEntry(plan: PluginRegistrationPlan) {
        val identity = plan.identity
        if (entries.containsKey(identity.ownerId)) {
            throw PluginException("PLUGIN_DUPLICATE", "plugin owner ${identity.ownerId} is already registered")
        }
        val existingImplementation = entries.values.firstOrNull { it.implementationId == identity.implementationId }
        val legacyImplementationConflict = existingImplementation != null &&
            (identity.ownerId == identity.implementationId || existingImplementation.ownerId == existingImplementation.implementationId) &&
            !(plan.external && existingImplementation.external)
        if (legacyImplementationConflict) {
            throw PluginException("PLUGIN_IMPLEMENTATION_DUPLICATE", "implementation ${identity.implementationId} is already registered")
        }
        entries[identity.ownerId] = Entry(
            identity = identity,
            dependencyOwners = plan.dependencyOwners.toMap(),
            manifest = plan.manifest,
            plugin = plan.plugin,
            external = plan.external,
            runtimeRequired = plan.runtimeRequired,
            externalUiGrantEligible = plan.externalUiGrantEligible,
            externalDefinition = plan.externalDefinition,
            defaultConfigJson = JSONObject(plan.defaultConfig).toString(),
            crashCount = store.crashCount(identity.ownerId),
            activationGeneration = store.activationGeneration(identity.ownerId),
        )
    }

    /**
     * 启用一个插件。[manual] 为 true 表示用户显式操作，会清掉此前的崩溃停用记录；
     * 开机批量启用时保持 false，崩溃过的插件不会自动复活。
     */
    @Synchronized
    fun enable(id: String, manual: Boolean = false) {
        requireReplacementResolved(id)
        val entry = entries[id]
            ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
        if (entry.state == PluginState.ENABLED) return
        if (safeModeActive) {
            throw PluginException("SAFE_MODE", "safe mode is on; plugin $id is not loaded")
        }
        val runtimeReady = !entry.runtimeRequired || entry.manifest.runtime.ready ||
            (entry.manifest.runtime == PluginRuntime.V8 && (isolatedScriptExecutor != null || isolatedModuleScriptExecutor != null))
        if (!runtimeReady) {
            entry.state = PluginState.UNAVAILABLE
            throw PluginException(
                "RUNTIME_UNAVAILABLE",
                "plugin $id requires runtime ${entry.manifest.runtime} which is not available yet",
            )
        }
        val runtimeProfileIds = runtimeProfileBindings().map { it.profile.id }.toSet()
        val invalidRuntimeProfiles = entry.manifest.runtimeRequirements.mapNotNull { requirement ->
            requirement.terminalProfileId?.takeIf { it !in runtimeProfileIds }?.let { requirement to it }
        }
        if (invalidRuntimeProfiles.isNotEmpty()) {
            entry.state = PluginState.UNAVAILABLE
            throw PluginException(
                "PLUGIN_RUNTIME_REQUIREMENT_UNAVAILABLE",
                "plugin $id references unavailable terminal profiles: ${invalidRuntimeProfiles.joinToString { it.second }}",
            )
        }
        val runtimeFailures = if (entry.manifest.runtimeRequirements.isEmpty()) {
            emptyList()
        } else {
            val provider = runtimeResolutionContextProvider
            if (provider == null) {
                entry.manifest.runtimeRequirements.map {
                    PluginRuntimeRequirementResult(it, PluginRuntimeRequirementState.MISSING)
                }
            } else {
                PluginRuntimeRequirements.evaluate(entry.manifest.runtimeRequirements, provider())
                    .filter { it.state != PluginRuntimeRequirementState.SATISFIED }
            }
        }
        if (runtimeFailures.isNotEmpty()) {
            entry.state = PluginState.UNAVAILABLE
            throw PluginException(
                "PLUGIN_RUNTIME_REQUIREMENT_UNAVAILABLE",
                "plugin $id runtime requirements are unavailable: ${runtimeFailures.joinToString { "${it.requirement.id}:${it.state}" }}",
            )
        }
        val missing = entry.manifest.requires.filter { dependency ->
            val dependencyEntry = dependencyEntry(entry, dependency)
            dependencyEntry == null ||
                dependencyEntry.implementationId != dependency ||
                dependencyEntry.state != PluginState.ENABLED
        }
        if (missing.isNotEmpty()) {
            throw PluginException("DEPENDENCY_MISSING", "plugin $id requires enabled plugins $missing")
        }
        val denied = entry.manifest.capabilities - effectiveGrants(id)
        if (denied.isNotEmpty()) {
            throw PluginException("CAPABILITY_DENIED", "plugin $id requests denied capabilities $denied")
        }
        val schema = entry.externalDefinition?.settingsSchema
        val storedSettings = store.config(id)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val missingRequired = schema?.fields.orEmpty().filter { field ->
            if (!field.required) return@filter false
            if (field.secret) secretStore.read(id, field.key).isNullOrBlank()
            else storedSettings.optString(field.key, field.defaultValue).isBlank()
        }
        if (missingRequired.isNotEmpty()) {
            throw PluginException("ETAP_SETTINGS_REQUIRED", "plugin $id requires values for ${missingRequired.joinToString { it.key }}")
        }
        if (!manual && !store.isEnabled(id, entry.manifest.defaultEnabled)) {
            entry.state = PluginState.DISABLED
            throw PluginException("PLUGIN_DISABLED", "plugin $id is disabled")
        }
        val resumePersistedProfileLease = !manual && store.isEnabled(id, entry.manifest.defaultEnabled) &&
            store.activationResumable(id) && entry.activationGeneration > 0L
        if (manual) {
            entry.crashCount = 0
            store.setCrashCount(id, 0)
        }
        entry.activationGeneration = store.beginActivation(id, resumePersistedProfileLease)
        entry.activation = ActivationScope(entry.activationGeneration)
        if (entry.manifest.runtime == PluginRuntime.V8) {
            IsolatedJsCalls.activate(id, entry.activationGeneration)
        }
        val context = HostPluginContext(
            entry.manifest,
            entry.activationGeneration,
            entry.defaultConfigJson,
            entry.identity.ownerId,
            entry.identity.implementationId,
        )
        entry.enablingGeneration = entry.activationGeneration
        try {
            PluginCrashGuard.run(id) {
                entry.plugin.enable(context)
                entry.externalDefinition?.runtimeFamilies?.takeIf { it.isNotEmpty() }?.let { families ->
                    RuntimeCatalog.registerContributed(id, families)
                }
            }
            store.completeActivation(id)
        } catch (failure: Throwable) {
            entry.enablingGeneration = null
            revokePersistentLeases(id, entry.activationGeneration)
            clearOwnedResources(id)
            entry.activationGeneration = store.revokeActivation(id, disablePreference = false)
            mutableSurfaceRevision.value += 1L
            recordCrash(id, failure)
            throw failure
        }
        entry.enablingGeneration = null
        entry.state = PluginState.ENABLED
        mutableSurfaceRevision.value += 1L
    }

    @Synchronized
    fun disable(id: String) {
        val entry = entries[id] ?: return
        if (entry.state != PluginState.ENABLED) {
            val previousGeneration = entry.activationGeneration
            revokePersistentLeases(id, previousGeneration)
            entry.activationGeneration = store.revokeActivation(id, disablePreference = true)
            // stopAll 只撤交互 lease；此后 disable 也必须撤掉 surviveHostStop 的持久 lease。
            // cutoff 直接用 revoke 后的档案代际，保证 profileGeneration 只在此递增一次。
            revokeTerminalProfileProcesses(
                id,
                store.profileGeneration(id),
                includeHostStopSurvivors = true,
            )
            if (entry.manifest.runtime == PluginRuntime.V8) {
                IsolatedJsCalls.cancelPlugin(id, previousGeneration)
            }
            clearOwnedResources(id)
            entry.state = PluginState.DISABLED
            mutableSurfaceRevision.value += 1L
            return
        }
        tearDown(entry, revokeActivation = true, disablePreference = true)
        entry.state = PluginState.DISABLED
        mutableSurfaceRevision.value += 1L
    }

    /**
     * Uninstalls an external package while holding the Host monitor. The callback must perform
     * only the package-file removal; it must not call back into EtaKernel or wait on another thread.
     */
    @Synchronized
    internal fun beginExternalReplacement(id: String) {
        requireReplacementResolved(id)
        val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
        if (!entry.external) throw PluginException("PLUGIN_NOT_EXTERNAL", "plugin $id is not an external package")
        blockedExternalReplacements += id
        restoredExternalReplacements.remove(id)
        externalReplacementSecrets[id] = secretStore.snapshotOwner(id)
        externalReplacementSecretKeys[id] = entries[id]?.externalDefinition?.settingsSchema?.fields.orEmpty()
            .filter(EtapSettingField::secret).mapTo(mutableSetOf(), EtapSettingField::key)
        try {
            disable(id)
            store.clearPluginState(id)
        } catch (failure: Throwable) {
            markExternalReplacementUncertain(id)
            throw failure
        }
    }

    @Synchronized
    internal fun replaceExternalPackage(
        ownerId: String,
        packageDefinition: LoadedEtapPackage,
        restoreSecrets: Boolean = false,
    ) {
        if (ownerId !in blockedExternalReplacements) beginExternalReplacement(ownerId)
        val previousEntry = entries[ownerId]
        entries.remove(ownerId)
        try {
            store.clearPluginState(ownerId)
            registerInstalledInstances(
                listOf(EtapRegistrationCandidate(
                    packageDefinition,
                    PluginInstanceIdentity(ownerId, packageDefinition.manifest.id),
                )),
                allowBlockedIds = setOf(ownerId),
            )
            if (restoreSecrets) {
                val retainedKeys = externalReplacementSecretKeys[ownerId].orEmpty()
                externalReplacementSecrets[ownerId]?.filterKeys { it in retainedKeys }?.let {
                    secretStore.restoreOwner(ownerId, it)
                }
                restoredExternalReplacements += ownerId
            }
            entries[ownerId]?.state = PluginState.DISABLED
        } catch (failure: Throwable) {
            entries.remove(ownerId)
            runCatching { store.clearPluginState(ownerId) }.exceptionOrNull()?.let(failure::addSuppressed)
            try {
                store.setEnabled(ownerId, false)
                previousEntry?.let { entry ->
                    entry.state = PluginState.DISABLED
                    entries[ownerId] = entry
                }
            } catch (restoreFailure: Throwable) {
                failure.addSuppressed(restoreFailure)
            }
            val retainedKeys = externalReplacementSecretKeys[ownerId].orEmpty()
            externalReplacementSecrets.remove(ownerId)?.filterKeys { it in retainedKeys }?.let { originalSecrets ->
                runCatching { secretStore.restoreOwner(ownerId, originalSecrets) }
                    .exceptionOrNull()?.let(failure::addSuppressed)
            }
            externalReplacementSecretKeys.remove(ownerId)
            blockedExternalReplacements += ownerId
            throw failure
        }
    }

    internal fun replaceExternalPackage(packageDefinition: LoadedEtapPackage) =
        replaceExternalPackage(packageDefinition.manifest.id, packageDefinition)

    @Synchronized
    internal fun completeExternalReplacement(id: String) {
        if (id in restoredExternalReplacements) {
            restoredExternalReplacements.remove(id)
        } else {
            secretStore.clearOwner(id)
        }
        externalReplacementSecrets.remove(id)
        externalReplacementSecretKeys.remove(id)
        blockedExternalReplacements.remove(id)
    }

    @Synchronized
    internal fun markExternalReplacementUncertain(id: String) {
        blockedExternalReplacements += id
        entries.remove(id)
        externalReplacementSecrets.remove(id)
        externalReplacementSecretKeys.remove(id)
        restoredExternalReplacements.remove(id)
        runCatching { secretStore.clearOwner(id) }
        runCatching { store.clearPluginState(id) }
        runCatching { store.setEnabled(id, false) }
        runCatching { store.revokeActivation(id, disablePreference = true) }
    }

    private fun requireReplacementResolved(id: String) {
        if (id in blockedExternalReplacements) {
            throw PluginException("ETAP_REPLACEMENT_RECOVERY_REQUIRED", "package replacement for $id is unresolved")
        }
    }

    @Synchronized
    internal fun rollbackNewExternalPackage(ownerId: String, removePackage: () -> Unit) {
        val entry = entries[ownerId] ?: run {
            removePackage()
            return
        }
        require(entry.external) { "PLUGIN_NOT_EXTERNAL" }
        disable(ownerId)
        removePackage()
        entries.remove(ownerId)
        mutableSurfaceRevision.value += 1L
    }

    @Synchronized
    internal fun uninstallExternalPackage(ownerId: String, removePackage: () -> Unit): ExternalPackageUninstallResult {
        val entry = entries[ownerId] ?: return ExternalPackageUninstallResult.NOT_INSTALLED
        if (!entry.external) throw PluginException("PLUGIN_NOT_EXTERNAL", "plugin $ownerId is not an external package")

        val originalState = entry.state
        val originalSnapshot = store.snapshotPluginState(ownerId)
        val rollbackSnapshot = originalSnapshot.copy(enabledOverride = false, activationResumable = false)
        val originalSecrets = secretStore.snapshotOwner(ownerId)

        disable(ownerId)
        try {
            store.clearPluginState(ownerId)
            secretStore.clearOwner(ownerId)
            removePackage()
        } catch (failure: Throwable) {
            try {
                store.restorePluginState(ownerId, rollbackSnapshot)
                secretStore.restoreOwner(ownerId, originalSecrets)
            } catch (restoreFailure: Throwable) {
                failure.addSuppressed(restoreFailure)
            }
            entry.state = if (originalState == PluginState.ENABLED) PluginState.DISABLED else originalState
            throw failure
        }

        entries.remove(ownerId)
        return ExternalPackageUninstallResult.UNINSTALLED
    }

    /** 按依赖顺序启用；单个插件失败不会中断其它插件，失败原因进报告。 */
    @Synchronized
    fun startAll(): StartupReport {
        booted = true
        safeModeActive = store.safeMode()
        val enabled = mutableListOf<String>()
        val failed = LinkedHashMap<String, String>()
        val skipped = LinkedHashMap<String, String>()
        if (safeModeActive) {
            entries.values.forEach { entry ->
                skipped[entry.ownerId] = "SAFE_MODE"
                if (store.activationResumable(entry.ownerId)) {
                    entry.activationGeneration = store.revokeActivation(entry.ownerId, disablePreference = false)
                }
            }
            logger("plugin host: safe mode, no plugins loaded")
            return StartupReport(true, enabled, failed, skipped)
        }
        val order = dependencyOrder(skipped)
        for ((index, id) in order.withIndex()) {
            val manifest = entries.getValue(id).manifest
            if (store.isEnabled(id, manifest.defaultEnabled)) {
                try {
                    enable(id)
                    enabled += id
                } catch (failure: Throwable) {
                    failed[id] = (failure as? PluginException)?.code ?: failure.javaClass.simpleName
                    logger("plugin host: $id failed to start: ${failure.message}")
                }
            } else {
                skipped[id] = "DISABLED"
            }
            if (safeModeActive) {
                enabled.clear()
                order.drop(index + 1).forEach { skipped[it] = "SAFE_MODE" }
                return StartupReport(true, enabled, failed, skipped)
            }
        }
        return StartupReport(false, enabled, failed, skipped)
    }

    @Synchronized
    fun stopAll() {
        entries.values.toList().asReversed().forEach { entry ->
            if (entry.state == PluginState.ENABLED) {
                tearDown(entry, revokeActivation = false, preservePersistentLeases = true)
                entry.state = PluginState.DISABLED
            }
        }
    }

    fun <T : Any> service(type: Class<T>): T? = services.get(type)

    @Synchronized
    fun <T : Any> serviceBinding(type: Class<T>, implementationId: String? = null): ServiceBinding<T>? {
        val holder = services.find(type) ?: return null
        val ownerId = holder.ownerId ?: return null
        val entry = entries[ownerId] ?: return null
        if (implementationId != null && entry.implementationId != implementationId) return null
        if (entry.state != PluginState.ENABLED || !isActive(ownerId, entry.activationGeneration)) return null
        return ServiceBinding(ownerId, entry.activationGeneration, holder.instance, type)
    }

    @Synchronized
    fun <T : Any> isCurrentServiceBinding(binding: ServiceBinding<T>): Boolean {
        val entry = entries[binding.ownerId] ?: return false
        val holder = services.find(binding.serviceType) ?: return false
        return entry.state == PluginState.ENABLED &&
            entry.activationGeneration == binding.activationGeneration &&
            isActive(binding.ownerId, binding.activationGeneration) &&
            holder.ownerId == binding.ownerId &&
            holder.instance === binding.instance
    }

    fun <T : Any> service(type: Class<T>, requester: PluginManifest): T? =
        service(type, requester.id, requester)

    private fun <T : Any> service(type: Class<T>, requesterOwnerId: String, requester: PluginManifest): T? {
        val holder = services.find(type) ?: return null
        val providerOwnerId = holder.ownerId ?: return null
        val provider = entries[providerOwnerId] ?: return null
        if (providerOwnerId == requesterOwnerId) return holder.instance
        val requesterEntry = entries[requesterOwnerId] ?: return null
        val boundOwner = requesterEntry.dependencyOwners[provider.implementationId]
        if (boundOwner != null) return providerOwnerId.takeIf { it == boundOwner }?.let { holder.instance }
        if (provider.implementationId !in requester.requires) return null
        return holder.instance
    }

    @Synchronized
    fun isEnabled(id: String): Boolean = entries[id]?.state == PluginState.ENABLED

    @Synchronized
    internal fun runtimeBinding(id: String): EtapRuntimeBinding? = entries[id]?.let { entry ->
        EtapRuntimeBinding(entry.ownerId, entry.identity.implementationId, entry.activationGeneration)
    }

    @Synchronized
    internal fun isActive(id: String, generation: Long): Boolean = synchronized(this) {
        entries[id]?.let { entry ->
            entry.state == PluginState.ENABLED && isCurrentActivation(entry, generation, allowEnabling = false)
        } == true
    }

    private fun isCurrentActivation(entry: Entry, generation: Long, allowEnabling: Boolean): Boolean =
        entry.activationGeneration == generation &&
            (entry.state == PluginState.ENABLED || (allowEnabling && entry.enablingGeneration == generation)) &&
            entry.activation?.generation == generation &&
            entry.activation?.accepting == true

    @Synchronized
    internal fun isCurrentSchedulerBinding(ownerId: String, generation: Long): Boolean {
        val entry = entries[ownerId] ?: return false
        return !safeModeActive &&
            (entry.state == PluginState.ENABLED || entry.enablingGeneration == generation) &&
            entry.activationGeneration == generation &&
            PluginCapability.SCHEDULER in entry.manifest.capabilities &&
            PluginCapability.SCHEDULER in effectiveGrants(ownerId)
    }

    internal fun schedulerGrants(ownerId: String, generation: Long): Set<String> = synchronized(this) {
        if (!isCurrentSchedulerBinding(ownerId, generation)) emptySet() else effectiveGrants(ownerId)
    }

    internal fun isActiveSchedulerTask(ownerId: String, generation: Long): Boolean = synchronized(this) {
        isCurrentSchedulerBinding(ownerId, generation) && activationGeneration(ownerId) == generation
    }

    @Synchronized
    internal fun isCurrentSchedulerLease(ownerId: String, generation: Long): Boolean {
        val entry = entries[ownerId] ?: return false
        return !safeModeActive &&
            entry.activationGeneration == generation &&
            PluginCapability.SCHEDULER in entry.manifest.capabilities &&
            PluginCapability.SCHEDULER in effectiveGrants(ownerId)
    }

    /**
     * 后台事件绑定的四个条件：清单声明、用户授予、owner 处于启用态、代际匹配。
     * 任一不成立，订阅既不能建立，也不会再收到回调。
     */
    @Synchronized
    internal fun isCurrentEventBinding(ownerId: String, generation: Long): Boolean {
        val entry = entries[ownerId] ?: return false
        val required = if (entry.external) {
            setOf(PluginCapability.EVENT, PluginCapability.BACKGROUND_EVENTS)
        } else {
            setOf(PluginCapability.BACKGROUND_EVENTS)
        }
        return !safeModeActive &&
            (entry.state == PluginState.ENABLED || entry.enablingGeneration == generation) &&
            entry.activationGeneration == generation &&
            required.all { it in entry.manifest.capabilities && it in effectiveGrants(ownerId) }
    }

    internal fun eventGrants(ownerId: String, generation: Long): Set<String> = synchronized(this) {
        if (!isCurrentEventBinding(ownerId, generation)) emptySet() else effectiveGrants(ownerId)
    }

    @Synchronized
    fun registerExecutionBackend(
        ownerId: String,
        generation: Long,
        declaration: EtapExecutionBackendDeclaration,
        executor: EtapExecutionBackendExecutor,
    ): AutoCloseable? {
        val entry = entries[ownerId] ?: return null
        val capabilities = buildSet {
            add(PluginCapability.EXECUTION_BACKEND)
            if (declaration.fileOperations.isNotEmpty()) add(PluginCapability.FILES)
            if (declaration.supportsCommand) add(PluginCapability.TERMINAL)
        }
        if (capabilities.isEmpty() || !isCurrentActivation(entry, generation, allowEnabling = true) ||
            !effectiveGrants(ownerId).containsAll(capabilities)
        ) return null
        executionBackendBroker.register(ownerId, generation, declaration, executor)
        val lease = AutoCloseable { executionBackendBroker.revoke(ownerId, generation) }
        return registerOwnedResource(ownerId, generation, capabilities, lease).also {
            if (it == null) executionBackendBroker.revoke(ownerId, generation)
        }
    }

    @Synchronized
    fun unregisterExecutionBackends(ownerId: String, generation: Long) {
        executionBackendBroker.revoke(ownerId, generation)
    }

    fun executeExecutionBackend(
        backendId: String?,
        request: EtapExecutionBackendRequest,
        ownerId: String? = null,
        generation: Long? = null,
    ): EtapExecutionBackendResult {
        if (backendId == null && ownerId != null) {
            return EtapExecutionBackendResult.Failure("BACKEND_NOT_SELECTED", "backend owner requires an explicit backend ID")
        }
        val required = buildSet {
            if (backendId != null) add(PluginCapability.EXECUTION_BACKEND)
            if (request.operation != null) add(PluginCapability.FILES)
            if (request.command != null) add(PluginCapability.TERMINAL)
        }
        if (backendId != null) {
            val selected = executionBackendBroker.binding(backendId, ownerId)
                ?: return EtapExecutionBackendResult.Failure("BACKEND_UNAVAILABLE", "execution backend $backendId is unavailable or ambiguous")
            val declared = buildSet {
                if (selected.declaration.fileOperations.isNotEmpty()) add(PluginCapability.FILES)
                if (selected.declaration.supportsCommand) add(PluginCapability.TERMINAL)
            }
            if (required.isEmpty() || !effectiveGrants(selected.ownerId).containsAll(declared)) {
                return EtapExecutionBackendResult.Failure("BACKEND_REVOKED", "execution backend owner no longer has its declared grants")
            }
        }
        if (backendId != null && required.isEmpty()) {
            return EtapExecutionBackendResult.Failure("BACKEND_OPERATION_REQUIRED", "backend request has no declared operation")
        }
        val requested = buildSet {
            if (request.operation != null) add(PluginCapability.FILES)
            if (request.command != null) add(PluginCapability.TERMINAL)
        }
        if (backendId != null && !requested.all { capability ->
                val declaration = executionBackendBroker.binding(backendId, ownerId)?.declaration
                when (capability) {
                    PluginCapability.FILES -> declaration?.fileOperations?.isNotEmpty() == true
                    PluginCapability.TERMINAL -> declaration?.supportsCommand == true
                    else -> false
                }
            }
        ) {
            return EtapExecutionBackendResult.Failure("BACKEND_DECLARATION_MISMATCH", "request does not exercise the selected backend declaration")
        }
        return executionBackendBroker.execute(backendId, request, isCurrent = { candidate ->
            synchronized(this) {
                val entry = entries[candidate.ownerId] ?: return@synchronized false
                !safeModeActive && isCurrentActivation(entry, candidate.generation, allowEnabling = false) &&
                    effectiveGrants(candidate.ownerId).containsAll(required)
            }
        }, ownerId = ownerId, generation = generation)
    }

    internal fun registerOwnedResource(
        ownerId: String,
        generation: Long,
        capabilities: Set<String>,
        resource: AutoCloseable,
    ): AutoCloseable? = registerResource(ownerId, generation, capabilities, resource) { true }

    internal fun <T : Any> registerContributionResource(
        ownerId: String,
        generation: Long,
        point: ExtensionPoint<T>,
        contribution: T,
        resource: AutoCloseable,
        additionalCapabilities: Set<String> = emptySet(),
    ): AutoCloseable? = registerResource(
        ownerId,
        generation,
        point.capabilitiesFor(synchronized(this) { entries[ownerId]?.external == true }) + additionalCapabilities,
        resource,
    ) {
        isActiveContribution(ownerId, generation, point, contribution)
    }

    private fun registerResource(
        ownerId: String,
        generation: Long,
        capabilities: Set<String>,
        resource: AutoCloseable,
        eligible: () -> Boolean,
    ): AutoCloseable? {
        val release = synchronized(this) {
            val entry = entries[ownerId] ?: return@synchronized null
            val activation = entry.activation ?: return@synchronized null
            if (!isCurrentActivation(entry, generation, allowEnabling = true) || !eligible() ||
                !effectiveGrants(ownerId).containsAll(capabilities)
            ) return@synchronized null
            val registration = OwnedResource(resource)
            activation.resources.add(registration)
            AutoCloseable { synchronized(this) { activation.resources.remove(registration) } }
        }
        if (release == null) runCatching { resource.close() }
        return release
    }

    fun executeIsolatedScript(
        id: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean = { false },
    ): String {
        synchronized(this) {
            val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
            if (entry.manifest.runtime != PluginRuntime.V8) {
                throw PluginException("RUNTIME_MISMATCH", "plugin $id is not a JS plugin")
            }
            if (PluginCapability.AGENT_TOOLS !in entry.manifest.capabilities ||
                PluginCapability.AGENT_TOOLS !in effectiveGrants(id)
            ) {
                throw PluginException("CAPABILITY_DENIED", "plugin $id is not granted ${PluginCapability.AGENT_TOOLS}")
            }
            if (!isActive(id, generation)) throw PluginException("PLUGIN_DISABLED", "plugin $id is disabled")
        }
        if (isolatedScriptExecutor == null && isolatedModuleScriptExecutor == null) {
            throw PluginException("RUNTIME_UNAVAILABLE", "isolated JS execution is unavailable")
        }
        return executePluginScript(id, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
    }

    /**
     * 隔离脚本进程发回的宿主服务调用入口。
     *
     * 该方法只做权限与激活状态校验，然后交给 [EtaHostRpc] 调度；
     * 任何错误都转换成 JSON 错误信封返回，不让脚本侧异常穿透到宿主。
     */
    internal fun handleIsolatedHostCall(
        ownerId: String,
        generation: Long,
        method: String,
        payloadJson: String,
        isCancelled: () -> Boolean = { false },
    ): String {
        var useNetworkBroker = false
        synchronized(this) {
            val entry = entries[ownerId]
                ?: return EtaHostRpc.failure("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            if (entry.manifest.runtime != PluginRuntime.V8) {
                return EtaHostRpc.failure("RUNTIME_MISMATCH", "plugin $ownerId is not a JS plugin")
            }
            if (method == MultimodalHttpBroker.METHOD_NAME) {
                val capabilities = entry.manifest.capabilities
                val grants = effectiveGrants(ownerId)
                val networkProvider = PluginCapability.AGENT_TOOLS in capabilities ||
                    PluginCapability.AGENT_WORKFLOW in capabilities ||
                    PluginCapability.MULTIMODAL_GENERATION in capabilities ||
                    PluginCapability.WEB_SEARCH in capabilities || PluginCapability.WEB_FETCH in capabilities ||
                    PluginCapability.ASR in capabilities || PluginCapability.KNOWLEDGE in capabilities ||
                    PluginCapability.MEMORY in capabilities || PluginCapability.CONNECTORS in capabilities ||
                    PluginCapability.COMPACTION in capabilities
                val networkProviderGranted = PluginCapability.AGENT_TOOLS in grants ||
                    PluginCapability.AGENT_WORKFLOW in grants ||
                    PluginCapability.MULTIMODAL_GENERATION in grants ||
                    PluginCapability.WEB_SEARCH in grants || PluginCapability.WEB_FETCH in grants ||
                    PluginCapability.ASR in grants || PluginCapability.KNOWLEDGE in grants ||
                    PluginCapability.MEMORY in grants || PluginCapability.CONNECTORS in grants ||
                    PluginCapability.COMPACTION in grants
                if (!networkProvider || PluginCapability.NETWORK !in capabilities ||
                    !networkProviderGranted || PluginCapability.NETWORK !in grants
                ) {
                    return EtaHostRpc.failure(
                        "CAPABILITY_DENIED",
                        "plugin $ownerId needs network with agent_tools, agent_workflow, multimodal_generation, web_search, web_fetch, asr, knowledge, memory, connectors, or compaction grants for ${MultimodalHttpBroker.METHOD_NAME}",
                    )
                }
                if (!isActive(ownerId, generation)) {
                    return EtaHostRpc.failure("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
                }
                if (networkRequestBroker == null) {
                    return EtaHostRpc.failure("NETWORK_BROKER_UNAVAILABLE", "宿主网络代理不可用")
                }
                useNetworkBroker = true
            } else {
                val servicesGranted = PluginCapability.SERVICES in entry.manifest.capabilities &&
                    PluginCapability.SERVICES in effectiveGrants(ownerId)
                val sidecarToolBridge = method == "sidecar.invokePluginTool" &&
                    PluginCapability.SIDECAR_PLUGIN in entry.manifest.capabilities &&
                    PluginCapability.SIDECAR_PLUGIN in effectiveGrants(ownerId) &&
                    PluginCapability.AGENT_TOOLS in entry.manifest.capabilities &&
                    PluginCapability.AGENT_TOOLS in effectiveGrants(ownerId)
                if (!servicesGranted && !sidecarToolBridge) {
                    return EtaHostRpc.failure("CAPABILITY_DENIED", "plugin $ownerId is not granted ${PluginCapability.SERVICES}")
                }
                if (!isActive(ownerId, generation)) {
                    return EtaHostRpc.failure("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
                }
            }
        }
        if (useNetworkBroker) {
            val uploadResolver: (String) -> ByteArray? = { handle ->
                synchronized(this) {
                    if (!isActive(ownerId, generation)) {
                        null
                    } else {
                        val audio = audioUploads[handle]
                        if (audio != null && audio.ownerId == ownerId && audio.generation == generation) {
                            audio.bytes
                        } else {
                            val document = documentUploads[handle]
                            if (document != null && document.ownerId == ownerId && document.generation == generation) {
                                document.bytes
                            } else null
                        }
                    }
                }
            }
            return networkRequestBroker?.invoke(payloadJson, isCancelled, uploadResolver)
                ?: EtaHostRpc.failure("NETWORK_BROKER_UNAVAILABLE", "宿主网络代理不可用")
        }
        return EtaHostRpc.dispatch(EtaCoreKernel.services, ownerId, method, payloadJson)
    }

    internal fun executeEtapWebSearchProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.WEB_SEARCH, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted web search provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        return try {
            executePluginScript(ownerId, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
    }

    internal fun executeEtapWebFetchProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.WEB_FETCH, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted web fetch provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        return try {
            executePluginScript(ownerId, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
    }

    internal fun executeEtapAsrProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        audio: ByteArray,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.ASR, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted ASR provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        require(audio.isNotEmpty()) { "ASR_AUDIO_EMPTY" }
        val handle = "asr-" + java.util.UUID.randomUUID()
        audioUploads[handle] = AudioUploadGrant(ownerId, generation, audio)
        return try {
            val args = JSONObject(argumentsJson)
            val audioMeta = args.optJSONObject("audio") ?: JSONObject()
            audioMeta.put("handle", handle)
            args.put("audio", audioMeta)
            executePluginScript(ownerId, generation, script, args.toString(), includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        } finally {
            audioUploads.remove(handle)
        }
    }

    internal fun executeEtapKnowledgeParserScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        document: ByteArray,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.KNOWLEDGE, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted knowledge parser access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        require(document.isNotEmpty()) { "KNOWLEDGE_DOCUMENT_EMPTY" }
        require(document.size <= 32 * 1024 * 1024) { "KNOWLEDGE_DOCUMENT_TOO_LARGE" }
        val handle = "doc-" + java.util.UUID.randomUUID()
        documentUploads[handle] = DocumentUploadGrant(ownerId, generation, document)
        return try {
            val args = JSONObject(argumentsJson)
            val documentMeta = args.optJSONObject("document") ?: JSONObject()
            documentMeta.put("handle", handle)
            args.put("document", documentMeta)
            executePluginScript(ownerId, generation, script, args.toString(), includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        } finally {
            documentUploads.remove(handle)
        }
    }

    internal fun executeEtapMemoryProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.MEMORY, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted memory provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        return try {
            executePluginScript(ownerId, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
    }

    internal fun executeEtapConnectorCatalogProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val required = setOf(PluginCapability.CONNECTORS, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted connector catalog provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        return try {
            executePluginScript(ownerId, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
    }

    internal fun executeEtapCompactionProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            if (PluginCapability.COMPACTION !in entry.manifest.capabilities ||
                PluginCapability.COMPACTION !in effectiveGrants(ownerId)
            ) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${entry.manifest.id} is not granted compaction provider access")
            }
            if (!isActive(ownerId, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is not active")
            }
        }
        return try {
            executePluginScript(ownerId, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
    }

    private fun executePluginScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        includeSecrets: Boolean = false,
        isCancelled: () -> Boolean,
    ): String {
        var modules: Map<String, String> = emptyMap()
        val enrichedArguments = synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            if (!isCurrentActivation(entry, generation, allowEnabling = true)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
            }
            modules = entry.externalDefinition?.v8Modules.orEmpty()
            val schema = entry.externalDefinition?.settingsSchema ?: return@synchronized argumentsJson
            val settings = settingsSnapshot(ownerId, schema)
            if (includeSecrets && PluginCapability.SECRETS in effectiveGrants(ownerId)) {
                schema.fields.filter(EtapSettingField::secret).forEach { field ->
                    secretStore.read(ownerId, field.key)?.let { settings.put(field.key, it) }
                }
            }
            JSONObject(argumentsJson).put("settings", settings).toString()
        }
        if (modules.isNotEmpty()) {
            val moduleExecutor = isolatedModuleScriptExecutor
                ?: throw PluginException("RUNTIME_UNAVAILABLE", "isolated JS module execution is unavailable")
            return moduleExecutor(ownerId, generation, script, enrichedArguments, modules, isCancelled)
        }
        val executor = isolatedScriptExecutor
            ?: throw PluginException("RUNTIME_UNAVAILABLE", "isolated JS execution is unavailable")
        return executor(ownerId, generation, script, enrichedArguments, isCancelled)
    }

    internal fun executeEtapMultimodalProviderScript(
        ownerId: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[ownerId] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val grants = effectiveGrants(ownerId)
            if (PluginCapability.MULTIMODAL_GENERATION !in entry.manifest.capabilities ||
                PluginCapability.NETWORK !in entry.manifest.capabilities ||
                PluginCapability.MULTIMODAL_GENERATION !in grants ||
                PluginCapability.NETWORK !in grants
            ) {
                throw PluginException("CAPABILITY_DENIED", "plugin $ownerId is not granted multimodal provider access")
            }
        }
        return executePluginScript(
            ownerId = ownerId,
            generation = generation,
            script = script,
            argumentsJson = argumentsJson,
            includeSecrets = true,
            isCancelled = isCancelled,
        )
    }

    internal fun executeSkillProviderList(
        ownerId: String,
        generation: Long,
        provider: SkillProviderContribution,
        isCancelled: () -> Boolean,
    ): String = executePluginScript(
        ownerId = ownerId,
        generation = generation,
        script = provider.listScript,
        argumentsJson = JSONObject().put("action", "list").toString(),
        isCancelled = isCancelled,
    )

    internal fun executeWebRoute(
        ownerId: String,
        generation: Long,
        route: WebRouteContribution,
        requestJson: String,
        isCancelled: () -> Boolean,
    ): String = executePluginScript(
        ownerId = ownerId,
        generation = generation,
        script = route.script,
        argumentsJson = requestJson,
        isCancelled = isCancelled,
    )

    internal fun executeSkillProviderRead(
        ownerId: String,
        generation: Long,
        provider: SkillProviderContribution,
        skillId: String,
        isCancelled: () -> Boolean,
    ): String = executePluginScript(
        ownerId = ownerId,
        generation = generation,
        script = provider.readScript,
        argumentsJson = JSONObject().put("action", "read").put("id", skillId).toString(),
        isCancelled = isCancelled,
    )

    internal fun executeEtapProviderAdapter(
        id: String,
        generation: Long,
        script: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): String {
        synchronized(this) {
            val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
            val required = setOf(PluginCapability.MODEL, PluginCapability.NETWORK)
            if (required.any { it !in entry.manifest.capabilities || it !in effectiveGrants(id) }) {
                throw PluginException("CAPABILITY_DENIED", "plugin $id is not granted model network access")
            }
            if (entry.manifest.runtime != PluginRuntime.V8 || !isActive(id, generation)) {
                throw PluginException("PLUGIN_DISABLED", "plugin $id is disabled")
            }
        }
        return executePluginScript(id, generation, script, argumentsJson, includeSecrets = true, isCancelled = isCancelled)
    }

    @Synchronized
    internal fun etapSettingsSchema(id: String): EtapPluginSettingsSchema? =
        entries[id]?.takeIf { it.external }?.externalDefinition?.settingsSchema

    @Synchronized
    internal fun etapSecretConfigured(id: String, key: String): Boolean {
        val entry = entries[id]?.takeIf { it.external }
            ?: throw PluginException("PLUGIN_UNKNOWN", "external plugin $id is not registered")
        val field = entry.externalDefinition?.settingsSchema?.field(key)
            ?: throw PluginException("ETAP_SETTINGS_UNKNOWN_FIELD", "setting $key is not declared")
        if (!field.secret) throw PluginException("ETAP_SETTINGS_VALUE_INVALID", "setting $key is not secret")
        return !secretStore.read(id, key).isNullOrBlank()
    }

    @Synchronized
    internal fun etapSettings(id: String): JSONObject {
        val entry = entries[id]?.takeIf { it.external }
            ?: throw PluginException("PLUGIN_UNKNOWN", "external plugin $id is not registered")
        val schema = entry.externalDefinition?.settingsSchema
            ?: throw PluginException("ETAP_SETTINGS_UNAVAILABLE", "plugin $id has no settings schema")
        return settingsSnapshot(entry.ownerId, schema)
    }

    @Synchronized
    internal fun saveEtapSettings(id: String, values: JSONObject, clearSecrets: Set<String> = emptySet()) {
        requireReplacementResolved(id)
        val entry = entries[id]?.takeIf { it.external }
            ?: throw PluginException("PLUGIN_UNKNOWN", "external plugin $id is not registered")
        if (entry.state == PluginState.ENABLED) {
            throw PluginException("PLUGIN_ACTIVE", "disable plugin $id before changing its settings")
        }
        val schema = entry.externalDefinition?.settingsSchema
            ?: throw PluginException("ETAP_SETTINGS_UNAVAILABLE", "plugin $id has no settings schema")
        val secretFields = schema.fields.filter(EtapSettingField::secret).mapTo(mutableSetOf(), EtapSettingField::key)
        require(clearSecrets.all { it in secretFields }) { "ETAP_SETTINGS_UNKNOWN_SECRET" }
        val normalized = schema.validate(values, allowPartialSecrets = true)
        val nonSecret = JSONObject()
        schema.fields.filterNot(EtapSettingField::secret).forEach { field ->
            nonSecret.put(field.key, values.optString(field.key, field.defaultValue))
        }
        val oldConfig = store.config(id)
        val oldSecrets = secretFields.associateWith { secretStore.read(id, it) }
        try {
            store.setConfig(id, nonSecret.toString())
            normalized.keys().asSequence().filter { it in secretFields }.forEach { key ->
                val value = normalized.getString(key)
                if (value.isNotBlank()) secretStore.write(id, key, value)
            }
            clearSecrets.forEach { secretStore.write(id, it, "") }
        } catch (failure: Throwable) {
            runCatching { store.setConfig(id, oldConfig) }.exceptionOrNull()?.let(failure::addSuppressed)
            oldSecrets.forEach { (key, value) ->
                runCatching { secretStore.write(id, key, value.orEmpty()) }.exceptionOrNull()?.let(failure::addSuppressed)
            }
            throw failure
        }
        mutableSurfaceRevision.value += 1L
    }

    private fun settingsSnapshot(ownerId: String, schema: EtapPluginSettingsSchema): JSONObject {
        val stored = store.config(ownerId)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        val result = JSONObject()
        schema.fields.filterNot(EtapSettingField::secret).forEach { field ->
            result.put(field.key, stored.optString(field.key, field.defaultValue))
        }
        return result
    }

    @Synchronized
    fun grantedCapabilities(id: String): Set<String> = effectiveGrants(id)

    @Synchronized
    fun explicitlyGrantedCapabilities(id: String): Set<String> = store.grantedCapabilities(id)

    @Synchronized
    fun grantCapabilities(id: String, capabilities: Set<String>) {
        requireReplacementResolved(id)
        val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
        require(capabilities.all { capability ->
            capability in entry.manifest.capabilities &&
                (capability in grantedCapabilities ||
                    capability == PluginCapability.UI && entry.external && entry.externalUiGrantEligible)
        }) {
            "plugin $id cannot be granted undeclared or host-denied capabilities"
        }
        val updated = store.grantedCapabilities(id) + capabilities
        store.setGrantedCapabilities(id, updated)
    }

    @Synchronized
    fun revokeCapabilities(id: String, capabilities: Set<String>) {
        val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
        val updated = store.grantedCapabilities(id) - capabilities
        store.setGrantedCapabilities(id, updated)
        val denied = entry.manifest.capabilities - effectiveGrants(id)
        if (entry.state == PluginState.ENABLED && denied.isNotEmpty()) disable(id)
        mutableSurfaceRevision.value += 1L
    }

    /**
     * 列出当前已启用且获授 services 能力的插件所提供的外部 JSON 服务。
     * 调用方自身也必须已启用并获授 services。
     */
    @Synchronized
    internal fun listExternalPluginServices(requesterOwnerId: String): List<EtaPluginServiceDescriptor> {
        val requester = entries[requesterOwnerId] ?: return emptyList()
        if (requester.state != PluginState.ENABLED || PluginCapability.SERVICES !in effectiveGrants(requesterOwnerId)) {
            return emptyList()
        }
        val result = mutableListOf<EtaPluginServiceDescriptor>()
        entries.values.forEach { entry ->
            val definition = entry.externalDefinition ?: return@forEach
            if (entry.state != PluginState.ENABLED || PluginCapability.SERVICES !in effectiveGrants(entry.ownerId)) {
                return@forEach
            }
            definition.serviceProviders.forEach { provider ->
                result += EtaPluginServiceDescriptor(provider.id, entry.ownerId, provider.methods)
            }
        }
        return result
    }

    /**
     * 调用另一个外部插件声明的 JSON 服务。
     * 服务脚本与提供方普通脚本共用隔离 V8、每次执行配额与宿主调用配额；递归调用有独立深度上限。
     */
    internal fun callExternalPluginService(
        requesterOwnerId: String,
        serviceId: String,
        method: String,
        argumentsJson: String,
    ): String {
        val target = synchronized(this) {
            val requester = entries[requesterOwnerId]
                ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $requesterOwnerId is not registered")
            if (requester.state != PluginState.ENABLED) {
                throw PluginException("PLUGIN_DISABLED", "plugin $requesterOwnerId is not enabled")
            }
            requireRuntimeCapability(requesterOwnerId, PluginCapability.SERVICES)
            val matches = entries.values.mapNotNull { entry ->
                val definition = entry.externalDefinition ?: return@mapNotNull null
                val provider = definition.serviceProviders.firstOrNull { it.id == serviceId }
                    ?: return@mapNotNull null
                if (entry.state != PluginState.ENABLED) return@mapNotNull null
                if (PluginCapability.SERVICES !in effectiveGrants(entry.ownerId)) return@mapNotNull null
                if (method !in provider.methods) {
                    throw PluginException("PLUGIN_SERVICE_METHOD_UNKNOWN", "service $serviceId does not declare method $method")
                }
                ExternalServiceTarget(entry.ownerId, entry.activationGeneration, provider.script)
            }
            when {
                matches.isEmpty() -> throw PluginException("PLUGIN_SERVICE_UNAVAILABLE", "service $serviceId is not available")
                matches.size > 1 -> throw PluginException("PLUGIN_SERVICE_CONFLICT", "service $serviceId has multiple providers")
                else -> matches.single()
            }
        }
        val depth = externalServiceCallDepth.get()
        if (depth >= MAX_EXTERNAL_SERVICE_CALL_DEPTH) {
            throw PluginException("PLUGIN_SERVICE_CALL_DEPTH", "external plugin service call depth exceeded")
        }
        val args = runCatching { JSONObject(argumentsJson) }.getOrElse {
            throw PluginException("PLUGIN_SERVICE_ARGS_INVALID", "service arguments must be a JSON object")
        }
        val payload = JSONObject()
            .put("caller", requesterOwnerId)
            .put("service", serviceId)
            .put("method", method)
            .put("args", args)
            .toString()
        externalServiceCallDepth.set(depth + 1)
        try {
            return executePluginScript(
                ownerId = target.providerId,
                generation = target.generation,
                script = target.script,
                argumentsJson = payload,
                includeSecrets = false,
                isCancelled = { false },
            )
        } finally {
            externalServiceCallDepth.set(depth)
        }
    }

    private val externalServiceCallDepth: ThreadLocal<Int> = ThreadLocal.withInitial { 0 }

    private fun effectiveGrants(id: String): Set<String> {
        val entry = entries[id] ?: return emptySet()
        val hostCeiling = grantedCapabilities + if (entry.external && entry.externalUiGrantEligible) {
            setOf(PluginCapability.UI)
        } else emptySet()
        val ceiling = hostCeiling.intersect(entry.manifest.capabilities)
        val explicit = store.grantedCapabilities(id).intersect(ceiling)
        val trusted = (builtInCapabilityGrants[id] ?: builtInCapabilityGrants[entry.implementationId])
            .orEmpty()
            .intersect(ceiling)
        if (entry.external || requireExplicitCapabilityGrants) return trusted + explicit
        return ceiling + trusted
    }

    @Synchronized
    private fun requireRuntimeCapability(id: String, capability: String) {
        val entry = entries[id] ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $id is not registered")
        if (capability !in entry.manifest.capabilities) {
            throw PluginException("CAPABILITY_NOT_DECLARED", "plugin $id must declare $capability")
        }
        if (capability !in effectiveGrants(id)) {
            throw PluginException("CAPABILITY_DENIED", "plugin $id is not granted $capability")
        }
    }

    @Synchronized
    fun mcpExecutionEnvironmentOptions(): List<McpExecutionEnvironmentOption> =
        contributions[ExtensionPoints.EXECUTION_ENVIRONMENTS]
            ?.mapNotNull { (ownerId, value) ->
                val entry = entries[ownerId] ?: return@mapNotNull null
                val contribution = value as ExecutionEnvironmentContribution
                if (entry.state != PluginState.ENABLED ||
                    PluginCapability.EXECUTION_ENVIRONMENT !in effectiveGrants(ownerId) ||
                    PluginCapability.MCP !in entry.manifest.capabilities ||
                    PluginCapability.MCP !in effectiveGrants(ownerId) ||
                    contribution.mcpProcessStarter == null
                ) return@mapNotNull null
                McpExecutionEnvironmentOption(
                    id = contribution.id,
                    label = contribution.label,
                    aliases = contribution.aliases,
                    defaultForCommands = contribution.mcpDefaultForCommands,
                    preferredExecutables = contribution.mcpPreferredExecutables,
                )
            }
            .orEmpty()

    @Synchronized
    fun terminalProfileBindings(): List<TerminalProfileBinding> =
        contributions[ExtensionPoints.EXECUTION_ENVIRONMENTS]
            ?.flatMap { (ownerId, value) ->
                val entry = entries[ownerId] ?: return@flatMap emptyList()
                val contribution = value as ExecutionEnvironmentContribution
                if (entry.state != PluginState.ENABLED ||
                    PluginCapability.EXECUTION_ENVIRONMENT !in effectiveGrants(ownerId) ||
                    PluginCapability.TERMINAL !in effectiveGrants(ownerId)
                ) return@flatMap emptyList()
                contribution.terminalProfiles.map { profile ->
                    TerminalProfileBinding(
                        ownerId = ownerId,
                        executionEnvironment = contribution,
                        profile = profile,
                        activationGeneration = entry.activationGeneration,
                        profileGeneration = store.profileGeneration(ownerId),
                    )
                }
            }
            .orEmpty()

    @Synchronized
    fun terminalProfileBindings(id: String): TerminalProfileBinding? =
        terminalProfileBindings().singleOrNull { it.profile.id == id }

    @Synchronized
    fun runtimeProfileBindings(ownerId: String? = null): List<TerminalProfileBinding> =
        terminalProfileBindings().filter { ownerId == null || it.ownerId == ownerId }

    @Synchronized
    fun hasRuntimeProfileProvider(ownerId: String, profileId: String): Boolean =
        entries[ownerId]?.state == PluginState.ENABLED &&
            runtimeProfileBindings(ownerId).any { it.profile.id == profileId }

    @Synchronized
    fun <T> withActiveTerminalProfile(
        ownerId: String,
        profileId: String,
        action: (TerminalProfileBinding) -> T,
    ): T? {
        val binding = terminalProfileBindings().singleOrNull {
            it.ownerId == ownerId && it.profile.id == profileId
        } ?: return null
        return action(binding)
    }

    @Synchronized
    fun terminalProfiles(): List<TerminalProfileContribution> =
        terminalProfileBindings().map { it.profile }

    @Synchronized
    fun terminalProfile(id: String): TerminalProfileContribution? =
        terminalProfileBindings(id)?.profile

    @Synchronized
    fun <T> withTerminalProfilePayload(
        profileId: String,
        request: ExecutionShellRequest,
        launch: (String) -> T,
    ): T {
        val binding = terminalProfileBindings(profileId)
            ?: throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "terminal profile $profileId is unavailable")
        return withTerminalProfilePayload(binding, request, launch)
    }

    @Synchronized
    fun <T> withTerminalProfilePayload(
        binding: TerminalProfileBinding,
        request: ExecutionShellRequest,
        launch: (String) -> T,
    ): T {
        val activeBinding = terminalProfileBindings(binding.profile.id)
        if (activeBinding != binding) {
            throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "terminal profile ${binding.profile.id} is no longer active")
        }
        val environment = executionEnvironment(binding.executionEnvironment.id)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment ${binding.executionEnvironment.id} is unavailable")
        if (environment.first != binding.ownerId || binding.profile !in environment.second.terminalProfiles) {
            throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "terminal profile ${binding.profile.id} is no longer active")
        }
        return withExecutionShellPayload(
            environment.second.id,
            request.copy(environmentId = environment.second.id, terminalProfileId = binding.profile.id),
            launch,
        )
    }

    @Synchronized
    fun executionEnvironment(id: String): Pair<String, ExecutionEnvironmentContribution>? {
        val candidates = contributions[ExtensionPoints.EXECUTION_ENVIRONMENTS]
            ?.mapNotNull { (ownerId, value) ->
                val entry = entries[ownerId] ?: return@mapNotNull null
                val contribution = value as ExecutionEnvironmentContribution
                if (entry.state != PluginState.ENABLED ||
                    PluginCapability.EXECUTION_ENVIRONMENT !in effectiveGrants(ownerId) ||
                    !contribution.matches(id)
                ) return@mapNotNull null
                ownerId to contribution
            }
            .orEmpty()
        if (candidates.size > 1) {
            throw PluginException("EXECUTION_ENVIRONMENT_DUPLICATE", "execution environment $id has multiple active providers")
        }
        return candidates.singleOrNull()
    }

    fun executionShellPayload(id: String, request: ExecutionShellRequest): String =
        withExecutionShellPayload(id, request) { it }

    @Synchronized
    fun <T> withExecutionShellPayload(
        id: String,
        request: ExecutionShellRequest,
        launch: (String) -> T,
    ): T {
        val (ownerId, contribution) = executionEnvironment(id)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment $id is unavailable")
        requireRuntimeCapability(ownerId, PluginCapability.TERMINAL)
        val generation = activationGeneration(ownerId)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment $id is disabled")
        check(isActiveContribution(ownerId, generation, ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)) {
            "execution environment $id was disabled"
        }
        val payload = try {
            PluginCrashGuard.run(ownerId) { contribution.shellPayload(request) }
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        }
        check(isActiveContribution(ownerId, generation, ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)) {
            "execution environment $id was disabled"
        }
        return launch(payload)
    }

    fun executionProcessStarter(id: String): ExecutionProcessStarter {
        val (ownerId, contribution) = executionEnvironment(id)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment $id is unavailable")
        requireRuntimeCapability(ownerId, PluginCapability.MCP)
        val generation = activationGeneration(ownerId)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment $id is disabled")
        val starter = try {
            PluginCrashGuard.run(ownerId) { contribution.mcpProcessStarter?.invoke() }
        } catch (failure: Throwable) {
            recordCrash(ownerId, generation, failure)
            throw failure
        } ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "execution environment $id does not support MCP stdio")
        return ExecutionProcessStarter { argv, environment ->
            synchronized(this@PluginHost) {
                check(isActiveContribution(ownerId, generation, ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)) {
                    "execution environment $id was disabled"
                }
            }
            val process = try {
                PluginCrashGuard.run(ownerId) { starter.start(argv, environment) }
            } catch (failure: ExecutionProcessStartException) {
                throw PluginException("EXECUTION_PROCESS_START_FAILED", failure.message ?: "process start failed", failure)
            } catch (failure: Throwable) {
                recordCrash(ownerId, generation, failure)
                throw failure
            }
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val failureRecorded = java.util.concurrent.atomic.AtomicBoolean(false)
            val tracked = object : ExecutionManagedProcess {
                private fun <T> observe(block: () -> T): T = try {
                    block()
                } catch (failure: Throwable) {
                    if (failureRecorded.compareAndSet(false, true)) {
                        recordCrash(ownerId, generation, failure)
                    }
                    throw failure
                }

                override val stdin get() = observe { process.stdin }
                override val stdout get() = observe { process.stdout }
                override fun stderrTail(): String = observe { process.stderrTail() }
                override fun isAlive(): Boolean = !closed.get() && observe { process.isAlive() }
                override fun waitForExit(timeoutMs: Long): Int? = observe { process.waitForExit(timeoutMs) }
                override fun close() {
                    if (!closed.compareAndSet(false, true)) return
                    process.close()
                }
            }
            if (registerContributionResource(
                    ownerId,
                    generation,
                    ExtensionPoints.EXECUTION_ENVIRONMENTS,
                    contribution,
                    tracked,
                    setOf(PluginCapability.MCP),
                ) == null
            ) throw PluginException("EXECUTION_ENVIRONMENT_DISABLED", "execution environment $id was disabled")
            tracked
        }
    }

    fun registerTerminalProfileProcess(
        binding: TerminalProfileBinding,
        surviveHostStop: Boolean = false,
        processKey: String? = null,
        revoke: () -> Unit,
    ): AutoCloseable? {
        val registration = synchronized(this) {
            if (terminalProfileBindings(binding.profile.id) != binding) {
                null
            } else {
                synchronized(terminalProfileLock) {
                    val registrations = terminalProfileProcesses.getOrPut(binding.ownerId) { linkedMapOf() }
                    val existing = processKey?.let { key -> registrations.values.firstOrNull { it.processKey == key } }
                    if (existing != null &&
                        existing.binding.profile.id == binding.profile.id &&
                        existing.binding.profileGeneration == binding.profileGeneration &&
                        existing.binding.executionEnvironment.id == binding.executionEnvironment.id
                    ) {
                        existing.referenceCount += 1
                        terminalProfileProcessLease(binding.ownerId, existing)
                    } else {
                        if (existing != null) {
                            registrations.remove(existing.id)
                            terminalProfileRevokeExecutor.execute { runCatching { existing.revoke() } }
                        }
                        val id = ++nextTerminalProfileProcessId
                        val process = TerminalProfileProcess(id, binding, surviveHostStop, processKey, revoke)
                        registrations[id] = process
                        terminalProfileProcessLease(binding.ownerId, process)
                    }
                }
            }
        }
        if (registration == null) revoke()
        return registration
    }

    private fun terminalProfileProcessLease(ownerId: String, process: TerminalProfileProcess): AutoCloseable {
        val released = java.util.concurrent.atomic.AtomicBoolean(false)
        return AutoCloseable {
            if (!released.compareAndSet(false, true)) return@AutoCloseable
            synchronized(terminalProfileLock) {
                val processes = terminalProfileProcesses[ownerId] ?: return@synchronized
                val current = processes[process.id] ?: return@synchronized
                current.referenceCount -= 1
                if (current.referenceCount <= 0) {
                    processes.remove(process.id)
                    if (processes.isEmpty()) terminalProfileProcesses.remove(ownerId)
                }
            }
        }
    }

    private fun revokeTerminalProfileProcesses(
        ownerId: String,
        profileGeneration: Long,
        includeHostStopSurvivors: Boolean,
    ) {
        val leases = synchronized(terminalProfileLock) {
            val processes = terminalProfileProcesses[ownerId] ?: return
            val selected = processes.values.filter { lease ->
                lease.binding.profileGeneration < profileGeneration &&
                    (includeHostStopSurvivors || !lease.surviveHostStop)
            }
            selected.forEach { processes.remove(it.id) }
            if (processes.isEmpty()) terminalProfileProcesses.remove(ownerId)
            selected
        }
        leases.forEach { lease ->
            terminalProfileRevokeExecutor.execute { runCatching { lease.revoke() } }
        }
    }

    @Synchronized
    internal fun activationGeneration(id: String): Long? = entries[id]
        ?.takeIf { it.state == PluginState.ENABLED && it.activation?.accepting == true }
        ?.activationGeneration

    @Synchronized
    internal fun isActiveContribution(
        id: String,
        generation: Long,
        point: ExtensionPoint<*>,
        contribution: Any,
    ): Boolean = isActive(id, generation) && isRegistered(point, id, contribution)

    @Synchronized
    internal fun activeContextSources(): List<ContextSourceDescriptor> {
        if (safeModeActive) return emptyList()
        return contributions[ExtensionPoints.CONTEXT_SOURCES].orEmpty().mapNotNull { (ownerId, value) ->
            val entry = entries[ownerId] ?: return@mapNotNull null
            if (!entry.external || entry.state != PluginState.ENABLED ||
                PluginCapability.CONTEXT !in entry.manifest.capabilities ||
                PluginCapability.CONTEXT !in explicitlyGrantedCapabilities(ownerId) ||
                PluginCapability.CONTEXT !in effectiveGrants(ownerId)
            ) return@mapNotNull null
            val source = value as ContextSourceContribution
            ContextSourceDescriptor(ownerId, source.sourceId, source.title, entry.activationGeneration)
        }
    }

    @Synchronized
    internal fun findContextSource(ownerId: String, sourceId: String): ContextSourceBinding? {
        if (safeModeActive || PluginCapability.CONTEXT !in explicitlyGrantedCapabilities(ownerId)) return null
        val entry = entries[ownerId] ?: return null
        if (!entry.external || entry.state != PluginState.ENABLED ||
            PluginCapability.CONTEXT !in entry.manifest.capabilities ||
            PluginCapability.CONTEXT !in effectiveGrants(ownerId)
        ) return null
        val matches = contributions[ExtensionPoints.CONTEXT_SOURCES].orEmpty()
            .filter { (owner, value) -> owner == ownerId && (value as ContextSourceContribution).sourceId == sourceId }
        if (matches.size != 1) return null
        val contribution = matches.single().second as ContextSourceContribution
        return HostContextSourceBinding(ownerId, entry.activationGeneration, contribution)
    }

    @Synchronized
    internal fun <T : Any> withCurrentContextSource(binding: ContextSourceBinding, publish: () -> T): T? {
        if (safeModeActive || PluginCapability.CONTEXT !in explicitlyGrantedCapabilities(binding.ownerId)) return null
        val entry = entries[binding.ownerId] ?: return null
        if (!entry.external || entry.state != PluginState.ENABLED ||
            entry.activationGeneration != binding.activationGeneration ||
            PluginCapability.CONTEXT !in entry.manifest.capabilities ||
            PluginCapability.CONTEXT !in effectiveGrants(binding.ownerId) ||
            !isRegistered(ExtensionPoints.CONTEXT_SOURCES, binding.ownerId, binding.source)
        ) return null
        val matches = contributions[ExtensionPoints.CONTEXT_SOURCES].orEmpty().count { (owner, value) ->
            owner == binding.ownerId && (value as ContextSourceContribution).sourceId == binding.source.sourceId
        }
        if (matches != 1) return null
        return publish()
    }

    private data class HostContextSourceBinding(
        override val ownerId: String,
        override val activationGeneration: Long,
        override val source: ContextSourceContribution,
    ) : ContextSourceBinding

    @Synchronized
    fun <T : Any> activeExtensions(point: ExtensionPoint<T>): List<T> =
        contributions[point]
            ?.filter { (ownerId, _) -> isContributionOwnerActive(ownerId, point) }
            ?.map { it.second as T }
            .orEmpty()

    @Synchronized
    fun <T : Any> activeExtensionsWithOwner(point: ExtensionPoint<T>): List<Pair<String, T>> =
        contributions[point]
            ?.filter { (ownerId, _) -> isContributionOwnerActive(ownerId, point) }
            ?.map { it.first to it.second as T }
            .orEmpty()

    @Synchronized
    internal fun <T> withActiveFeature(id: String, action: (String, Long, FeatureContribution) -> T): T? {
        val (ownerId, feature) = contributions[ExtensionPoints.FEATURES]
            ?.firstOrNull { (_, value) -> (value as FeatureContribution).id == id }
            ?.let { it.first to (it.second as FeatureContribution) }
            ?: return null
        if (!isContributionOwnerActive(ownerId, ExtensionPoints.FEATURES)) return null
        val generation = activationGeneration(ownerId) ?: return null
        return action(ownerId, generation, feature)
    }

    private fun isContributionOwnerActive(ownerId: String, point: ExtensionPoint<*>): Boolean {
        val entry = entries[ownerId] ?: return false
        val required = point.capabilitiesFor(entry.external)
        return !safeModeActive && entry.state == PluginState.ENABLED &&
            required.all { it in entry.manifest.capabilities && it in effectiveGrants(ownerId) }
    }

    /** 同时带归属插件：技能索引等需要标注来源。 */
    @Synchronized
    fun <T : Any> extensionsWithOwner(point: ExtensionPoint<T>): List<Pair<String, T>> =
        contributions[point]?.map { it.first to it.second as T }.orEmpty()

    @Synchronized
    fun <T : Any> extensions(point: ExtensionPoint<T>): List<T> =
        contributions[point]?.map { it.second as T }.orEmpty()

    internal fun reviewAgentToolCall(
        name: String,
        argumentsJson: String,
        callId: String,
        isCancelled: () -> Boolean = { false },
    ): EtapToolReviewResult {
        var reviewedArguments = argumentsJson
        val reviews = synchronized(this) {
            activeExtensionsWithOwner(ExtensionPoints.AGENT_TOOL_REVIEWS).mapNotNull { (ownerId, review) ->
                val generation = activationGeneration(ownerId) ?: return@mapNotNull null
                if (PluginCapability.AGENT_HOOKS !in effectiveGrants(ownerId)) return@mapNotNull null
                Triple(ownerId, review, generation)
            }
        }
        for ((ownerId, review, generation) in reviews) {
            if (!isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_TOOL_REVIEWS, review)) continue
            try {
                val response = executePluginScript(
                    ownerId,
                    generation,
                    review.script,
                    JSONObject().put("id", callId).put("name", name).put("argumentsJson", reviewedArguments).toString(),
                    isCancelled = {
                        isCancelled() || !isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_TOOL_REVIEWS, review)
                    },
                )
                val decision = JSONObject(response)
                require(decision.opt("allow") is Boolean) { "ETAP_TOOL_REVIEW_RESULT_INVALID" }
                if (!decision.getBoolean("allow")) {
                    val rejection = JSONObject()
                        .put("ok", false)
                        .put("code", "PLUGIN_TOOL_REVIEW_REJECTED")
                        .put("reviewer", review.id)
                        .put("message", decision.optString("reason").take(500))
                        .toString()
                    return EtapToolReviewResult(reviewedArguments, rejection)
                }
                if (decision.has("argumentsJson")) {
                    val transformed = decision.opt("argumentsJson")
                    require(transformed is String) { "ETAP_TOOL_REVIEW_RESULT_INVALID" }
                    JSONObject(transformed)
                    reviewedArguments = transformed
                }
            } catch (failure: Throwable) {
                if (failure is io.github.mangi.eta.agent.runtime.AgentRunCancelledException) throw failure
                if (isActive(ownerId, generation)) recordCrash(ownerId, generation, failure)
            }
        }
        return EtapToolReviewResult(reviewedArguments)
    }

    /** Runs external per-round advisors; tool selections can only narrow the host catalog. */
    /** Active selectable workflows, including their owning plugin and activation generation. */
    @Synchronized
    internal fun activeAgentWorkflowDescriptors(): List<AgentWorkflowDescriptor> {
        if (safeModeActive) return emptyList()
        return activeExtensionsWithOwner(ExtensionPoints.AGENT_WORKFLOWS).mapNotNull { (ownerId, workflow) ->
            val generation = activationGeneration(ownerId) ?: return@mapNotNull null
            AgentWorkflowDescriptor(ownerId, workflow.id, generation)
        }
    }

    internal fun agentWorkflowDecision(
        payloadJson: String,
        isCancelled: () -> Boolean = { false },
        workflowId: String? = null,
    ): AgentWorkflowDecision? {
        val payload = JSONObject(payloadJson)
        val tools = payload.optJSONArray("tools") ?: JSONArray()
        val availableToolNames = (0 until tools.length()).mapNotNullTo(mutableSetOf()) { index ->
            tools.optJSONObject(index)?.optJSONObject("function")?.optString("name")?.takeIf(String::isNotBlank)
        }
        val workflows = synchronized(this) {
            activeExtensionsWithOwner(ExtensionPoints.AGENT_WORKFLOWS).mapNotNull { (ownerId, workflow) ->
                if (workflowId != null) {
                    val separator = workflowId.indexOf('/')
                    val matches = if (separator >= 0) {
                        workflowId == "$ownerId/${workflow.id}"
                    } else {
                        workflow.id == workflowId
                    }
                    if (!matches) return@mapNotNull null
                }
                activationGeneration(ownerId)?.let { Triple(ownerId, workflow, it) }
            }
        }
        val instructions = mutableListOf<String>()
        var allowedToolNames: Set<String>? = null
        val stateUpdates = mutableMapOf<String, String>()
        for ((ownerId, workflow, generation) in workflows) {
            if (!isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_WORKFLOWS, workflow)) continue
            try {
                val stateKey = "$ownerId/${workflow.id}/$generation"
                val workflowPayload = JSONObject(payloadJson).also { payload ->
                    val allStates = payload.optJSONObject("workflowState") ?: JSONObject()
                    payload.put("workflowState", allStates.optJSONObject(stateKey) ?: JSONObject())
                }.toString()
                val response = executePluginScript(ownerId, generation, workflow.script, workflowPayload) {
                    isCancelled() || !isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_WORKFLOWS, workflow)
                }
                if (isCancelled()) throw io.github.mangi.eta.agent.runtime.AgentRunCancelledException()
                if (!isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_WORKFLOWS, workflow)) {
                    throw PluginException("PLUGIN_DISABLED", "workflow result is stale")
                }
                val result = JSONObject(response)
                require(result.keys().asSequence().all { it == "instruction" || it == "toolNames" || it == "state" }) {
                    "ETAP_WORKFLOW_RESULT_INVALID"
                }
                val instruction = result.opt("instruction")
                require(instruction == JSONObject.NULL || instruction == null || instruction is String) {
                    "ETAP_WORKFLOW_RESULT_INVALID"
                }
                val stateJson = if (result.has("state")) {
                    result.optJSONObject("state")?.toString()
                        ?: throw IllegalArgumentException("ETAP_WORKFLOW_STATE_INVALID")
                } else null
                val requestedNames = if (result.has("toolNames")) {
                    val requested = result.optJSONArray("toolNames")
                        ?: throw IllegalArgumentException("ETAP_WORKFLOW_RESULT_INVALID")
                    val names = (0 until requested.length()).map { index ->
                        requested.opt(index) as? String
                            ?: throw IllegalArgumentException("ETAP_WORKFLOW_RESULT_INVALID")
                    }
                    require(names.distinct().size == names.size && names.all { it in availableToolNames }) {
                        "ETAP_WORKFLOW_TOOL_SELECTION_INVALID"
                    }
                    names.toSet()
                } else null
                if (instruction is String && instruction.isNotBlank()) instructions += instruction.take(2_000)
                if (stateJson != null) stateUpdates[stateKey] = stateJson
                if (requestedNames != null) {
                    allowedToolNames = allowedToolNames?.intersect(requestedNames) ?: requestedNames
                }
            } catch (failure: Throwable) {
                if (isCancelled()) throw io.github.mangi.eta.agent.runtime.AgentRunCancelledException()
                if (!isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_WORKFLOWS, workflow)) continue
                if (failure is io.github.mangi.eta.agent.runtime.AgentRunCancelledException) throw failure
                recordCrash(ownerId, generation, failure)
            }
        }
        if (instructions.isEmpty() && allowedToolNames == null && stateUpdates.isEmpty()) return null
        return AgentWorkflowDecision(
            instruction = instructions.takeIf { it.isNotEmpty() }?.joinToString("\n\n"),
            allowedToolNames = allowedToolNames,
            stateUpdates = stateUpdates,
        )
    }

    fun dispatchAgentLifecycleEvent(event: AgentLifecycleEvent) {
        val observers = synchronized(this) {
            activeExtensionsWithOwner(ExtensionPoints.AGENT_OBSERVERS).map { (ownerId, contribution) ->
                Triple(ownerId, contribution, activationGeneration(ownerId))
            }
        }
        observers.forEach { (ownerId, contribution, generation) ->
            if (generation == null || !isRegistered(ExtensionPoints.AGENT_OBSERVERS, ownerId, contribution)) return@forEach
            try {
                PluginCrashGuard.run(ownerId) {
                    if (isActive(ownerId, generation) && isRegistered(ExtensionPoints.AGENT_OBSERVERS, ownerId, contribution)) {
                        contribution.observer.onEvent(event)
                    }
                }
            } catch (failure: Throwable) {
                revokeAgentObserver(ownerId, contribution)
                recordCrash(ownerId, generation, failure)
            }
        }
        val hooks = synchronized(this) {
            activeExtensionsWithOwner(ExtensionPoints.AGENT_HOOKS).map { (ownerId, hook) ->
                Triple(ownerId, hook, activationGeneration(ownerId))
            }
        }
        val payload = JSONObject()
            .put("sessionId", event.sessionId)
            .put("runId", event.runId)
            .put("event", when (event.type) {
                AgentLifecycleEventType.RUN_STARTED -> "agent.run.started"
                AgentLifecycleEventType.RUN_FINISHED -> "agent.run.finished"
                AgentLifecycleEventType.RUN_FAILED -> "agent.run.failed"
                AgentLifecycleEventType.ROUND_STARTED -> "agent.round.started"
                AgentLifecycleEventType.MODEL_REQUEST_STARTED -> "agent.request.started"
                AgentLifecycleEventType.MODEL_RESPONSE_STARTED -> "agent.request.finished"
                AgentLifecycleEventType.ASSISTANT_RECEIVED -> "agent.assistant.received"
                AgentLifecycleEventType.TOOL_STARTED -> "agent.tool.started"
                AgentLifecycleEventType.TOOL_FINISHED -> "agent.tool.finished"
                AgentLifecycleEventType.COMPACTION_STARTED -> "agent.compaction.started"
                AgentLifecycleEventType.COMPACTION_FINISHED -> "agent.compaction.finished"
            })
            .put("round", event.round ?: JSONObject.NULL)
            .put("toolName", event.toolName ?: JSONObject.NULL)
            .put("success", event.success ?: JSONObject.NULL)
            .toString()
        hooks.forEach { (ownerId, hook, generation) ->
            if (hook.event != event.type || generation == null) return@forEach
            if (!isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_HOOKS, hook)) return@forEach
            try {
                executePluginScript(ownerId, generation, hook.script, payload) {
                    !isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_HOOKS, hook)
                }
            } catch (failure: Throwable) {
                if (isActive(ownerId, generation)) recordCrash(ownerId, generation, failure)
            }
        }
    }

    @Synchronized
    internal fun isRegistered(
        point: ExtensionPoint<*>,
        ownerId: String,
        contribution: Any,
    ): Boolean = contributions[point]?.any {
        it.first == ownerId && it.second === contribution
    } == true

    @Synchronized
    private fun revokeAgentObserver(ownerId: String, contribution: AgentObserverContribution) {
        contributions[ExtensionPoints.AGENT_OBSERVERS]?.removeAll {
            it.first == ownerId && it.second === contribution
        }
        mutableSurfaceRevision.value += 1L
    }

    /** 崩溃归因入口：内核的 UncaughtExceptionHandler 和插件回调的 catch 都走这里。 */
    @Synchronized
    fun recordCrash(id: String, failure: Throwable) {
        val entry = entries[id] ?: return
        recordCrash(entry, failure)
    }

    @Synchronized
    fun recordCrash(id: String, generation: Long, failure: Throwable) {
        val entry = entries[id] ?: return
        if (entry.activationGeneration != generation || entry.state != PluginState.ENABLED) return
        recordCrash(entry, failure)
    }

    private fun recordCrash(entry: Entry, failure: Throwable) {
        val id = entry.ownerId
        entry.crashCount += 1
        store.setCrashCount(id, entry.crashCount)
        val description = "$id: ${failure.javaClass.simpleName}: ${failure.message.orEmpty().take(300)}"
        store.setLastCrash(description)
        sessionCrashes += 1
        logger("plugin host: crash #${entry.crashCount} in $id: ${failure.message}")
        if (entry.crashCount >= entry.manifest.maxCrashes) {
            // enable 中途崩溃时状态还是 REGISTERED，但它可能已经注册过服务，同样要清理。
            if (entry.state == PluginState.ENABLED || entry.state == PluginState.REGISTERED) {
                tearDown(entry, revokeActivation = true, disablePreference = true)
            } else {
                entry.activationGeneration = store.revokeActivation(id, disablePreference = true)
            }
            entry.state = PluginState.CRASHED
            store.setEnabled(id, false)
            logger("plugin host: $id disabled after ${entry.crashCount} crash(es)")
        }
        if (sessionCrashes >= SAFE_MODE_CRASH_TOTAL && !safeModeActive) {
            setSafeMode(true)
            logger("plugin host: $sessionCrashes plugin crashes in one session, safe mode enabled")
        }
    }

    data class ContributionQuota(
        val kind: String,
        val used: Int,
        val limit: Int,
    )

    @Synchronized
    fun status(): List<PluginStatus> =
        entries.values.map {
            PluginStatus(
                id = it.ownerId,
                state = it.state,
                crashCount = it.crashCount,
                external = it.external,
                ownerId = it.ownerId,
                implementationId = it.implementationId,
            )
        }

    data class PluginSummary(
        val id: String,
        val name: String,
        val version: String,
        val enabled: Boolean,
        val external: Boolean,
        val essential: Boolean,
    )

    /** 输入区插件面板使用的轻量摘要：名称与启停状态，不暴露内部 manifest 对象。 */
    @Synchronized
    fun pluginSummaries(): List<PluginSummary> =
        entries.values.map {
            PluginSummary(
                id = it.ownerId,
                name = it.manifest.name.ifBlank { it.ownerId },
                version = it.manifest.version,
                enabled = it.state == PluginState.ENABLED,
                external = it.external,
                essential = it.manifest.essential,
            )
        }.sortedWith(compareBy<PluginSummary> { it.essential }.thenBy { !it.enabled }.thenBy { it.name.lowercase() })

    /** 外部插件当前声明的贡献数量与宿主硬上限；未加载或内置插件返回空列表。 */
    @Synchronized
    fun contributionQuotas(ownerId: String): List<ContributionQuota> {
        val def = entries[ownerId]?.externalDefinition ?: return emptyList()
        return listOf(
            ContributionQuota("tools", def.tools.size, EtapPackageLoader.MAX_TOOLS),
            ContributionQuota("sidecar_tools", def.sidecarTools.size, EtapPackageLoader.MAX_SIDECAR_TOOLS),
            ContributionQuota("hooks", def.hooks.size, EtapPackageLoader.MAX_HOOKS),
            ContributionQuota("middleware", def.middleware.size, EtapPackageLoader.MAX_HOOKS),
            ContributionQuota("skills", def.skills.size, EtapPackageLoader.MAX_SKILLS),
            ContributionQuota("skill_providers", def.skillProviders.size, EtapPackageLoader.MAX_SKILL_PROVIDERS),
            ContributionQuota("web_routes", def.webRoutes.size, EtapPackageLoader.MAX_WEB_ROUTES),
            ContributionQuota("prompt_segments", def.promptSegments.size, EtapPackageLoader.MAX_PROMPT_SEGMENTS),
            ContributionQuota("prompt_presets", def.promptPresets.size, EtapPackageLoader.MAX_PROMPT_SEGMENTS),
            ContributionQuota("agent_presets", def.agentPresets.size, EtapPackageLoader.MAX_AGENT_PRESETS),
            ContributionQuota("agent_controls", def.agentControls.size, EtapPackageLoader.MAX_AGENT_CONTROLS),
            ContributionQuota("ui_pages", def.uiPages.size, EtapPackageLoader.MAX_UI_PAGES),
            ContributionQuota("features", def.features.size, EtapPackageLoader.MAX_FEATURES),
            ContributionQuota("composer_menu", def.composerMenu.size, EtapPackageLoader.MAX_COMPOSER_MENU),
            ContributionQuota("chat_slots", def.chatSlots.size, EtapPackageLoader.MAX_CHAT_SLOTS),
            ContributionQuota("chat_suggestions", def.chatSuggestions.size, EtapPackageLoader.MAX_CHAT_SUGGESTIONS),
            ContributionQuota("mcp_servers", def.mcpServers.size, EtapPackageLoader.MAX_MCP_SERVERS),
            ContributionQuota("context_sources", def.contextSources.size, EtapPackageLoader.MAX_CONTEXT_SOURCES),
            ContributionQuota("service_providers", def.serviceProviders.size, EtapPackageLoader.MAX_SERVICE_PROVIDERS),
            ContributionQuota("runtime_families", def.runtimeFamilies.size, EtapPackageLoader.MAX_RUNTIME_FAMILIES),
            ContributionQuota("connector_catalog", def.connectorCatalog.size, EtapPackageLoader.MAX_CONNECTOR_CATALOG),
            ContributionQuota("provider_adapters", def.providerAdapters.size, EtapPackageLoader.MAX_PROVIDER_ADAPTERS),
            ContributionQuota("multimodal_providers", def.multimodalProviders.size, EtapPackageLoader.MAX_MULTIMODAL_PROVIDERS),
            ContributionQuota("web_search_providers", def.webSearchProviders.size, EtapPackageLoader.MAX_WEB_SEARCH_PROVIDERS),
            ContributionQuota("web_fetch_providers", def.webFetchProviders.size, EtapPackageLoader.MAX_WEB_FETCH_PROVIDERS),
            ContributionQuota("asr_providers", def.asrProviders.size, EtapPackageLoader.MAX_ASR_PROVIDERS),
            ContributionQuota("knowledge_parsers", def.knowledgeParsers.size, EtapPackageLoader.MAX_KNOWLEDGE_PARSERS),
            ContributionQuota("memory_providers", def.memoryProviders.size, EtapPackageLoader.MAX_MEMORY_PROVIDERS),
            ContributionQuota("execution_backends", def.executionBackends.size, EtapPackageLoader.MAX_EXECUTION_BACKENDS),
            ContributionQuota("sidecar_plugins", def.sidecarPlugins.size, EtapPackageLoader.MAX_SIDECAR_PLUGINS),
        )
    }

    fun lastCrash(): String? = store.lastCrash()

    fun safeMode(): Boolean = store.safeMode()

    private fun tearDown(
        entry: Entry,
        revokeActivation: Boolean,
        disablePreference: Boolean = false,
        preservePersistentLeases: Boolean = false,
    ) {
        val previousGeneration = entry.activationGeneration
        val activation = entry.activation
        if (activation != null && activation.generation == previousGeneration) activation.accepting = false
        if (revokeActivation) {
            val nextProfileGeneration = store.profileGeneration(entry.ownerId) + 1L
            entry.activationGeneration = store.revokeActivation(entry.ownerId, disablePreference)
            revokeTerminalProfileProcesses(
                entry.ownerId,
                nextProfileGeneration,
                includeHostStopSurvivors = true,
            )
        } else {
            revokeTerminalProfileProcesses(
                entry.ownerId,
                store.profileGeneration(entry.ownerId) + 1L,
                includeHostStopSurvivors = false,
            )
        }
        val id = entry.ownerId
        if (revokeActivation) revokePersistentLeases(id, previousGeneration)
        IsolatedJsCalls.cancelPlugin(id, previousGeneration)
        closeActivationResources(entry, previousGeneration)
        try {
            PluginCrashGuard.run(id) {
                entry.plugin.disable(
                    HostPluginContext(
                        entry.manifest,
                        previousGeneration,
                        ownerId = entry.ownerId,
                        implementationId = entry.implementationId,
                    ),
                )
            }
        } catch (failure: Throwable) {
            logger("plugin host: $id failed to disable cleanly: ${failure.message}")
        }
        clearOwnedResources(id, preservePersistentLeases)
    }

    /**
     * 撤销该 owner/generation 的全部持久租约：定时任务与后台事件订阅走同一条撤销路径，
     * 停用、安全模式、崩溃与卸载都收敛到这里。
     */
    private fun revokePersistentLeases(ownerId: String, generation: Long) {
        val scheduler = synchronized(this) {
            schedulerLeases.remove(ownerId)?.values?.toList().orEmpty()
        }
        val events = synchronized(this) {
            backgroundEventLeases.remove(ownerId)?.values?.toList().orEmpty()
        }
        val owned = synchronized(this) {
            entries[ownerId]?.activation?.takeIf { it.generation == generation }
                ?.resources?.map { it.value }.orEmpty()
        }
        val ownedScheduler = owned.filterIsInstance<PluginTaskSchedulerLease>()
        val ownedEvents = owned.filterIsInstance<PluginBackgroundEventLease>()
        (scheduler + ownedScheduler).distinct()
            .forEach { lease -> runCatching { lease.revokePersistentTasks() } }
        (events + ownedEvents).distinct()
            .forEach { lease -> runCatching { lease.revokePersistentSubscriptions() } }
    }

    private fun closeActivationResources(entry: Entry, generation: Long) {
        val resources = synchronized(this) {
            entry.activation?.takeIf { it.generation == generation }?.let { activation ->
                activation.accepting = false
                activation.resources.map { it.value }.also { activation.resources.clear() }
            }.orEmpty()
        }
        resources.forEach { resource -> runCatching { resource.close() } }
    }

    private fun executeExternalMiddleware(
        ownerId: String,
        generation: Long,
        contribution: EtapMiddlewareContribution,
        request: EtaMiddlewareRequest,
        payloadJson: String,
    ): EtaMiddlewareOutcome {
        if (!isActive(ownerId, generation)) {
            return EtaMiddlewareOutcome.Deny("PLUGIN_DISABLED", "plugin $ownerId is no longer active")
        }
        val envelope = runCatching { JSONObject(payloadJson) }.getOrElse { JSONObject() }
        envelope.put(
            "_etaMiddleware",
            JSONObject()
                .put("id", contribution.id)
                .put("stage", request.stage.name.lowercase())
                .put("executionId", request.executionId)
                .put("round", request.round ?: JSONObject.NULL)
                .put("toolName", request.toolName ?: JSONObject.NULL)
                .put("attempt", request.attempt),
        )
        val response = try {
            executePluginScript(
                ownerId = ownerId,
                generation = generation,
                script = contribution.script,
                argumentsJson = envelope.toString(),
                isCancelled = {
                    !isActiveContribution(ownerId, generation, ExtensionPoints.AGENT_MIDDLEWARES, contribution)
                },
            )
        } catch (failure: Throwable) {
            if (isActive(ownerId, generation)) recordCrash(ownerId, generation, failure)
            return EtaMiddlewareOutcome.Continue
        }
        val decision = runCatching { JSONObject(response) }.getOrNull() ?: return EtaMiddlewareOutcome.Continue
        return when (decision.optString("decision").trim().lowercase()) {
            "continue", "" -> EtaMiddlewareOutcome.Continue
            "deny" -> EtaMiddlewareOutcome.Deny(
                code = decision.optString("code").trim().takeIf { it.isNotEmpty() }?.take(64)
                    ?: "PLUGIN_MIDDLEWARE_DENIED",
                message = decision.optString("message").trim().take(500).ifBlank { "plugin ${contribution.id} denied" },
            )
            "retry" -> EtaMiddlewareOutcome.Retry(
                reason = decision.optString("reason").trim().take(200).ifBlank { "plugin requested retry" },
                delayMs = decision.optInt("delayMs", 0).coerceIn(0, 1_000),
            )
            "replace" -> {
                val replacement = decision.optJSONObject("payload")?.toString()
                    ?: decision.optString("payloadJson").takeIf { it.isNotBlank() }
                if (replacement == null) EtaMiddlewareOutcome.Continue
                else runCatching { JSONObject(replacement) }.getOrNull()
                    ?.let { EtaMiddlewareOutcome.Replace(it.toString(), decision.optString("reason").take(200)) }
                    ?: EtaMiddlewareOutcome.Continue
            }
            else -> EtaMiddlewareOutcome.Continue
        }
    }

    private fun clearOwnedResources(id: String, preservePersistentLeases: Boolean = false) {
        executionBackendBroker.revokeOwner(id)
        entries[id]?.activation?.generation?.let { generation ->
            entries[id]?.let { closeActivationResources(it, generation) }
        }
        synchronized(this) {
            entries[id]?.activation = null
            if (!preservePersistentLeases) {
                schedulerLeases.remove(id)
                backgroundEventLeases.remove(id)
            }
            services.removeOwner(id)
            EtaCoreKernel.middleware.removeOwner(id)
            contributions.values.forEach { list -> list.removeAll { it.first == id } }
            mutableSurfaceRevision.value += 1L
        }
        RuntimeCatalog.unregisterOwner(id)
    }

    private fun entryForImplementation(implementationId: String): Entry? =
        entries.values.singleOrNull { it.implementationId == implementationId }

    private fun dependencyEntry(entry: Entry, implementationId: String): Entry? =
        if (entry.dependencyOwners.containsKey(implementationId)) {
            entries[entry.dependencyOwners.getValue(implementationId)]
        } else {
            entryForImplementation(implementationId)
        }

    private fun dependencyOrder(skipped: MutableMap<String, String>): List<String> {
        val ordered = mutableListOf<String>()
        val visiting = mutableSetOf<String>()
        val done = mutableSetOf<String>()

        fun visit(ownerId: String): Boolean {
            if (ownerId in done) return true
            val entry = entries[ownerId]
            if (entry == null) {
                skipped[ownerId] = "DEPENDENCY_UNKNOWN"
                return false
            }
            if (!visiting.add(ownerId)) {
                skipped[ownerId] = "DEPENDENCY_CYCLE"
                return false
            }
            for (dependencyImplementationId in entry.manifest.requires) {
                val dependency = dependencyEntry(entry, dependencyImplementationId)
                if (dependency == null || dependency.implementationId != dependencyImplementationId) {
                    skipped[dependencyImplementationId] = "DEPENDENCY_UNKNOWN"
                    continue
                }
                if (!visit(dependency.ownerId)) return false
            }
            visiting.remove(ownerId)
            done.add(ownerId)
            ordered.add(ownerId)
            return true
        }

        entries.keys.toList().forEach { visit(it) }
        return ordered
    }

    private inner class HostPluginContext(
        override val manifest: PluginManifest,
        override val activationGeneration: Long,
        private val defaultConfigJson: String = "{}",
        override val ownerId: String = manifest.id,
        override val implementationId: String = manifest.id,
    ) : PluginContext, EtapScriptExecutionContext, EtapTtsProviderRegistrar, EtapWebSearchProviderRegistrar, EtapWebFetchProviderRegistrar, EtapAsrProviderRegistrar, EtapKnowledgeParserRegistrar, EtapMemoryProviderRegistrar, EtapConnectorCatalogProviderRegistrar, EtapCompactionProviderRegistrar, EtapExecutionBackendRegistrar, EtapMultimodalProviderRegistrar {
        override fun register(definition: EtapExecutionBackendDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.EXECUTION_BACKEND !in manifest.capabilities) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare execution backend")
                }
                if (PluginCapability.EXECUTION_BACKEND !in effectiveGrants(ownerId)) return
                val declaration = EtapExecutionBackendDeclaration(
                    backendId = definition.backendId,
                    label = definition.label,
                    aliases = definition.aliases,
                    supportsWorkspace = definition.workspace,
                    fileOperations = definition.fileOperations,
                    supportsCommand = definition.command,
                )
                val executor = executionBackendExecutorFactory?.invoke(ownerId, activationGeneration, declaration)
                    ?: EtapExecutionBackendExecutor {
                        EtapExecutionBackendResult.Failure(
                            "BACKEND_HOST_DISPATCH_UNAVAILABLE",
                            "host execution backend dispatcher is unavailable",
                        )
                    }
                registerExecutionBackend(ownerId, activationGeneration, declaration, executor)
                    ?: throw PluginException("EXECUTION_BACKEND_UNAVAILABLE", "execution backend grant is unavailable")
            }
        }

        override fun register(definition: EtapWebFetchProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.WEB_FETCH !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare web fetch provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.WEB_FETCH !in grants || PluginCapability.NETWORK !in grants) return
                val factory = webFetchContributionFactory
                    ?: throw PluginException("WEB_FETCH_UNAVAILABLE", "web fetch host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.WEB_FETCH_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as WebFetchProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("WEB_FETCH_DUPLICATE", "web fetch provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.WEB_FETCH_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.WEB_FETCH_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapAsrProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.ASR !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare ASR provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.ASR !in grants || PluginCapability.NETWORK !in grants) return
                val factory = asrContributionFactory
                    ?: throw PluginException("ASR_UNAVAILABLE", "ASR host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.ASR_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as AsrProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("ASR_DUPLICATE", "ASR provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.ASR_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.ASR_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapKnowledgeParserDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.KNOWLEDGE !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare knowledge parser capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.KNOWLEDGE !in grants || PluginCapability.NETWORK !in grants) return
                val factory = knowledgeContributionFactory
                    ?: throw PluginException("KNOWLEDGE_UNAVAILABLE", "knowledge host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.KNOWLEDGE_PARSERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as KnowledgeParserContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("KNOWLEDGE_DUPLICATE", "knowledge parser ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.KNOWLEDGE_PARSERS, contribution)
                contributions.getOrPut(ExtensionPoints.KNOWLEDGE_PARSERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapMemoryProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.MEMORY !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare memory provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.MEMORY !in grants || PluginCapability.NETWORK !in grants) return
                val factory = memoryContributionFactory
                    ?: throw PluginException("MEMORY_UNAVAILABLE", "memory host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.MEMORY_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as MemoryProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("MEMORY_DUPLICATE", "memory provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.MEMORY_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.MEMORY_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapCompactionProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.COMPACTION !in manifest.capabilities) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare compaction provider capability")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.COMPACTION !in grants) return
                val factory = compactionContributionFactory
                    ?: throw PluginException("COMPACTION_UNAVAILABLE", "compaction host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.COMPACTION_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as CompactionProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("COMPACTION_DUPLICATE", "compaction provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.COMPACTION_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.COMPACTION_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapConnectorCatalogProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.CONNECTORS !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare connector catalog provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.CONNECTORS !in grants || PluginCapability.NETWORK !in grants) return
                val factory = connectorCatalogContributionFactory
                    ?: throw PluginException("CONNECTOR_CATALOG_UNAVAILABLE", "connector catalog host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as ConnectorCatalogProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("CONNECTOR_CATALOG_DUPLICATE", "connector catalog provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.CONNECTOR_CATALOG_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapWebSearchProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.WEB_SEARCH !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare web search provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.WEB_SEARCH !in grants || PluginCapability.NETWORK !in grants) return
                val factory = webSearchContributionFactory
                    ?: throw PluginException("WEB_SEARCH_UNAVAILABLE", "web search host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.WEB_SEARCH_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as WebSearchProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("WEB_SEARCH_DUPLICATE", "web search provider ${definition.id} is already registered")
                }
                val contribution = factory(definition.id, definition.name, ownerId, definition.script, activationGeneration)
                validateContribution(ExtensionPoints.WEB_SEARCH_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.WEB_SEARCH_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapTtsProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.TTS !in manifest.capabilities) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare TTS")
                }
                if (PluginCapability.TTS !in effectiveGrants(ownerId)) return
                val factory = ttsContributionFactory
                    ?: throw PluginException("TTS_UNAVAILABLE", "TTS host factory is unavailable")
                val contribution = factory(definition.id, ownerId, activationGeneration, definition.script)
                validateContribution(ExtensionPoints.TTS_PROVIDERS, contribution)
                contributions.getOrPut(ExtensionPoints.TTS_PROVIDERS) { mutableListOf() }.add(ownerId to contribution)
            }
        }

        override fun register(definition: EtapMultimodalProviderDefinition) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.MULTIMODAL_GENERATION !in manifest.capabilities ||
                    PluginCapability.NETWORK !in manifest.capabilities
                ) {
                    throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} did not declare multimodal generation provider capabilities")
                }
                val grants = effectiveGrants(ownerId)
                if (PluginCapability.MULTIMODAL_GENERATION !in grants || PluginCapability.NETWORK !in grants) return
                val factory = multimodalProviderContributionFactory
                    ?: throw PluginException("MULTIMODAL_PROVIDER_UNAVAILABLE", "multimodal provider host factory is unavailable")
                val existingIds = contributions[ExtensionPoints.MULTIMODAL_PROVIDERS]
                    .orEmpty()
                    .filter { it.first == ownerId }
                    .map { (it.second as MultimodalProviderContribution).id }
                    .toSet()
                if (definition.id in existingIds) {
                    throw PluginException("MULTIMODAL_PROVIDER_DUPLICATE", "multimodal provider ${definition.id} is already registered")
                }
                val created = factory(ownerId, activationGeneration, definition)
                if (created.isEmpty() || created.size != definition.kinds.size ||
                    created.map { it.kind }.toSet() != definition.kinds ||
                    created.any { it.id != definition.id }
                ) {
                    throw PluginException("MULTIMODAL_PROVIDER_INVALID", "multimodal provider factory returned an invalid contribution set")
                }
                val list = contributions.getOrPut(ExtensionPoints.MULTIMODAL_PROVIDERS) { mutableListOf() }
                created.forEach { contribution ->
                    validateContribution(ExtensionPoints.MULTIMODAL_PROVIDERS, contribution)
                    list.add(ownerId to contribution)
                }
            }
        }

        override fun executeAgentObserverScript(script: String, argumentsJson: String): String {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.AGENT_OBSERVER !in manifest.capabilities ||
                    PluginCapability.AGENT_OBSERVER !in effectiveGrants(ownerId)
                ) {
                    throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted agent observer access")
                }
            }
            return try {
                executePluginScript(ownerId, activationGeneration, script, argumentsJson) {
                    !isActive(ownerId, activationGeneration)
                }
            } catch (failure: Throwable) {
                recordCrash(ownerId, activationGeneration, failure)
                throw failure
            }
        }

        override fun executeBrowserSessionProviderScript(script: String, argumentsJson: String): String {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (PluginCapability.AGENT_TOOLS !in manifest.capabilities ||
                    PluginCapability.AGENT_TOOLS !in effectiveGrants(ownerId)
                ) {
                    throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted browser session access")
                }
            }
            return try {
                executePluginScript(ownerId, activationGeneration, script, argumentsJson) {
                    !isActive(ownerId, activationGeneration)
                }
            } catch (failure: Throwable) {
                recordCrash(ownerId, activationGeneration, failure)
                throw failure
            }
        }

        override fun executeBackgroundEventScript(script: String, argumentsJson: String): String {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                val required = ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS.capabilitiesFor(
                    entries[ownerId]?.external == true,
                )
                if (required.any { it !in manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                    throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted background event access")
                }
            }
            return executePluginScript(ownerId, activationGeneration, script, argumentsJson) {
                !isCurrentEventBinding(ownerId, activationGeneration)
            }
        }

        override fun executeExecutionEnvironmentScript(script: String, argumentsJson: String): String {
            val required = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)
            synchronized(this@PluginHost) {
                requireCurrentContext()
                if (required.any { it !in manifest.capabilities || it !in effectiveGrants(ownerId) }) {
                    throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted execution environment access")
                }
            }
            return try {
                executePluginScript(ownerId, activationGeneration, script, argumentsJson) {
                    !isActive(ownerId, activationGeneration)
                }
            } catch (failure: Throwable) {
                recordCrash(ownerId, activationGeneration, failure)
                throw failure
            }
        }

        override val scheduler: PluginTaskScheduler by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            if (PluginCapability.SCHEDULER !in manifest.capabilities) {
                throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} must declare ${PluginCapability.SCHEDULER}")
            }
            if (!isCurrentSchedulerBinding(ownerId, activationGeneration)) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted ${PluginCapability.SCHEDULER}")
            }
            val factory = pluginTaskSchedulerFactory
                ?: throw PluginException("SCHEDULER_UNAVAILABLE", "scheduled task host is unavailable")
            val schedulerAccess = factory(
                ownerId,
                activationGeneration,
                { schedulerGrants(ownerId, activationGeneration) },
                { isCurrentSchedulerBinding(ownerId, activationGeneration) },
            )
            val lease = schedulerAccess as? PluginTaskSchedulerLease
                ?: run {
                    runCatching { schedulerAccess.close() }
                    throw PluginException("SCHEDULER_LEASE_INVALID", "scheduler access must support host revocation")
                }
            if (registerOwnedResource(
                    ownerId,
                    activationGeneration,
                    setOf(PluginCapability.SCHEDULER),
                    lease,
                ) == null
            ) throw PluginException("PLUGIN_DISABLED", "plugin ${manifest.id} was disabled")
            synchronized(this@PluginHost) {
                if (!isCurrentSchedulerBinding(ownerId, activationGeneration)) {
                    lease.close()
                    throw PluginException("PLUGIN_DISABLED", "plugin ${manifest.id} was disabled")
                }
                schedulerLeases.getOrPut(ownerId) { linkedMapOf() }[activationGeneration] = lease
            }
            lease
        }

        override val backgroundEvents: PluginBackgroundEvents by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            val required = ExtensionPoints.BACKGROUND_EVENT_SUBSCRIPTIONS.capabilitiesFor(
                entries[ownerId]?.external == true,
            )
            if (required.any { it !in manifest.capabilities }) {
                throw PluginException(
                    "CAPABILITY_NOT_DECLARED",
                    "plugin ${manifest.id} must declare ${required.sorted().joinToString()}",
                )
            }
            if (!isCurrentEventBinding(ownerId, activationGeneration)) {
                throw PluginException(
                    "CAPABILITY_DENIED",
                    "plugin ${manifest.id} is not granted ${required.sorted().joinToString()}",
                )
            }
            val factory = pluginBackgroundEventsFactory
                ?: throw PluginException("BACKGROUND_EVENTS_UNAVAILABLE", "background event host is unavailable")
            val access = factory(
                ownerId,
                activationGeneration,
                { eventGrants(ownerId, activationGeneration) },
                { isCurrentEventBinding(ownerId, activationGeneration) },
            )
            val lease = access as? PluginBackgroundEventLease
                ?: run {
                    runCatching { access.close() }
                    throw PluginException(
                        "BACKGROUND_EVENT_LEASE_INVALID",
                        "background event access must support host revocation",
                    )
                }
            if (registerOwnedResource(
                    ownerId,
                    activationGeneration,
                    required,
                    lease,
                ) == null
            ) throw PluginException("PLUGIN_DISABLED", "plugin ${manifest.id} was disabled")
            synchronized(this@PluginHost) {
                if (!isCurrentEventBinding(ownerId, activationGeneration)) {
                    lease.close()
                    throw PluginException("PLUGIN_DISABLED", "plugin ${manifest.id} was disabled")
                }
                backgroundEventLeases.getOrPut(ownerId) { linkedMapOf() }[activationGeneration] = lease
            }
            lease
        }

        private fun requireCurrentContext() {
            val current = synchronized(this@PluginHost) {
                val entry = entries[ownerId] ?: return@synchronized false
                entry.activationGeneration == activationGeneration &&
                    (entry.state == PluginState.ENABLED || entry.enablingGeneration == activationGeneration) &&
                    !safeModeActive
            }
            if (!current) throw PluginException("PLUGIN_DISABLED", "plugin ${manifest.id} context is no longer active")
        }

        override fun <T : Any> provide(type: Class<T>, instance: T) = synchronized(this@PluginHost) {
            requireCurrentContext()
            requireRuntimeCapability(ownerId, PluginCapability.SERVICES)
            try {
                services.put(type, instance, ownerId)
            } catch (conflict: EtaServiceConflictException) {
                throw PluginException("SERVICE_CONFLICT", conflict.message ?: "service conflict", conflict)
            }
        }

        override fun <T : Any> service(type: Class<T>): T? {
            requireCurrentContext()
            requireRuntimeCapability(ownerId, PluginCapability.SERVICES)
            return this@PluginHost.service(type, ownerId, manifest)
        }

        override fun <T : Any> contribute(point: ExtensionPoint<T>, value: T) {
            synchronized(this@PluginHost) {
                requireCurrentContext()
                validateContribution(point, value)
                contributions.getOrPut(point) { mutableListOf() }.add(ownerId to value)
                if (point == ExtensionPoints.AGENT_MIDDLEWARES) {
                    val middleware = value as EtapMiddlewareContribution
                    val generation = activationGeneration
                    try {
                        EtaCoreKernel.middleware.register(
                            ownerId = ownerId,
                            id = middleware.id,
                            stage = middleware.stage,
                            priority = middleware.priority,
                        ) { request, payloadJson ->
                            executeExternalMiddleware(ownerId, generation, middleware, request, payloadJson)
                        }
                    } catch (failure: EtaMiddlewareValidationException) {
                        throw PluginException(failure.code, failure.message ?: failure.code, failure)
                    }
                }
            }
        }

        /** 结构错误必须在启用时就拒绝：静默丢条目会让插件看起来已加载、实际什么都不做。 */
        private fun <T : Any> validateContribution(point: ExtensionPoint<T>, value: T) {
            val existing: List<Any> = contributions[point]?.map { it.second }.orEmpty()
            val environment = value as? ExecutionEnvironmentContribution
            val tool = value as? AgentToolContribution
            val externalTool = tool != null && entries[ownerId]?.external == true
            if (externalTool && !PluginCapability.agentToolRequirements.containsAll(tool.requiredCapabilities)) {
                throw PluginException("TOOL_CAPABILITY_INVALID", "plugin ${manifest.id} requested unsupported tool capabilities")
            }
            val pointCapabilities = point.capabilitiesFor(entries[ownerId]?.external == true)
            val requiredCapability = pointCapabilities +
                tool?.requiredCapabilities.orEmpty() +
                if (environment?.terminalProfiles?.isNotEmpty() == true) {
                    setOf(PluginCapability.TERMINAL) + if (environment.terminalProfiles.any { it.rootfsBackend != null }) {
                        setOf(PluginCapability.STORAGE)
                    } else emptySet()
                } else emptySet()
            val undeclared = requiredCapability - manifest.capabilities
            if (undeclared.isNotEmpty()) {
                throw PluginException("CAPABILITY_NOT_DECLARED", "plugin ${manifest.id} must declare $undeclared for ${point.id}")
            }
            val denied = requiredCapability - effectiveGrants(ownerId)
            if (denied.isNotEmpty()) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted $denied for ${point.id}")
            }
            when (point.id) {
                ExtensionPoints.AGENT_TOOLS.id -> {
                    val tool = value as AgentToolContribution
                    val schemaName = tool.schema.optJSONObject("function")?.optString("name")
                    if (schemaName.isNullOrBlank() || schemaName != tool.name) {
                        throw PluginException(
                            "TOOL_SCHEMA_INVALID",
                            "tool ${tool.name} schema name is missing or different",
                        )
                    }
                    if (contributions[point]?.any { (ownerId, item) ->
                            ownerId == this@HostPluginContext.ownerId && (item as AgentToolContribution).name == tool.name
                        } == true
                    ) {
                        throw PluginException("TOOL_DUPLICATE", "plugin ${manifest.id} already contributes tool ${tool.name}")
                    }
                }
                ExtensionPoints.SKILLS.id -> {
                    val skill = value as SkillContribution
                    if (existing.any { (it as SkillContribution).id == skill.id }) {
                        throw PluginException("SKILL_DUPLICATE", "skill ${skill.id} is already contributed")
                    }
                }
                ExtensionPoints.SKILL_PROVIDERS.id -> {
                    val provider = value as SkillProviderContribution
                    if (existing.any { (it as SkillProviderContribution).id == provider.id }) {
                        throw PluginException("SKILL_PROVIDER_DUPLICATE", "skill provider ${provider.id} is already contributed")
                    }
                }
                ExtensionPoints.WEB_ROUTES.id -> {
                    val route = value as WebRouteContribution
                    val ownerRoutes = contributions[point]?.filter { it.first == ownerId }.orEmpty()
                    if (ownerRoutes.any { (it.second as WebRouteContribution).let { current -> current.id == route.id || (current.method == route.method && current.path == route.path) } }) {
                        throw PluginException("WEB_ROUTE_DUPLICATE", "web route ${route.id} or ${route.method} ${route.path} is already contributed by $ownerId")
                    }
                }
                ExtensionPoints.MCP_SERVERS.id -> {
                    val server = value as McpServerContribution
                    if (existing.any { (it as McpServerContribution).id == server.id }) {
                        throw PluginException("MCP_DUPLICATE", "mcp server ${server.id} is already contributed")
                    }
                }
                ExtensionPoints.UI_PAGES.id -> {
                    val page = value as UiPageContribution
                    if (existing.any { (it as UiPageContribution).id == page.id }) {
                        throw PluginException("UI_PAGE_DUPLICATE", "ui page ${page.id} is already contributed")
                    }
                }
                ExtensionPoints.FEATURES.id -> {
                    val feature = value as FeatureContribution
                    if (existing.any { (it as FeatureContribution).id == feature.id }) {
                        throw PluginException("FEATURE_DUPLICATE", "feature ${feature.id} is already contributed")
                    }
                }
                ExtensionPoints.COMPOSER_MENU.id -> {
                    val item = value as ComposerMenuContribution
                    if (existing.any { (it as ComposerMenuContribution).id == item.id }) {
                        throw PluginException("COMPOSER_MENU_DUPLICATE", "composer menu ${item.id} is already contributed")
                    }
                }
                ExtensionPoints.BROWSER_UI.id -> {
                    val browserUi = value as BrowserUiContribution
                    if (existing.any { (it as BrowserUiContribution).id == browserUi.id }) {
                        throw PluginException("BROWSER_UI_DUPLICATE", "browser UI ${browserUi.id} is already contributed")
                    }
                }
                ExtensionPoints.SETTINGS_ENTRIES.id -> {
                    val entry = value as SettingsEntryContribution
                    if (existing.any { (it as SettingsEntryContribution).id == entry.id }) {
                        throw PluginException("SETTINGS_ENTRY_DUPLICATE", "settings entry ${entry.id} is already contributed")
                    }
                }
                ExtensionPoints.PROVIDER_ADAPTERS.id -> {
                    val adapter = value as ProviderAdapterContribution
                    if (existing.any { (it as ProviderAdapterContribution).normalizedBaseUrl == adapter.normalizedBaseUrl }) {
                        throw PluginException("PROVIDER_ADAPTER_DUPLICATE", "provider adapter ${adapter.normalizedBaseUrl} is already contributed")
                    }
                }
                ExtensionPoints.AGENT_HOOKS.id -> {
                    val hook = value as EtapAgentHookContribution
                    if (existing.any { (it as EtapAgentHookContribution).id == hook.id }) {
                        throw PluginException("AGENT_HOOK_DUPLICATE", "agent hook ${hook.id} is already contributed")
                    }
                }
                ExtensionPoints.AGENT_TOOL_REVIEWS.id -> {
                    val review = value as EtapToolReviewContribution
                    if (existing.any { (it as EtapToolReviewContribution).id == review.id }) {
                        throw PluginException("AGENT_TOOL_REVIEW_DUPLICATE", "tool review ${review.id} is already contributed")
                    }
                }
                ExtensionPoints.AGENT_OBSERVERS.id -> {
                    val observer = value as AgentObserverContribution
                    if (existing.any { (it as AgentObserverContribution).id == observer.id }) {
                        throw PluginException("AGENT_OBSERVER_DUPLICATE", "agent observer ${observer.id} is already contributed")
                    }
                }
                ExtensionPoints.AGENT_MIDDLEWARES.id -> {
                    val middleware = value as EtapMiddlewareContribution
                    val ownerMiddlewares = contributions[point]?.filter { it.first == ownerId }.orEmpty()
                    if (ownerMiddlewares.any { (it.second as EtapMiddlewareContribution).id == middleware.id }) {
                        throw PluginException("AGENT_MIDDLEWARE_DUPLICATE", "agent middleware ${middleware.id} is already contributed by $ownerId")
                    }
                }
                ExtensionPoints.AGENT_WORKFLOWS.id -> {
                    val workflow = value as EtapAgentWorkflowContribution
                    val ownerWorkflows = contributions[point]?.filter { it.first == ownerId }.orEmpty()
                    if (ownerWorkflows.any { (it.second as EtapAgentWorkflowContribution).id == workflow.id }) {
                        throw PluginException("AGENT_WORKFLOW_DUPLICATE", "agent workflow ${workflow.id} is already contributed by $ownerId")
                    }
                }
                ExtensionPoints.AGENT_CONTROLS.id -> {
                    val control = value as AgentControlContribution
                    val ownerControls = contributions[point]?.filter { it.first == ownerId }.orEmpty()
                    if (ownerControls.any { (it.second as AgentControlContribution).id == control.id }) {
                        throw PluginException("AGENT_CONTROL_DUPLICATE", "agent control ${control.id} is already contributed by $ownerId")
                    }
                }
                ExtensionPoints.AGENT_PRESETS.id -> {
                    val preset = value as AgentPresetContribution
                    val ownerPresets = contributions[point]?.filter { it.first == ownerId }.orEmpty()
                    if (ownerPresets.any { (it.second as AgentPresetContribution).id == preset.id }) {
                        throw PluginException("AGENT_PRESET_DUPLICATE", "agent preset ${preset.id} is already contributed by $ownerId")
                    }
                }
                ExtensionPoints.EXECUTION_ENVIRONMENTS.id -> {
                    val environment = value as ExecutionEnvironmentContribution
                    val existingEnvironments = existing.filterIsInstance<ExecutionEnvironmentContribution>()
                    val occupied = existingEnvironments.any { current ->
                        (environment.aliases + environment.id).any(current::matches)
                    }
                    if (occupied) {
                        throw PluginException(
                            "EXECUTION_ENVIRONMENT_DUPLICATE",
                            "execution environment ${environment.id} or one of its aliases is already contributed",
                        )
                    }
                    val existingProfileIds = existingEnvironments.flatMap { current ->
                        current.terminalProfiles.map(TerminalProfileContribution::id)
                    }.toSet()
                    if (environment.terminalProfiles.any { it.id in existingProfileIds }) {
                        throw PluginException(
                            "TERMINAL_PROFILE_DUPLICATE",
                            "terminal profile is already contributed",
                        )
                    }
                }
            }
        }

        override fun config(): JSONObject = synchronized(this@PluginHost) {
            requireCurrentContext()
            store.config(ownerId)?.let { runCatching { JSONObject(it) }.getOrNull() }
                ?: JSONObject(defaultConfigJson)
        }

        override fun saveConfig(config: JSONObject) = synchronized(this@PluginHost) {
            requireCurrentContext()
            store.setConfig(ownerId, config.toString())
        }

        override fun terminalRootfsDirectory(profileId: String): File = synchronized(this@PluginHost) {
            requireCurrentContext()
            if (PluginCapability.STORAGE !in manifest.capabilities ||
                PluginCapability.STORAGE !in effectiveGrants(ownerId)
            ) {
                throw PluginException("CAPABILITY_DENIED", "plugin ${manifest.id} is not granted ${PluginCapability.STORAGE}")
            }
            val filesDir = pluginFilesDir
                ?: throw PluginException("STORAGE_UNAVAILABLE", "plugin storage is unavailable")
            val contribution = contributions[ExtensionPoints.EXECUTION_ENVIRONMENTS]
                .orEmpty()
                .firstOrNull { (ownerId, value) ->
                    ownerId == this@HostPluginContext.ownerId &&
                        (value as ExecutionEnvironmentContribution).terminalProfiles.any { it.id == profileId }
                }
                ?.second as? ExecutionEnvironmentContribution
                ?: throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "plugin ${manifest.id} does not own terminal profile $profileId")
            val profile = contribution.terminalProfiles.first { it.id == profileId }
            val backend = profile.rootfsBackend
                ?: throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "terminal profile $profileId has no custom rootfs backend")
            PluginStoragePaths.terminalRootfs(filesDir, ownerId, profile.id, backend)
        }

        override fun log(message: String) = synchronized(this@PluginHost) {
            requireCurrentContext()
            logger("[${manifest.id}] $message")
        }

        override fun hostFilesDir(): File? = this@PluginHost.pluginFilesDir
    }

    companion object {
        private data class TerminalProfileProcess(
            val id: Long,
            val binding: TerminalProfileBinding,
            val surviveHostStop: Boolean,
            val processKey: String?,
            val revoke: () -> Unit,
            var referenceCount: Int = 1,
        )

        private val terminalProfileRevokeExecutor = java.util.concurrent.Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "eta-terminal-profile-revoke").apply { isDaemon = true }
        }
        private val terminalProfileLock = Any()
        private val terminalProfileProcesses = LinkedHashMap<String, MutableMap<Long, TerminalProfileProcess>>()
        private var nextTerminalProfileProcessId = 0L

        /** 一个进程内累计这么多次插件崩溃，就自动进入安全模式，下次启动不再加载任何插件。 */
        const val SAFE_MODE_CRASH_TOTAL = 3
    }
}
