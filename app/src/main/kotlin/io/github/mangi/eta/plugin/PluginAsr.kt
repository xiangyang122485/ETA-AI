package io.github.mangi.eta.plugin

/**
 * 外部插件可接管的语音识别服务。
 *
 * 宿主把核心语音输入的录音 WAV 交给所选插件脚本；脚本用 hostCall("http.request")
 * 的 audio 多部分请求上传音频并返回转写文本。插件失败/停用时回退到内置识别服务。
 */
internal data class PluginAsrRequest(
    val audio: ByteArray,
    val mimeType: String = "audio/wav",
    val language: String = "",
)

internal fun interface PluginAsrProvider {
    fun transcribe(request: PluginAsrRequest, isCancelled: () -> Boolean): String
}

internal data class AsrProviderContribution(
    val id: String,
    val name: String,
    val provider: PluginAsrProvider,
) {
    init {
        require(ID.matches(id)) { "asr provider id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none(Char::isISOControl)) {
            "asr provider name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

internal data class ActiveAsrProvider(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object AsrProviders {
    internal fun active(): List<ActiveAsrProvider> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS).map { (ownerId, contribution) ->
            ActiveAsrProvider(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, AsrProviderContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.ASR_PROVIDERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}
