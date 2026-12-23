package io.github.mangi.eta.agent.knowledge

import io.github.mangi.eta.agent.search.Bm25Index
import io.github.mangi.eta.agent.search.QueryTerms
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.core.DeviceLocalTime
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * 知识库的四条工具动作：搜、列、收、删。
 *
 * 参数口径与档案层一致：非数字、越界、没登记的形状一律折成 INVALID_ARGUMENT，不悄悄换默认值。
 * 检索只在已生效资料的块上进行；待确认的资料只报数量，不参与召回，也不许表述为"已经收录"。
 */
internal class KnowledgeTools(
    private val store: KnowledgeStore,
    private val ingestService: KnowledgeIngest,
    /** 系统分词给的整词表；给不出回 null，检索退回二字组原路径。默认关，测试不碰 Binder。 */
    private val queryWords: (String) -> List<String>? = { null },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    fun search(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, MAX_SEARCH_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return invalidArguments(it) }
        val window = DeviceListPaging.window(args, DEFAULT_SEARCH_LIMIT, MAX_SEARCH_LIMIT)
        val query = args.optString("query").trim()
        if (query.isEmpty()) return invalidArguments("knowledge_search 需要 query；列出全部资料请用 knowledge_list")
        if (query.length > MAX_QUERY_CHARS) return invalidArguments("query 最多 $MAX_QUERY_CHARS 字，这次有 ${query.length} 字")
        val documentId = args.optString("document_id").trim()
        val documents = store.documents()
        val byId = documents.associateBy { it.id }
        if (documentId.isNotEmpty() && documentId !in byId) {
            return failureResult("knowledge_search", KnowledgeException("KNOWLEDGE_NOT_FOUND", "知识库里没有 id 为「$documentId」的资料；用 knowledge_list 列出现存资料。"))
        }
        if (io.github.mangi.eta.agent.memory.MemoryTextTokenizer.tokens(query).isEmpty()) {
            return statsJson(
                "knowledge_search",
                JSONObject()
                    .put("ok", true)
                    .put("query_unsearchable", true)
                    .put("matched_total", 0)
                    .put("count", 0)
                    .put("offset", window.offset)
                    .put("has_more", false)
                    .put("hits", JSONArray()),
                mutableListOf("query 里没有可检索的字词（只有标点或符号），这次没有搜任何块；请换成关键词重查。"),
            ).toString()
        }
        val chunks = when {
            documentId.isEmpty() -> store.activeChunks()
            byId[documentId]?.status == KnowledgeStatus.Active -> store.chunksOf(documentId)
            else -> emptyList()
        }
        val index = Bm25Index(
            items = chunks,
            fieldsOf = { listOf(it.text) },
            timeOf = { byId[it.docId]?.createdAtMillis ?: 0L },
            idOf = { "${it.docId}#${it.ordinal}" },
        )
        // 一次算完整份再切页：排名是相对的，切完再算会让两页用两套分数。
        // 查询词表来自注入的系统分词（有则收窄跨词噪音，无则 null 走原路径）。
        val words = queryWords(query)
        val recall = index.recall(query, nowMillis(), MAX_SCAN_TOTAL, 0, words)
        val ranked = recall.hits
        val scanLimited = ranked.size >= MAX_SCAN_TOTAL
        val page = ranked.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < ranked.size
        val absentTerms = recall.absentTerms.filter(QueryTerms::isContentTerm)
        val result = JSONObject()
            .put("ok", true)
            .put("matched_total", ranked.size)
            .put("count", page.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .apply {
                if (absentTerms.isNotEmpty()) {
                    put("query_absent_terms", JSONArray(absentTerms.take(MAX_ABSENT_TERMS_LISTED)))
                    put("query_absent_terms_total", absentTerms.size)
                }
            }
            .put(
                "hits",
                JSONArray().apply {
                    page.forEach { hit ->
                        val chunk = hit.item
                        val document = byId[chunk.docId]
                        put(
                            JSONObject()
                                .put("document_id", chunk.docId)
                                .put("title", document?.title ?: "")
                                .put("locator", chunk.locator)
                                .put("chunk", chunk.ordinal)
                                .put("text", chunk.text)
                                .put("score", kotlin.math.round(hit.score * 1_000).toLong() / 1_000.0)
                                .put("matched_terms", JSONArray(hit.matchedTerms.take(MAX_MATCHED_TERMS)))
                                .apply { if (hit.matchedTerms.size > MAX_MATCHED_TERMS) put("matched_terms_truncated", true) },
                        )
                    }
                },
            )
        val notices = mutableListOf<String>()
        if (documentId.isNotEmpty() && byId[documentId]?.pending == true) {
            notices += "这份资料还在待确认状态，确认前不参与检索；请提示用户到知识库页确认。"
        }
        if (ranked.isEmpty() && absentTerms.isNotEmpty()) {
            val listed = absentTerms.take(MAX_ABSENT_TERMS_LISTED).joinToString("") { "「$it」" }
            notices += "查询中的$listed${absentTermsOverflow(absentTerms)}在知识库中从未出现，也没有其他块命中；" +
                "知识库未收录这些内容，不代表网上或用户的文件里没有；需要时可用 knowledge_ingest 收录后再查。"
        } else if (ranked.isEmpty()) {
            notices += "知识库中没有命中的块；仅说明已收录的资料里没有，不代表该信息不存在。"
        } else if (absentTerms.isNotEmpty()) {
            val listed = absentTerms.take(MAX_ABSENT_TERMS_LISTED).joinToString("") { "「$it」" }
            notices += "查询中的$listed${absentTermsOverflow(absentTerms)}在知识库中从未出现；" +
                "每条结果的 matched_terms 只列出实际命中的词，引用前需核对正文。"
        }
        notices += "引用检索结果时带上 title 与 locator（页码/章节/段落），正文以 hit 的 text 为准。"
        if (scanLimited) {
            result.put("scan_limited", true)
            notices += "命中的块已超过 $MAX_SCAN_TOTAL 条扫描上限，matched_total 不是总数；请换更具体的关键词。"
        }
        return statsJson("knowledge_search", result, notices).toString()
    }

    fun list(args: JSONObject): String {
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, MAX_LIST_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return invalidArguments(it) }
        val window = DeviceListPaging.window(args, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT)
        val status = args.optString("status").trim()
        if (status.isNotEmpty() && status !in STATUSES) {
            return invalidArguments("status 只能是 ${STATUSES.joinToString("、")}，收到「$status」")
        }
        val documents = store.documents().filter { status.isEmpty() || it.status.wire == status }
        val ranked = Bm25Index.newest(documents, { it.createdAtMillis }, { it.id }, documents.size, 0)
        val page = ranked.drop(window.offset).take(window.limit)
        val hasMore = window.offset + page.size < ranked.size
        val result = JSONObject()
            .put("ok", true)
            .put("total", ranked.size)
            .put("count", page.size)
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .apply { if (hasMore) put("next_offset", window.offset + page.size) }
            .put("documents", JSONArray().apply { page.forEach { put(documentJson(it.item)) } })
        val notices = mutableListOf<String>()
        val pending = documents.count { it.pending }
        if (pending > 0) notices += "有 $pending 份资料由 Agent 收录、正等待用户在知识库页确认；确认前不参与 knowledge_search。"
        return statsJson("knowledge_list", result, notices).toString()
    }

    fun ingest(args: JSONObject): String {
        val path = args.optString("path").trim()
        val url = args.optString("url").trim()
        if (path.isEmpty() == url.isEmpty()) {
            return invalidArguments("path 与 url 必须且只能提供一个：本地文件给 path，网页给 url")
        }
        val title = args.optString("title").trim().takeIf(String::isNotEmpty)
        if (title != null && title.length > KnowledgeStore.MAX_TITLE_CHARS) {
            return invalidArguments("title 最多 ${KnowledgeStore.MAX_TITLE_CHARS} 字，这次有 ${title.length} 字")
        }
        return try {
            val document = if (path.isNotEmpty()) {
                val file = File(path)
                if (!file.isAbsolute) return invalidArguments("path 必须是绝对路径")
                if (!file.isFile || !file.canRead()) return invalidArguments("path 指向的文件当前不存在或不可读：$path")
                ingestService.file(
                    displayName = file.name,
                    mime = null,
                    sourceLocator = file.absolutePath,
                    origin = KnowledgeOrigin.Agent,
                ) { FileInputStream(file) }
            } else {
                val scheme = url.substringBefore(':', "").lowercase()
                if (scheme != "http" && scheme != "https") return invalidArguments("url 只支持 http/https")
                ingestService.web(url, title, KnowledgeOrigin.Agent)
            }
            val notices = mutableListOf(
                "这份资料已进入待确认：用户在知识库页确认前，它不参与 knowledge_search，也不应当表述为已经收录；" +
                    "正文副本已存进应用私有目录，原始来源失效不影响确认后的使用。",
            )
            statsJson("knowledge_ingest", notices = notices, fromWrite = true)
                .put("ok", true)
                .put("document", documentJson(document))
                .toString()
        } catch (duplicate: KnowledgeDuplicate) {
            store.cleanupOrphanedFiles()
            JSONObject()
                .put("ok", false)
                .put("tool", "knowledge_ingest")
                .put("code", duplicate.code)
                .put("message", duplicate.message)
                .put("existing", documentJson(duplicate.existing))
                .toString()
        } catch (failure: KnowledgeException) {
            store.cleanupOrphanedFiles()
            failureResult("knowledge_ingest", failure)
        } catch (failure: IOException) {
            store.cleanupOrphanedFiles()
            invalidArguments("读取文件失败：${failure.message}")
        }
    }

    fun delete(args: JSONObject): String {
        val id = args.optString("id").trim()
        if (id.isEmpty()) return invalidArguments("knowledge_delete 需要资料 id；用 knowledge_list 列出现存资料和它们的 id")
        return try {
            val removed = store.delete(id)
            val notices = mutableListOf(
                "这份资料已从知识库删除，正文块与没人引用的副本一并回收；如需恢复请重新导入或收录。",
            )
            statsJson("knowledge_delete", notices = notices, fromWrite = true)
                .put("ok", true)
                .put("removed", documentJson(removed))
                .toString()
        } catch (failure: KnowledgeException) {
            failureResult("knowledge_delete", failure)
        }
    }

    private fun documentJson(document: KnowledgeDocument): JSONObject = JSONObject()
        .put("id", document.id)
        .put("title", document.title)
        .put("format", document.format.wire)
        .put("origin", document.origin.wire)
        .put("status", document.status.wire)
        .put("source", document.sourceLocator)
        .put("path", document.storedPath)
        .put("available", File(document.storedPath).let { it.isFile && it.canRead() })
        .put("mime", document.mime ?: JSONObject.NULL)
        .put("size_bytes", document.sizeBytes)
        .put("sha256", document.sha256)
        .put("chunks", document.chunkCount)
        .put("text_chars", document.textChars)
        .put("created_local", DeviceLocalTime.of(document.createdAtMillis, DeviceLocalTime.Unit.MILLISECONDS))
        .put("notes", JSONArray(document.notes))

    private fun absentTermsOverflow(terms: List<String>): String =
        if (terms.size > MAX_ABSENT_TERMS_LISTED) "等 ${terms.size} 个词" else ""

    /** 体积与残行每次一起回；压缩说明只有真正写过的动作才取走，纯检索只看不取。 */
    private fun statsJson(
        tool: String,
        base: JSONObject = JSONObject(),
        notices: MutableList<String> = mutableListOf(),
        fromWrite: Boolean = false,
    ): JSONObject {
        val stats = store.stats()
        val usage = store.usage()
        val warning = if (fromWrite) store.consumeCompactWarning() else store.peekCompactWarning()
        warning?.let {
            notices += if (fromWrite) {
                "本次改动已写入知识库台账，但其后的台账压缩未完成（$it）；不影响已写入的内容，下次写入会再试。"
            } else {
                "上一次写入已完成，但其后的台账压缩未完成（$it）；资料记录都还在，只是已删除的资料仍留在台账里。"
            }
        }
        if (stats.unreadableLines > 0) {
            notices += "知识库台账中有 ${stats.unreadableLines} 行无法解析（通常由写入中断导致），对应资料当前不可检索。"
        }
        if (stats.unreadableChunkLines > 0) {
            notices += "有 ${stats.unreadableChunkLines} 行块正文无法解析，对应块当前不可检索；重新导入该资料可修复。"
        }
        if (notices.isNotEmpty()) base.put("notice", notices.joinToString("；"))
        return base
            .put("tool", tool)
            .put("knowledge_documents", stats.activeDocuments)
            .put("knowledge_pending", stats.pendingDocuments)
            .put("knowledge_bytes", usage.bytes)
            .put("knowledge_max_bytes", usage.maxBytes)
            .put("knowledge_text_chars", stats.textChars)
    }

    private fun invalidArguments(message: String): String =
        JSONObject().put("ok", false).put("code", "INVALID_ARGUMENT").put("message", message).toString()

    private fun failureResult(tool: String, failure: KnowledgeException): String = JSONObject()
        .put("ok", false)
        .put("tool", tool)
        .put("code", failure.code)
        .put("message", failure.message)
        .toString()

    private companion object {
        const val DEFAULT_SEARCH_LIMIT = 8
        const val MAX_SEARCH_LIMIT = 30
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
        const val MAX_SCAN_TOTAL = 10_000
        const val MAX_QUERY_CHARS = 300
        const val MAX_MATCHED_TERMS = 8
        const val MAX_ABSENT_TERMS_LISTED = 6
        val STATUSES = listOf("active", "pending")
    }
}