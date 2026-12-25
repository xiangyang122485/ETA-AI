package io.github.mangi.eta.agent.multimodal

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.AudioGenBackend
import io.github.mangi.eta.data.model.ImageGenBackend
import io.github.mangi.eta.data.model.VideoGenBackend
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MultimodalProviderCancellation
import io.github.mangi.eta.plugin.MultimodalProviderContribution
import io.github.mangi.eta.plugin.MultimodalProviderException
import io.github.mangi.eta.plugin.MultimodalProviderKind
import io.github.mangi.eta.plugin.MultimodalProviderRequest
import io.github.mangi.eta.plugin.MultimodalProviderResult
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.builtin.CoreMultimodalProvidersPlugin

internal data class MultimodalProviderOption(
    val key: String,
    val kind: MultimodalProviderKind,
    val label: String,
    val summary: String,
    val ownerId: String?,
    val plugin: Boolean,
)

internal object MultimodalProviderKeys {
    fun builtin(kind: MultimodalProviderKind, backendWire: String): String =
        "builtin.${kind.wire}.$backendWire"

    fun plugin(ownerId: String, contributionId: String, kind: MultimodalProviderKind): String =
        "plugin:$ownerId:$contributionId:${kind.wire}"

    fun isPlugin(key: String): Boolean = key.startsWith("plugin:")

    fun parsePlugin(key: String): Triple<String, String, MultimodalProviderKind>? {
        val parts = key.split(":")
        if (parts.size != 4 || parts[0] != "plugin") return null
        val ownerId = parts[1].takeIf { it.isNotBlank() } ?: return null
        val contributionId = parts[2].takeIf { it.isNotBlank() } ?: return null
        val kind = MultimodalProviderKind.fromWire(parts[3]) ?: return null
        return Triple(ownerId, contributionId, kind)
    }

    fun parseBuiltin(key: String, expected: MultimodalProviderKind): String? {
        val prefix = "builtin.${expected.wire}."
        return key.removePrefix(prefix).takeIf { key.startsWith(prefix) && it.isNotBlank() && !it.contains(':') }
    }

    fun builtinImage(backend: ImageGenBackend): String = builtin(MultimodalProviderKind.IMAGE, backend.wireValue)

    fun builtinVideo(backend: VideoGenBackend): String = builtin(MultimodalProviderKind.VIDEO, backend.wireValue)

    fun builtinAudio(backend: AudioGenBackend): String = builtin(MultimodalProviderKind.AUDIO, backend.wireValue)
}

/**
 * 统一多模态服务商注册表与调用入口。
 *
 * 内置服务商来自 `core.multimodal_providers` 内置插件，第三方服务商来自 ETAP 的
 * `multimodalProviders` 声明；两者都进入 [ExtensionPoints.MULTIMODAL_PROVIDERS]，
 * 调用方只持有 provider 键。
 */
internal object MultimodalProviderEngine {
    fun available(
        kind: MultimodalProviderKind,
        host: PluginHost? = EtaKernel.pluginHost(),
    ): List<MultimodalProviderOption> = builtinOptions(kind) + pluginOptions(kind, host)

    fun pluginOptions(
        kind: MultimodalProviderKind,
        host: PluginHost? = EtaKernel.pluginHost(),
    ): List<MultimodalProviderOption> {
        host ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.MULTIMODAL_PROVIDERS)
            .mapNotNull { (ownerId, raw) ->
                val contribution = raw as? MultimodalProviderContribution ?: return@mapNotNull null
                if (ownerId == CoreMultimodalProvidersPlugin.ID || contribution.kind != kind) return@mapNotNull null
                MultimodalProviderOption(
                    key = MultimodalProviderKeys.plugin(ownerId, contribution.id, kind),
                    kind = kind,
                    label = contribution.label,
                    summary = contribution.summary,
                    ownerId = ownerId,
                    plugin = true,
                )
            }
    }

    fun builtinOptions(kind: MultimodalProviderKind): List<MultimodalProviderOption> = when (kind) {
        MultimodalProviderKind.IMAGE -> ImageGenBackend.entries.map { backend ->
            MultimodalProviderOption(
                key = MultimodalProviderKeys.builtinImage(backend),
                kind = kind,
                label = CoreMultimodalProvidersPlugin.imageBackendLabel(backend),
                summary = "",
                ownerId = CoreMultimodalProvidersPlugin.ID,
                plugin = false,
            )
        }
        MultimodalProviderKind.VIDEO -> VideoGenBackend.entries.map { backend ->
            MultimodalProviderOption(
                key = MultimodalProviderKeys.builtinVideo(backend),
                kind = kind,
                label = backend.displayName,
                summary = "",
                ownerId = CoreMultimodalProvidersPlugin.ID,
                plugin = false,
            )
        }
        MultimodalProviderKind.AUDIO -> AudioGenBackend.entries.map { backend ->
            MultimodalProviderOption(
                key = MultimodalProviderKeys.builtinAudio(backend),
                kind = kind,
                label = backend.displayName,
                summary = "",
                ownerId = CoreMultimodalProvidersPlugin.ID,
                plugin = false,
            )
        }
    }

    fun isAvailable(kind: MultimodalProviderKind, key: String, host: PluginHost? = EtaKernel.pluginHost()): Boolean {
        val host = host ?: return key.startsWith("builtin.")
        return resolve(kind, key, host) != null
    }

    fun invoke(
        kind: MultimodalProviderKind,
        providerKey: String,
        request: MultimodalProviderRequest,
        runController: AgentRunController,
    ): List<MultimodalProviderResult> {
        val host = EtaKernel.pluginHost()
            ?: throw MultimodalProviderException("MULTIMODAL_PROVIDER_UNAVAILABLE", "插件宿主尚未就绪，请稍后重试")
        val resolved = resolve(kind, providerKey, host)
            ?: throw MultimodalProviderException(
                "MULTIMODAL_PROVIDER_UNAVAILABLE",
                "所选多模态服务商插件未启用或已卸载，请重新选择服务商",
            )
        val ownerId = resolved.ownerId
        val isBuiltinOwner = ownerId == CoreMultimodalProvidersPlugin.ID
        val cancellation = MultimodalProviderCancellation {
            runController.throwIfCancelled()
            if (!isBuiltinOwner && !ownerActive(host, ownerId)) {
                throw MultimodalProviderException("MULTIMODAL_PROVIDER_UNAVAILABLE", "所选多模态服务商插件已停用")
            }
        }
        return try {
            val results = PluginCrashGuard.run(ownerId) {
                resolved.contribution.provider.generate(request, cancellation)
            }
            cancellation.throwIfCancelled()
            if (results.isEmpty()) {
                throw MultimodalProviderException("MULTIMODAL_PROVIDER_EMPTY", "服务商没有返回任何媒体结果")
            }
            results
        } catch (cancelled: AgentRunCancelledException) {
            throw cancelled
        } catch (failure: MultimodalProviderException) {
            throw failure
        } catch (failure: Throwable) {
            throw MultimodalProviderException(
                "MULTIMODAL_PROVIDER_FAILED",
                "多模态服务商调用失败：${failure.message.orEmpty().take(200).ifBlank { failure.javaClass.simpleName }}",
            )
        }
    }

    private data class Resolved(val ownerId: String, val contribution: MultimodalProviderContribution)

    private fun resolve(
        kind: MultimodalProviderKind,
        key: String,
        host: PluginHost,
    ): Resolved? {
        val entries = host.activeExtensionsWithOwner(ExtensionPoints.MULTIMODAL_PROVIDERS)
        val builtinWire = MultimodalProviderKeys.parseBuiltin(key, kind)
        if (builtinWire != null) {
            val expectedId = "${kind.wire}.$builtinWire"
            val match = entries.firstOrNull { (owner, raw) ->
                owner == CoreMultimodalProvidersPlugin.ID &&
                    (raw as? MultimodalProviderContribution)?.let { it.id == expectedId && it.kind == kind } == true
            } ?: return null
            return Resolved(match.first, match.second as MultimodalProviderContribution)
        }
        val parsed = MultimodalProviderKeys.parsePlugin(key) ?: return null
        if (parsed.third != kind) return null
        val match = entries.firstOrNull { (owner, raw) ->
            val contribution = raw as? MultimodalProviderContribution
            owner == parsed.first && contribution?.id == parsed.second && contribution.kind == kind
        } ?: return null
        return Resolved(match.first, match.second as MultimodalProviderContribution)
    }

    private fun ownerActive(host: PluginHost, ownerId: String): Boolean =
        host.status().any { it.ownerId == ownerId && it.state == PluginHost.PluginState.ENABLED }
}