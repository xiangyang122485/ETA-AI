package io.github.mangi.eta.ui.model

/** 聊天输入框上方固定卡片位里的连接器推荐；用户忽略或去连接后不再重复出现。 */
internal data class ConnectorSuggestionUi(
    val id: String,
    val name: String,
    val matchedTerm: String,
    /** 模型按能力缺口推荐时给出的一句话原因；关键词触发时为空。 */
    val reason: String = "",
    /** 卡片左侧品牌字标与底色，来自连接器目录条目。 */
    val monogram: String = "",
    val brandColor: Long = 0L,
)
