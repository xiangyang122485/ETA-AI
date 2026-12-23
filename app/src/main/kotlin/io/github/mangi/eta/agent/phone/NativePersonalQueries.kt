package io.github.mangi.eta.agent.phone

import android.net.Uri
import io.github.mangi.eta.agent.context.PersonalContextTimeUnit
import io.github.mangi.eta.agent.tool.putCursor
import io.github.mangi.eta.core.Android17OtpDelay
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/** 原始个人数据使用固定字段与绑定参数；调用方不能提供 URI 或 SQL。 */
internal class NativePersonalQueries(
    private val resolver: PhoneProviderAccess,
    private val userId: Int,
) {
    data class Source(
        val uri: String,
        val columns: List<String>,
        val search: List<String>,
        val order: String,
        val time: String,
        val millis: Boolean,
        val where: String? = null,
        /** 主时间列之外还要额外换算成本地时间的列（列名 → 是否毫秒）。这些列不参与时间窗筛选。 */
        val extraTimes: Map<String, Boolean> = emptyMap(),
    )

    fun execute(tool: String, args: JSONObject): JSONObject {
        if (args.has("current_only")) PhoneOperation.boolean(args, "current_only")
        if (args.has("match") && args.optString("match") != "name")
            PhoneOperation.error("INVALID_ARGUMENT", "当前数据源不支持此检索方式")
        val source = sources.getValue(tool)
        val query = PhoneOperation.text(args, "query", false, 200)
        val limit = PhoneOperation.integer(args, "limit", 1, 30, 10).toInt()
        val offset = PhoneOperation.integer(args, "offset", 0, 10000, 0).toInt()
        val sort = PhoneOperation.text(args, "sort", false, 10) ?: "newest"
        if (sort !in setOf("newest", "oldest")) PhoneOperation.error("INVALID_ARGUMENT", "sort 无效")
        val clauses = mutableListOf<String>()
        val values = mutableListOf<String>()
        source.where?.let(clauses::add)
        query?.takeIf(String::isNotBlank)?.let {
            val keyword = "%${it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")}%"
            clauses +=
                source.search.joinToString(" OR ", "(", ")") { name ->
                    values += keyword
                    "$name LIKE ? ESCAPE '\\'"
                }
        }
        val start = PhoneOperation.text(args, "start_time", false, 64)?.let(::parseTime)
        val end = PhoneOperation.text(args, "end_time", false, 64)?.let(::parseTime)
        if (start != null && end != null && end <= start)
            PhoneOperation.error("INVALID_ARGUMENT", "结束时间必须晚于开始")
        if (source.time.isBlank() && (start != null || end != null))
            PhoneOperation.error("TIME_FILTER_UNSUPPORTED", "此来源没有可靠的时间字段")
        val bounds =
            (if (source.millis) PersonalContextTimeUnit.MILLISECONDS
                else PersonalContextTimeUnit.SECONDS)
                .toBounds(start, end)
        bounds.startInclusive?.let {
            clauses += "${source.time} >= ?"
            values += it.toString()
        }
        bounds.endExclusive?.let {
            clauses += "${source.time} < ?"
            values += it.toString()
        }
        val base = Uri.parse(source.uri)
        val uri =
            if (resolver.userQualifiedAuthority) {
                base.buildUpon().authority("$userId@${base.authority}").build()
            } else {
                base
            }
        val order = source.order + if (sort == "oldest") " ASC" else " DESC"
        val cursor =
            resolver.query(
                uri,
                source.columns.toTypedArray(),
                clauses.takeIf { it.isNotEmpty() }?.joinToString(" AND "),
                values.toTypedArray(),
                order,
            ) ?: PhoneOperation.error("PERSONAL_DATA_UNAVAILABLE", "个人数据源没有返回可读取结果")
        val items = JSONArray()
        val clippedFields = linkedSetOf<String>()
        var more = false
        var truncated = false
        var budget = 40000
        cursor.use { c ->
            if (offset > 0) c.moveToPosition(offset - 1)
            while (c.moveToNext()) {
                if (items.length() >= limit) {
                    more = true
                    break
                }
                val row = JSONObject()
                val rowClipped = mutableListOf<String>()
                source.columns.forEach { name ->
                    val index = c.getColumnIndex(name)
                    val raw = if (index < 0 || c.isNull(index)) null else c.getString(index)
                    if (raw != null && raw.length > 1500) {
                        truncated = true
                        rowClipped += name
                    }
                    row.put(name, raw?.take(1500) ?: JSONObject.NULL)
                }
                if (tool == "search_media")
                    row.put("uri", "content://media/external/images/media/${row.optString("_id")}")
                if (tool == "search_contacts") row.put("contact_id", row.optString("_id"))
                if (tool == "search_notes") row.put("note_id", row.optString("local_id"))
                // 通话记录的 type 是系统里的数字枚举，模型容易把 2 读成"未接"之外的一切；这里逐行翻成标签。
                if (tool == "search_call_history")
                    row.put("type_label", CALL_TYPES[row.optString("type")] ?: "unknown")
                attachLocalTimes(row, source)
                val size = row.toString().length
                if (size > budget) {
                    more = true
                    truncated = true
                    break
                }
                budget -= size
                clippedFields += rowClipped
                items.put(row)
            }
        }
        return PhoneOperation.ok(tool)
            .put("backend", "native_provider")
            .put("freshness", "live")
            .put("items", items)
            .put("count", items.length())
            .put("has_more", more)
            .put("truncated", truncated)
            .put("truncated_fields", JSONArray(clippedFields.toList()))
            .putCursor(more, offset + items.length())
            .also { result ->
                // Android 17 起含动态密码的短信延迟约 3 小时才可读；空结果要讲，非空更要讲——
                // 被扣住的那条根本不在这一页里，"查到了"完全可能是更早的一条，模型得当心过期码。
                if (tool == "search_messages" && Android17OtpDelay.applies) {
                    result.put(
                        "notice",
                        "Android 17 起系统会把含动态密码的短信延迟约 3 小时才允许程序读取；" +
                            "结果里没有验证码，不等于没有收到，读到的也可能不是最新一条，请按每行的 date_local 判断新旧",
                    )
                }
            }
    }

    /**
     * 入参必须认我们自己发出去的那一列：`*_local` 用的是本家写法（空格分隔、偏移跟在后面），
     * 模型照着结果里看到的写法回填 start_time/end_time，只认带 `T` 的 ISO 会把合法输入判成非法参数，
     * 报错看上去还像它写错了。这一条在离机沙箱里就是差分项：同一时刻两种写法都得进同一个窗口。
     */
    private fun parseTime(value: String) = DeviceLocalTime.parse(value)
        ?: PhoneOperation.error("INVALID_ARGUMENT", "时间认「${DeviceLocalTime.EXAMPLE}」这种写法，也认带时区偏移的 ISO 8601")

    /**
     * 裸 epoch 值不能直接交给模型：13 位毫秒和 10 位秒在不同来源里混着用，换算时区全靠它自己猜，
     * 猜错就讲成别的时间。这里按来源登记的时间列统一补 `*_local`（设备时区），原始列一律保留，
     * 筛选与排序照旧走裸值。单位取自 [Source.millis]/[Source.extraTimes]——也就是时间窗筛选
     * 已经在用的同一份登记，两处不会出现"筛选按秒、显示按毫秒"这种自相矛盾。
     */
    private fun attachLocalTimes(row: JSONObject, source: Source) {
        if (source.time.isNotBlank()) attachLocal(row, source.time, source.millis)
        source.extraTimes.forEach { (column, millis) -> attachLocal(row, column, millis) }
    }

    private fun attachLocal(row: JSONObject, column: String, millis: Boolean) {
        if (millis) DeviceLocalTime.attachMillis(row, column) else DeviceLocalTime.attachSeconds(row, column)
    }

    fun probe(tool: String): Boolean {
        val s = sources.getValue(tool)
        val base = Uri.parse(s.uri)
        return resolver
            .query(
                base.buildUpon().authority("$userId@${base.authority}").build(),
                s.columns.toTypedArray(),
                "0",
                null,
                null,
            )
            ?.use { true } ?: false
    }

    companion object {
        private fun columns(value: String) = value.split(',')

        /** CallLog.Calls.TYPE 的系统枚举值，按官方定义逐个对号。 */
        private val CALL_TYPES =
            mapOf(
                "1" to "outgoing",
                "2" to "incoming",
                "3" to "missed",
                "4" to "voicemail",
                "5" to "rejected",
                "6" to "blocked",
                "7" to "answered_externally",
            )

        val sources =
            mapOf(
                "search_media" to
                    Source(
                        "content://media/external/images/media",
                        columns(
                            "_id,_display_name,mime_type,relative_path,datetaken,date_added,date_modified,_size"
                        ),
                        columns("_display_name,relative_path"),
                        "date_added",
                        "date_added",
                        false,
                        extraTimes = mapOf("datetaken" to true, "date_modified" to false),
                    ),
                "search_files" to
                    Source(
                        "content://media/external/file",
                        columns("_id,_display_name,mime_type,relative_path,date_modified,_size"),
                        columns("_display_name,relative_path"),
                        "date_modified",
                        "date_modified",
                        false,
                        "media_type=0",
                    ),
                "search_audio" to
                    Source(
                        "content://media/external/audio/media",
                        columns(
                            "_id,title,_display_name,artist,album,relative_path,duration,date_modified"
                        ),
                        columns("title,_display_name,artist"),
                        "date_modified",
                        "date_modified",
                        false,
                    ),
                "search_recordings" to
                    Source(
                        "content://media/external/audio/media",
                        columns("_id,title,_display_name,relative_path,duration,date_modified"),
                        columns("title,_display_name,relative_path"),
                        "date_modified",
                        "date_modified",
                        false,
                        "relative_path LIKE '%Record%'",
                    ),
                "search_contacts" to
                    Source(
                        "content://com.android.contacts/contacts",
                        columns(
                            "_id,display_name,lookup,has_phone_number,contact_last_updated_timestamp"
                        ),
                        columns("display_name"),
                        "contact_last_updated_timestamp",
                        "contact_last_updated_timestamp",
                        true,
                    ),
                "search_messages" to
                    Source(
                        "content://sms",
                        columns("_id,thread_id,address,body,date,type,read"),
                        columns("address,body"),
                        "date",
                        "date",
                        true,
                    ),
                "search_call_history" to
                    Source(
                        "content://call_log/calls",
                        columns("_id,number,name,date,duration,type"),
                        columns("number,name"),
                        "date",
                        "date",
                        true,
                    ),
                // 2026-10-27 23:55 实测：`content://downloads/all_downloads` 在 uid 2000 下报
                // SecurityException: requires android.permission.ACCESS_ALL_DOWNLOADS（signature|privileged，
                // 普通 App 和 shell 都拿不到），但 MediaStore 自己的下载集合完全可读：本机 760 行、
                // 逐行带 title/mime_type/_size/date_modified（秒），zip 与 tar.gz 都在，删除不会留幽灵行。
                // 语义差别要认：这里给的是"下载目录里的文件"，没有 DownloadManager 的任务状态与进度。
                "search_downloads" to
                    Source(
                        "content://media/external/downloads",
                        columns(
                            "_id,title,description,mime_type,_data,_size,date_modified,is_download,is_pending"
                        ),
                        columns("title,description,_data"),
                        "date_modified",
                        "date_modified",
                        false,
                        "is_download=1",
                    ),
                "search_notes" to
                    Source(
                        "content://com.nearme.note/rich_notes",
                        columns("local_id,raw_title,raw_text,update_time,create_time,folder_id"),
                        columns("raw_title,raw_text"),
                        "update_time",
                        "update_time",
                        true,
                        "deleted=0 AND recycle_time=0 AND encrypted=0",
                        extraTimes = mapOf("create_time" to true),
                    ),
                "search_recording_summaries" to
                    Source(
                        "content://com.coloros.soundrecorder.provider/summary",
                        columns("_id,record_uuid,note_content,note_state,media_id,media_path"),
                        columns("note_content,media_path"),
                        "_id",
                        "",
                        true,
                    ),
                // ColorOS 专有来源。这里登记的单位是毫秒，与时间窗筛选用的是同一份声明；本机（vivo）
                // 装不上这个提供器，所以单位没在真机上核过。*_local 只是照同一假设换算，
                // 不会引入比筛选更错的口径——真要纠正，改这一处即可，两处一起跟着变。
                "search_coloros_recordings" to
                    Source(
                        "content://com.coloros.soundrecorder.provider/records",
                        columns(
                            "_id,display_name,_data,duration,date_modified,record_type,relative_path"
                        ),
                        columns("display_name,_data,relative_path"),
                        "date_modified",
                        "date_modified",
                        true,
                        "deleted=0 AND is_recycle=0",
                    ),
            )
    }
}
