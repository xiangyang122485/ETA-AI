package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.AgentProviderClient
import io.github.mangi.eta.agent.model.provider.ProviderEvent
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderResponse
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import io.github.mangi.eta.agent.terminal.RuntimeInstaller
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.rootfsBackendOrNull
import io.github.mangi.eta.agent.terminal.terminalEnvironmentOrNull
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.agent.terminal.ShellProcessSupervisor
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.agent.skill.ResolvedSkillContext
import io.github.mangi.eta.agent.skill.SkillIndexEntry
import io.github.mangi.eta.agent.model.AgentContextReferenceAccess
import io.github.mangi.eta.agent.voice.tts.EtapTtsScriptProviderFactory
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaMiddlewareChain
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.data.model.CustomBody
import io.github.mangi.eta.data.model.CustomHeader
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.File
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import io.github.mangi.eta.plugin.policy.CompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultCompactionPolicy
import io.github.mangi.eta.plugin.policy.DefaultPromptPolicy
import io.github.mangi.eta.plugin.policy.DefaultReflectionPolicy
import io.github.mangi.eta.plugin.policy.PromptPolicy
import io.github.mangi.eta.plugin.policy.ReflectionPolicy

/**
 * 插件内核入口。
 *
 * 内核只持有服务表和一个 [PluginHost]；Agent 等宿主代码通过类型取策略，
 * 永远不依赖具体插件：插件没装、被停用或处于安全模式时，取到的都是内置默认实现。
 * 这样「关掉一个插件」与「从来没有这个插件」是同一条路径。
 */
internal object EtaKernel {
    @Volatile
    private var host: PluginHost? = null

    @Volatile
    private var booted = false

    private var etapRepository: EtapPackageRepository? = null
    private var applicationContext: Context? = null

    private val executionBackendDispatcherId = AtomicLong()
    private val executionBackendDispatchers = ConcurrentHashMap<Long, EtapExecutionBackendHostDispatcher>()

    internal fun registerExecutionBackendDispatcher(
        dispatcher: EtapExecutionBackendHostDispatcher,
    ): AutoCloseable {
        val id = executionBackendDispatcherId.incrementAndGet()
        executionBackendDispatchers[id] = dispatcher
        return AutoCloseable { executionBackendDispatchers.remove(id, dispatcher) }
    }

    internal fun executionBackendExecutor(
        ownerId: String,
        generation: Long,
        declaration: EtapExecutionBackendDeclaration,
    ): EtapExecutionBackendExecutor = object : EtapExecutionBackendExecutor {
        override fun execute(request: EtapExecutionBackendRequest): EtapExecutionBackendResult =
            execute(request, io.github.mangi.eta.plugin.EtapExecutionBackendCancellation())

        override fun execute(
            request: EtapExecutionBackendRequest,
            cancellation: io.github.mangi.eta.plugin.EtapExecutionBackendCancellation,
        ): EtapExecutionBackendResult {
            cancellation.checkActive()
            val dispatchers = executionBackendDispatchers.values.toList()
            return when {
                dispatchers.isEmpty() -> EtapExecutionBackendResult.Failure(
                    "BACKEND_HOST_DISPATCH_UNAVAILABLE",
                    "no host workspace dispatcher is registered for ${declaration.backendId}",
                )
                dispatchers.size > 1 -> EtapExecutionBackendResult.Failure(
                    "BACKEND_HOST_DISPATCH_AMBIGUOUS",
                    "multiple host workspace dispatchers are registered for ${declaration.backendId}",
                )
                else -> dispatchers.single().execute(ownerId, generation, declaration, request, cancellation)
            }
        }
    }

    /** Agent 中间件链在所有 run 之间共享，处理器按 owner 精确撤销。 */
    val middleware: EtaMiddlewareChain
        get() = EtaCoreKernel.middleware

    val reflectionPolicy: ReflectionPolicy
        get() = host?.service(ReflectionPolicy::class.java) ?: DefaultReflectionPolicy

    val compactionPolicy: CompactionPolicy
        get() = host?.service(CompactionPolicy::class.java) ?: DefaultCompactionPolicy

    val promptPolicy: PromptPolicy
        get() = host?.service(PromptPolicy::class.java) ?: DefaultPromptPolicy

    data class AgentToolBinding(
        val ownerId: String,
        val activationGeneration: Long,
        val modelName: String,
        val contribution: AgentToolContribution,
        val sidecarPluginId: String? = null,
        val sidecarToolName: String? = null,
    ) {
        val isDynamicSidecarTool: Boolean get() = sidecarPluginId != null && sidecarToolName != null
    }

    data class PluginMcpServerBinding(
        internal val host: PluginHost,
        val ownerId: String,
        val activationGeneration: Long,
        val contribution: McpServerContribution,
        val setting: McpServerSetting,
    )

    data class BrowserUiBinding(
        internal val host: PluginHost,
        val ownerId: String,
        val activationGeneration: Long,
        val contribution: BrowserUiContribution,
    )

    fun pluginHost(): PluginHost? = host

    internal fun activeContextSources(): List<ContextSourceDescriptor> = host?.activeContextSources().orEmpty()

    internal val contextReferenceAccess: AgentContextReferenceAccess = object : AgentContextReferenceAccess {
        override fun find(ownerId: String, sourceId: String): ContextSourceBinding? =
            host?.findContextSource(ownerId, sourceId)

        override fun <T : Any> withCurrent(binding: ContextSourceBinding, publish: () -> T): T? =
            host?.withCurrentContextSource(binding, publish)
    }

    internal fun isSchedulerTaskActive(ownerId: String, generation: Long): Boolean =
        host?.isActiveSchedulerTask(ownerId, generation) == true

    internal fun isSchedulerTaskLeaseCurrent(ownerId: String, generation: Long): Boolean? =
        host?.isCurrentSchedulerLease(ownerId, generation)

    /** 后台事件订阅的派发前绑定判定：清单声明 + 用户授予 + 启用态 + 代际匹配。 */
    internal fun isBackgroundEventBindingActive(ownerId: String, generation: Long): Boolean =
        host?.isCurrentEventBinding(ownerId, generation) == true

    /** 插件事件回调失败只归因到该插件；达到 maxCrashes 由 Host 自动停用并撤销订阅。 */
    internal fun recordPluginFailure(ownerId: String, generation: Long, failure: Throwable) {
        host?.recordCrash(ownerId, generation, failure)
    }

    fun installEtapPackage(
        source: InputStream,
        ownerId: String? = null,
        dependencyBindings: Map<String, String> = emptyMap(),
    ): PluginManifest = synchronized(this) {
        val pluginHost = host
            ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        val rawBytes = source.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= EtapPackageLoader.MAX_ARCHIVE_BYTES) { "ETAP_ARCHIVE_SIZE_INVALID" }
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        }
        val conversion = DshPackageCompat.convertIfNeeded(rawBytes)
        if (conversion.converted) {
            AndroidAgentLogger.info(
                "plugin: converted DSH-style package id=${conversion.pluginId} skills=${conversion.skillCount} " +
                    "prompts=${conversion.promptCount} hints=${conversion.unsupportedToolHints.size} sidecar=${conversion.sidecarEmbedded} " +
                    "bridgedTools=${conversion.generatedToolCount} bridgedPrompts=${conversion.generatedPromptCount}",
            )
        }
        val installed = repository.install(
            ByteArrayInputStream(conversion.bytes),
            beforePublish = pluginHost::prepareExternalPackageInstall,
            ownerId = ownerId,
        )
        try {
            pluginHost.registerInstalledPackage(
                installed.packageDefinition,
                imported = false,
                ownerId = installed.ownerId,
                dependencyBindings = dependencyBindings,
            )
        } catch (failure: Throwable) {
            if (!isDeferredEtapDependencyFailure(failure)) {
                runCatching { repository.remove(installed.file) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
            AndroidAgentLogger.warn(
                "plugin: ${installed.packageDefinition.manifest.id} installed but deferred until dependencies are available: ${failure.message}",
            )
        }
        activateDeferredEtapPackages(repository, pluginHost)
        installed.packageDefinition.manifest
    }

    private fun activateDeferredEtapPackages(repository: EtapPackageRepository, pluginHost: PluginHost) {
        val registeredOwners = pluginHost.status().map { it.ownerId }.toSet()
        val candidates = repository.installedPackages().mapNotNull { file ->
            val ownerId = file.nameWithoutExtension
            if (ownerId in registeredOwners || !repository.verifyContent(file)) return@mapNotNull null
            runCatching { EtapPackageLoader.load(file) }.getOrNull()?.let { definition ->
                EtapRegistrationCandidate(definition, PluginInstanceIdentity(ownerId, definition.manifest.id))
            }
        }
        if (candidates.isNotEmpty()) {
            runCatching { pluginHost.registerInstalledInstances(candidates) }
                .onFailure { failure -> AndroidAgentLogger.warn("plugin: deferred ETAP activation pending: ${failure.message}") }
        }
    }

    private fun isDeferredEtapDependencyFailure(failure: Throwable): Boolean =
        failure is IllegalArgumentException && failure.message.orEmpty().contains("DEPENDENCY_MISSING")

    internal fun preflightEtapReplacement(
        ownerId: String,
        archiveBytes: ByteArray,
        source: EtapSourceProvenance = EtapSourceProvenance("local-picker"),
    ): EtapReplacementReview = synchronized(this) {
            val pluginHost = host
                ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
            val repository = etapRepository
                ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
            require(archiveBytes.size.toLong() in 1..EtapPackageLoader.MAX_ARCHIVE_BYTES) {
                "ETAP_ARCHIVE_SIZE_INVALID"
            }
            val candidateSnapshot = archiveBytes.copyOf()
            val snapshot = repository.replacementSnapshot(ownerId, candidateSnapshot)
            val oldRuntime = pluginHost.runtimeBinding(ownerId)
                ?: throw PluginException("PLUGIN_UNKNOWN", "plugin $ownerId is not registered")
            val candidateRuntime = oldRuntime.copy(
                generation = Math.addExact(oldRuntime.generation, 1L),
            )
            val preflight = when (val decision = EtapUpdatePreflight.evaluate(
                EtapUpdatePreflightInput(
                    installed = snapshot.installed,
                    installedArchiveSha256 = snapshot.installedArchiveSha256,
                    candidate = snapshot.candidate,
                    candidateArchiveSha256 = snapshot.candidateArchiveSha256,
                    source = source,
                    hostCapabilities = PluginCapability.all,
                    oldRuntime = oldRuntime,
                    candidateRuntime = candidateRuntime,
                ),
            )) {
                is EtapUpdatePreflightDecision.Ready -> decision.result
                is EtapUpdatePreflightDecision.Rejected -> throw PluginException(decision.code, decision.code)
            }
            EtapReplacementReview(preflight, source, oldRuntime, candidateRuntime, candidateSnapshot, ownerId)
        }

    internal fun replaceEtapPackage(
        review: EtapReplacementReview,
        explicitlyConfirmed: Boolean,
    ): PluginManifest {
        if (!explicitlyConfirmed) {
            throw PluginException("ETAP_UPDATE_CONFIRMATION_REQUIRED", "package replacement requires explicit confirmation")
        }
        return replaceEtapPackage(review.openArchive(), review.authorization(explicitlyConfirmed = true))
    }

    fun replaceEtapPackage(source: InputStream): PluginManifest {
        throw PluginException("ETAP_UPDATE_CONFIRMATION_REQUIRED", "package replacement requires an approved preflight")
    }

    fun replaceEtapPackage(
        source: InputStream,
        authorization: EtapUpdateReplacementAuthorization,
    ): PluginManifest = synchronized(this) {
        val pluginHost = host
            ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        if (authorization.ownerId != authorization.oldRuntime.ownerId ||
            authorization.oldRuntime.instanceId != authorization.preflight.manifestId ||
            authorization.oldRuntime != authorization.preflight.oldRuntime ||
            authorization.candidateRuntime.ownerId != authorization.ownerId ||
            authorization.candidateRuntime.instanceId != authorization.oldRuntime.instanceId ||
            authorization.candidateRuntime.generation != Math.addExact(authorization.oldRuntime.generation, 1L) ||
            authorization.candidateRuntime != authorization.preflight.candidateRuntime
        ) {
            throw PluginException("ETAP_REPLACEMENT_IDENTITY_MISMATCH", "replacement authorization identity is inconsistent")
        }
        var published = false
        val installed = repository.replace(
            source,
            onBegin = pluginHost::beginExternalReplacement,
            onPublished = { definition ->
                pluginHost.replaceExternalPackage(authorization.ownerId, definition)
                published = true
            },
            onRollback = { previous -> pluginHost.replaceExternalPackage(authorization.ownerId, previous, restoreSecrets = true) },
            ownerId = authorization.ownerId,
            onComplete = pluginHost::completeExternalReplacement,
            onUncertain = pluginHost::markExternalReplacementUncertain,
            beforeBegin = { previous, installedDigest, candidate, candidateDigest ->
                require(previous.manifest.id == authorization.oldRuntime.instanceId &&
                    candidate.manifest.id == authorization.oldRuntime.instanceId) {
                    "ETAP_REPLACEMENT_ID_MISMATCH"
                }
                require(authorization.oldRuntime.ownerId == authorization.ownerId &&
                    authorization.oldRuntime.instanceId == authorization.preflight.manifestId &&
                    authorization.candidateRuntime.ownerId == authorization.ownerId &&
                    authorization.candidateRuntime.instanceId == authorization.oldRuntime.instanceId &&
                    authorization.candidateRuntime.generation == Math.addExact(authorization.oldRuntime.generation, 1L)
                ) {
                    "ETAP_REPLACEMENT_IDENTITY_MISMATCH"
                }
                val currentRuntime = pluginHost.runtimeBinding(authorization.ownerId)
                if (currentRuntime != authorization.oldRuntime || authorization.ownerId != authorization.oldRuntime.ownerId) {
                    throw PluginException(
                        "ETAP_UPDATE_RUNTIME_BINDING_STALE",
                        "plugin runtime binding changed after replacement review",
                    )
                }
                EtapUpdateReplacementAdapter.validate(
                    authorization,
                    previous,
                    installedDigest,
                    candidate,
                    candidateDigest,
                    System.currentTimeMillis(),
                )
            },
        )
        if (!published) throw PluginException("ETAP_REPLACEMENT_FAILED", "package replacement was not registered")
        runBlocking {
            ScheduledTaskRepository.deletePluginTasks(
                installed.ownerId,
                context = requireNotNull(applicationContext),
            )
        }
        installed.packageDefinition.manifest
    }

    internal fun etapRollbackHistory(id: String): EtapRollbackHistoryStatus = synchronized(this) {
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        repository.rollbackHistoryStatus(id)
    }

    internal fun rollbackEtapPackage(selection: EtapRollbackSelection): PluginManifest = synchronized(this) {
        val pluginHost = host ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        repository.rollback(
            selection,
            onBegin = pluginHost::beginExternalReplacement,
            onPublished = { definition -> pluginHost.replaceExternalPackage(selection.ownerId, definition) },
            onRollback = { definition -> pluginHost.replaceExternalPackage(selection.ownerId, definition, restoreSecrets = true) },
            onComplete = pluginHost::completeExternalReplacement,
            onUncertain = pluginHost::markExternalReplacementUncertain,
        ).packageDefinition.manifest.also {
            runBlocking { ScheduledTaskRepository.deletePluginTasks(selection.ownerId, context = requireNotNull(applicationContext)) }
        }
    }

    internal fun invalidUnregisteredEtapPackages(): List<String> = synchronized(this) {
        val pluginHost = host
            ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        repository.invalidUnregisteredPackageIds(pluginHost.status().map { it.id }.toSet())
    }

    fun removeInvalidUnregisteredEtapPackage(id: String): Boolean = synchronized(this) {
        val pluginHost = host
            ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        val removed = repository.removeInvalidUnregisteredPackage(
            id = id,
            registeredIds = pluginHost.status().map { it.id }.toSet(),
            beforeRemove = pluginHost::rejectQuarantinedPackage,
        )
        if (removed) {
            runBlocking { ScheduledTaskRepository.deletePluginTasks(id, context = requireNotNull(applicationContext)) }
        }
        removed
    }

    /** 独立的回滚 API 接线点：不进入 registry discovery 或兼容预检 UI 流程。 */
    /** 卸载由 EtaKernel 串行化，避免与包写入/注册交错产生磁盘或 Host 幽灵条目。 */
    fun isEtapPackageInstalled(id: String): Boolean = synchronized(this) {
        etapRepository?.installedPackages()?.any { it.name == "$id.etap" } == true
    }

    /** Lightweight metadata read for the market's installed/update badges. */
    fun installedEtapManifests(): List<PluginManifest> = synchronized(this) {
        etapRepository?.installedPackages()?.mapNotNull { file ->
            runCatching { EtapPackageLoader.load(file).manifest }.getOrNull()
        }.orEmpty()
    }

    fun installAndEnableApprovedEtapPackage(
        archiveBytes: ByteArray,
    ): PluginManifest = synchronized(this) {
        require(archiveBytes.size.toLong() in 1..EtapPackageLoader.MAX_ARCHIVE_BYTES) { "ETAP_ARCHIVE_SIZE_INVALID" }
        val pluginHost = host ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        val staged = File.createTempFile("eta-approved-preflight-", ".etap", requireNotNull(applicationContext).cacheDir)
        val manifest = try {
            staged.writeBytes(archiveBytes)
            EtapPackageLoader.load(staged).manifest
        } finally {
            staged.delete()
        }
        require(pluginHost.status().none { it.id == manifest.id } &&
            repository.installedPackages().none { it.name == "${manifest.id}.etap" }) {
            "PLUGIN_ID_ALREADY_REGISTERED"
        }
        val installedManifest = installEtapPackage(ByteArrayInputStream(archiveBytes))
        require(installedManifest.id == manifest.id && installedManifest.capabilities == manifest.capabilities) {
            "ETAP_INSTALL_MANIFEST_CHANGED"
        }
        try {
            pluginHost.grantCapabilities(manifest.id, manifest.capabilities)
            pluginHost.enable(manifest.id, manual = true)
        } catch (failure: Throwable) {
            runCatching {
                val repository = etapRepository
                    ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
                pluginHost.rollbackNewExternalPackage(manifest.id) {
                    repository.installedPackages()
                        .firstOrNull { it.name == "${manifest.id}.etap" }
                        ?.let(repository::remove)
                }
            }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
        manifest
    }

    fun uninstallEtapPackage(ownerId: String): Boolean = synchronized(this) {
        val pluginHost = host
            ?: throw PluginException("PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable")
        val repository = etapRepository
            ?: throw PluginException("PLUGIN_STORAGE_UNAVAILABLE", "plugin storage is unavailable")
        val ownedRuntimeProfiles = pluginHost.runtimeProfileBindings(ownerId)
        val result = pluginHost.uninstallExternalPackage(ownerId) {
            repository.removeByOwnerId(ownerId)
        }
        if (result == PluginHost.ExternalPackageUninstallResult.NOT_INSTALLED &&
            repository.installedPackages().any { it.name == "$ownerId.etap" }
        ) {
            throw PluginException("PLUGIN_UNKNOWN", "installed package $ownerId is not registered by the plugin host")
        }
        if (result == PluginHost.ExternalPackageUninstallResult.UNINSTALLED) {
            runBlocking {
                ScheduledTaskRepository.deletePluginTasks(ownerId, context = requireNotNull(applicationContext))
            }
            ownedRuntimeProfiles.forEach { binding ->
                val backend = binding.rootfsBackendOrNull() ?: return@forEach
                val rootfs = TerminalPrivateStorage.pluginRootfs(
                    requireNotNull(applicationContext).filesDir,
                    ownerId,
                    binding.profile.id,
                    backend,
                )
                rootfs.deleteRecursively()
            }
        }
        result == PluginHost.ExternalPackageUninstallResult.UNINSTALLED
    }

    internal fun builtinComposition(): PluginCompositionSpec {
        val context = applicationContext ?: return BuiltinPlugins.defaultComposition
        val store = SharedPreferencesPluginStateStore(context)
        return runCatching {
            store.builtinCompositionJson()?.let(PluginCompositionCodec::decode)
                ?.let(BuiltinPlugins::withNewDefaults)
        }.getOrNull() ?: BuiltinPlugins.defaultComposition
    }

    /** 插件页“内置插件目录”：列出全部内置插件实例及其当前启用状态。 */
    internal fun builtinPluginCatalog(): List<BuiltinPlugins.CatalogItem> =
        BuiltinPlugins.catalog(builtinComposition())

    /** 切换一个内置插件实例的启用状态并保存组合；下次内核启动生效。 */
    internal fun setBuiltinPluginEnabled(instanceId: String, enabled: Boolean): Boolean {
        val next = BuiltinPlugins.withEnabled(builtinComposition(), instanceId, enabled)
        saveBuiltinComposition(PluginCompositionCodec.encode(next, pretty = true))
        return true
    }

    internal fun saveBuiltinComposition(json: String) {
        PluginCompositionCodec.decode(json)
        val context = applicationContext ?: throw PluginException(
            "PLUGIN_KERNEL_UNAVAILABLE", "plugin kernel is unavailable",
        )
        SharedPreferencesPluginStateStore(context).setBuiltinCompositionJson(json)
    }

    fun isPluginEnabled(id: String): Boolean = host?.isEnabled(id) == true

    fun executionShellPayload(request: ExecutionShellRequest): String =
        withExecutionShellPayload(request) { it }

    fun <T> withExecutionShellPayload(request: ExecutionShellRequest, launch: (String) -> T): T =
        resolveExecutionShellPayload(
            request = request,
            activeHost = host,
            rootGranted = RootAccess.isGranted,
            launch = launch,
            fallback = {
                val payload = ShellProcessSupervisor().buildAndroidPayload(
                    ExecutionIdentity.require(request.identity).wireName,
                    request.command,
                    interactivePty = request.interactivePty,
                )
                launch(payload)
            },
        )

    internal fun <T> resolveExecutionShellPayload(
        request: ExecutionShellRequest,
        activeHost: PluginHost?,
        rootGranted: Boolean,
        launch: (String) -> T,
        fallback: () -> T,
    ): T {
        if (request.terminalProfileId != null) {
            val profileHost = activeHost
                ?: throw PluginException("TERMINAL_PROFILE_UNAVAILABLE", "terminal profile ${request.terminalProfileId} is unavailable")
            return profileHost.withTerminalProfilePayload(request.terminalProfileId, request, launch)
        }
        if (activeHost?.executionEnvironment(request.environmentId) != null) {
            try {
                return activeHost.withExecutionShellPayload(request.environmentId, request, launch)
            } catch (failure: PluginException) {
                if (failure.code != "EXECUTION_ENVIRONMENT_UNAVAILABLE") throw failure
                throw PluginException(
                    "EXECUTION_ENVIRONMENT_PROVIDER_FAILED",
                    "active execution provider ${request.environmentId} failed",
                    failure,
                )
            }
        }
        val identity = ExecutionIdentity.parse(request.identity)
        if (request.environmentId == ExecutionEnvironmentIds.ANDROID && request.terminalProfileId == null) {
            if (request.rootfsPath != null) {
                throw PluginException("ANDROID_FALLBACK_NOT_ALLOWED", "Android fallback does not accept a rootfs path")
            }
            return when (identity) {
                ExecutionIdentity.USER -> fallback()
                ExecutionIdentity.ROOT -> if (rootGranted) fallback() else {
                    throw PluginException("ROOT_ACCESS_DENIED", "root access has not been granted")
                }
                else -> throw PluginException(
                    "ANDROID_FALLBACK_NOT_ALLOWED",
                    "Android fallback does not support this identity",
                )
            }
        }
        throw PluginException(
            "EXECUTION_ENVIRONMENT_UNAVAILABLE",
            "execution environment ${request.environmentId} is unavailable",
        )
    }

    fun <T> withTerminalProfilePayload(
        profileId: String,
        request: ExecutionShellRequest,
        launch: (String) -> T,
    ): T = host?.withTerminalProfilePayload(profileId, request, launch)
        ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "插件内核尚未安装")

    fun <T> withTerminalProfilePayload(
        binding: TerminalProfileBinding,
        request: ExecutionShellRequest,
        launch: (String) -> T,
    ): T = host?.withTerminalProfilePayload(binding, request, launch)
        ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "插件内核尚未安装")

    fun registerTerminalProfileProcess(
        binding: TerminalProfileBinding,
        surviveHostStop: Boolean = false,
        processKey: String? = null,
        revoke: () -> Unit,
    ): AutoCloseable? {
        val activeHost = host
        if (activeHost == null) {
            revoke()
            return null
        }
        return activeHost.registerTerminalProfileProcess(binding, surviveHostStop, processKey, revoke)
    }

    fun executionProcessStarter(id: String): ExecutionProcessStarter =
        host?.executionProcessStarter(id)
            ?: throw PluginException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "插件内核尚未安装")

    fun executeExecutionBackend(
        backendId: String,
        request: EtapExecutionBackendRequest,
        ownerId: String? = null,
        generation: Long? = null,
    ): EtapExecutionBackendResult = host?.executeExecutionBackend(backendId, request, ownerId, generation)
        ?: EtapExecutionBackendResult.Failure("BACKEND_UNAVAILABLE", "execution backend $backendId is unavailable")

    fun mcpExecutionEnvironmentOptions(): List<McpExecutionEnvironmentOption> =
        host?.mcpExecutionEnvironmentOptions().orEmpty()

    fun terminalProfileBindings(): List<TerminalProfileBinding> =
        host?.terminalProfileBindings().orEmpty()

    fun terminalProfileBinding(id: String): TerminalProfileBinding? =
        host?.terminalProfileBindings(id)

    fun <T> withActiveTerminalProfile(
        ownerId: String,
        profileId: String,
        action: (TerminalProfileBinding) -> T,
    ): T? = host?.withActiveTerminalProfile(ownerId, profileId, action)

    fun terminalProfiles(): List<TerminalProfileContribution> =
        terminalProfileBindings().map { it.profile }

    fun terminalProfile(id: String): TerminalProfileContribution? =
        terminalProfileBinding(id)?.profile

    fun providerAdapter(
        config: AgentModelClient.ModelConfig,
        source: PluginHost? = host,
    ): AgentProviderClient? {
        val pluginHost = source ?: return null
        if (config.providerSourceType != ProviderSourceTypes.CUSTOM) return null
        return io.github.mangi.eta.agent.model.provider.ProviderClientFactory
            .getClient(config, pluginHost)
            .takeIf { it.id.startsWith("plugin:") }
    }

    fun agentToolsWithOwner(source: PluginHost? = host): List<Pair<String, AgentToolContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.AGENT_TOOLS).orEmpty()

    /** Currently active workflow choices; descriptors are refreshed from the active Host. */
    fun activeAgentWorkflowDescriptors(source: PluginHost? = host): List<AgentWorkflowDescriptor> =
        source?.activeAgentWorkflowDescriptors().orEmpty()

    /** Production AgentLoop seam for external per-round workflow guidance. */
    internal fun agentWorkflowDecision(
        payloadJson: String,
        isCancelled: () -> Boolean = { false },
        workflowId: String? = null,
        source: PluginHost? = host,
    ): AgentWorkflowDecision? = source?.agentWorkflowDecision(payloadJson, isCancelled, workflowId)

    fun agentToolBindings(source: PluginHost? = host): List<AgentToolBinding> {
        val activeHost = source ?: return emptyList()
        val staticBindings = agentToolsWithOwner(activeHost).mapNotNull { (ownerId, contribution) ->
            val generation = activeHost.activationGeneration(ownerId) ?: return@mapNotNull null
            val modelName = if (contribution.trustedNative) contribution.name else pluginToolName(ownerId, contribution.name)
            AgentToolBinding(ownerId, generation, modelName, contribution)
        }
        if (activeHost.safeModeActive) return staticBindings
        val staticSidecarTargets = staticBindings.mapNotNull { binding ->
            val pluginId = binding.contribution.sidecarPluginId ?: return@mapNotNull null
            val toolName = binding.contribution.sidecarToolName ?: return@mapNotNull null
            Triple(binding.ownerId, pluginId, toolName)
        }.toHashSet()
        val usedModelNames = staticBindings.mapTo(HashSet()) { it.modelName }
        val usedLocalNames = staticBindings.mapTo(HashSet()) { it.contribution.name }
        val statuses = activeHost.status().associateBy { it.ownerId }
        val dynamicBindings = EtaSidecarManager.runtimeTools().mapNotNull { tool ->
            val status = statuses[tool.ownerId] ?: return@mapNotNull null
            if (!status.external || status.state != PluginHost.PluginState.ENABLED) return@mapNotNull null
            val generation = activeHost.activationGeneration(tool.ownerId) ?: return@mapNotNull null
            val grants = activeHost.grantedCapabilities(tool.ownerId)
            if (PluginCapability.AGENT_TOOLS !in grants || PluginCapability.SIDECAR_PLUGIN !in grants) return@mapNotNull null
            if (Triple(tool.ownerId, tool.pluginId, tool.name) in staticSidecarTargets) return@mapNotNull null
            val localName = sidecarDynamicLocalName(tool.pluginId, tool.name)
            if (!usedLocalNames.add(localName)) return@mapNotNull null
            val modelName = pluginToolName(tool.ownerId, localName)
            if (!usedModelNames.add(modelName)) return@mapNotNull null
            val parameters = runCatching { JSONObject(tool.parametersJson) }.getOrNull() ?: return@mapNotNull null
            val function = JSONObject()
                .put("name", modelName)
                .put("description", tool.description.ifBlank { "Sidecar plugin tool: ${tool.name}" }.take(2_000))
                .put("parameters", parameters)
            val schema = JSONObject().put("type", "function").put("function", function)
            val contribution = AgentToolContribution(
                name = localName,
                schema = schema,
                risk = PluginToolRisk.HIGH_RISK,
                requiredCapabilities = emptySet(),
                isolatedScript = EtapPackageLoader.buildSidecarToolScript(tool.pluginId, tool.name),
            )
            AgentToolBinding(
                ownerId = tool.ownerId,
                activationGeneration = generation,
                modelName = modelName,
                contribution = contribution,
                sidecarPluginId = tool.pluginId,
                sidecarToolName = tool.name,
            )
        }
        return staticBindings + dynamicBindings
    }

    private fun sidecarDynamicLocalName(pluginId: String, toolName: String): String {
        val pluginPart = pluginId.substringAfterLast('.').ifBlank { pluginId }
        val raw = "${pluginPart}_$toolName".lowercase()
            .replace(Regex("[^a-z0-9_]+"), "_")
            .trim('_')
        val prefixed = if (raw.firstOrNull()?.isLetter() == true) raw else "s_$raw"
        return prefixed.take(40).trim('_').ifBlank { "sidecar_tool" }
    }

    internal fun isCurrentAgentToolBinding(
        binding: AgentToolBinding,
        source: PluginHost? = host,
    ): Boolean {
        val activeHost = source ?: return false
        return synchronized(activeHost) {
            if (activeHost.safeModeActive) return false
            if (binding.isDynamicSidecarTool) {
                val pluginId = binding.sidecarPluginId ?: return false
                val toolName = binding.sidecarToolName ?: return false
                val status = activeHost.status().firstOrNull { it.ownerId == binding.ownerId } ?: return false
                if (!status.external || status.state != PluginHost.PluginState.ENABLED) return false
                if (activeHost.activationGeneration(binding.ownerId) != binding.activationGeneration) return false
                val grants = activeHost.grantedCapabilities(binding.ownerId)
                if (PluginCapability.AGENT_TOOLS !in grants || PluginCapability.SIDECAR_PLUGIN !in grants) return false
                return EtaSidecarManager.runtimeTools().any {
                    it.ownerId == binding.ownerId && it.pluginId == pluginId && it.name == toolName
                }
            }
            PluginCapability.AGENT_TOOLS in activeHost.grantedCapabilities(binding.ownerId) &&
                activeHost.isActiveContribution(
                    binding.ownerId,
                    binding.activationGeneration,
                    ExtensionPoints.AGENT_TOOLS,
                    binding.contribution,
                )
        }
    }

    fun agentToolSchema(binding: AgentToolBinding): JSONObject = JSONObject(binding.contribution.schema.toString()).apply {
        getJSONObject("function").put("name", binding.modelName)
    }

    fun pluginToolName(ownerId: String, localName: String): String {
        val ownerHash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(ownerId.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { "%02x".format(it) }
        return "plugin_${ownerHash}_$localName"
    }

    /** 模型工具目录追加项。schema 在启用时已校验，这里只拷贝，避免插件后续改到共享对象。 */
    fun agentToolSchemas(source: PluginHost? = host): JSONArray {
        val schemas = JSONArray()
        agentToolBindings(source)
            .filter { isAgentToolAuthorized(it, source) }
            .forEach { schemas.put(agentToolSchema(it)) }
        return schemas
    }

    internal fun isAgentToolAuthorized(
        binding: AgentToolBinding,
        source: PluginHost? = host,
    ): Boolean {
        val activeHost = source ?: return false
        if (!isCurrentAgentToolBinding(binding, activeHost)) return false
        val grants = activeHost.grantedCapabilities(binding.ownerId)
        return binding.contribution.requiredCapabilities.all { it in grants }
    }

    fun executeAgentTool(
        call: AgentModelClient.ToolCall,
        binding: AgentToolBinding,
        source: PluginHost? = host,
        isCancelled: () -> Boolean = { false },
        browserActionExecutor: ((String, String, String) -> String)? = null,
        fileOperationExecutor: ((String, String, () -> Unit) -> String)? = null,
    ): AgentModelClient.ToolResult? {
        val pluginHost = source ?: return null
        if (call.name != binding.modelName || !isAgentToolAuthorized(binding, pluginHost)) return null
        return try {
            val content = when {
                binding.contribution.browserAction != null -> requireNotNull(browserActionExecutor) {
                    "browser action broker is unavailable"
                }(binding.contribution.browserAction, call.argumentsJson, call.id)
                binding.contribution.fileOperation != null -> {
                    val checkActive = {
                        if (isCancelled()) throw AgentRunCancelledException()
                        if (!isAgentToolAuthorized(binding, pluginHost)) throw PluginException(
                            "PLUGIN_DISABLED",
                            "plugin ${binding.ownerId} is no longer authorized",
                        )
                    }
                    checkActive()
                    requireNotNull(fileOperationExecutor) {
                        "workspace file-operation broker is unavailable"
                    }(binding.contribution.fileOperation, call.argumentsJson, checkActive).also { checkActive() }
                }
                binding.contribution.isolatedScript != null -> pluginHost.executeIsolatedScript(
                    binding.ownerId,
                    binding.activationGeneration,
                    binding.contribution.isolatedScript,
                    call.argumentsJson,
                    isCancelled = isCancelled,
                )
                else -> PluginCrashGuard.run(binding.ownerId) {
                    requireNotNull(binding.contribution.handler)(call.argumentsJson)
                }
            }
            AgentModelClient.ToolResult(content = content)
        } catch (failure: Throwable) {
            if (failure is AgentRunCancelledException) throw failure
            if (failure is PluginException && failure.code in setOf(
                    "PLUGIN_DISABLED", "CAPABILITY_DENIED", "RUNTIME_UNAVAILABLE",
                    "SERVICE_DIED", "SERVICE_UNAVAILABLE",
                )) {
                return AgentModelClient.ToolResult(
                    content = JSONObject().put("ok", false).put("code", failure.code).toString(),
                )
            }
            // 模型调用工具时的脚本异常/参数错误属于单次调用失败，不是插件宿主崩溃：
            // 只把错误结果交还给模型，绝不能因此累加 crashCount 并自动停用插件。
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", false)
                    .put("code", "PLUGIN_TOOL_FAILED")
                    .put("message", "插件工具 ${call.name} 本次执行失败（插件仍保持启用）：${failure.message.orEmpty().take(240)}")
                    .toString(),
            )
        }
    }

    /** 旧式插件参考块：没有声明 section 的 promptSegment，会进入 <plugin_prompt_reference>。 */
    fun promptSegments(roleplay: Boolean, source: PluginHost? = host): List<PromptSegment> =
        source?.activeExtensions(ExtensionPoints.PROMPT_SEGMENTS).orEmpty()
            .filter { it.section == null }
            .filter { if (roleplay) !it.realTasksOnly else !it.roleplayOnly }
            .sortedBy { it.priority }

    /**
     * DSH 风格命名系统段：保持插件激活顺序（同一段名后注册者遮蔽前者），
     * 由提示词组装器叠加到宿主内置段之上，并交由会话选中的预设做段级覆盖。
     */
    fun systemSectionBindings(
        roleplay: Boolean,
        source: PluginHost? = host,
    ): List<SystemPromptSectionBinding> {
        val activeSource = source ?: return emptyList()
        return synchronized(activeSource) {
            if (activeSource.safeModeActive) return@synchronized emptyList()
            activeSource.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).mapNotNull { (ownerId, segment) ->
                if (segment.section == null) return@mapNotNull null
                if (roleplay && segment.realTasksOnly || !roleplay && segment.roleplayOnly) return@mapNotNull null
                val generation = activeSource.activationGeneration(ownerId) ?: return@mapNotNull null
                if (!activeSource.isActiveContribution(ownerId, generation, ExtensionPoints.PROMPT_SEGMENTS, segment)) {
                    return@mapNotNull null
                }
                SystemPromptSectionBinding(ownerId, generation, segment)
            }
        }
    }

    fun systemSections(roleplay: Boolean, source: PluginHost? = host): List<PromptSegment> =
        systemSectionBindings(roleplay, source).map { it.segment }

    /** 插件技能以索引条目形式并入技能列表；正文不落盘，动态提供者按需执行脚本。 */
    fun skillEntries(source: PluginHost? = host): List<SkillIndexEntry> {
        val activeHost = source ?: return emptyList()
        val staticEntries = activeHost.activeExtensionsWithOwner(ExtensionPoints.SKILLS).mapNotNull { (ownerId, skill) ->
            val generation = activeHost.activationGeneration(ownerId) ?: return@mapNotNull null
            if (PluginCapability.SKILLS !in activeHost.grantedCapabilities(ownerId) ||
                !activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILLS, skill)
            ) return@mapNotNull null
            SkillIndexEntry(
                id = skill.id,
                name = skill.name,
                description = skill.description,
                rootPath = "",
                skillFilePath = "",
                hasScripts = false,
                hasReferences = false,
                hasAssets = false,
                hasEvals = false,
                enabled = true,
                source = "plugin:$ownerId",
                installed = true,
                pluginOwnerId = ownerId,
                pluginGeneration = generation,
            )
        }
        val dynamicEntries = activeHost.activeExtensionsWithOwner(ExtensionPoints.SKILL_PROVIDERS)
            .flatMap { (ownerId, provider) ->
                val generation = activeHost.activationGeneration(ownerId) ?: return@flatMap emptyList()
                if (PluginCapability.SKILLS !in activeHost.grantedCapabilities(ownerId) ||
                    !activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILL_PROVIDERS, provider)
                ) return@flatMap emptyList()
                val isCancelled = {
                    !activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILL_PROVIDERS, provider)
                }
                val output = runCatching {
                    activeHost.executeSkillProviderList(ownerId, generation, provider, isCancelled)
                }.onFailure { activeHost.recordCrash(ownerId, generation, it) }.getOrNull() ?: return@flatMap emptyList()
                val items = runCatching { EtaDynamicSkillProtocol.parseList(provider.id, output) }
                    .getOrElse { return@flatMap emptyList() }
                items.map { item ->
                    SkillIndexEntry(
                        id = item.id,
                        name = item.name,
                        description = item.description,
                        rootPath = "",
                        skillFilePath = "",
                        hasScripts = item.hasScripts,
                        hasReferences = item.hasReferences,
                        hasAssets = item.hasAssets,
                        hasEvals = item.hasEvals,
                        enabled = true,
                        source = "plugin:$ownerId",
                        installed = true,
                        pluginOwnerId = ownerId,
                        pluginGeneration = generation,
                        pluginProviderId = provider.id,
                    )
                }
            }
        return staticEntries + dynamicEntries + sidecarHostSkillEntries(activeHost)
    }

    /** 侧车插件通过宿主回调登记、已写回 Eta 技能索引的条目；内容读取走同一归属校验。 */
    private fun sidecarHostSkillEntries(host: PluginHost): List<SkillIndexEntry> =
        EtaSidecarHostRegistry.listSkills().mapNotNull { record ->
            val generation = host.activationGeneration(record.ownerId) ?: return@mapNotNull null
            if (PluginCapability.SIDECAR_PLUGIN !in host.grantedCapabilities(record.ownerId)) return@mapNotNull null
            SkillIndexEntry(
                id = record.skillId,
                name = record.name,
                description = record.description,
                rootPath = "",
                skillFilePath = "",
                hasScripts = false,
                hasReferences = record.references.isNotEmpty(),
                hasAssets = false,
                hasEvals = false,
                enabled = true,
                source = "plugin:${record.ownerId}",
                installed = true,
                pluginOwnerId = record.ownerId,
                pluginGeneration = generation,
                pluginProviderId = "sidecar:${record.pluginId}",
            )
        }

    fun pluginSkill(
        entry: SkillIndexEntry,
        triggerReason: String,
        source: PluginHost? = host,
    ): ResolvedSkillContext? {
        val ownerId = entry.pluginOwnerId ?: return null
        val generation = entry.pluginGeneration ?: return null
        if (entry.source != "plugin:$ownerId") return null
        val activeHost = source ?: return null
        if (activeHost.activationGeneration(ownerId) != generation) return null
        val providerId = entry.pluginProviderId
        if (providerId != null && providerId.startsWith("sidecar:")) {
            if (PluginCapability.SIDECAR_PLUGIN !in activeHost.grantedCapabilities(ownerId)) return null
            val pluginId = providerId.removePrefix("sidecar:")
            val record = EtaSidecarHostRegistry.readSkill(ownerId, pluginId, entry.id) ?: return null
            return ResolvedSkillContext(
                skillId = entry.id,
                frontmatter = mapOf(
                    "name" to record.name,
                    "description" to record.description,
                ),
                bodyMarkdown = record.body,
                loadedReferences = record.references,
                triggerReason = triggerReason,
            )
        }
        if (PluginCapability.SKILLS !in activeHost.grantedCapabilities(ownerId)) return null
        if (providerId != null) {
            val provider = activeHost.activeExtensionsWithOwner(ExtensionPoints.SKILL_PROVIDERS)
                .firstOrNull { (candidateOwner, contribution) ->
                    candidateOwner == ownerId && contribution.id == providerId &&
                        activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILL_PROVIDERS, contribution)
                }?.second ?: return null
            val isCancelled = {
                !activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILL_PROVIDERS, provider)
            }
            val output = runCatching {
                activeHost.executeSkillProviderRead(ownerId, generation, provider, entry.id, isCancelled)
            }.onFailure { activeHost.recordCrash(ownerId, generation, it) }.getOrNull() ?: return null
            val detail = EtaDynamicSkillProtocol.parseRead(output) ?: return null
            return ResolvedSkillContext(
                skillId = entry.id,
                frontmatter = mapOf(
                    "name" to (detail.name ?: entry.name),
                    "description" to (detail.description ?: entry.description),
                ),
                bodyMarkdown = detail.body,
                loadedReferences = detail.references,
                triggerReason = triggerReason,
            )
        }
        val skill = activeHost.activeExtensionsWithOwner(ExtensionPoints.SKILLS).firstOrNull { (candidateOwner, contribution) ->
            candidateOwner == ownerId && contribution.id == entry.id &&
                activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.SKILLS, contribution)
        }?.second ?: return null
        return ResolvedSkillContext(
            skillId = skill.id,
            frontmatter = mapOf("name" to skill.name, "description" to skill.description),
            bodyMarkdown = skill.instructions,
            triggerReason = triggerReason,
        )
    }

    /** Plugin MCP servers are ephemeral, retain owner/generation, and never inherit user credentials. */
    fun pluginMcpServers(source: PluginHost? = host): List<PluginMcpServerBinding> {
        val activeHost = source ?: return emptyList()
        return activeHost.activeExtensionsWithOwner(ExtensionPoints.MCP_SERVERS).mapNotNull { (ownerId, contribution) ->
            val generation = activeHost.activationGeneration(ownerId) ?: return@mapNotNull null
            if (PluginCapability.MCP !in activeHost.grantedCapabilities(ownerId) ||
                PluginCapability.NETWORK !in activeHost.grantedCapabilities(ownerId) ||
                !activeHost.isActiveContribution(ownerId, generation, ExtensionPoints.MCP_SERVERS, contribution)
            ) return@mapNotNull null
            val setting = runCatching {
                mcpJson.decodeFromString(McpServerSetting.serializer(), contribution.definitionJson.toString())
            }.getOrElse { failure ->
                AndroidAgentLogger.warn(
                    "plugin: $ownerId mcp server ${contribution.id} invalid (${failure.javaClass.simpleName})",
                )
                return@mapNotNull null
            }
            if (setting.transport != McpTransportKind.HTTP ||
                setting.authorizationType != io.github.mangi.eta.data.model.McpAuthorizationType.NONE ||
                setting.customHeaderNames.isNotEmpty() || setting.urlKeyParam.isNotBlank()
            ) {
                AndroidAgentLogger.warn("plugin: $ownerId mcp server ${contribution.id} requests unsupported transport or credentials")
                return@mapNotNull null
            }
            PluginMcpServerBinding(
                host = activeHost,
                ownerId = ownerId,
                activationGeneration = generation,
                contribution = contribution,
                setting = setting.copy(id = "plugin.$ownerId.${contribution.id}"),
            )
        }
    }

    fun isPluginMcpBindingActive(binding: PluginMcpServerBinding): Boolean {
        val activeHost = binding.host
        return PluginCapability.MCP in activeHost.grantedCapabilities(binding.ownerId) &&
            PluginCapability.NETWORK in activeHost.grantedCapabilities(binding.ownerId) &&
            activeHost.isActiveContribution(
                binding.ownerId,
                binding.activationGeneration,
                ExtensionPoints.MCP_SERVERS,
                binding.contribution,
            )
    }

    fun registerPluginMcpClient(binding: PluginMcpServerBinding, client: AutoCloseable): AutoCloseable? {
        val activeHost = binding.host
        if (!isPluginMcpBindingActive(binding)) {
            runCatching { client.close() }
            return null
        }
        return activeHost.registerOwnedResource(
            ownerId = binding.ownerId,
            generation = binding.activationGeneration,
            capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK),
            resource = client,
        )
    }

    fun uiPages(source: PluginHost? = host): List<UiPageContribution> =
        source?.activeExtensions(ExtensionPoints.UI_PAGES).orEmpty()

    /** 带归属插件 ID 的界面页，用于只打开某个插件自己的面板。 */
    fun uiPagesWithOwner(source: PluginHost? = host): List<Pair<String, UiPageContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.UI_PAGES).orEmpty()

    /** 当前启用插件提供的插件市场源，随插件启停自动出现或撤回。 */
    fun marketSourceContributions(source: PluginHost? = host): List<Pair<String, MarketSourceContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.MARKET_SOURCES).orEmpty()

    /** 当前启用插件贡献的 Agent 预设（带 ownerId 命名空间隔离）。 */
    fun agentPresetContributions(source: PluginHost? = host): List<Pair<String, AgentPresetContribution>> {
        val static = source?.activeExtensionsWithOwner(ExtensionPoints.AGENT_PRESETS).orEmpty()
        if (source == null) return static
        // DSH / Node 侧车插件运行时通过 ctx.agentPresets.register 提供的预设也强制进入同一个面板；
        // 只要求所属 ETAP 包处于启用且仍有 sidecar_plugin 授权，不要求它额外声明 UI 或 agent_presets。
        val dynamic = EtaSidecarManager.agentPresets().mapNotNull { preset ->
            if (!source.isSidecarPluginOwnerActive(preset.ownerId)) return@mapNotNull null
            preset.ownerId to preset.contribution
        }
        val merged = LinkedHashMap<Pair<String, String>, Pair<String, AgentPresetContribution>>()
        for ((ownerId, preset) in static + dynamic) {
            val key = ownerId to preset.id
            val previous = merged[key]
            if (previous == null || agentPresetRichness(preset) > agentPresetRichness(previous.second)) {
                merged[key] = ownerId to preset
            }
        }
        return merged.values.toList()
    }

    private fun agentPresetRichness(preset: AgentPresetContribution): Int =
        (if (preset.systemPrompt.isNotBlank()) 1000 else 0) +
            preset.promptOverrides.size * 100 +
            (if (preset.promptGuidance.isNotBlank()) 10 else 0)

    fun themeContributions(source: PluginHost? = host): List<Pair<String, EtapThemeContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.THEMES).orEmpty()

    fun startupAnimationContributions(source: PluginHost? = host): List<Pair<String, EtapStartupAnimationContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.STARTUP_ANIMATIONS).orEmpty()

    fun browserUiBindings(source: PluginHost? = host): List<BrowserUiBinding> {
        val pluginHost = source ?: return emptyList()
        return synchronized(pluginHost) {
            pluginHost.activeExtensionsWithOwner(ExtensionPoints.BROWSER_UI).mapNotNull { (ownerId, contribution) ->
                val generation = pluginHost.activationGeneration(ownerId) ?: return@mapNotNull null
                BrowserUiBinding(pluginHost, ownerId, generation, contribution)
            }
        }
    }

    fun isCurrentBrowserUiBinding(binding: BrowserUiBinding): Boolean = synchronized(binding.host) {
        !binding.host.safeModeActive &&
            PluginCapability.UI in binding.host.grantedCapabilities(binding.ownerId) &&
            binding.host.isActiveContribution(
                binding.ownerId,
                binding.activationGeneration,
                ExtensionPoints.BROWSER_UI,
                binding.contribution,
            )
    }

    fun settingsEntries(source: PluginHost? = host): List<SettingsEntryContribution> {
        val pluginHost = source ?: return emptyList()
        val pages = pluginHost.activeExtensions(ExtensionPoints.UI_PAGES).mapTo(mutableSetOf()) { it.id }
        val pageEntries = pluginHost.activeExtensionsWithOwner(ExtensionPoints.SETTINGS_ENTRIES)
            .filter { (_, entry) -> entry.id in pages }
            .map { it.second }
        return pageEntries
    }

    fun features(source: PluginHost? = host): List<FeatureContribution> =
        source?.activeExtensions(ExtensionPoints.FEATURES).orEmpty()

    /** 当前启用插件贡献的 Agent 模式页控制项（计划/目标/省 Token 等）。 */
    fun agentControlContributions(
        source: PluginHost? = host,
    ): List<Pair<String, AgentControlContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.AGENT_CONTROLS).orEmpty()

    /** 当前启用插件贡献的输入框加号菜单项，按分区由宿主渲染。 */
    fun composerMenuContributions(
        source: PluginHost? = host,
    ): List<Pair<String, ComposerMenuContribution>> =
        source?.activeExtensionsWithOwner(ExtensionPoints.COMPOSER_MENU).orEmpty()

    /** 执行功能入口；异常归因到插件并返回失败文案，界面永远拿到可展示的结果。 */
    fun runFeature(id: String, source: PluginHost? = host): FeatureOutcome? {
        val pluginHost = source ?: return null
        return pluginHost.withActiveFeature(id) { ownerId, generation, feature ->
            try {
                FeatureOutcome(true, PluginCrashGuard.run(ownerId) { feature.handler() })
            } catch (failure: Throwable) {
                pluginHost.recordCrash(ownerId, generation, failure)
                FeatureOutcome(false, "插件功能执行失败：${failure.message.orEmpty().take(200)}")
            }
        }
    }

    data class FeatureOutcome(val success: Boolean, val message: String)

    private val pluginJson = Json {
        encodeDefaults = true
    }

    private val mcpJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun isInstalled(): Boolean = host != null

    fun isSafeMode(): Boolean = host?.safeModeActive ?: false

    /**
     * 初始化内核并启动内置插件。只在主进程调用；重复调用返回 null。
     * 启动失败不能让 App 起不来：记录日志后保留默认实现。
     */
    fun install(
        context: Context,
        builtinComposition: PluginCompositionSpec? = null,
    ): PluginHost.StartupReport? = synchronized(this) {
        if (booted) return null
        val appContext = context.applicationContext
        EtaHostServiceInstaller.install(appContext)
        SidecarSettingsRepository.init(appContext)
        val stateStore = SharedPreferencesPluginStateStore(appContext)
        var selectedComposition = builtinComposition ?: runCatching {
            stateStore.builtinCompositionJson()?.let(PluginCompositionCodec::decode)
                ?.let(BuiltinPlugins::withNewDefaults)
        }.onFailure { failure ->
            AndroidAgentLogger.error("plugin kernel: persisted builtin composition rejected; using default composition", failure)
        }.getOrNull() ?: BuiltinPlugins.defaultComposition
        selectedComposition = runCatching {
            selectedComposition.also(PluginCompositionCodec::validate)
        }.getOrElse { failure ->
            if (builtinComposition != null) throw failure
            AndroidAgentLogger.error("plugin kernel: persisted builtin registration plan rejected; using default composition", failure)
            BuiltinPlugins.defaultComposition.also(PluginCompositionCodec::validate)
        }
        var pluginHostRef: PluginHost? = null
        fun runIsolatedPlugin(
            pluginId: String,
            generation: Long,
            script: String,
            argumentsJson: String,
            modules: Map<String, String>,
            isCancelled: () -> Boolean,
        ): String = IsolatedV8Runner.evaluate(
            appContext,
            pluginId,
            generation,
            script,
            argumentsJson,
            isCancelled = isCancelled,
            hostCallHandler = { method, payload ->
                val host = pluginHostRef ?: throw IllegalStateException("PLUGIN_HOST_UNAVAILABLE")
                host.handleIsolatedHostCall(pluginId, generation, method, payload, isCancelled = isCancelled)
            },
            modules = modules,
        )
        val pluginHost = PluginHost(
            store = stateStore,
            grantedCapabilities = setOf(
                PluginCapability.SERVICES,
                PluginCapability.SCHEDULER,
                PluginCapability.EVENT,
                PluginCapability.BACKGROUND_EVENTS,
                PluginCapability.EXECUTION_ENVIRONMENT,
                PluginCapability.TERMINAL,
                PluginCapability.MCP,
                PluginCapability.MODEL,
                PluginCapability.HOST_MODEL,
                PluginCapability.NETWORK,
                PluginCapability.AGENT_TOOLS,
                PluginCapability.AGENT_HOOKS,
                PluginCapability.AGENT_OBSERVER,
                PluginCapability.AGENT_WORKFLOW,
                PluginCapability.SKILLS,
                PluginCapability.PROMPT,
                PluginCapability.PROMPT_OVERRIDE,
                PluginCapability.AGENT_PRESETS,
                PluginCapability.AGENT_CONTROLS,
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
                PluginCapability.SIDECAR,
                PluginCapability.SIDECAR_PLUGIN,
            ),
            logger = { message -> AndroidAgentLogger.warn("plugin: $message") },
            builtInCapabilityGrants = BuiltinPlugins.trustedCapabilities,
            requireExplicitCapabilityGrants = true,
            pluginFilesDir = appContext.filesDir,
            secretStore = EncryptedEtapPluginSecretStore(appContext),
            isolatedScriptExecutor = { pluginId, generation, script, argumentsJson, isCancelled ->
                runIsolatedPlugin(pluginId, generation, script, argumentsJson, emptyMap(), isCancelled)
            },
            isolatedModuleScriptExecutor = { pluginId, generation, script, argumentsJson, modules, isCancelled ->
                runIsolatedPlugin(pluginId, generation, script, argumentsJson, modules, isCancelled)
            },
            pluginTaskSchedulerFactory = { ownerId, generation, grants, isCurrent ->
                PluginTaskSchedulerAccess(appContext, ownerId, generation, grants, isCurrent)
            },
            pluginBackgroundEventsFactory = { ownerId, generation, grants, isCurrent ->
                PluginBackgroundEventAccess(ownerId, generation, grants, isCurrent)
            },
            ttsContributionFactory = { id, ownerId, generation, script ->
                EtapTtsScriptProviderFactory.contribution(
                    id = id,
                    ownerId = ownerId,
                    generation = generation,
                    script = script,
                    executor = EtapTtsScriptProviderFactory.isolatedExecutor(appContext),
                )
            },
            networkRequestBroker = { payload, isCancelled, audioResolver ->
                io.github.mangi.eta.agent.multimodal.MultimodalHttpBroker.request(
                    payloadJson = payload,
                    isCancelled = isCancelled,
                    audioResolver = audioResolver,
                )
            },
            webSearchContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.web.EtapWebSearchProviderFactory.contribution(
                    id = id,
                    name = name,
                    ownerId = ownerId,
                    script = script,
                    execute = { scriptBody, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("WEB_SEARCH_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapWebSearchProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            webFetchContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.web.EtapWebFetchProviderFactory.contribution(
                    id = id,
                    name = name,
                    ownerId = ownerId,
                    script = script,
                    execute = { scriptBody, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("WEB_FETCH_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapWebFetchProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            asrContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.voice.asr.EtapAsrProviderFactory.contribution(
                    id = id,
                    name = name,
                    script = script,
                    execute = { scriptBody, argumentsJson, audio, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("ASR_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapAsrProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            audio = audio,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            knowledgeContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.knowledge.EtapKnowledgeParserFactory.contribution(
                    id = id,
                    name = name,
                    script = script,
                    execute = { scriptBody, argumentsJson, document, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("KNOWLEDGE_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapKnowledgeParserScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            document = document,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            memoryContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.memory.EtapMemoryProviderFactory.contribution(
                    id = id,
                    name = name,
                    script = script,
                    execute = { scriptBody, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("MEMORY_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapMemoryProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            connectorCatalogContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.mcp.EtapConnectorCatalogProviderFactory.contribution(
                    id = id,
                    name = name,
                    script = script,
                    execute = { scriptBody, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("CONNECTOR_CATALOG_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapConnectorCatalogProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            compactionContributionFactory = { id, name, ownerId, script, generation ->
                io.github.mangi.eta.agent.model.EtapCompactionProviderFactory.contribution(
                    id = id,
                    name = name,
                    script = script,
                    execute = { scriptBody, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("COMPACTION_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapCompactionProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = scriptBody,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            multimodalProviderContributionFactory = { ownerId, generation, definition ->
                io.github.mangi.eta.agent.multimodal.EtapMultimodalProviderFactory.contributions(
                    ownerId = ownerId,
                    definition = definition,
                    context = appContext,
                    execute = { script, argumentsJson, cancelled ->
                        val host = pluginHostRef
                            ?: throw PluginException("MULTIMODAL_PROVIDER_UNAVAILABLE", "插件宿主尚未就绪")
                        host.executeEtapMultimodalProviderScript(
                            ownerId = ownerId,
                            generation = generation,
                            script = script,
                            argumentsJson = argumentsJson,
                            isCancelled = cancelled,
                        )
                    },
                )
            },
            executionBackendExecutorFactory = ::executionBackendExecutor,
            runtimeResolutionContextProvider = {
                PluginRuntimeResolutionContext(
                    platform = "android",
                    architecture = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown",
                    available = EtaKernel.pluginHost()?.runtimeAvailability().orEmpty(),
                    etaRuntimes = runCatching {
                        val distribution = LinuxEnvironmentSettingsRepository.current(appContext)
                        val installer = RuntimeInstaller(appContext, distribution)
                        runtimeAvailability(installer)
                    }.getOrDefault(emptyList()),
                    etaRuntimesByProfile = runCatching {
                        EtaKernel.pluginHost()?.runtimeProfileBindings().orEmpty().associate { binding ->
                            val backend = binding.rootfsBackendOrNull() ?: return@associate binding.profile.id to emptyList()
                            val rootfs = when {
                                binding.terminalEnvironmentOrNull() != TerminalEnvironment.CUSTOM_LINUX ->
                                    LinuxEnvironmentPaths.rootfsDir(appContext, LinuxEnvironmentSettingsRepository.current(appContext))
                                else -> TerminalPrivateStorage.pluginRootfs(
                                    appContext.filesDir,
                                    binding.ownerId,
                                    binding.profile.id,
                                    backend,
                                )
                            }
                            binding.profile.id to if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) {
                                emptyList()
                            } else {
                                runtimeAvailability(RuntimeInstaller(appContext, rootfs))
                            }
                        }
                    }.getOrDefault(emptyMap()),
                )
            },
            onSidecarPluginsChanged = { SidecarSettingsRepository.schedulePluginRefresh() },
        )
        pluginHostRef = pluginHost
        val repository = EtapPackageRepository(File(appContext.filesDir, "plugins/etap"))
        etapRepository = repository
        try {
            BuiltinPlugins.registerAll(pluginHost, appContext, selectedComposition)
        } catch (failure: IllegalArgumentException) {
            AndroidAgentLogger.error("plugin kernel: builtin composition rejected; retrying default composition", failure)
            try {
                BuiltinPlugins.registerAll(pluginHost, appContext, BuiltinPlugins.defaultComposition)
            } catch (fallbackFailure: IllegalArgumentException) {
                AndroidAgentLogger.error("plugin kernel: default builtin composition rejected", fallbackFailure)
                return null
            }
        }
        val interruptedReplacements = try {
            repository.recoverInterruptedReplacements(pluginHost::rejectInterruptedReplacement)
        } catch (failure: Throwable) {
            AndroidAgentLogger.error("plugin: replacement recovery failed; refusing ETAP startup", failure)
            return null
        }
        interruptedReplacements.forEach { id ->
            AndroidAgentLogger.warn("plugin: $id replacement was interrupted and will not be registered this startup")
        }
        val installedFiles = runCatching { repository.installedPackages() }
            .onFailure { AndroidAgentLogger.warn("plugin: cannot scan installed packages: ${it.message}") }
            .getOrDefault(emptyList())
        val loadedPackages = mutableListOf<EtapRegistrationCandidate>()
        installedFiles.forEach { file ->
            if (file.nameWithoutExtension in interruptedReplacements) return@forEach
            // Fail closed on the app-private content pin before any package is loaded or
            // registered: missing or mismatched bytes must never inherit the previous grants.
            val verified = runCatching { repository.verifyContent(file) }
                .onFailure { failure ->
                    AndroidAgentLogger.warn("plugin: ${file.name} content pin check failed: ${failure.message}")
                }
                .getOrDefault(false)
            if (!verified) {
                try {
                    repository.quarantine(file, beforeMove = pluginHost::rejectQuarantinedPackage)
                } catch (failure: Throwable) {
                    AndroidAgentLogger.error("plugin: ${file.name} rejected but state cleanup failed; refusing ETAP startup", failure)
                    return null
                }
                AndroidAgentLogger.warn("plugin: ${file.name} rejected: content hash pin is missing or mismatched")
                return@forEach
            }
            runCatching { EtapPackageLoader.load(file) }
                .onSuccess { definition ->
                    loadedPackages += EtapRegistrationCandidate(
                        definition,
                        PluginInstanceIdentity(file.nameWithoutExtension, definition.manifest.id),
                    )
                }
                .onFailure { failure -> AndroidAgentLogger.warn("plugin: ${file.name} rejected: ${failure.message}") }
        }
        if (loadedPackages.isNotEmpty()) {
            runCatching { pluginHost.registerInstalledInstances(loadedPackages) }
                .onFailure { failure ->
                    AndroidAgentLogger.warn("plugin: installed ETAP composition rejected; retrying independently: ${failure.message}")
                    var pending = loadedPackages
                    while (pending.isNotEmpty()) {
                        val registeredOwners = pluginHost.status().map { it.ownerId }.toSet()
                        val nextPending = mutableListOf<EtapRegistrationCandidate>()
                        var registeredAny = false
                        pending.forEach { candidate ->
                            if (candidate.identity.ownerId in registeredOwners) return@forEach
                            val packageFailure = runCatching {
                                pluginHost.registerInstalledInstances(listOf(candidate))
                            }.exceptionOrNull()
                            if (packageFailure == null) {
                                registeredAny = true
                            } else {
                                if (!isDeferredEtapDependencyFailure(packageFailure)) {
                                    AndroidAgentLogger.warn(
                                        "plugin: ${candidate.identity.ownerId} not registered: ${packageFailure.message}",
                                    )
                                }
                                nextPending += candidate
                            }
                        }
                        if (!registeredAny) {
                            nextPending.forEach { candidate ->
                                AndroidAgentLogger.warn(
                                    "plugin: ${candidate.identity.ownerId} remains unavailable: dependency composition did not resolve",
                                )
                            }
                            break
                        }
                        pending = nextPending
                    }
                }
        }
        // 一次性升级迁移：旧市场流程“只安装未启用”导致已装好的 Agent 预设插件一直不显示，
        // 这里把携带 agentPresets 载荷的外部包自动恢复启用；只跑一次，不覆盖之后用户手动停用。
        val presetMigrationPrefs = appContext.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE)
        if (!stateStore.safeMode() && !presetMigrationPrefs.getBoolean("agent_preset_force_enable_r26", false)) {
            val forced = runCatching { pluginHost.forceEnablePresetBearingPackagesOnce() }
                .onFailure { failure -> AndroidAgentLogger.warn("plugin: preset auto-enable migration failed: ${failure.message}") }
                .getOrDefault(emptyList())
            if (forced.isNotEmpty()) {
                AndroidAgentLogger.info("plugin: auto-enabled preset packages on upgrade: ${forced.joinToString()}")
            }
            presetMigrationPrefs.edit().putBoolean("agent_preset_force_enable_r26", true).apply()
        }
        val report = try {
            pluginHost.startAll()
        } catch (failure: Throwable) {
            AndroidAgentLogger.error("plugin kernel: startAll failed", failure)
            return null
        }
        host = pluginHost
        applicationContext = appContext
        booted = true
        installCrashHandler(pluginHost)
        report.failed.forEach { (id, code) ->
            AndroidAgentLogger.warn("plugin kernel: $id not started ($code)")
        }
        report
    }

    private fun runtimeAvailability(installer: RuntimeInstaller): List<PluginRuntimeAvailability> =
        listOf("node", "python", "jdk").flatMap { familyId ->
            val runtime = installer.verifiedAvailability(familyId) ?: return@flatMap emptyList()
            val id = if (runtime.family == "jdk") "java" else runtime.family
            runtime.commands.map { command ->
                PluginRuntimeAvailability(
                    id,
                    runtime.version,
                    command,
                    platform = "linux",
                    architecture = "aarch64",
                )
            }
        }

    fun shutdown() {
        synchronized(this) {
            host?.stopAll()
            host = null
            etapRepository = null
            applicationContext = null
            booted = false
        }
    }

    /** 切换安全模式：打开时立即停用全部插件，下次启动也不再加载。 */
    fun setSafeMode(enabled: Boolean): Boolean {
        val pluginHost = host ?: return false
        pluginHost.setSafeMode(enabled)
        return true
    }

    private fun installCrashHandler(pluginHost: PluginHost) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { io.github.mangi.eta.core.CrashJournal.recordFatal(thread, error) }
            runCatching {
                io.github.mangi.eta.core.DiagnosticFileLog.append("FATAL uncaught on ${thread.name}", error, "E")
            }
            // 插件在自己创建的线程里崩溃时，回调的 catch 拦不住；只看线程归属就能把责任落回插件。
            PluginCrashGuard.current()?.let { pluginId ->
                runCatching { pluginHost.recordCrash(pluginId, error) }
            }
            previous?.uncaughtException(thread, error)
        }
    }
}
