package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.runtime.AgentRunController
import java.io.File

/** 多模态生成 Provider 的媒体类型（插件扩展面内部契约，不直接暴露给第三方脚本）。 */
internal enum class MultimodalProviderKind(val wire: String, val mimePrefix: String) {
    IMAGE("image", "image/"),
    VIDEO("video", "video/"),
    AUDIO("audio", "audio/");

    companion object {
        fun fromWire(value: String): MultimodalProviderKind? = entries.firstOrNull { it.wire == value }
    }
}

internal data class MultimodalReferenceImage(val bytes: ByteArray, val mimeType: String)

/**
 * 统一的多模态生成请求。内置 Provider 与外部插件 Provider 共用同一个入口，
 * 调用方不再直接依赖具体服务商客户端。
 */
internal data class MultimodalProviderRequest(
    val kind: MultimodalProviderKind,
    val prompt: String,
    val aspectRatio: String = "",
    val resolution: String = "",
    val count: Int = 1,
    val durationSeconds: Int = 0,
    val voice: String = "",
    val speed: Float = 1f,
    val referenceImages: List<MultimodalReferenceImage> = emptyList(),
    /** 宿主执行上下文，仅内置 Provider 使用；外部脚本 Provider 不能读取。 */
    internal val runController: AgentRunController? = null,
)

internal class MultimodalProviderResult(
    val mimeType: String,
    val bytes: ByteArray? = null,
    val tempFile: File? = null,
    val durationSeconds: Int = 0,
    val model: String = "",
    val revisedPrompt: String? = null,
) {
    init {
        require(bytes != null || tempFile != null) { "MULTIMODAL_PROVIDER_RESULT_EMPTY" }
    }
}

internal class MultimodalProviderException(
    val code: String,
    override val message: String,
) : RuntimeException(message)

internal fun interface MultimodalProviderCancellation {
    fun throwIfCancelled()
}

internal fun interface PluginMultimodalProvider {
    /** 返回一条或多条媒体结果；图片生成可一次返回多张。 */
    fun generate(
        request: MultimodalProviderRequest,
        cancellation: MultimodalProviderCancellation,
    ): List<MultimodalProviderResult>
}

/**
 * 多模态服务商贡献。宿主内置服务商与第三方插件服务商都通过该贡献进入同一注册表，
 * 设置页据此列出服务来源，工具执行器据此路由。
 */
internal data class MultimodalProviderContribution(
    val id: String,
    val kind: MultimodalProviderKind,
    val label: String,
    val summary: String = "",
    val provider: PluginMultimodalProvider,
) {
    init {
        require(PROVIDER_ID.matches(id)) { "invalid multimodal provider id: $id" }
        require(label.isNotBlank() && label.length <= 64 && label.none(Char::isISOControl)) {
            "invalid multimodal provider label"
        }
        require(summary.length <= 240 && summary.none(Char::isISOControl)) {
            "invalid multimodal provider summary"
        }
    }

    private companion object {
        val PROVIDER_ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

/** ETAP 清单 `multimodalProviders` 中的一条声明。 */
internal data class EtapMultimodalProviderDefinition(
    val id: String,
    val kinds: Set<MultimodalProviderKind>,
    val label: String,
    val summary: String,
    val script: String,
)

internal fun interface EtapMultimodalProviderRegistrar {
    fun register(definition: EtapMultimodalProviderDefinition)
}