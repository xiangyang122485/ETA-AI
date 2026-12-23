package io.github.mangi.eta.agent.evolution

import java.io.File
import org.json.JSONObject

/**
 * 分析节流状态：每个会话上一次真正发起分析的时刻。
 *
 * 只记时刻，不记账单内容；文件损坏按空状态处理，不阻断任务收尾。
 */
internal class EvolutionAnalysisState(
    private val file: File,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val lastAnalyzedByConversation: LinkedHashMap<String, Long> = read()

    fun lastAnalyzedAt(conversationId: String): Long? = synchronized(lock) {
        lastAnalyzedByConversation[conversationId]
    }

    fun recordAnalysis(conversationId: String) {
        if (conversationId.isBlank()) return
        synchronized(lock) {
            lastAnalyzedByConversation[conversationId] = nowMillis()
            while (lastAnalyzedByConversation.size > MAX_CONVERSATIONS) {
                lastAnalyzedByConversation.remove(lastAnalyzedByConversation.keys.first())
            }
            write()
        }
    }

    private fun read(): LinkedHashMap<String, Long> {
        val restored = LinkedHashMap<String, Long>()
        if (!file.isFile) return restored
        val json = runCatching { JSONObject(file.readText()) }.getOrNull() ?: return restored
        json.keys().forEach { key ->
            val value = json.optLong(key, 0L)
            if (key.isNotBlank() && value > 0L) restored[key] = value
        }
        return restored
    }

    private fun write() {
        val json = JSONObject()
        lastAnalyzedByConversation.forEach { (key, value) -> json.put(key, value) }
        file.parentFile?.mkdirs()
        file.writeText(json.toString())
    }

    private companion object {
        const val MAX_CONVERSATIONS = 32
    }
}
