package io.github.mangi.eta.plugin

/**
 * 外部插件可接管知识库的文件解析：宿主把待入库文件的一次性句柄交给脚本，
 * 脚本可以本地解析，也可以通过 hostCall("http.request") 的 document 多部分上传送 OCR/解析服务。
 * 插件失败、停用或卸载时，知识库自动回退到内置文档解析链。
 */
internal data class PluginKnowledgeRequest(
    val bytes: ByteArray,
    val displayName: String,
    val mimeType: String = "",
    val formatHint: String = "text",
)

internal data class PluginKnowledgeSegment(
    val locator: String,
    val text: String,
)

internal data class PluginKnowledgeResult(
    val format: String? = null,
    val segments: List<PluginKnowledgeSegment>,
    val notes: List<String> = emptyList(),
)

internal fun interface PluginKnowledgeParser {
    fun parse(request: PluginKnowledgeRequest, isCancelled: () -> Boolean): PluginKnowledgeResult
}

internal data class KnowledgeParserContribution(
    val id: String,
    val name: String,
    val parser: PluginKnowledgeParser,
) {
    init {
        require(ID.matches(id)) { "knowledge parser id is invalid" }
        require(name.isNotBlank() && name.length <= 48 && name.none(Char::isISOControl)) {
            "knowledge parser name is invalid"
        }
    }

    private companion object {
        val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    }
}

internal data class ActiveKnowledgeParser(
    val key: String,
    val ownerId: String,
    val label: String,
)

internal object KnowledgeParsers {
    internal fun active(): List<ActiveKnowledgeParser> {
        val host = EtaKernel.pluginHost() ?: return emptyList()
        return host.activeExtensionsWithOwner(ExtensionPoints.KNOWLEDGE_PARSERS).map { (ownerId, contribution) ->
            ActiveKnowledgeParser(
                key = "$ownerId/${contribution.id}",
                ownerId = ownerId,
                label = "$ownerId · ${contribution.name}",
            )
        }
    }

    internal fun find(key: String): Pair<String, KnowledgeParserContribution>? {
        val normalized = key.trim()
        if (normalized.isEmpty()) return null
        val host = EtaKernel.pluginHost() ?: return null
        return host.activeExtensionsWithOwner(ExtensionPoints.KNOWLEDGE_PARSERS)
            .firstOrNull { (ownerId, contribution) -> "$ownerId/${contribution.id}" == normalized }
    }
}
