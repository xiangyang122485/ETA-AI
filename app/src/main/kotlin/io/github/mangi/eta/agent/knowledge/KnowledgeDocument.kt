package io.github.mangi.eta.agent.knowledge

/** 资料是谁收进来的：用户导入立即生效，Agent 收录必须先等用户确认。 */
internal enum class KnowledgeOrigin(val wire: String) {
    User("user"),
    Agent("agent"),
    ;

    companion object {
        fun from(wire: String): KnowledgeOrigin? = entries.firstOrNull { it.wire == wire }
    }
}

internal enum class KnowledgeStatus(val wire: String) {
    Active("active"),
    Pending("pending"),
    ;

    companion object {
        fun from(wire: String): KnowledgeStatus? = entries.firstOrNull { it.wire == wire }
    }
}

/** 正文是按哪条解析链读出来的；召回结果的出处说明与它对应。 */
internal enum class KnowledgeFormat(val wire: String) {
    Pdf("pdf"),
    Word("word"),
    Presentation("presentation"),
    Spreadsheet("spreadsheet"),
    Text("text"),
    Webpage("webpage"),
    ;

    companion object {
        val wires: List<String> = entries.map(KnowledgeFormat::wire)

        fun from(wire: String): KnowledgeFormat? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * 知识库里的一份资料。
 *
 * 与档案记忆的分工：档案存"关于用户的事实"，每句话自包含；知识库存"用户给的参考材料"，
 * 正文按块召回、引用时带文件名与页码/章节。[storedPath] 指向应用私有目录里的内容寻址副本，
 * 原始来源（[sourceLocator]）失效不影响召回；网页资料存的是抓取当时的正文快照。
 */
internal data class KnowledgeDocument(
    val id: String,
    val title: String,
    val origin: KnowledgeOrigin,
    val status: KnowledgeStatus,
    val format: KnowledgeFormat,
    val sourceLocator: String,
    val storedPath: String,
    val mime: String?,
    val sizeBytes: Long,
    val sha256: String,
    val chunkCount: Int,
    val textChars: Long,
    val createdAtMillis: Long,
    val notes: List<String> = emptyList(),
) {
    val pending: Boolean get() = status == KnowledgeStatus.Pending
}

/** 一块可召回的正文：[locator] 是出处（页码、章节、幻灯片号或网页段落序号）。 */
internal data class KnowledgeChunk(
    val docId: String,
    val ordinal: Int,
    val locator: String,
    val text: String,
)

internal open class KnowledgeException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** 同一份内容（sha256 相同）已经在库里：不算失败，把已有那份交给调用方。 */
internal class KnowledgeDuplicate(val existing: KnowledgeDocument) :
    KnowledgeException(
        "KNOWLEDGE_DUPLICATE",
        "这份资料已经在知识库里（id=${existing.id}，标题「${existing.title}」），这次没有重复收录。",
    )