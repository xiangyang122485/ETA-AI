package io.github.mangi.eta.ui.model

/** 聊天页里的一次轻量连接器推荐；用户忽略或去连接后不再重复出现。 */
internal data class ConnectorSuggestionUi(
    val id: String,
    val name: String,
    val matchedTerm: String,
    /** 模型按能力缺口推荐时给出的一句话原因；关键词触发时为空。 */
    val reason: String = "",
)
