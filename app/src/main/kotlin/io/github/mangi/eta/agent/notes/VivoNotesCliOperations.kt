package io.github.mangi.eta.agent.notes

import android.content.Context
import io.github.mangi.eta.agent.phone.NoteContentPaging
import io.github.mangi.eta.agent.phone.PhoneOperation
import io.github.mangi.eta.agent.phone.PhoneOperationFailure
import io.github.mangi.eta.agent.tool.putCursor
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * 便签工具的出口：把本地 HTTP 服务的返回摊成与原生来源同一套形状（`items/count/has_more/next_offset`），
 * 模型不必知道这台机器上便签是从 provider 读的还是从一个本地 HTTP 服务读的。
 *
 * `delete_note` 不在这里：便签的本地接口只有增、改、读、搜，没有删（文档 §3.2 的端点表里就没有 DELETE），
 * 所以那条继续留在 [io.github.mangi.eta.agent.tool.ToolAccessMap] 的本机不可用一档，不拿"移到回收站"糊过去。
 */
internal class VivoNotesCliOperations(private val context: Context) {
    fun execute(tool: String, args: JSONObject): JSONObject = when (tool) {
        "search_notes" -> search(args)
        "read_note" -> read(args)
        "create_note" -> create(args)
        else -> PhoneOperation.failure("UNKNOWN_TOOL", "便签没有这条操作")
    }

    private fun search(args: JSONObject): JSONObject =
        try {
            searchNotes(args)
        } catch (failure: PhoneOperationFailure) {
            // 服务没起来要交回一个失败对象，不能继续往外抛：外层是拿 `code` 决定能不能退回历史索引的，
            // 抛出会绕过那道判断（异常被最外层的 catch 接住），用户只会看到一句错话，连兜底都没了。
            // 令牌与权限的问题不在这里兜——那些要用户自己去便签里修，退回旧索引反而会让他以为数据还是新的。
            if (failure.code == "NOTES_CLI_OFFLINE")
                PhoneOperation.failure(failure.code, failure.message ?: "便签的本地接口没起来")
            else throw failure
        }

    private fun searchNotes(args: JSONObject): JSONObject {
        val query = PhoneOperation.text(args, "query", false, 200)
        val limit = PhoneOperation.integer(args, "limit", 1, 30, 10).toInt()
        val offset = PhoneOperation.integer(args, "offset", 0, 10_000, 0).toInt()
        val sort = PhoneOperation.text(args, "sort", false, 10) ?: "newest"
        if (sort !in setOf("newest", "oldest")) PhoneOperation.error("INVALID_ARGUMENT", "sort 无效")
        val start = optionalTime(args, "start_time")
        val end = optionalTime(args, "end_time")
        if (start != null && end != null && end <= start) {
            PhoneOperation.error("INVALID_ARGUMENT", "结束时间必须晚于开始")
        }

        // 关键词命中只能交给搜索端点：列表端点（文档 §4.5）只给 id/标题/文件夹/时间，连正文和摘要都没有，
        // 拿它当命中结果等于把关键词丢掉。时间筛选、旧→新排序和 100 条之后的翻页这条接口不支持，
        // 只能把命中拿回我们这侧自己排、自己切。
        val source = NotesCliProtocol.searchSource(query, start, end, sort, offset, limit)
        val (rows, capped) = when (source) {
            NotesCliProtocol.SearchSource.SERVER_SEARCH ->
                searchRows(query.orEmpty(), (offset + limit).coerceAtMost(NotesCliProtocol.PAGE_LIMIT)) to false
            NotesCliProtocol.SearchSource.SEARCH_SCAN -> {
                val hits = searchRows(query.orEmpty(), NotesCliProtocol.PAGE_LIMIT)
                hits to (hits.size >= NotesCliProtocol.PAGE_LIMIT)
            }
            NotesCliProtocol.SearchSource.LIST_SCAN -> scanNotes()
        }
        val capNote = when {
            !capped -> null
            source == NotesCliProtocol.SearchSource.SEARCH_SCAN ->
                "关键词只取回前 ${NotesCliProtocol.PAGE_LIMIT} 条命中参与本次排序/筛选，更多的这条接口给不到"
            else -> "只翻了本机前 $MAX_SCAN_ROWS 条便签，更早的没参与筛选"
        }

        val slice = NotesCliProtocol.select(rows, start, end, sort, offset, limit)
        val items = JSONArray()
        slice.rows.forEach { items.put(NotesCliProtocol.note(it)) }
        // 行上的被截列汇总一份到顶层：折叠行摘要读的是结果顶层的 `truncated_fields`，不钻 items。
        val clippedFields = LinkedHashSet<String>()
        for (index in 0 until items.length()) {
            val fields = items.getJSONObject(index).optJSONArray("truncated_fields") ?: continue
            for (position in 0 until fields.length()) clippedFields.add(fields.getString(position))
        }
        return PhoneOperation.ok("search_notes")
            .put("backend", "notes_cli")
            .put("freshness", "live")
            .put("items", items)
            .put("count", items.length())
            .put("has_more", slice.hasMore || capped)
            .put("truncated", capped)
            .putCursor(slice.hasMore, offset + slice.rows.size)
            .put(
                "notice",
                listOfNotNull(
                    capNote,
                    // 列表结果里根本没有正文，不写这句，模型会以为这些便签是空的。
                    if (source == NotesCliProtocol.SearchSource.LIST_SCAN)
                        "这是列表结果，只带标题；正文要按 note_id 用 read_note 取"
                    else null,
                    "加锁笔记不出现在结果里，这是便签接口本身的边界",
                ).joinToString("；"),
            )
            .apply {
                if (clippedFields.isNotEmpty()) put("truncated_fields", JSONArray(clippedFields.toList()))
            }
    }

    /** 搜索端点的行：读不出结构要明说，不许塌成"搜到了 0 条"。 */
    private fun searchRows(query: String, limit: Int): List<JSONObject> {
        val body = request(NotesCliProtocol.searchPath(query, limit), null, "GET")
        return NotesCliProtocol.rows(body)
            ?: PhoneOperation.error("NOTES_CLI_BAD_SHAPE", "便签搜索返回的结构读不出来，这次不算\"没有便签\"")
    }

    /** 翻列表最多翻 [MAX_SCAN_PAGES] 页；触顶如实标 `has_more`，中途出错直接按失败抛出，不交半截结果。 */
    private fun scanNotes(): Pair<List<JSONObject>, Boolean> {
        val collected = mutableListOf<JSONObject>()
        for (page in 1..MAX_SCAN_PAGES) {
            val body = request(NotesCliProtocol.listPath(page, NotesCliProtocol.PAGE_LIMIT), null, "GET")
            val batch = NotesCliProtocol.rows(body)
                ?: PhoneOperation.error("NOTES_CLI_BAD_SHAPE", "便签列表第 $page 页的结构读不出来，本次没有拼出完整结果")
            collected += batch
            val total = runCatching { JSONObject(body).optJSONObject("meta")?.optInt("total", -1) }.getOrNull() ?: -1
            if (batch.size < NotesCliProtocol.PAGE_LIMIT || (total >= 0 && total <= collected.size)) {
                return collected to false
            }
        }
        return collected to (collected.size >= MAX_SCAN_ROWS)
    }

    private fun read(args: JSONObject): JSONObject {
        val id = noteId(PhoneOperation.text(args, "note_id", true, 64)!!)
        val offset =
            PhoneOperation.integer(args, "offset", 0, NoteContentPaging.MAX_OFFSET.toLong(), 0).toInt()
        val body = request(NotesCliProtocol.notePath(id), null, "GET")
        val data = NotesCliProtocol.payload(body)
            ?: PhoneOperation.error("NOTES_CLI_FAILED", "便签返回的内容读不出结构")
        // 先按原样取全文再分页：`note()` 的 contentLimit 会把尾巴切掉且不留痕迹。
        return PhoneOperation.ok("read_note")
            .put("backend", "notes_cli")
            .put("freshness", "live")
            .put("note", NoteContentPaging.page(NotesCliProtocol.note(data, contentLimit = Int.MAX_VALUE), offset))
    }

    private fun create(args: JSONObject): JSONObject {
        val content = PhoneOperation.text(args, "content", true, NotesCliProtocol.MAX_CONTENT_CODE_POINTS)!!
        val title = PhoneOperation.text(args, "title", false, 200)
        val finalTitle = NotesCliProtocol.titleForCreate(title, content)
        if (finalTitle.isBlank()) {
            PhoneOperation.error("INVALID_ARGUMENT", "便签要求标题非空，正文里也没找到能当标题的第一行")
        }
        val body = request("/notes", JSONObject().put("title", finalTitle).put("content", content), "POST")
        val id = NotesCliProtocol.validId(NotesCliProtocol.payload(body)?.optString("id"))
        if (id == null) {
            return PhoneOperation.changed("create_note", false)
                .put("backend", "notes_cli")
                .put("notice", "便签已接受创建但未返回 ID，本次未做读回确认；先查询列表核对，不要重复创建")
        }
        val after = runCatching { request(NotesCliProtocol.notePath(id), null, "GET") }.getOrNull()
        val note = after?.let(NotesCliProtocol::payload)
        val readBack = note?.let { NotesCliProtocol.note(it, contentLimit = NotesCliProtocol.MAX_DETAIL_CHARS) }
        val titleMatched = note?.optString("title") == finalTitle
        // 比对用读回的原文，不用摊给模型的那份——`note()` 里的正文还要按上限截。
        val contentMatched = note?.optString("content") == content
        return PhoneOperation.changed("create_note", note != null && titleMatched)
            .put("backend", "notes_cli")
            .put("note_id", id)
            .put("note", readBack ?: JSONObject.NULL)
            .put("content_matched", contentMatched)
            .put(
                "notice",
                when {
                    note == null -> "创建请求已被接受，但按返回的 ID 读不回便签；先查列表确认再决定是否重来"
                    !contentMatched -> "便签读回的正文与提交内容不一致：接口读回的是纯文本，Markdown 会被转换；标题一致已确认这条便签在"
                    else -> "已按返回的 ID 读回验证"
                },
            )
    }

    /**
     * 一条业务请求：先确保服务在线，再把 HTTP 层的结果换成功/抛错。
     *
     * 返回体只在内存里过一遍，不落盘也不写日志——便签正文是个人的东西。
     */
    private fun request(path: String, payload: JSONObject?, method: String): String {
        if (!VivoNotesCli.ensureOnline(context)) throwOffline()
        val reply = when (method) {
            "POST" -> VivoNotesCli.post(context, path, payload?.toString().orEmpty())
            else -> VivoNotesCli.get(context, path)
        } ?: throwOffline()
        val accepted = if (method == "POST") reply.status in 200..299 else reply.status == 200
        if (!accepted) throw failure(reply)
        return reply.body
    }

    private fun failure(reply: VivoNotesCli.Reply): Nothing {
        val code = NotesCliProtocol.errorCode(reply.status, reply.body)
        if (code.startsWith("NOTES_CLI_TOKEN")) VivoNotesCli.dropRememberedPort(context)
        PhoneOperation.error(code, NotesCliProtocol.failureMessage(code))
    }

    private fun throwOffline(): Nothing = PhoneOperation.error(
        "NOTES_CLI_OFFLINE",
        "便签的本地接口没起来：在便签「设置 → 关于 → CLI」里确认总开关已开启，或在 Eta 的权限页重填令牌",
    )

    private fun noteId(raw: String): String =
        NotesCliProtocol.validId(raw)
            ?: PhoneOperation.error("INVALID_ARGUMENT", "note_id 必须是便签返回的原始 ID")

    private fun optionalTime(args: JSONObject, key: String): Long? {
        if (!args.has(key)) return null
        val raw = args.opt(key) as? String
            ?: PhoneOperation.error("INVALID_ARGUMENT", "$key 必须是文本")
        return DeviceLocalTime.parse(raw)?.toEpochMilli()
            ?: PhoneOperation.error("INVALID_ARGUMENT", "$key 认「${DeviceLocalTime.EXAMPLE}」这种写法，也认带时区偏移的 ISO 8601")
    }

    companion object {
        /** 列表最多翻 3 页（每页上限见 [NotesCliProtocol.PAGE_LIMIT]）；触顶就如实标 `truncated`。 */
        private const val MAX_SCAN_PAGES = 3
        private const val MAX_SCAN_ROWS = NotesCliProtocol.PAGE_LIMIT * MAX_SCAN_PAGES

        /** 这三条走便签自己的接口；`delete_note` 没有对应端点，继续留在原来的（本机不通的）路径上。 */
        private val handled = setOf("search_notes", "create_note", "read_note")

        fun handles(context: Context, tool: String): Boolean =
            tool in handled && VivoNotesCli.configured(context)
    }
}
