package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.model.provider.gemini.GeminiGenerateContentProvider
import io.github.mangi.eta.agent.model.provider.gemini.GeminiInteractionsProvider
import io.github.mangi.eta.agent.model.provider.gemini.VertexGenerateContentProvider
import io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider
import io.github.mangi.eta.agent.model.provider.openai.OpenAiResponsesProvider
import io.github.mangi.eta.data.model.GeminiEndpointMode
import io.github.mangi.eta.data.model.OpenAiEndpointMode
import io.github.mangi.eta.data.model.ProviderSourceTypes
import io.github.mangi.eta.data.model.ProviderTypes
import io.github.mangi.eta.data.provider.ProviderConnectionProfile
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.ProviderAdapterCapabilities
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal fun createEtapBrokeredProviderAdapter(
    host: PluginHost,
    ownerId: String,
    generation: Long,
    script: String,
): BrokeredProviderAdapter = object : BrokeredProviderAdapter {
    override val capabilities = ProviderAdapterCapabilities()

    override fun prepare(
        input: BrokeredProviderInput,
        cancellation: io.github.mangi.eta.plugin.ProviderAdapterCancellation,
    ): BrokeredProviderRequest {
        cancellation.throwIfCancelled()
        val arguments = JSONObject()
            .put("model", input.model)
            .put("systemPrompt", input.systemPrompt)
            .put("messagesJson", input.messagesJson)
            .put("toolsJson", input.toolsJson)
            .put("toolResultImagesJson", input.toolResultImagesJson)
            .put("purpose", input.purpose)
        val response = JSONObject(host.executeEtapProviderAdapter(
            ownerId,
            generation,
            script,
            arguments.toString(),
            { runCatching { cancellation.throwIfCancelled() }.isFailure },
        ))
        require(response.length() == 2 && response.has("pathSegments") && response.has("body")) {
            "ETAP_PROVIDER_ADAPTER_RESULT_INVALID"
        }
        val path = response.getJSONArray("pathSegments")
        val pathSegments = (0 until path.length()).map { path.getString(it) }
        return BrokeredProviderRequest(pathSegments, response.getJSONObject("body"))
    }
}

internal object ProviderClientFactory {

    fun getClient(
        config: AgentModelClient.ModelConfig,
        pluginHost: PluginHost? = EtaKernel.pluginHost(),
    ): AgentProviderClient = getClientInternal(config, pluginHost)

    internal fun getClient(
        config: AgentModelClient.ModelConfig,
        pluginHost: PluginHost?,
        fallbackForPlugin: AgentProviderClient?,
    ): AgentProviderClient = getClientInternal(config, pluginHost, fallbackForPlugin)

    private fun getClientInternal(
        config: AgentModelClient.ModelConfig,
        pluginHost: PluginHost?,
        fallbackForPlugin: AgentProviderClient? = null,
    ): AgentProviderClient {
        ProviderConnectionProfile.forAuthMode(config.authMode)?.let { profile ->
            return when (profile.endpointMode) {
                OpenAiEndpointMode.RESPONSES -> OpenAiResponsesProvider
                else -> OpenAiChatCompletionsProvider
            }
        }
        val host = pluginHost
        if (config.providerSourceType == ProviderSourceTypes.CUSTOM && host != null) {
            val matched = host.activeExtensionsWithOwner(ExtensionPoints.PROVIDER_ADAPTERS)
                .firstOrNull { (_, contribution) -> contribution.normalizedBaseUrl == normalizeBaseUrl(config.baseUrl) }
            if (matched != null) {
                val (ownerId, contribution) = matched
                val generation = host.activationGeneration(ownerId)
                    ?: throw brokerFailure("OWNER_REVOKED", "Provider 插件激活代际已失效。")
                if (io.github.mangi.eta.plugin.PluginCapability.MODEL !in host.grantedCapabilities(ownerId) ||
                    io.github.mangi.eta.plugin.PluginCapability.NETWORK !in host.grantedCapabilities(ownerId)
                ) throw brokerFailure("GRANT_REVOKED", "Provider 插件缺少 MODEL 或 NETWORK 授权。")
                val binding = ProviderBrokerBinding(host, ownerId, generation, contribution)
                val adapter = contribution.adapter as? BrokeredProviderAdapter ?: contribution.isolatedScript?.let { script ->
                    createEtapBrokeredProviderAdapter(host, ownerId, generation, script)
                }
                val adapterCapabilities = ProviderCapabilities(
                    endpoint = endpointKind(config),
                    streamingText = false,
                    streamingToolCalls = false,
                    imageInput = false,
                    toolResultImages = false,
                    strictTools = false,
                    parallelToolCalls = false,
                )
                return BrokeredProviderClient(
                    binding,
                    adapter,
                    config.providerId,
                    adapterCapabilities,
                    ProviderHttpsBroker.default,
                )
            }
        }
        if (fallbackForPlugin != null) return fallbackForPlugin
        return builtInClient(config)
    }

    private fun endpointKind(config: AgentModelClient.ModelConfig): EndpointKind = when (config.providerType) {
        ProviderTypes.OPENAI_COMPATIBLE -> if (config.openAiEndpointMode == OpenAiEndpointMode.RESPONSES) {
            EndpointKind.RESPONSES
        } else EndpointKind.CHAT_COMPLETIONS
        ProviderTypes.ANTHROPIC -> EndpointKind.ANTHROPIC_MESSAGES
        ProviderTypes.GEMINI -> when (GeminiEndpointMode.normalize(config.geminiEndpointMode)) {
            GeminiEndpointMode.VERTEX_AI -> EndpointKind.VERTEX_GENERATE_CONTENT
            GeminiEndpointMode.GENERATE_CONTENT -> EndpointKind.GEMINI_GENERATE_CONTENT
            else -> EndpointKind.GEMINI_INTERACTIONS
        }
        else -> error("不支持的 Provider 协议类型：${config.providerType}")
    }

    private fun builtInClient(config: AgentModelClient.ModelConfig): AgentProviderClient = when (config.providerType) {
        ProviderTypes.OPENAI_COMPATIBLE -> when (config.openAiEndpointMode) {
            OpenAiEndpointMode.RESPONSES -> OpenAiResponsesProvider
            else -> OpenAiChatCompletionsProvider
        }
        ProviderTypes.ANTHROPIC -> AnthropicMessagesProvider
        ProviderTypes.GEMINI -> when (GeminiEndpointMode.normalize(config.geminiEndpointMode)) {
            GeminiEndpointMode.VERTEX_AI -> VertexGenerateContentProvider
            GeminiEndpointMode.GENERATE_CONTENT -> GeminiGenerateContentProvider
            else -> GeminiInteractionsProvider
        }
        else -> error("不支持的 Provider 协议类型：${config.providerType}")
    }

    private fun normalizeBaseUrl(value: String): String? =
        value.trim().toHttpUrlOrNull()?.takeIf {
            it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null
        }?.toString()?.trimEnd('/')
}
