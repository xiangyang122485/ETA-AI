package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.memory.MemoryArchiveKind
import io.github.mangi.eta.agent.memory.MemoryArchiveStore
import io.github.mangi.eta.core.DeviceLocalTime
import io.github.mangi.eta.data.repository.AgentMemoryStore
import org.json.JSONArray
import org.json.JSONObject

/** 声明持久记忆的有界读取与原子局部更新工具。 */
internal object AgentMemoryToolCatalog {
    fun appendTo(tools: JSONArray, writable: Boolean = true) {
        tools
            .put(
                AgentToolSchema.function(
                    name = "memory_get",
                    description = "Read persistent cross-session MEMORY.md. Call when <memory> headings match the topic, when background or preferences are needed, when asked what is remembered, or to refresh after a revision conflict. Prefer query over reading the whole file.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "query",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", 500)
                                        .put("description", "Optional case-insensitive search term."),
                                )
                                .put(
                                    "start_line",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 1)
                                        .put("description", "1-based start line for pagination when query is omitted (default 1)."),
                                )
                                .put(
                                    "max_chars",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", AgentMemoryStore.MIN_REQUESTED_READ_CHARS)
                                        .put("maximum", AgentMemoryStore.MAX_READ_CHARS)
                                        .put("description", "Max characters to return (default 12000, max 32000)."),
                                ),
                        ),
                ),
            )
        // 「取」即使关掉写入也要在场：档案能不能被召回，和允不允许新写是两件事。
        appendRecallTool(tools)
        if (!writable) return
        tools
            .put(
                AgentToolSchema.function(
                    name = "memory_write",
                    description = "Update persistent MEMORY.md. Store only durable facts, preferences, relationships, and ongoing projects—never secrets, credentials, OTPs, or one-off asks. Keep '# 核心记忆' concise and prefer updating existing sections over appending duplicates.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "mode",
                                    JSONObject()
                                        .put("type", "string")
                                        .put(
                                            "enum",
                                            JSONArray()
                                                .put("replace_range")
                                                .put("append")
                                                .put("clear"),
                                        )
                                        .put("description", "replace_range replaces inclusive 1-based lines; append adds a section; clear wipes all memory."),
                                )
                                .put(
                                    "revision",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("minLength", 64)
                                        .put("maxLength", 64)
                                        .put("description", "Optional 64-char SHA-256 optimistic-lock revision from memory_get/memory_write."),
                                )
                                .put(
                                    "start_line",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 1)
                                        .put("description", "Required for replace_range: 1-based start line (inclusive)."),
                                )
                                .put(
                                    "end_line",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 1)
                                        .put("description", "Required for replace_range: 1-based end line (inclusive)."),
                                )
                                .put(
                                    "content",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("maxLength", AgentMemoryStore.MAX_WRITE_CONTENT_CHARS)
                                        .put("description", "Markdown content to write (max 3500 chars); pass empty string with replace_range to delete lines."),
                                ),
                        )
                        .put("required", JSONArray().put("mode")),
                ),
            )
        appendArchiveWriteTools(tools)
    }

    /**
     * 档案层的「取」。
     *
     * 与 MEMORY.md 的分工写进每条描述里，模型才知道什么时候该用哪一层：
     * 精选层每轮都注入所以必须小，档案层不注入所以能长——但档案只在被取回时才回到模型面前。
     */
    private fun appendRecallTool(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "memory_recall",
                description = "Retrieve the long-term archive (not MEMORY.md): entries the agent stored across all past conversations, ranked by word overlap with the query. Call it before saying you do not know something the user may have told you earlier; the archive is not injected automatically, so absence from the current context proves nothing. Leave query empty to list the whole archive newest-first. Each entry carries matched_terms: the query words actually found in it (matched_terms_truncated marks a capped list) - entries that only share a filler character do not show the subject was recorded. query_absent_terms lists query content words that appear nowhere in the archive; treat those as evidence the archive never recorded that subject. Entries with a resource carry title plus path or url and available; read local images with read_image, local files with read_file/read_document, and links with fetch_url. Agent-proposed resources stay pending until the user confirms them; pending_resources reports how many exist and they are not part of the results. Times use \"$EXAMPLE\" with the offset the value carries; feed a `created_local` column back into since/until unchanged.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "query",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 300)
                                    .put("description", "Words to rank archive entries by (Chinese is matched per character and per two-character pair; Latin words case-insensitively). Omit to list by time."),
                            )
                            .put(
                                "kind",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(MemoryArchiveKind.wires))
                                    .put("description", "Keep only entries stored under this kind; an unknown value is rejected instead of treated as no filter."),
                            )
                            .put(
                                "since",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Inclusive lower bound on when an entry was stored, in the house format e.g. $EXAMPLE or ISO-8601 with an offset; a bare date or a bare epoch is rejected. Feed a created_local value back unchanged."),
                            )
                            .put(
                                "until",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Inclusive upper bound on when an entry was stored, same accepted shapes as since: the house format e.g. $EXAMPLE or ISO-8601 with an offset."),
                            )
                            .put(
                                "sort",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(SORTS))
                                    .put("description", "relevance (default) ranks by query match with a small recency bonus; recent sorts by time only and does not use the query at all, in which case the answer carries query_ignored=true. With no query both return newest-first."),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1)
                                    .put("maximum", MAX_RECALL_LIMIT)
                                    .put("description", "Maximum entries to return; default $DEFAULT_RECALL_LIMIT."),
                            )
                            .put(
                                "offset",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put("description", "Entries to skip before this page; continue with the returned next_offset while has_more is true."),
                            ),
                    ),
            ),
        )
    }

    /** 写档案的两条跟随 memoryWritable：关掉写入开关时，模型连"存一条"的口子都不该看到。 */
    private fun appendArchiveWriteTools(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "memory_remember",
                description = "Store one durable fact, or the index of one resource (image, file, link), in the long-term archive. It keeps growing and is only read through memory_recall, so use it for detail that would bloat MEMORY.md: full numbers, addresses, model names, project history, decisions with reasons, dated events. Never store secrets, credentials or verification codes. Write one self-contained sentence per call, understandable on its own years later. The same text twice returns MEMORY_DUPLICATE with the existing id; to correct an entry pass its id in supersedes. For a resource, pass resource with a readable absolute path (image/file) or an http(s) URL (link) and make text state what it is and when it will be reused. Image/file copies are stored privately under the app; links keep only the address. Resource entries stay pending and are not recalled until the user confirms them in the memory page, so say the entry awaits confirmation instead of claiming it is already remembered. Attach only durable references the user asked to keep or that will clearly be reused; never caches, build outputs, one-off intermediates, credential-bearing URLs or private material the user did not ask to keep.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", MAX_ENTRY_TEXT_CHARS)
                                    .put("description", "One self-contained statement, at most $MAX_ENTRY_TEXT_CHARS characters."),
                            )
                            .put(
                                "kind",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray(MemoryArchiveKind.wires))
                                    .put("description", "What kind of statement this is; default \"fact\". Anything outside the enum is rejected."),
                            )
                            .put(
                                "tags",
                                JSONObject()
                                    .put("type", "array")
                                    .put("items", JSONObject().put("type", "string").put("maxLength", MAX_TAG_CHARS))
                                    .put("maxItems", MAX_TAGS_PER_ENTRY)
                                    .put("description", "Up to $MAX_TAGS_PER_ENTRY short labels, each at most $MAX_TAG_CHARS characters; they are searched along with the text."),
                            )
                            .put(
                                "supersedes",
                                JSONObject()
                                    .put("type", "array")
                                    .put("items", JSONObject().put("type", "string"))
                                    .put("description", "Ids of archive entries this one replaces; those entries stop being recalled. Unknown ids fail the whole call so nothing is half-applied."),
                            )
                            .put(
                                "conversation",
                                JSONObject()
                                    .put("type", "string")
                                    .put("maxLength", 64)
                                    .put("description", "Optional id of the conversation this fact came from, stored for provenance but not used for ranking."),
                            )
                            .put(
                                "resource",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "description",
                                        "Optional index of one resource to keep with this memory. Image/file sources are copied into app-private storage, so the original may be deleted afterwards; links keep only the URL. Entries with a resource stay pending until the user confirms them.",
                                    )
                                    .put(
                                        "properties",
                                        JSONObject()
                                            .put(
                                                "type",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("enum", JSONArray().put("image").put("file").put("link"))
                                                    .put("description", "image or file require path; link requires url."),
                                            )
                                            .put(
                                                "path",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 1024)
                                                    .put("description", "Absolute path of an existing readable image or file."),
                                            )
                                            .put(
                                                "url",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 2048)
                                                    .put("description", "http(s) URL for type=link; URLs carrying credentials in the query are rejected."),
                                            )
                                            .put(
                                                "title",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 120)
                                                    .put("description", "Optional short display name; local files default to the file name, links to host and path."),
                                            )
                                            .put(
                                                "mime",
                                                JSONObject()
                                                    .put("type", "string")
                                                    .put("maxLength", 100)
                                                    .put("description", "Optional MIME type. Image validity is checked from the file header, not from this value."),
                                            ),
                                    )
                                    .put("required", JSONArray().put("type")),
                            ),
                    )
                    .put("required", JSONArray().put("text")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "memory_forget",
                description = "Delete one archive entry by id. Only remove something the user asked you to forget, or an entry you are actively replacing (memory_remember with supersedes is the usual way - it retires the old entry in the same call). MEMORY.md and this archive are separate: this never edits the curated file. Unknown id returns MEMORY_ENTRY_NOT_FOUND instead of a silent success.",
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
                                    .put("description", "Exact id from a memory_recall result."),
                            ),
                    )
                    .put("required", JSONArray().put("id")),
            ),
        )
    }

    private const val EXAMPLE = DeviceLocalTime.EXAMPLE
    private val SORTS = listOf("relevance", "recent")
    private const val DEFAULT_RECALL_LIMIT = 8
    private const val MAX_RECALL_LIMIT = 30
    private const val MAX_ENTRY_TEXT_CHARS = MemoryArchiveStore.MAX_ENTRY_TEXT_CHARS
    private const val MAX_TAGS_PER_ENTRY = MemoryArchiveStore.MAX_TAGS_PER_ENTRY
    private const val MAX_TAG_CHARS = MemoryArchiveStore.MAX_TAG_CHARS
}
