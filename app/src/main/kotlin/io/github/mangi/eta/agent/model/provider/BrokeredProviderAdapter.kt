package io.github.mangi.eta.agent.model.provider

import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.plugin.PluginCrashGuard
import io.github.mangi.eta.plugin.ProviderAdapter
import io.github.mangi.eta.plugin.ProviderAdapterCancellation
import io.github.mangi.eta.plugin.ProviderAdapterRequest
import java.util.concurrent.CancellationException
import io.github.mangi.eta.agent.model.provider.openai.OpenAiChatCompletionsProvider
import org.json.JSONArray
import org.json.JSONObject

data class BrokeredProviderInput(
    val model: String,
    val systemPrompt: String,
    val messagesJson: String,
    val toolsJson: String,
    val toolResultImagesJson: String,
    val purpose: String,
)

interface BrokeredProviderAdapter : ProviderAdapter {
    fun prepare(input: BrokeredProviderInput, cancellation: ProviderAdapterCancellation): BrokeredProviderRequest

    override fun complete(request: ProviderAdapterRequest, cancellation: ProviderAdapterCancellation): String =
        error("Provider adapter requires the host HTTPS broker")
}

internal class BrokeredProviderClient(
    private val binding: ProviderBrokerBinding,
    private val adapter: BrokeredProviderAdapter?,
    private val providerId: String,
    override val capabilities: ProviderCapabilities,
    private val broker: ProviderHttpsBroker,
) : AgentProviderClient {
    override val id = "plugin:${binding.ownerId}"

    override fun complete(
        request: ProviderRequest,
        runController: AgentRunController,
        onEvent: (ProviderEvent) -> Unit,
    ): ProviderResponse {
        checkCurrent(binding, runController)
        if (adapter == null) throw brokerFailure(
            "LEGACY_ADAPTER_DENIED", "此 Provider 插件未实现宿主 HTTPS broker，不能执行旧版直连。",
        )
        val activeAdapter = adapter
        val config = request.effectiveConfig
        if (config.providerId != providerId) {
            throw brokerFailure("TARGET_DENIED", "Provider 插件绑定的用户配置已更改。")
        }
        broker.validateConfig(binding, config)
        val input = BrokeredProviderInput(
            model = config.model,
            systemPrompt = config.systemPrompt,
            messagesJson = legacyMessagesJson(request.messages).toString(),
            toolsJson = legacyToolsJson(request.effectiveTools).toString(),
            toolResultImagesJson = JSONObject().apply {
                request.toolResultImages.forEach { (id, images) ->
                    put(id, JSONArray().apply {
                        images.forEach { image ->
                            put(JSONObject()
                                .put("reference", image.reference)
                                .put("mimeType", image.mimeType)
                                .put("bytes", image.bytes)
                                .put("width", image.width)
                                .put("height", image.height)
                                .put("source", image.source)
                                .put("preserveOriginal", image.preserveOriginal))
                        }
                    })
                }
            }.toString(),
            purpose = request.purpose.name,
        )
        val cancellation = ProviderAdapterCancellation { checkCurrent(binding, runController) }
        val prepared = try {
            invokeAdapter(runController, "PREPARE_FAILED") { activeAdapter.prepare(input, cancellation) }
        } catch (failure: AgentModelFailure) {
            if (failure.code != "PROVIDER_BROKER_PREPARE_FAILED") throw failure
            checkCurrent(binding, runController)
            BrokeredProviderRequest(
                listOf("chat", "completions"),
                OpenAiChatCompletionsProvider.buildRequestJson(
                    config,
                    JSONArray(input.messagesJson),
                    JSONArray(input.toolsJson),
                    request.purpose,
                ),
            )
        }
        val completion = broker.execute(binding, config, prepared, runController)
        checkCurrent(binding, runController)
        return ProviderResponse(legacyAssistantMessageFromJson(completion.assistantMessage))
    }

    private fun <T> invokeAdapter(controller: AgentRunController, code: String, action: () -> T): T {
        checkCurrent(binding, controller)
        val result = try {
            PluginCrashGuard.run(binding.ownerId, action)
        } catch (failure: Exception) {
            checkCurrent(binding, controller)
            if (failure is CancellationException || failure is AgentRunCancelledException) throw failure
            val safeFailure = brokerFailure(code, "Provider 插件无法构造请求或解析响应。")
            binding.attributeFailure(safeFailure)
            throw safeFailure
        }
        checkCurrent(binding, controller)
        return result
    }
}
