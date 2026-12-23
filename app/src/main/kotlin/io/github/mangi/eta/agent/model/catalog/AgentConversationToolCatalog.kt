package io.github.mangi.eta.agent.model.catalog

import org.json.JSONObject

/** 只声明当前会话的历史检索，不允许模型指定其他会话身份。 */
internal object AgentConversationToolCatalog {
    const val READ_HISTORY = "conversation_history"

    fun schema(): JSONObject = AgentToolSchema.function(
        name = READ_HISTORY,
        description = "Search or page through this conversation's full redacted history, including early messages collapsed by context compaction. " +
            "With query, search by keyword and return matched excerpts plus message_index, offset and total_chars; " +
            "without query, expand a message's original text by message_index and offset, or read sequentially. " +
            "Continue along next_message_index and next_offset; a continued read stays on the same snapshot of the history, " +
            "while starting over refreshes it. Never mistake one page for the whole history. " +
            "Raw sensitive-tool text and transient images are not kept in the persistent history.",
        parameters = JSONObject().put("type", "object").put("properties", JSONObject()
            .put("query", JSONObject().put("type", "string").put("maxLength", 500))
            .put("message_index", JSONObject().put("type", "integer").put("minimum", 0))
            .put("offset", JSONObject().put("type", "integer").put("minimum", 0))
            .put("max_chars", JSONObject().put("type", "integer").put("minimum", 256).put("maximum", 8000))),
    )
}
