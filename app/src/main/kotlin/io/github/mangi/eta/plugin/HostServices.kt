package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.legacyProviderMessagesToTyped
import android.content.Context
import io.github.mangi.eta.agent.skill.SkillRuntime
import io.github.mangi.eta.agent.terminal.shellQuote

import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.provider.ProviderClientFactory
import io.github.mangi.eta.agent.model.provider.ProviderRequest
import io.github.mangi.eta.agent.model.provider.ProviderRequestPurpose
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.kernel.EtaHostInfo
import io.github.mangi.eta.kernel.EtaHostModelException
import io.github.mangi.eta.kernel.EtaHostModelResponse
import io.github.mangi.eta.kernel.EtaHostModelService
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
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.json.JSONArray
import org.json.JSONObject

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

/**
 * 用宿主当前配置的模型执行一次性文本补全。
 *
 * 插件看不到 API Key，也不能改 baseUrl；只负责提交提示词/消息。超时在调用线程上等待，
 * 超时会取消底层 HTTP 连接，避免插件脚本长时间占住隔离执行槽位。
 */
internal class AndroidHostModelService : EtaHostModelService {
    override fun complete(ownerId: String, requestJson: String): EtaHostModelResponse {
        val payload = runCatching { JSONObject(requestJson) }.getOrElse {
            throw EtaHostModelException("MODEL_REQUEST_INVALID", "host model payload must be a JSON object")
        }
        val systemParts = ArrayList<String>()
        payload.optString("systemPrompt").trim().takeIf { it.isNotEmpty() }?.let { systemParts.add(it) }
        val messages = JSONArray()
        var totalChars = systemParts.sumOf { it.length }
        val rawMessages = payload.optJSONArray("messages")
        if (rawMessages != null) {
            if (rawMessages.length() > MAX_MESSAGES) {
                throw EtaHostModelException("MODEL_REQUEST_INVALID", "messages exceeds $MAX_MESSAGES entries")
            }
            for (index in 0 until rawMessages.length()) {
                val item = rawMessages.optJSONObject(index)
                    ?: throw EtaHostModelException("MODEL_REQUEST_INVALID", "messages[$index] must be an object")
                val role = item.optString("role").trim().lowercase()
                val content = item.optString("content")
                if (role !in setOf("system", "user", "assistant")) {
                    throw EtaHostModelException("MODEL_REQUEST_INVALID", "unsupported message role: $role")
                }
                if (content.isBlank()) continue
                totalChars += content.length
                if (totalChars > MAX_TOTAL_CHARS) {
                    throw EtaHostModelException("MODEL_REQUEST_TOO_LARGE", "model request exceeds $MAX_TOTAL_CHARS characters")
                }
                if (role == "system") {
                    systemParts.add(content)
                } else {
                    messages.put(JSONObject().put("role", role).put("content", content))
                }
            }
        } else {
            val prompt = payload.optString("prompt")
            if (prompt.isBlank()) {
                throw EtaHostModelException("MODEL_REQUEST_INVALID", "prompt or messages is required")
            }
            if (systemParts.sumOf { it.length } + prompt.length > MAX_TOTAL_CHARS) {
                throw EtaHostModelException("MODEL_REQUEST_TOO_LARGE", "model request exceeds $MAX_TOTAL_CHARS characters")
            }
            messages.put(JSONObject().put("role", "user").put("content", prompt))
        }
        if (messages.length() == 0) {
            throw EtaHostModelException("MODEL_REQUEST_INVALID", "at least one user or assistant message is required")
        }
        val timeoutMs = parseBoundedLong(payload, "timeoutMs", MIN_TIMEOUT_MS, MAX_TIMEOUT_MS, DEFAULT_TIMEOUT_MS)
        val requestedMaxTokens = if (payload.has("maxOutputTokens") && !payload.isNull("maxOutputTokens")) {
            parseBoundedLong(payload, "maxOutputTokens", 1L, MAX_OUTPUT_TOKENS.toLong(), -1L).toInt()
        } else null
        val baseConfig = runCatching { AgentModelClient.loadConfig() }.getOrElse { failure ->
            throw EtaHostModelException("MODEL_NOT_CONFIGURED", "无法读取当前模型配置：${failure.message.orEmpty().take(160)}")
        }
        if (baseConfig.baseUrl.isBlank() || baseConfig.model.isBlank()) {
            throw EtaHostModelException("MODEL_NOT_CONFIGURED", "当前没有可用的大模型配置")
        }
        val systemText = systemParts.joinToString("\n\n").ifBlank { DEFAULT_SYSTEM_PROMPT }
        val config = baseConfig.copy(
            systemPrompt = systemText,
            maxOutputTokens = requestedMaxTokens ?: baseConfig.maxOutputTokens,
            hostedWebSearchEnabled = false,
            extraBodyJson = "",
            customBody = emptyList(),
        )
        val controller = AgentRunController()
        val provider = ProviderClientFactory.getClient(config, null)
        val task = FutureTask<EtaHostModelResponse> {
            val response = provider.complete(
                ProviderRequest(
                    config = config,
                    messages = legacyProviderMessagesToTyped(messages),
                    tools = emptyList(),
                    purpose = ProviderRequestPurpose.EVOLUTION,
                ),
                controller,
            )
            val assistant = response.assistantMessage
            val content = assistant.textContent
            EtaHostModelResponse(
                content = content,
                model = config.model,
                providerName = config.providerName.ifBlank { config.providerId },
                finishReason = assistant.rawStopReason.ifBlank { assistant.stopReason.name },
            )
        }
        val thread = Thread(task, "eta-host-model-$ownerId").apply {
            isDaemon = true
            start()
        }
        try {
            return task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            controller.cancel()
            task.cancel(true)
            thread.interrupt()
            throw EtaHostModelException("MODEL_TIMEOUT", "模型请求超过 ${timeoutMs}ms 未返回")
        } catch (interrupted: InterruptedException) {
            controller.cancel()
            task.cancel(true)
            thread.interrupt()
            Thread.currentThread().interrupt()
            throw EtaHostModelException("MODEL_CANCELLED", "模型请求已取消")
        } catch (failed: ExecutionException) {
            val cause = failed.cause ?: failed
            if (cause is EtaHostModelException) throw cause
            throw EtaHostModelException(
                "MODEL_REQUEST_FAILED",
                "模型请求失败：${cause.message.orEmpty().take(220).ifBlank { cause.javaClass.simpleName }}",
            )
        }
    }

    private fun parseBoundedLong(
        payload: JSONObject,
        key: String,
        min: Long,
        max: Long,
        default: Long,
    ): Long {
        if (!payload.has(key) || payload.isNull(key)) return default
        val raw = payload.opt(key)
        if (raw !is Number) {
            throw EtaHostModelException("MODEL_REQUEST_INVALID", "$key must be a number")
        }
        val value = raw.toDouble()
        if (value.isNaN() || value != value.toLong().toDouble() || value < min || value > max) {
            throw EtaHostModelException("MODEL_REQUEST_INVALID", "$key must be between $min and $max")
        }
        return value.toLong()
    }

    private companion object {
        const val MAX_MESSAGES = 64
        const val MAX_TOTAL_CHARS = 600_000
        const val MAX_OUTPUT_TOKENS = 32_768
        const val MIN_TIMEOUT_MS = 5_000L
        const val MAX_TIMEOUT_MS = 180_000L
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val DEFAULT_SYSTEM_PROMPT = "You are a helpful assistant. Follow the user's instructions and answer concisely."
    }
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
        if (!services.isRegistered(EtaHostServiceKeys.LLM)) {
            services.provide(EtaHostServiceKeys.LLM, AndroidHostModelService())
        }
    }
}