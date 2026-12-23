package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.knowledge.KnowledgeStore
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 声明知识库的四条工具：搜、列、收、删。
 *
 * 与记忆档案的分工写进描述里：档案存一句话级别的事实，知识库存整份资料的正文块；
 * 收录一律待确认，模型不能把「已提交收录」说成「已经记住」。
 */
internal object AgentKnowledgeToolCatalog {
    fun appendTo(tools: JSONArray, writable: Boolean = true) {
        tools.put(
            AgentToolSchema.function(
                name = "knowledge_search",
                description = "Search the knowledge library: full documents the user imported or you collected, split into text chunks and ranked by word overlap with the query (BM25). Only confirmed documents are searched; agent-collected documents stay pending until the user confirms them in the knowledge page. Call it before answering from general knowledge when the user has imported material on the subject. Each hit carries document_id, title, locator (page/section/paragraph), chunk text, score and matched_terms - cite title and locator when quoting; the hit text is the source of truth. query_absent_terms lists query content words that appear nowhere in the library: evidence the library never recorded that subject, not evidence the information does not exist elsewhere. An empty result only means the library has no match; use knowledge_ingest to collect material first when needed. Times use \"$EXAMPLE\"; feed a created_local value back unchanged.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", MAX_QUERY_CHARS)
                                    .put("description", "Keywords to rank chunks by (Chinese matched per character and per two-character pair; Latin words case-insensitively). Required; use knowledge_list to browse instead."),
                            )
                            .put(
                                "document_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 64)
                                    .put("description", "Restrict the search to one document by its id from knowledge_list or a previous hit; a pending document returns no hits and says so."),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put("maximum", MAX_SEARCH_LIMIT)
                                    .put("description", "Maximum chunks to return; default $DEFAULT_SEARCH_LIMIT."),
                            )
                            .put(
                                "offset",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put("description", "Chunks to skip before this page; continue with next_offset while has_more is true. Ranking is computed over the whole library before paging."),
                            ),
                    )
                    .put("required", JSONArray().put("query")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "knowledge_list",
                description = "List knowledge library documents newest-first: id, title, format, origin (user/agent), status (active/pending), source, private stored path, size, chunk count and notes. Use it to see what material exists before searching, to find a document_id, or to check pending collections. Pending documents are reported but do not participate in knowledge_search until the user confirms them. Each document carries available (stored copy readable) and created_local in \"$EXAMPLE\" format.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "status",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("active").put("pending"))
                                    .put("description", "Keep only documents in this state; omit to list both. Unknown values are rejected."),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put("maximum", MAX_LIST_LIMIT)
                                    .put("description", "Maximum documents to return; default $DEFAULT_LIST_LIMIT."),
                            )
                            .put(
                                "offset",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put("description", "Documents to skip before this page; continue with next_offset while has_more is true."),
                            ),
                    ),
            ),
        )
        if (!writable) return
        tools.put(
            AgentToolSchema.function(
                name = "knowledge_ingest",
                description = "Collect one document into the knowledge library: pass exactly one of path (absolute path of a readable local file) or url (http/https page). The content is copied into app-private storage, parsed into text chunks and indexed. Supported: PDF with a text layer (Android 15+; scanned PDFs without text fail with KNOWLEDGE_NO_TEXT), Word/PPT/Excel, plain text/Markdown/CSV/JSON/HTML and similar text files, and web pages (fetched through the same channel as fetch_url, stored as a snapshot). Limits: ${KnowledgeStore.MAX_FILE_BYTES / (1024 * 1024)} MiB per file, ${KnowledgeStore.MAX_TOTAL_BYTES / (1024 * 1024)} MiB total. Agent-collected documents are PENDING until the user confirms them in the knowledge page and are not searchable yet, so say the document awaits confirmation instead of claiming it is already collected. Identical content returns KNOWLEDGE_DUPLICATE with the existing document. Collect only material the user asked to keep or that will clearly be reused; never credential-bearing URLs or private material the user did not ask to keep.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "path",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", KnowledgeStore.MAX_LOCATOR_CHARS)
                                    .put("description", "Absolute path of an existing readable local file; mutually exclusive with url."),
                            )
                            .put(
                                "url",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", KnowledgeStore.MAX_LOCATOR_CHARS)
                                    .put("description", "http(s) URL of a web page to snapshot; mutually exclusive with path."),
                            )
                            .put(
                                "title",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", KnowledgeStore.MAX_TITLE_CHARS)
                                    .put("description", "Optional short display name; local files default to the file name, web pages to the page title or host."),
                            ),
                    ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "knowledge_delete",
                description = "Delete one knowledge library document by id, including its chunks and stored copy. Only remove something the user asked to delete. Unknown id returns KNOWLEDGE_NOT_FOUND instead of a silent success. This never touches memory (MEMORY.md or the archive).",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 64)
                                    .put("description", "Exact document id from knowledge_list or a knowledge_search hit."),
                            ),
                    )
                    .put("required", JSONArray().put("id")),
            ),
        )
    }

    private const val EXAMPLE = DeviceLocalTime.EXAMPLE
    private const val MAX_QUERY_CHARS = 300
    private const val DEFAULT_SEARCH_LIMIT = 8
    private const val MAX_SEARCH_LIMIT = 30
    private const val DEFAULT_LIST_LIMIT = 20
    private const val MAX_LIST_LIMIT = 50
}