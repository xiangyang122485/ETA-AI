package io.github.mangi.eta.agent.knowledge

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import org.json.JSONObject

/**
 * 收录管线：复制副本 → 解析正文 → 切块 → 落台账，文件与网页走同一套后半程。
 *
 * 网页抓取复用 fetch_url 的同一条通道（含分页）：逐页取回正文再拼成快照，
 * 抓取端配置的 backend、编码判定与截断说明都原样继承，不在这里另写一套 HTTP。
 * 任何一步失败都把没人引用的副本清掉，失败原因原样交回。
 */
internal class KnowledgeIngest(
    private val store: KnowledgeStore,
    private val webFetch: (JSONObject) -> JSONObject = {
        throw KnowledgeException("KNOWLEDGE_WEB_UNAVAILABLE", "本轮没有可用的网页抓取通道")
    },
    private val pluginParser: ((File, String, String?) -> KnowledgeTextExtractor.Extracted?)? = null,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    /** 用户导入或 Agent 收录一份本地文件；[sourceLocator] 只作出处记录，副本落私有目录。 */
    fun file(
        displayName: String,
        mime: String?,
        sourceLocator: String,
        origin: KnowledgeOrigin,
        open: () -> InputStream,
    ): KnowledgeDocument {
        val copy = store.importCopy(displayName, mime, open)
        return try {
            val sourceFile = File(copy.storedPath)
            val extracted = pluginParser?.invoke(sourceFile, displayName, mime)
                ?: KnowledgeTextExtractor.extract(sourceFile, displayName, mime)
            finish(copy, extracted.format, extracted.segments, extracted.notes, displayName, sourceLocator, mime, origin)
        } catch (failure: Throwable) {
            store.cleanupOrphanedFiles()
            throw failure
        }
    }

    /** 从网上收一份网页：逐页取回正文，存抓取当时的快照；原始 URL 只作出处。 */
    fun web(url: String, title: String?, origin: KnowledgeOrigin): KnowledgeDocument {
        val text = StringBuilder()
        val notes = mutableListOf<String>()
        var first: JSONObject? = null
        var args = JSONObject().put("url", url).put("max_chars", WEB_PAGE_CHARS)
        while (true) {
            val response = webFetch(args)
            if (!response.optBoolean("ok")) {
                throw KnowledgeException(
                    response.optString("code").ifEmpty { "KNOWLEDGE_WEB_FETCH_FAILED" },
                    "网页抓取失败：${response.optString("message").ifEmpty { "未给出原因" }}",
                )
            }
            if (first == null) {
                first = response
                if (response.optBoolean("decoding_lossy")) notes += "网页编码无法可靠解码，正文可能有缺字"
                if (response.optBoolean("source_truncated")) {
                    val reasons = response.optJSONArray("truncation_reasons")
                    val listed = reasons?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
                    notes += "网页正文在抓取端已被截断${if (listed.isEmpty()) "" else "（${listed.joinToString("、")}）"}，收录的是取回的部分"
                }
            }
            text.append(response.optString("text"))
            if (text.length >= KnowledgeChunker.MAX_TOTAL_CHARS) {
                notes += "网页正文超过 ${KnowledgeChunker.MAX_TOTAL_CHARS} 字，只收录了前一部分"
                break
            }
            if (!response.optBoolean("has_more")) break
            args = JSONObject()
                .put("document_id", response.getString("document_id"))
                .put("offset_chars", response.optInt("next_offset_chars"))
                .put("max_chars", WEB_PAGE_CHARS)
        }
        val head = first
        if (text.isBlank()) throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这个网页没有解析出正文，无法收录。")
        val finalUrl = head.optString("final_url").ifEmpty { url }
        val pageTitle = title?.trim()?.takeIf(String::isNotEmpty)
            ?: head.optString("title").trim().takeIf { it.isNotEmpty() && it != "null" }
            ?: runCatching { java.net.URI(finalUrl).host }.getOrNull()?.takeIf(String::isNotEmpty)
            ?: "网页资料"
        val copy = store.importCopy("$pageTitle.html", "text/html") {
            ByteArrayInputStream(text.toString().toByteArray(Charsets.UTF_8))
        }
        return try {
            finish(
                copy = copy,
                format = KnowledgeFormat.Webpage,
                segments = KnowledgeChunker.paragraphs(text.toString()),
                extraNotes = notes,
                title = pageTitle,
                sourceLocator = finalUrl,
                mime = "text/html",
                origin = origin,
            )
        } catch (failure: Throwable) {
            store.cleanupOrphanedFiles()
            throw failure
        }
    }

    private fun finish(
        copy: KnowledgeStore.StoredCopy,
        format: KnowledgeFormat,
        segments: List<KnowledgeChunker.Segment>,
        extraNotes: List<String>,
        title: String,
        sourceLocator: String,
        mime: String?,
        origin: KnowledgeOrigin,
    ): KnowledgeDocument {
        val chunked = KnowledgeChunker.chunk(segments)
        if (chunked.chunks.isEmpty()) {
            throw KnowledgeException("KNOWLEDGE_NO_TEXT", "这份资料没有解析出任何正文，不能收录。")
        }
        val notes = extraNotes + listOfNotNull(chunked.capReason)
        // 块文件按资料 id 命名，写入时 id 还没生成；docId 在读取时由台账回填。
        val chunks = chunked.chunks.mapIndexed { index, draft ->
            KnowledgeChunk(docId = "", ordinal = index, locator = draft.locator, text = draft.text)
        }
        return store.addDocument(
            title = title,
            origin = origin,
            status = if (origin == KnowledgeOrigin.User) KnowledgeStatus.Active else KnowledgeStatus.Pending,
            format = format,
            sourceLocator = sourceLocator,
            copy = copy,
            mime = mime,
            chunks = chunks,
            notes = notes,
            nowMillis = nowMillis(),
        )
    }

    private companion object {
        /** 与 fetch_url 的单页上限同档：分页循环把整份正文取全。 */
        const val WEB_PAGE_CHARS = 16_000
    }
}