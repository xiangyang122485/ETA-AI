package io.github.mangi.eta.plugin

import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipFile
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.terminal.RuntimeArtifact
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeFamily
import io.github.mangi.eta.agent.terminal.RuntimePayload
import io.github.mangi.eta.agent.terminal.RuntimeVersion
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact
import io.github.mangi.eta.kernel.EtaMiddlewareStage
import io.github.mangi.eta.kernel.EtaUiNode
import io.github.mangi.eta.kernel.EtaUiSlotContribution
import io.github.mangi.eta.kernel.EtaUiSlotValidationException
import io.github.mangi.eta.kernel.EtaUiSlotValidator
import io.github.mangi.eta.kernel.EtaUiSlots
import io.github.mangi.eta.kernel.EtaUiTextStyle
import io.github.mangi.eta.kernel.EtaUiTone
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_AGENT_CONTROLS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_AGENT_PRESETS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_ASR_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CHAT_SLOTS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CHAT_SUGGESTIONS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_COMPACTION_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CONNECTOR_CATALOG
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CONNECTOR_CATALOG_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CONNECTOR_KEYWORDS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CONNECTOR_KEYWORD_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_CONTEXT_SOURCES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_EXECUTION_BACKENDS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_EXECUTION_BACKEND_ALIASES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_EXECUTION_BACKEND_LABEL_CHARS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_FEATURES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_FEATURE_RESPONSE_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_HOOKS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_KNOWLEDGE_PARSERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_LIST_ITEMS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_MARKET_SOURCES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_MCP_SERVERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_MCP_TEXT_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_MEMORY_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_MULTIMODAL_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_PROMPT_SEGMENTS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_PROMPT_TEXT_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_PROVIDER_ADAPTERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RESOURCES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RESOURCES_TOTAL_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RUNTIME_ARTIFACTS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RUNTIME_COMMANDS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RUNTIME_FAMILIES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_RUNTIME_VERSIONS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SERVICE_METHODS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SERVICE_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_BINARY_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_BUNDLE_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_BUNDLE_FILES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_CONFIG_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_PLUGINS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_SCRIPT_BYTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_SERVICES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_TIMEOUT_MS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SIDECAR_TOOLS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SKILLS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_SKILL_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_TOOLS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_UI_PAGES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_UI_SECTIONS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_UI_TEXT_LENGTH
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_UI_WEB_HTML_CHARS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_WEB_FETCH_PROVIDERS
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_WEB_ROUTES
import io.github.mangi.eta.plugin.EtapPackageLoader.MAX_WEB_SEARCH_PROVIDERS


internal object EtapPackageValidator {
    internal fun validateLoadedPackage(packageDefinition: LoadedEtapPackage) {
        val manifest = packageDefinition.manifest
        require(manifest.runtime == PluginRuntime.V8) { "ETAP_RUNTIME_UNSUPPORTED" }
        val scriptLimit = EtapRuntimeQuotas.forRuntime(manifest.runtime).maxScriptBytes
        val packageCapabilities = PluginCapability.etapExternal
        val hasSecretSettings = packageDefinition.settingsSchema?.fields?.any(EtapSettingField::secret) == true
        require((PluginCapability.SECRETS in manifest.capabilities) == hasSecretSettings) {
            "ETAP_SETTINGS_SECRET_CAPABILITY_MISMATCH"
        }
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
        require(PluginCapability.NETWORK !in manifest.capabilities ||
            PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities || PluginCapability.HOST_MODEL in manifest.capabilities ||
                PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                PluginCapability.WEB_SEARCH in manifest.capabilities ||
                PluginCapability.WEB_FETCH in manifest.capabilities ||
                PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities || PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities || PluginCapability.COMPACTION in manifest.capabilities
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
        require(packageDefinition.schedulerTasks.isEmpty() ||
            PluginCapability.BACKGROUND_EVENTS in manifest.capabilities
        ) { "ETAP_SCHEDULER_CAPABILITY_PAIR_INVALID" }
        require(packageDefinition.ttsProviders.size <= 1 &&
            (PluginCapability.TTS in manifest.capabilities) == packageDefinition.ttsProviders.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.ttsProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.script.isNotBlank() &&
                provider.script.length <= scriptLimit
            ) { "ETAP_TTS_PROVIDER_INVALID" }
        }
        require(packageDefinition.webSearchProviders.size <= MAX_WEB_SEARCH_PROVIDERS &&
            (PluginCapability.WEB_SEARCH in manifest.capabilities) == packageDefinition.webSearchProviders.isNotEmpty() &&
            (packageDefinition.webSearchProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.webSearchProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_WEB_SEARCH_PROVIDER_INVALID" }
        }
        require(packageDefinition.webFetchProviders.size <= MAX_WEB_FETCH_PROVIDERS &&
            (PluginCapability.WEB_FETCH in manifest.capabilities) == packageDefinition.webFetchProviders.isNotEmpty() &&
            (packageDefinition.webFetchProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.webFetchProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_WEB_FETCH_PROVIDER_INVALID" }
        }
        require(packageDefinition.asrProviders.size <= MAX_ASR_PROVIDERS &&
            (PluginCapability.ASR in manifest.capabilities) == packageDefinition.asrProviders.isNotEmpty() &&
            (packageDefinition.asrProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.asrProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_ASR_PROVIDER_INVALID" }
        }
        require(packageDefinition.knowledgeParsers.size <= MAX_KNOWLEDGE_PARSERS &&
            (PluginCapability.KNOWLEDGE in manifest.capabilities) == packageDefinition.knowledgeParsers.isNotEmpty() &&
            (packageDefinition.knowledgeParsers.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.knowledgeParsers.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_KNOWLEDGE_PARSER_INVALID" }
        }
        require(packageDefinition.memoryProviders.size <= MAX_MEMORY_PROVIDERS &&
            (PluginCapability.MEMORY in manifest.capabilities) == packageDefinition.memoryProviders.isNotEmpty() &&
            (packageDefinition.memoryProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.memoryProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_MEMORY_PROVIDER_INVALID" }
        }
        require(packageDefinition.connectorCatalogProviders.size <= MAX_CONNECTOR_CATALOG_PROVIDERS &&
            (PluginCapability.CONNECTORS in manifest.capabilities) == packageDefinition.connectorCatalogProviders.isNotEmpty() &&
            (packageDefinition.connectorCatalogProviders.isEmpty() || PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.connectorCatalogProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_CONNECTOR_CATALOG_PROVIDER_INVALID" }
        }
        require(packageDefinition.compactionProviders.size <= MAX_COMPACTION_PROVIDERS &&
            (PluginCapability.COMPACTION in manifest.capabilities) == packageDefinition.compactionProviders.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        packageDefinition.compactionProviders.forEach { provider ->
            require(PAYLOAD_ID.matches(provider.id) && provider.name.isNotBlank() && provider.name.length <= 48 &&
                provider.name.none { it.isISOControl() || it == '\u2028' || it == '\u2029' } &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_COMPACTION_PROVIDER_INVALID" }
        }
        require(packageDefinition.multimodalProviders.size <= MAX_MULTIMODAL_PROVIDERS) {
            "ETAP_MULTIMODAL_PROVIDER_COUNT_INVALID"
        }
        packageDefinition.multimodalProviders.forEach { provider ->
            require(PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities &&
                PluginCapability.NETWORK in manifest.capabilities
            ) { "ETAP_MULTIMODAL_CAPABILITY_PAIR_INVALID" }
            require(PAYLOAD_ID.matches(provider.id) && provider.kinds.isNotEmpty() &&
                provider.label.isNotBlank() && provider.label.length <= 64 && provider.label.none(Char::isISOControl) &&
                provider.summary.length <= 240 && provider.summary.none(Char::isISOControl) &&
                provider.script.isNotBlank() && provider.script.length <= scriptLimit
            ) { "ETAP_MULTIMODAL_PROVIDER_INVALID" }
        }
        require(packageDefinition.executionBackends.size <= MAX_EXECUTION_BACKENDS &&
            (PluginCapability.EXECUTION_BACKEND in manifest.capabilities) == packageDefinition.executionBackends.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val executionBackendIds = mutableSetOf<String>()
        packageDefinition.executionBackends.forEach { backend ->
            require(!backend.command) { "ETAP_EXECUTION_BACKEND_COMMAND_UNSUPPORTED" }
            require(EXECUTION_BACKEND_ID.matches(backend.backendId) &&
                backend.label.isNotBlank() && backend.label.length <= MAX_EXECUTION_BACKEND_LABEL_CHARS &&
                backend.aliases.size <= MAX_EXECUTION_BACKEND_ALIASES &&
                backend.aliases.all(EXECUTION_BACKEND_ID::matches) &&
                backend.fileOperations.size <= EtapExecutionBackendDeclaration.FILE_OPERATIONS.size &&
                backend.fileOperations.all { it in EtapExecutionBackendDeclaration.FILE_OPERATIONS } &&
                !backend.command &&
                (backend.workspace || backend.fileOperations.isEmpty()) &&
                executionBackendIds.add(backend.backendId) &&
                executionBackendIds.addAll(backend.aliases) &&
                (backend.fileOperations.isEmpty() || PluginCapability.FILES in manifest.capabilities) &&
                (!backend.command || PluginCapability.TERMINAL in manifest.capabilities)
            ) { "ETAP_EXECUTION_BACKEND_INVALID" }
        }
        require((PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities) == packageDefinition.executionEnvironments.isNotEmpty()) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require(PluginCapability.STORAGE !in manifest.capabilities ||
            packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_SET_INVALID" }
        require((PluginCapability.STORAGE in manifest.capabilities) ==
            packageDefinition.executionEnvironments.any { it.terminalProfiles.isNotEmpty() }
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        require(PluginCapability.EXECUTION_ENVIRONMENT !in manifest.capabilities ||
            PluginCapability.TERMINAL in manifest.capabilities
        ) { "ETAP_EXECUTION_ENVIRONMENT_CAPABILITY_PAIR_INVALID" }
        val terminalProfileIds = mutableSetOf<String>()
        packageDefinition.executionEnvironments.forEach { environment ->
            require(PAYLOAD_ID.matches(environment.id) && environment.label.isNotBlank() &&
                environment.aliases.all(PAYLOAD_ID::matches) && environment.id !in environment.aliases &&
                environment.script.isNotBlank()
            ) { "ETAP_EXECUTION_ENVIRONMENT_INVALID" }
            environment.terminalProfiles.forEach { profile ->
                require(PAYLOAD_ID.matches(profile.id) && terminalProfileIds.add(profile.id) &&
                    profile.executionEnvironmentId == environment.id &&
                    profile.kind == TerminalProfileKind.LINUX_ROOTFS &&
                    profile.rootfsBackend == TerminalRootfsBackend.PROOT &&
                    profile.workingDirectoryPolicy == TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE &&
                    PAYLOAD_ID.matches(profile.rootfsKey.orEmpty()) &&
                    (profile.supportsBlockTerminal || profile.supportsConsole)
                ) { "ETAP_TERMINAL_PROFILE_INVALID" }
            }
        }
        require((PluginCapability.AGENT_OBSERVER in manifest.capabilities) == packageDefinition.observers.isNotEmpty()) {
            "ETAP_CAPABILITY_PAYLOAD_MISMATCH"
        }
        require(packageDefinition.browserSessionProviders.size <= 1 &&
            (PluginCapability.AGENT_TOOLS in manifest.capabilities || packageDefinition.browserSessionProviders.isEmpty())
        ) { "ETAP_BROWSER_SESSION_PROVIDER_CAPABILITY_INVALID" }
        require(packageDefinition.connectorCatalog.size <= MAX_CONNECTOR_CATALOG &&
            (packageDefinition.connectorCatalog.isEmpty() ||
                PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities)
        ) { "ETAP_CONNECTOR_CATALOG_CAPABILITY_INVALID" }
        val connectorIdsForValidation = mutableSetOf<String>()
        packageDefinition.connectorCatalog.forEach { entry ->
            require(CONNECTOR_CATALOG_ID.matches(entry.id) && connectorIdsForValidation.add(entry.id) &&
                entry.name.isNotBlank() && entry.name.length <= 48 && entry.description.isNotBlank() &&
                entry.description.length <= 240 && entry.category in CONNECTOR_CATEGORIES && entry.auth in CONNECTOR_AUTHS &&
                entry.keywords.size <= MAX_CONNECTOR_KEYWORDS && entry.keywords.all {
                    it.length in 2..MAX_CONNECTOR_KEYWORD_LENGTH && it.none(Char::isISOControl)
                }
            ) { "ETAP_CONNECTOR_CATALOG_INVALID" }
        }
        require(packageDefinition.runtimeFamilies.size <= MAX_RUNTIME_FAMILIES &&
            (PluginCapability.RUNTIME_FAMILIES in manifest.capabilities) == packageDefinition.runtimeFamilies.isNotEmpty()
        ) { "ETAP_RUNTIME_FAMILY_CAPABILITY_INVALID" }
        val runtimeFamilyIdsForValidation = mutableSetOf<String>()
        packageDefinition.runtimeFamilies.forEach { family ->
            require(RUNTIME_FAMILY_ID.matches(family.id) && !RuntimeCatalog.isBuiltinFamily(family.id) &&
                runtimeFamilyIdsForValidation.add(family.id) && family.displayName.isNotBlank() && family.displayName.length <= 48 &&
                family.versions.size in 1..MAX_RUNTIME_VERSIONS
            ) { "ETAP_RUNTIME_FAMILY_INVALID" }
            val versionIds = mutableSetOf<String>()
            family.versions.forEach { version ->
                require(version.family == family.id && RUNTIME_VERSION.matches(version.version) && versionIds.add(version.version) &&
                    version.artifacts.size in 1..MAX_RUNTIME_ARTIFACTS && version.commands.size in 1..MAX_RUNTIME_COMMANDS &&
                    version.versionArgs.isNotEmpty() && version.versionArgs.first() in version.commands &&
                    version.versionExpect.isNotBlank()
                ) { "ETAP_RUNTIME_VERSION_INVALID" }
            }
        }
        require(packageDefinition.serviceProviders.size <= MAX_SERVICE_PROVIDERS &&
            (PluginCapability.SERVICES in manifest.capabilities) == packageDefinition.serviceProviders.isNotEmpty()
        ) { "ETAP_SERVICE_PROVIDER_CAPABILITY_INVALID" }
        val serviceProviderIdsForValidation = mutableSetOf<String>()
        packageDefinition.serviceProviders.forEach { provider ->
            require(PLUGIN_SERVICE_ID.matches(provider.id) && serviceProviderIdsForValidation.add(provider.id) &&
                provider.script.isNotBlank() && provider.methods.isNotEmpty() && provider.methods.size <= MAX_SERVICE_METHODS &&
                provider.methods.all { PLUGIN_SERVICE_METHOD.matches(it) }
            ) { "ETAP_SERVICE_PROVIDER_INVALID" }
        }
        val browserProviderIds = mutableSetOf<String>()
        packageDefinition.browserSessionProviders.forEach { provider ->
            require(BROWSER_PROVIDER_ID.matches(provider.id) && browserProviderIds.add(provider.id) && provider.script.isNotBlank()) {
                "ETAP_BROWSER_SESSION_PROVIDER_INVALID"
            }
        }
        val observerIds = mutableSetOf<String>()
        packageDefinition.observers.forEach { observer ->
            require(PAYLOAD_ID.matches(observer.id) && observerIds.add(observer.id) && observer.script.isNotBlank() &&
                observer.events.isNotEmpty() && observer.events.size <= AgentLifecycleEventType.values().size
            ) { "ETAP_OBSERVER_INVALID" }
        }
        packageDefinition.hooks.forEach { hook ->
            require(PAYLOAD_ID.matches(hook.id) && hook.script.isNotBlank()) { "ETAP_HOOK_INVALID" }
        }
        packageDefinition.toolReviews.forEach { review ->
            require(PAYLOAD_ID.matches(review.id) && review.script.isNotBlank()) { "ETAP_TOOL_REVIEW_INVALID" }
        }
        val providerAdapterUrls = packageDefinition.providerAdapters.map { adapter ->
            val contribution = runCatching {
                ProviderAdapterContribution(adapter.baseUrl, adapter = null, isolatedScript = adapter.script)
            }.getOrElse { error("ETAP_PROVIDER_ADAPTER_INVALID") }
            contribution.normalizedBaseUrl
        }
        require(providerAdapterUrls.distinct().size == providerAdapterUrls.size &&
            providerAdapterUrls.size <= MAX_PROVIDER_ADAPTERS
        ) { "ETAP_PROVIDER_ADAPTER_DUPLICATE" }
        packageDefinition.tools.forEach { tool ->
            require(
                PAYLOAD_ID.matches(tool.name) &&
                    listOf(tool.script != null, tool.browserAction != null, tool.fileOperation != null).count { it } == 1,
            ) { "ETAP_TOOL_EXECUTOR_INVALID" }
            require(tool.fileOperation == null || tool.fileOperation in setOf(
                "stat_file", "read_file", "write_file", "edit_file", "list_directory", "glob_files", "grep_files",
            )) { "ETAP_FILE_OPERATION_INVALID" }
            require(tool.fileOperation == null || PluginCapability.FILES in tool.requiredCapabilities) {
                "ETAP_FILE_OPERATION_CAPABILITY_REQUIRED"
            }
            require(tool.browserAction == null || tool.browserAction in BROWSER_ACTIONS) {
                "ETAP_BROWSER_ACTION_INVALID"
            }
            require(tool.requiredCapabilities.size == tool.requiredCapabilities.distinct().size &&
                tool.requiredCapabilities.all { it in PluginCapability.agentToolRequirements }
            ) { "ETAP_TOOL_CAPABILITY_INVALID" }
            require(tool.browserAction == null || tool.risk != PluginToolRisk.READ_ONLY || tool.browserAction in BROWSER_READ_ACTIONS) {
                "ETAP_BROWSER_ACTION_RISK_INVALID"
            }
            require(
                tool.fileOperation !in setOf("write_file", "edit_file") || tool.risk != PluginToolRisk.READ_ONLY,
            ) { "ETAP_FILE_OPERATION_RISK_INVALID" }
            require(tool.schema.optJSONObject("function")?.optString("name") == tool.name &&
                tool.schema.optJSONObject("function")?.optJSONObject("parameters")?.optString("type") == "object"
            ) { "ETAP_TOOL_SCHEMA_INVALID" }
            require(tool.requiredCapabilities.all { it in PluginCapability.agentToolRequirements } &&
                manifest.capabilities.containsAll(tool.requiredCapabilities)
            ) { "ETAP_TOOL_CAPABILITY_INVALID" }
        }
        val toolCapabilities = packageDefinition.tools.flatMap { it.requiredCapabilities }.toSet()
        val backendFileCapability = packageDefinition.executionBackends.any { it.fileOperations.isNotEmpty() }
        val backendCommandCapability = packageDefinition.executionBackends.any { it.command }
        require(
            (PluginCapability.TERMINAL !in manifest.capabilities ||
                PluginCapability.EXECUTION_ENVIRONMENT in manifest.capabilities ||
                PluginCapability.TERMINAL in toolCapabilities ||
                backendCommandCapability) &&
                (PluginCapability.FILES in manifest.capabilities) ==
                (PluginCapability.FILES in toolCapabilities || backendFileCapability) &&
                (PluginCapability.DEVICE in manifest.capabilities) == (PluginCapability.DEVICE in toolCapabilities) &&
                (PluginCapability.UI_AUTOMATION in manifest.capabilities) ==
                (PluginCapability.UI_AUTOMATION in toolCapabilities)
        ) { "ETAP_TOOL_CAPABILITY_PAYLOAD_MISMATCH" }
        val themeIds = mutableSetOf<String>()
        packageDefinition.themes.forEach { theme ->
            require(PAYLOAD_ID.matches(theme.id) && themeIds.add(theme.id) && theme.label.isNotBlank() && theme.label.length <= 80) { "ETAP_THEME_INVALID" }
            val allowed = setOf(
                        "primary", "onPrimary", "primaryVariant", "onPrimaryVariant", "primaryContainer", "onPrimaryContainer",
                        "secondary", "onSecondary", "secondaryVariant", "onSecondaryVariant", "secondaryContainer", "onSecondaryContainer",
                        "tertiaryContainer", "onTertiaryContainer", "background", "onBackground", "onBackgroundVariant",
                        "surface", "onSurface", "surfaceVariant", "onSurfaceSecondary", "onSurfaceVariantSummary",
                        "surfaceContainer", "onSurfaceContainer", "surfaceContainerHigh", "onSurfaceContainerHigh",
                        "surfaceContainerHighest", "onSurfaceContainerHighest", "error", "onError", "errorContainer",
                        "onErrorContainer", "outline", "dividerLine", "disabledPrimary", "disabledOnPrimary",
                    )
            listOf(theme.light, theme.dark).forEach { colors ->
                require(colors.isNotEmpty() && colors.size <= allowed.size && colors.keys.all { it in allowed } && colors.values.all { it in 0..0xFFFFFFFFL }) { "ETAP_THEME_COLORS_INVALID" }
            }
            require(theme.backgroundAlpha.isFinite() && theme.backgroundAlpha in 0.05f..1f) {
                "ETAP_THEME_BACKGROUND_ALPHA_INVALID"
            }
            theme.backgroundImage?.let(::validateThemeImageBytes)
        }
        val animationIds = mutableSetOf<String>()
        packageDefinition.startupAnimations.forEach { animation ->
            require(PAYLOAD_ID.matches(animation.id) && animationIds.add(animation.id) && animation.label.isNotBlank() && animation.label.length <= 80 && animation.text.isNotBlank() && animation.text.length <= 120 && animation.durationMs in 500..8000 && animation.fadeInMs in 100..animation.durationMs && animation.scaleFrom.isFinite() && animation.scaleFrom in 0.5f..1f && animation.backgroundColor in 0..0xFFFFFFFFL && animation.foregroundColor in 0..0xFFFFFFFFL) { "ETAP_STARTUP_ANIMATION_INVALID" }
            require(animation.frames.size <= 12 && animation.frameDurationMs in 40..500) {
                "ETAP_STARTUP_ANIMATION_FRAMES_INVALID"
            }
            animation.frames.forEach(::validateThemeImageBytes)
        }
        val composerMenuFeatureIds = packageDefinition.features.map { it.id }.toSet()
        val composerMenuIdsForValidation = mutableSetOf<String>()
        packageDefinition.composerMenu.forEach { item ->
            require(PAYLOAD_ID.matches(item.id) && composerMenuIdsForValidation.add(item.id)) {
                "ETAP_COMPOSER_MENU_ID_INVALID"
            }
            require(item.title.isNotBlank() && item.title.length <= 64 && item.summary.length <= 512 && item.order in 0..10000) {
                "ETAP_COMPOSER_MENU_INVALID"
            }
            require(item.featureId in composerMenuFeatureIds) { "ETAP_COMPOSER_MENU_FEATURE_INVALID" }
        }
        val featureIdsForBrowserUi = packageDefinition.features.map { it.id }.toSet()
        packageDefinition.browserUi.forEach { contribution ->
            require(PAYLOAD_ID.matches(contribution.id) && contribution.sections.size in 1..8) {
                "ETAP_BROWSER_UI_INVALID"
            }
            val sectionKeys = mutableSetOf<String>()
            contribution.sections.forEach { section ->
                require(section.opt("kind") is String && section.opt("key") is String) {
                    "ETAP_BROWSER_UI_SECTION_INVALID"
                }
                val key = section.getString("key")
                require(PAYLOAD_ID.matches(key) && sectionKeys.add(key)) { "ETAP_BROWSER_UI_SECTION_KEY_INVALID" }
                when (section.getString("kind")) {
                    "text" -> {
                        requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "key", "text"))
                        require(section.opt("text") is String && section.getString("text").isNotBlank() &&
                            section.getString("text").length <= 200) { "ETAP_BROWSER_UI_TEXT_INVALID" }
                    }
                    "list" -> {
                        requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "key", "items"))
                        val items = section.optJSONArray("items") ?: error("ETAP_BROWSER_UI_LIST_INVALID")
                        require(items.length() in 1..8 && (0 until items.length()).all { index ->
                            items.opt(index) is String && items.getString(index).isNotBlank() && items.getString(index).length <= 200
                        }) { "ETAP_BROWSER_UI_LIST_INVALID" }
                    }
                    "button" -> {
                        requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "key", "label", "feature"))
                        require(section.opt("label") is String && section.getString("label").isNotBlank() &&
                            section.getString("label").length <= 80 && section.opt("feature") is String &&
                            section.getString("feature") in featureIdsForBrowserUi
                        ) { "ETAP_BROWSER_UI_FEATURE_REFERENCE_INVALID" }
                    }
                    else -> error("ETAP_BROWSER_UI_SECTION_KIND_INVALID")
                }
            }
        }
        require(packageDefinition.browserUi.map { it.id }.distinct().size == packageDefinition.browserUi.size) {
            "ETAP_BROWSER_UI_ID_INVALID"
        }
        val chatSlotIdsForValidation = mutableSetOf<String>()
        packageDefinition.chatSlots.forEach { contribution ->
            try {
                EtaUiSlotValidator.validate(
                    EtaUiSlotContribution(
                        id = contribution.id,
                        slotId = contribution.slotId,
                        priority = contribution.priority,
                        exclusive = contribution.exclusive,
                        nodes = contribution.nodes,
                    ),
                )
            } catch (failure: EtaUiSlotValidationException) {
                throw IllegalArgumentException(failure.code, failure)
            }
            require(chatSlotIdsForValidation.add(contribution.id)) { "ETAP_CHAT_SLOT_ID_INVALID" }
        }
        require(packageDefinition.chatSuggestions.size <= MAX_CHAT_SUGGESTIONS &&
            packageDefinition.chatSuggestions.map { it.id }.distinct().size == packageDefinition.chatSuggestions.size
        ) { "ETAP_CHAT_SUGGESTIONS_INVALID" }
        require(packageDefinition.sidecarPlugins.size <= MAX_SIDECAR_PLUGINS &&
            (PluginCapability.SIDECAR_PLUGIN in manifest.capabilities) == packageDefinition.sidecarPlugins.isNotEmpty()
        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val sidecarPluginIdsForValidation = mutableSetOf<String>()
        packageDefinition.sidecarPlugins.forEach { plugin ->
            val pluginFiles = plugin.files.ifEmpty { mapOf("index.mjs" to plugin.script) }
            require(SIDECAR_PLUGIN_ID.matches(plugin.id) && sidecarPluginIdsForValidation.add(plugin.id) &&
                plugin.script.isNotBlank() && plugin.script.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_SCRIPT_BYTES &&
                SIDECAR_RELATIVE_ENTRY.matches(plugin.entry) && isSafeSidecarRelativePath(plugin.entry) && plugin.entry in pluginFiles &&
                pluginFiles.size + plugin.binaryFiles.size <= MAX_SIDECAR_BUNDLE_FILES &&
                (pluginFiles.values.sumOf { it.toByteArray(Charsets.UTF_8).size } +
                    plugin.binaryFiles.values.sumOf { it.size }) <= MAX_SIDECAR_BUNDLE_BYTES &&
                pluginFiles.all { (path, source) ->
                    SIDECAR_RELATIVE_FILE.matches(path) && isSafeSidecarRelativePath(path) && source.isNotBlank() &&
                        source.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_SCRIPT_BYTES &&
                        (!path.endsWith(".json") || runCatching { org.json.JSONTokener(source).nextValue() }.isSuccess)
                } &&
                plugin.binaryFiles.all { (path, bytes) ->
                    SIDECAR_RELATIVE_BINARY.matches(path) && isSafeSidecarRelativePath(path) &&
                        path !in pluginFiles && bytes.size in 1..MAX_SIDECAR_BINARY_BYTES
                } &&
                (!plugin.allowInstallScripts || plugin.installDependencies) &&
                plugin.script == pluginFiles[plugin.entry] &&
                plugin.config.toByteArray(Charsets.UTF_8).size <= MAX_SIDECAR_CONFIG_BYTES &&
                runCatching { JSONObject(plugin.config) }.isSuccess &&
                plugin.provides.size <= MAX_SIDECAR_SERVICES && plugin.requires.size <= MAX_SIDECAR_SERVICES &&
                plugin.provides.distinct().size == plugin.provides.size &&
                plugin.requires.distinct().size == plugin.requires.size &&
                plugin.provides.all(SIDECAR_SERVICE_ID::matches) && plugin.requires.all(SIDECAR_SERVICE_ID::matches) &&
                plugin.timeoutMs in 100..MAX_SIDECAR_TIMEOUT_MS && plugin.compat in setOf("eta", "cordis")
            ) { "ETAP_SIDECAR_PLUGIN_INVALID" }
        }
        require(packageDefinition.resources.size <= MAX_RESOURCES &&
            packageDefinition.resources.values.sumOf { it.toByteArray(Charsets.UTF_8).size } <= MAX_RESOURCES_TOTAL_BYTES
        ) { "ETAP_RESOURCES_TOO_LARGE" }
        require(packageDefinition.sidecarTools.size <= MAX_SIDECAR_TOOLS) { "ETAP_SIDECAR_TOOL_COUNT_INVALID" }
        require(packageDefinition.sidecarTools.isEmpty() || (
            PluginCapability.AGENT_TOOLS in manifest.capabilities &&
                PluginCapability.SIDECAR_PLUGIN in manifest.capabilities
            )) { "ETAP_SIDECAR_TOOL_CAPABILITY_REQUIRED" }
        val combinedToolNames = mutableSetOf<String>()
        packageDefinition.tools.forEach { tool ->
            require(combinedToolNames.add(tool.name)) { "ETAP_TOOL_DUPLICATE" }
        }
        packageDefinition.sidecarTools.forEach { tool ->
            val script = tool.script.orEmpty()
            val pluginId = Regex("plugin:\\s*\"([^\"]+)\"").find(script)?.groupValues?.get(1).orEmpty()
            val methodName = Regex("tool:\\s*\"([^\"]+)\"").find(script)?.groupValues?.get(1).orEmpty()
            require(combinedToolNames.add(tool.name) && SIDECAR_TOOL_AGENT_NAME.matches(tool.name)) {
                "ETAP_SIDECAR_TOOL_INVALID"
            }
            require(pluginId.isNotEmpty() && pluginId in sidecarPluginIdsForValidation) {
                "ETAP_SIDECAR_TOOL_INVALID"
            }
            require(methodName.isNotEmpty() && SIDECAR_TOOL_PATTERN.matches(methodName) &&
                script == buildSidecarToolScript(pluginId, methodName)
            ) { "ETAP_SIDECAR_TOOL_INVALID" }
            runCatching {
                AgentToolContribution(
                    tool.name,
                    JSONObject(tool.schema.toString()),
                    tool.risk,
                    tool.requiredCapabilities,
                    isolatedScript = tool.script,
                )
            }.getOrElse { error("ETAP_SIDECAR_TOOL_INVALID") }
        }
        require(
            (PluginCapability.AGENT_TOOLS in manifest.capabilities) ==
                (packageDefinition.tools.isNotEmpty() || packageDefinition.sidecarTools.isNotEmpty()) &&
                packageDefinition.tools.size + packageDefinition.sidecarTools.size <= MAX_TOOLS &&
                (PluginCapability.AGENT_HOOKS in manifest.capabilities) ==
                    (packageDefinition.hooks.isNotEmpty() || packageDefinition.toolReviews.isNotEmpty() || packageDefinition.middleware.isNotEmpty()) &&
                packageDefinition.hooks.size <= MAX_HOOKS && packageDefinition.toolReviews.size <= MAX_HOOKS && packageDefinition.middleware.size <= MAX_HOOKS &&
                (PluginCapability.AGENT_WORKFLOW in manifest.capabilities) == packageDefinition.workflows.isNotEmpty() &&
                packageDefinition.workflows.size <= MAX_HOOKS &&
                (PluginCapability.SKILLS in manifest.capabilities) ==
                    (packageDefinition.skills.isNotEmpty() || packageDefinition.skillProviders.isNotEmpty()) &&
                packageDefinition.skills.size <= MAX_SKILLS &&
                packageDefinition.skillProviders.size <= MAX_SKILL_PROVIDERS &&
                (PluginCapability.PROMPT in manifest.capabilities) == packageDefinition.promptSegments.isNotEmpty() &&
                packageDefinition.promptSegments.size <= MAX_PROMPT_SEGMENTS &&
                (PluginCapability.PROMPT_OVERRIDE in manifest.capabilities) == packageDefinition.promptPresets.isNotEmpty() &&
                packageDefinition.promptPresets.size <= MAX_PROMPT_SEGMENTS &&
                packageDefinition.agentPresets.size <= MAX_AGENT_PRESETS &&
                (PluginCapability.AGENT_CONTROLS in manifest.capabilities) == packageDefinition.agentControls.isNotEmpty() &&
                packageDefinition.agentControls.size <= MAX_AGENT_CONTROLS &&
                (PluginCapability.UI in manifest.capabilities) ==
                (packageDefinition.uiPages.isNotEmpty() || packageDefinition.features.isNotEmpty() || packageDefinition.composerMenu.isNotEmpty() || packageDefinition.browserUi.isNotEmpty() || packageDefinition.chatSlots.isNotEmpty() || packageDefinition.chatSuggestions.isNotEmpty() || packageDefinition.webRoutes.isNotEmpty() || packageDefinition.themes.isNotEmpty() || packageDefinition.startupAnimations.isNotEmpty() || packageDefinition.marketSources.isNotEmpty()) &&
                packageDefinition.browserUi.size <= 8 && packageDefinition.chatSlots.size <= MAX_CHAT_SLOTS && packageDefinition.chatSuggestions.size <= MAX_CHAT_SUGGESTIONS &&
                packageDefinition.webRoutes.size <= MAX_WEB_ROUTES &&
                packageDefinition.themes.size <= 8 && packageDefinition.startupAnimations.size <= 8 &&
                (PluginCapability.NETWORK !in manifest.capabilities ||
                    (PluginCapability.MCP in manifest.capabilities || PluginCapability.MODEL in manifest.capabilities || PluginCapability.HOST_MODEL in manifest.capabilities ||
                        PluginCapability.AGENT_TOOLS in manifest.capabilities || PluginCapability.AGENT_WORKFLOW in manifest.capabilities ||
                        PluginCapability.IMAGE_GENERATION in manifest.capabilities ||
                        PluginCapability.MULTIMODAL_GENERATION in manifest.capabilities ||
                        PluginCapability.WEB_SEARCH in manifest.capabilities ||
                        PluginCapability.WEB_FETCH in manifest.capabilities ||
                        PluginCapability.ASR in manifest.capabilities || PluginCapability.KNOWLEDGE in manifest.capabilities ||
                        PluginCapability.MEMORY in manifest.capabilities || PluginCapability.CONNECTORS in manifest.capabilities ||
                        PluginCapability.COMPACTION in manifest.capabilities)) &&
                (PluginCapability.MCP in manifest.capabilities) == packageDefinition.mcpServers.isNotEmpty() &&
                (PluginCapability.MODEL in manifest.capabilities) == packageDefinition.providerAdapters.isNotEmpty() &&
                packageDefinition.providerAdapters.size <= MAX_PROVIDER_ADAPTERS &&
                (PluginCapability.CONTEXT in manifest.capabilities) == packageDefinition.contextSources.isNotEmpty() &&
                packageDefinition.contextSources.size <= MAX_CONTEXT_SOURCES &&
                (PluginCapability.SCHEDULER in manifest.capabilities) == packageDefinition.schedulerTasks.isNotEmpty() &&
                (PluginCapability.BACKGROUND_EVENTS in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
                (PluginCapability.EVENT in manifest.capabilities) == packageDefinition.backgroundEvents.isNotEmpty() &&
                packageDefinition.backgroundEvents.size <= 6,

        ) { "ETAP_CAPABILITY_PAYLOAD_MISMATCH" }
        val backgroundEventKeys = packageDefinition.backgroundEvents.map { event ->
            require(event.eventKey in ScheduledTaskEvents.all &&
                (event.eventKey == ScheduledTaskEvents.NOTIFICATION_POSTED) == (event.sourcePackageName != null) &&
                (event.sourcePackageName == null || PACKAGE_NAME_PATTERN.matches(event.sourcePackageName))
            ) { "ETAP_BACKGROUND_EVENT_INVALID" }
            require(event.script.isNotBlank() && event.script.toByteArray(Charsets.UTF_8).size <= scriptLimit) {
                "ETAP_BACKGROUND_EVENT_SCRIPT_INVALID"
            }
            event.eventKey to event.sourcePackageName
        }
        require(backgroundEventKeys.distinct().size == backgroundEventKeys.size) { "ETAP_BACKGROUND_EVENT_DUPLICATE" }
        val contextSourceIds = packageDefinition.contextSources.map { source ->
            require(PAYLOAD_ID.matches(source.sourceId) && source.title.isNotBlank() && source.title.length <= 256 &&
                source.text.isNotBlank() && source.text.toByteArray(Charsets.UTF_8).size <= ContextSourceContribution.MAX_TEXT_BYTES
            ) { "ETAP_CONTEXT_SOURCE_INVALID" }
            source.sourceId
        }
        require(contextSourceIds.distinct().size == contextSourceIds.size) { "ETAP_CONTEXT_SOURCE_ID_INVALID" }
        require(packageDefinition.features.size <= MAX_FEATURES && packageDefinition.uiPages.size <= MAX_UI_PAGES) {
            "ETAP_UI_COUNT_INVALID"
        }
        require(packageDefinition.mcpServers.size <= MAX_MCP_SERVERS &&
            (PluginCapability.MCP in manifest.capabilities && PluginCapability.NETWORK in manifest.capabilities) ==
                packageDefinition.mcpServers.isNotEmpty()
        ) { "ETAP_MCP_COUNT_INVALID" }
        val mcpNames = mutableSetOf<String>()
        val mcpIds = packageDefinition.mcpServers.map { server ->
            val definition = server.definitionJson
            requireKeys(definition, setOf("id", "name", "url", "transport", "enabled", "protocolMode", "authorizationType"),
                setOf("id", "name", "url", "transport", "enabled", "protocolMode", "authorizationType"))
            require(
                definition.opt("id") is String &&
                    definition.opt("name") is String &&
                    definition.opt("url") is String &&
                    definition.opt("transport") is String &&
                    definition.opt("enabled") is Boolean &&
                    definition.opt("protocolMode") is String &&
                    definition.opt("authorizationType") is String &&
                    PAYLOAD_ID.matches(server.id) && definition.getString("id") == server.id &&
                    definition.getString("transport") == "http" && definition.getBoolean("enabled") &&
                    definition.getString("protocolMode") == "auto" &&
                    definition.getString("authorizationType") == "none" &&
                    isSafeMcpHttpUrl(definition.getString("url")) &&
                    definition.getString("name").isNotBlank() &&
                    definition.getString("name").length <= MAX_MCP_TEXT_LENGTH &&
                    mcpNames.add(definition.getString("name"))
            ) { "ETAP_MCP_DEFINITION_INVALID" }
            server.id
        }
        require(mcpIds.distinct().size == mcpIds.size) { "ETAP_MCP_ID_INVALID" }
        require(mcpNames.size == packageDefinition.mcpServers.size) { "ETAP_MCP_NAME_INVALID" }
        val promptIds = packageDefinition.promptSegments.map { segment ->
            require(PAYLOAD_ID.matches(segment.id) && segment.text.isNotBlank() &&
                segment.text.length <= MAX_PROMPT_TEXT_LENGTH && segment.priority in 0..10_000 &&
                !(segment.roleplayOnly && segment.realTasksOnly)
            ) { "ETAP_PROMPT_INVALID" }
            segment.id
        }
        require(promptIds.distinct().size == promptIds.size) { "ETAP_PROMPT_ID_INVALID" }
        val featureIds = packageDefinition.features.map { feature ->
            require(PAYLOAD_ID.matches(feature.id) && feature.title.isNotBlank() &&
                feature.title.length <= MAX_UI_TEXT_LENGTH && feature.description.length <= MAX_UI_TEXT_LENGTH &&
                feature.response.isNotBlank() && feature.response.length <= MAX_FEATURE_RESPONSE_LENGTH
            ) { "ETAP_FEATURE_INVALID" }
            feature.id
        }
        require(featureIds.distinct().size == featureIds.size) { "ETAP_FEATURE_ID_INVALID" }
        require(packageDefinition.marketSources.size <= MAX_MARKET_SOURCES &&
            packageDefinition.marketSources.map { it.id }.distinct().size == packageDefinition.marketSources.size &&
            packageDefinition.marketSources.all {
                PAYLOAD_ID.matches(it.id) && it.title.isNotBlank() && it.title.length <= MAX_UI_TEXT_LENGTH &&
                    it.summary.length <= MAX_UI_TEXT_LENGTH &&
                    isEtapRegistrySourceReference("remote", it.url)
            }
        ) { "ETAP_MARKET_SOURCES_INVALID" }
        val pageIds = packageDefinition.uiPages.map { page ->
            require(PAYLOAD_ID.matches(page.id) && page.title.isNotBlank() && page.title.length <= MAX_UI_TEXT_LENGTH) {
                "ETAP_UI_PAGE_INVALID"
            }
            require(page.kind in setOf(UiPageContribution.KIND_NATIVE, UiPageContribution.KIND_WEB) &&
                page.placements.isNotEmpty() && page.placements.all { it in UiPageContribution.ALL_PLACEMENTS } &&
                page.summary.length <= MAX_UI_TEXT_LENGTH
            ) { "ETAP_UI_PAGE_INVALID" }
            if (page.kind == UiPageContribution.KIND_WEB) {
                require(!page.webHtml.isNullOrBlank() && page.webHtml.length <= MAX_UI_WEB_HTML_CHARS) {
                    "ETAP_UI_WEB_HTML_INVALID"
                }
            } else {
            requireKeys(page.spec, setOf("version", "sections", "slotOperations"), setOf("version"))
            require(page.spec.optInt("version", -1) == 1) { "ETAP_UI_SCHEMA_VERSION_INVALID" }
            require(!page.spec.has("sections") || page.spec.optJSONArray("sections") != null) { "ETAP_UI_SECTIONS_INVALID" }
            require(!page.spec.has("slotOperations") || page.spec.optJSONArray("slotOperations") != null) {
                "ETAP_UI_SLOT_OPERATIONS_INVALID"
            }
            val sections = page.spec.optJSONArray("sections") ?: org.json.JSONArray()
            val operations = page.spec.optJSONArray("slotOperations") ?: org.json.JSONArray()
            require(sections.length() + operations.length() in 1..MAX_UI_SECTIONS) { "ETAP_UI_SECTION_COUNT_INVALID" }
            require(sections.length() <= MAX_UI_SECTIONS && operations.length() <= MAX_UI_SECTIONS) {
                "ETAP_UI_SECTION_COUNT_INVALID"
            }
            val liveKeys = mutableSetOf<String>()
            for (index in 0 until sections.length()) {
                val section = sections.getJSONObject(index)
                require(section.opt("kind") is String && (!section.has("key") || section.opt("key") is String)) {
                    "ETAP_UI_SECTION_INVALID"
                }
                val kind = section.optString("kind")
                val key = section.optString("key", "section.$index")
                require(PAYLOAD_ID.matches(key) && liveKeys.add(key)) { "ETAP_UI_SECTION_KEY_INVALID" }
                when (kind) {
                    "text" -> {
                        requireKeys(section, setOf("kind", "key", "text"), setOf("kind", "key", "text"))
                        val text = section.getString("text")
                        require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
                    }
                    "list" -> {
                        requireKeys(section, setOf("kind", "key", "items"), setOf("kind", "key", "items"))
                        val items = section.getJSONArray("items")
                        require(items.length() in 1..MAX_LIST_ITEMS) { "ETAP_UI_LIST_COUNT_INVALID" }
                        for (itemIndex in 0 until items.length()) {
                            val item = items.getString(itemIndex)
                            require(item.isNotBlank() && item.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_LIST_ITEM_INVALID" }
                        }
                    }
                    "button" -> {
                        requireKeys(section, setOf("kind", "key", "label", "feature"), setOf("kind", "key", "feature"))
                        require(section.getString("feature") in featureIds) { "ETAP_UI_FEATURE_REFERENCE_INVALID" }
                        require(!section.has("label") || section.opt("label") is String) {
                            "ETAP_UI_BUTTON_LABEL_INVALID"
                        }
                        require(section.optString("label").length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_BUTTON_LABEL_INVALID" }
                    }
                    else -> error("ETAP_UI_SECTION_KIND_INVALID")
                }
            }
            val allKeys = liveKeys.toMutableSet()
            for (operationIndex in 0 until operations.length()) {
                val operation = operations.getJSONObject(operationIndex)
                require(operation.opt("slotId") is String && operation.opt("operation") is String &&
                    operation.opt("key") is String && operation.opt("text") is String &&
                    (!operation.has("targetKey") || operation.opt("targetKey") is String)
                ) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                val kind = operation.optString("operation")
                require(kind in setOf("add", "replace", "wrap")) { "ETAP_UI_SLOT_OPERATION_INVALID" }
                requireKeys(operation, setOf("slotId", "operation", "key", "text", "targetKey"),
                    if (kind == "add") setOf("slotId", "operation", "key", "text")
                    else setOf("slotId", "operation", "key", "text", "targetKey"))
                require(operation.getString("slotId") == "page.body") { "ETAP_UI_SLOT_INVALID" }
                val key = operation.getString("key")
                require(PAYLOAD_ID.matches(key) && allKeys.add(key)) { "ETAP_UI_SLOT_KEY_INVALID" }
                val targetKey = operation.optString("targetKey")
                if (kind == "add") {
                    require(!operation.has("targetKey")) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    liveKeys.add(key)
                } else {
                    require(targetKey in liveKeys && targetKey != key) { "ETAP_UI_SLOT_TARGET_INVALID" }
                    liveKeys.remove(targetKey)
                    liveKeys.add(key)
                }
                val text = operation.optString("text")
                require(text.isNotBlank() && text.length <= MAX_UI_TEXT_LENGTH) { "ETAP_UI_TEXT_INVALID" }
            }
            }
            page.id
        }
        require(pageIds.distinct().size == pageIds.size) { "ETAP_UI_PAGE_ID_INVALID" }
    }
}
