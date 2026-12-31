package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.terminal.shellQuote

import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaHostInfo
import io.github.mangi.eta.kernel.EtaHostInfoService
import io.github.mangi.eta.kernel.EtaHostServiceKeys
import io.github.mangi.eta.kernel.EtaPluginSettingsCatalog
import io.github.mangi.eta.kernel.EtaPluginServiceBus
import io.github.mangi.eta.kernel.EtaPluginServiceDescriptor
import io.github.mangi.eta.kernel.EtaScopedStorageService
import io.github.mangi.eta.kernel.EtaSkillCatalog
import io.github.mangi.eta.kernel.EtaSkillContent
import io.github.mangi.eta.kernel.EtaSkillSummary
import io.github.mangi.eta.kernel.EtaSidecarCatalog
import io.github.mangi.eta.kernel.EtaSidecarDescriptor
import io.github.mangi.eta.kernel.EtaSidecarException
import io.github.mangi.eta.kernel.EtaSidecarHealth
import io.github.mangi.eta.kernel.EtaSidecarManager
import io.github.mangi.eta.plugin.builtin.NativeFeatures
import io.github.mangi.eta.plugin.builtin.NativeSkillsFeature
import java.io.File

internal class AndroidHostInfoService(context: Context) : EtaHostInfoService {
    private val appContext = context.applicationContext

    override fun info(): EtaHostInfo {
        val packageInfo = appContext.packageManager.getPackageInfo(appContext.packageName, 0)
        return EtaHostInfo(
            applicationId = appContext.packageName,
            versionName = packageInfo.versionName.orEmpty(),
            versionCode = packageInfo.longVersionCode,
        )
    }
}

/** 把磁盘 Skills 暴露为只读宿主服务；不向插件泄露技能目录路径。 */
internal class AndroidSkillCatalog(context: Context) : EtaSkillCatalog {
    private val appContext = context.applicationContext

    override fun list(): List<EtaSkillSummary> = runCatching {
        if (!NativeFeatures.isEnabled(NativeSkillsFeature::class.java)) return@runCatching emptyList()
        SkillRuntime.createIndexService(appContext).listInstalledSkills().map { entry ->
            EtaSkillSummary(
                id = entry.id,
                name = entry.name,
                description = entry.description,
            )
        }
    }.getOrDefault(emptyList())

    override fun read(id: String): EtaSkillContent? = runCatching {
        if (!NativeFeatures.isEnabled(NativeSkillsFeature::class.java)) return@runCatching null
        val entry = SkillRuntime.createIndexService(appContext).findInstalledSkill(id) ?: return@runCatching null
        val loaded = SkillRuntime.createLoader(appContext).load(entry, "host:plugin") ?: return@runCatching null
        EtaSkillContent(
            id = entry.id,
            name = entry.name,
            bodyMarkdown = loaded.bodyMarkdown,
            references = loaded.loadedReferences,
        )
    }.getOrNull()
}

/** 把插件自身非敏感设置暴露给宿主 RPC；设置仍由 PluginHost 统一校验和保存。 */
internal class AndroidPluginSettingsCatalog : EtaPluginSettingsCatalog {
    override fun read(ownerId: String): Map<String, String>? {
        val host = EtaKernel.pluginHost() ?: return null
        val settings = runCatching { host.etapSettings(ownerId) }.getOrNull() ?: return null
        return settings.keys().asSequence().associateWith { key -> settings.optString(key) }
    }
}

/** 暴露已装配的辅内核，并作为插件访问侧车的受控入口；不泄露 endpoint 与 token。 */
internal class AndroidSidecarCatalog(private val context: Context) : EtaSidecarCatalog {
    override fun list(): List<EtaSidecarDescriptor> = EtaCoreKernel.sidecars.list().map { kernel ->
        EtaSidecarDescriptor(kernel.id, kernel.displayName, kernel.kind)
    }

    override fun health(ownerId: String): EtaSidecarHealth {
        requireSidecarGrant(ownerId)
        return EtaSidecarManager.health()
    }

    override fun call(ownerId: String, method: String, paramsJson: String): String {
        requireSidecarGrant(ownerId)
        return EtaSidecarManager.call(ownerId, method, paramsJson)
    }

    override fun executeRuntime(ownerId: String, runtime: String, script: String, argsJson: String, timeoutMs: Long): String {
        requireSidecarGrant(ownerId)
        val host = EtaKernel.pluginHost()
            ?: throw EtaSidecarException("SIDECAR_UNAVAILABLE", "plugin host is not ready")
        if (PluginCapability.SIDECAR_PLUGIN !in host.grantedCapabilities(ownerId)) {
            throw EtaSidecarException("CAPABILITY_DENIED", "plugin $ownerId is not granted ${PluginCapability.SIDECAR_PLUGIN}")
        }
        val executable = when (runtime) {
            "python", "python3" -> "python3"
            "node", "nodejs" -> "node"
            else -> throw EtaSidecarException("RUNTIME_UNSUPPORTED", "unsupported runtime: $runtime")
        }
        if (script.isBlank() || script.length > 64 * 1024) {
            throw EtaSidecarException("RUNTIME_SCRIPT_INVALID", "runtime script is blank or too large")
        }
        val env = mapOf("ETA_ARGS" to argsJson.take(64 * 1024))
        val command = "$executable -c ${shellQuote(script)}"
        val result = AndroidSidecarHostCatalog(context).executeLinuxShell(command, timeoutMs.coerceIn(1000L, 120000L), env, null)
            ?: throw EtaSidecarException("RUNTIME_UNAVAILABLE", "Linux 环境尚未安装或未就绪")
        return result.toString()
    }

    override fun invokePluginTool(ownerId: String, pluginId: String, tool: String, argsJson: String): String {
        val host = EtaKernel.pluginHost()
            ?: throw EtaSidecarException("SIDECAR_UNAVAILABLE", "plugin host is not ready")
        if (host.activationGeneration(ownerId) == null) {
            throw EtaSidecarException("PLUGIN_DISABLED", "plugin $ownerId is not active")
        }
        val grants = host.grantedCapabilities(ownerId)
        if (PluginCapability.SIDECAR_PLUGIN !in grants || PluginCapability.AGENT_TOOLS !in grants) {
            throw EtaSidecarException(
                "CAPABILITY_DENIED",
                "plugin $ownerId needs ${PluginCapability.SIDECAR_PLUGIN} and ${PluginCapability.AGENT_TOOLS}",
            )
        }
        val args = runCatching { org.json.JSONObject(argsJson) }.getOrElse {
            throw EtaSidecarException("SIDECAR_PARAMS_INVALID", "args must be a JSON object")
        }
        val params = org.json.JSONObject()
            .put("plugin", pluginId)
            .put("tool", tool)
            .put("args", args)
        return EtaSidecarManager.call(ownerId, "plugins.invokeTool", params.toString())
    }

    private fun requireSidecarGrant(ownerId: String) {
        val host = EtaKernel.pluginHost()
            ?: throw EtaSidecarException("SIDECAR_UNAVAILABLE", "plugin host is not ready")
        if (host.activationGeneration(ownerId) == null) {
            throw EtaSidecarException("PLUGIN_DISABLED", "plugin $ownerId is not active")
        }
        if (PluginCapability.SIDECAR !in host.grantedCapabilities(ownerId)) {
            throw EtaSidecarException("CAPABILITY_DENIED", "plugin $ownerId is not granted the sidecar capability")
        }
    }
}

/** 主内核宿主服务的首次装配；每个进程只注册一次。 */
/** 把 [PluginHost] 的外部插件服务表包装成宿主服务总线。 */
internal class AndroidPluginServiceBus : EtaPluginServiceBus {
    override fun list(requesterOwnerId: String): List<EtaPluginServiceDescriptor> =
        EtaKernel.pluginHost()?.listExternalPluginServices(requesterOwnerId).orEmpty()

    override fun call(requesterOwnerId: String, serviceId: String, method: String, argumentsJson: String): String {
        val host = EtaKernel.pluginHost()
            ?: throw PluginException("KERNEL_UNAVAILABLE", "plugin host is not initialized")
        return host.callExternalPluginService(requesterOwnerId, serviceId, method, argumentsJson)
    }
}

internal object EtaHostServiceInstaller {
    fun install(context: Context) {
        val services = EtaCoreKernel.services
        if (!services.isRegistered(EtaHostServiceKeys.HOST_INFO)) {
            services.provide(EtaHostServiceKeys.HOST_INFO, AndroidHostInfoService(context))
        }
        if (!services.isRegistered(EtaHostServiceKeys.SKILLS)) {
            services.provide(EtaHostServiceKeys.SKILLS, AndroidSkillCatalog(context))
        }
        if (!services.isRegistered(EtaHostServiceKeys.STORAGE)) {
            services.provide(
                EtaHostServiceKeys.STORAGE,
                EtaScopedStorageService(File(context.applicationContext.filesDir, "plugin-host-storage")),
            )
        }
        if (!services.isRegistered(EtaHostServiceKeys.EVENTS)) {
            services.provide(EtaHostServiceKeys.EVENTS, EtaCoreKernel.events)
        }
        if (!services.isRegistered(EtaHostServiceKeys.SETTINGS)) {
            services.provide(EtaHostServiceKeys.SETTINGS, AndroidPluginSettingsCatalog())
        }
        if (!services.isRegistered(EtaHostServiceKeys.SIDECARS)) {
            services.provide(EtaHostServiceKeys.SIDECARS, AndroidSidecarCatalog(context.applicationContext))
        }
        if (!services.isRegistered(EtaHostServiceKeys.PLUGIN_SERVICES)) {
            services.provide(EtaHostServiceKeys.PLUGIN_SERVICES, AndroidPluginServiceBus())
        }
    }
}