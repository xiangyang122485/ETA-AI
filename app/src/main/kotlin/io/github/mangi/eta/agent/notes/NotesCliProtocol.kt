package io.github.mangi.eta.agent.notes

import io.github.mangi.eta.core.DeviceLocalTime
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject

/**
 * vivo 原子笔记（5.4.5+）自带一个只监听 `127.0.0.1` 的本地 HTTP 服务，读写便签都走它。
 *
 * 这台机器上便签的两条 provider 都没导出（uid 2000 下 `content query` 一律 Could not find provider），
 * 私有目录又要有 root 才读得到，所以这条正门是唯一通路。这里只放与 Android 无关的协议细节——
 * URL、参数、错误码、字段换算——真机那侧（唤醒 Provider、OkHttp）留在 [VivoNotesCli]。
 *
 * 依据是笔记 App 附带的 `notes-LocalHttp-development.md`。
 */
internal object NotesCliProtocol {
    /** 服务默认端口；实际端口以唤醒 Provider 回执与端口文件为准。 */
    const val DEFAULT_PORT = 18080

    /** 唤醒口令是文档里的固定字符串，只用来过滤系统扫描器的误触发，不是密钥。 */
    const val WAKE_TOKEN = "notes_cli_wake"

    /** 内销/外销包名不同，authority 与权限名都跟着 applicationId 走。 */
    val packages = listOf("com.android.notes", "com.vivo.notes")

    /** 端口文件在共享存储里，Android 13+ 常被拦掉，读不到就回默认端口。 */
    const val PORT_FILE = "Documents/notes-cli/notes-cli-port"

    /** 列表和搜索的端点都一次最多 100 条（文档 §3.2 的 `limit` 上限），超过就得翻页。 */
    const val PAGE_LIMIT = 100

    /** 列表/搜索里单字段的上限（与原生搜索来源一致）。 */
    const val MAX_FIELD_CHARS = 1500

    /** `read_note` 的上限对齐原生便签读取（`NoteOperations.read` 用 24000），不能比原来能读的还少。 */
    const val MAX_DETAIL_CHARS = 24_000

    /** 便签的 GUID 形如 `n810e769e`，会直接拼进 URL 路径，所以先按白名单挡掉斜杠与 `..`。 */
    private val idPattern = Regex("[A-Za-z0-9_-]{1,64}")

    /** 便签标题最长 64 字符（文档 §4.7），正文按创建请求的上限。 */
    const val MAX_TITLE_CODE_POINTS = 64
    const val MAX_CONTENT_CODE_POINTS = 20_000

    fun baseUrl(port: Int): String = "http://127.0.0.1:$port/api/v1"

    fun wakeUri(packageName: String): String =
        "content://$packageName.cli.wake/wake?cli_token=$WAKE_TOKEN"

    fun permissionName(packageName: String): String = "$packageName.cli.permission.WAKE"

    fun portFromText(raw: String?): Int? =
        raw?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 }

    fun validId(raw: String?): String? = raw?.takeIf { idPattern.matches(it) }

    fun listPath(page: Int, limit: Int): String = "/notes?limit=$limit&page=$page"

    fun searchPath(query: String, limit: Int): String =
        "/notes/search?query=${encode(query)}&limit=$limit"

    fun notePath(id: String): String = "/notes/$id"

    /**
     * `URLEncoder` 把空格写成 `+`，而 `+` 只有按表单编码解析才等于空格；
     * 换成 `%20` 两种解析都能读对，搜索关键词里的空格才不会变成加号。
     */
    fun encode(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    /** `/health` 免鉴权，用它判断服务在不在线；连接被拒或超时由调用方按离线处理。 */
    fun isHealthy(body: String?): Boolean =
        rootStatus(body) == "success" && payload(body)?.optString("status") == "ok"

    fun rootStatus(body: String?): String? =
        runCatching { JSONObject(body ?: "").optString("status") }.getOrNull()

    fun payload(body: String?): JSONObject? =
        runCatching { JSONObject(body ?: "").optJSONObject("data") }.getOrNull()

    /**
     * 列表/搜索的行。返回 null 表示**没读到**（不是 JSON、`data` 不是数组、整批都不是对象），
     * 返回空列表才表示"读到了，便签里确实没有"。这两件事必须分开：服务端一改版就把解析失败报成
     * "你一条便签都没有"，是拿用户的私有数据替他下错结论。
     */
    fun rows(body: String?): List<JSONObject>? {
        val data = runCatching { JSONObject(body ?: "").optJSONArray("data") }.getOrNull() ?: return null
        val parsed = (0 until data.length()).mapNotNull(data::optJSONObject)
        return if (data.length() > 0 && parsed.isEmpty()) null else parsed
    }

    fun serverErrorCode(body: String?): String? =
        runCatching { JSONObject(body ?: "").optJSONObject("error")?.optString("code") }.getOrNull()

    /** 文档 §3.4 的错误码翻译成 Eta 自己的码；令牌问题与开关没开必须分开，用户的下一步动作不一样。 */
    fun errorCode(status: Int, body: String?): String = when {
        status == 401 && serverErrorCode(body) == "TOKEN_EXPIRED" -> "NOTES_CLI_TOKEN_EXPIRED"
        status == 401 -> "NOTES_CLI_TOKEN_INVALID"
        status == 403 && serverErrorCode(body) == "FOLDER_FORBIDDEN" -> "NOTES_CLI_FOLDER_FORBIDDEN"
        status == 403 -> "NOTES_CLI_SCOPE_DENIED"
        status == 404 -> "NOTES_CLI_NOT_FOUND"
        status == 400 -> "NOTES_CLI_REJECTED"
        status in 500..599 -> "NOTES_CLI_SERVER_ERROR"
        else -> "NOTES_CLI_FAILED"
    }

    fun failureMessage(code: String): String = when (code) {
        "NOTES_CLI_TOKEN_EXPIRED" -> "便签令牌已过期，请在便签的 CLI 页里重新复制令牌并填回来"
        "NOTES_CLI_TOKEN_INVALID" -> "便签令牌无效，请在便签「设置 → 关于 → CLI」里复制令牌重填"
        "NOTES_CLI_SCOPE_DENIED" -> "该令牌不具备读写权限，请在便签应用内新建具备读写权限的令牌"
        "NOTES_CLI_FOLDER_FORBIDDEN" -> "该令牌未被授权访问该文件夹"
        "NOTES_CLI_NOT_FOUND" -> "便签里没有这条记录"
        "NOTES_CLI_REJECTED" -> "便签拒绝了请求（标题为空或超长）"
        "NOTES_CLI_SERVER_ERROR" -> "便签服务内部出错，本次没有拿到结果"
        else -> "便签本地接口调用失败"
    }

    /** 摘要里的 `<em>会议</em>` 是高亮标记，给模型纯文本就好。 */
    fun stripHighlight(value: String?): String? =
        value?.replace("<em>", "")?.replace("</em>", "")

    /**
     * 列表与搜索的正文按 [MAX_FIELD_CHARS] 截；`read_note` 是明确要读一条便签，
     * 上限要和原生来源对齐（`NoteOperations.read` 用的是 24000），否则这条工具会比原来能读的还少。
     * 被截短的列写进 `truncated_fields`。
     */
    fun note(
        row: JSONObject,
        zone: ZoneId = ZoneId.systemDefault(),
        contentLimit: Int = MAX_FIELD_CHARS,
    ): JSONObject {
        val snippet = stripHighlight(row.optString("snippet")).orEmpty()
        val content = row.optString("content")
        return JSONObject()
            .put("note_id", row.optString("id"))
            .put("title", row.opt("title") ?: JSONObject.NULL)
            .put("folder", row.opt("folder") ?: row.opt("parent_id") ?: JSONObject.NULL)
            .put("updated_at", row.opt("updated") ?: JSONObject.NULL)
            .put("updated_local", localTime(row.optLong("updated", -1L), zone))
            .also { out ->
                // 列表与搜索结果只有 snippet，详情才有 content；空字段留着只会让模型以为正文是空的。
                val clipped = mutableListOf<String>()
                if (content.isNotEmpty()) {
                    val kept = content.take(contentLimit)
                    out.put("content", kept)
                    if (kept.length < content.length) clipped.add("content")
                }
                if (snippet.isNotEmpty()) {
                    val kept = snippet.take(MAX_FIELD_CHARS)
                    out.put("snippet", kept)
                    if (kept.length < snippet.length) clipped.add("snippet")
                }
                // 截了哪一列必须点名：模型只看结果时，1500 字的开头和整篇正文长得一样。
                if (clipped.isNotEmpty()) out.put("truncated_fields", JSONArray(clipped.toList()))
            }
    }

    private fun localTime(epochMillis: Long, zone: ZoneId): Any =
        if (epochMillis <= 0L) JSONObject.NULL else DeviceLocalTime.of(Instant.ofEpochMilli(epochMillis), zone)

    /**
     * 便签要求标题非空且不超过 64 字符，而工具参数里 `title` 是可选的。
     * 缺标题就拿正文第一行顶上，超了就按码点截——截在 64 个字符以内是系统的要求，不是我们自己加的。
     */
    fun titleForCreate(title: String?, content: String): String {
        val candidate = title?.takeIf { it.isNotBlank() }
            ?: content.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty()
        val trimmed = candidate.trim()
        if (trimmed.codePointCount(0, trimmed.length) <= MAX_TITLE_CODE_POINTS) return trimmed
        var index = 0
        var kept = 0
        val builder = StringBuilder()
        while (index < trimmed.length && kept < MAX_TITLE_CODE_POINTS) {
            val codePoint = trimmed.codePointAt(index)
            builder.appendCodePoint(codePoint)
            index += Character.charCount(codePoint)
            kept++
        }
        return builder.toString()
    }

    /**
     * 便签的时间筛选、排序和翻页都得在我们这侧做：它的列表接口只给 `page/limit`，没有时间和排序参数。
     *
     * 没有 `updated` 的记录不参与时间命中——按"读不到时间"处理，不按 0 年处理；
     * 排序时同样一律排到末尾，因为让它按 `-1` 参与升序就等于宣称"这是最旧的一条便签"。
     */
    class Slice(val rows: List<JSONObject>, val hasMore: Boolean)

    fun select(
        rows: List<JSONObject>,
        start: Long?,
        end: Long?,
        sort: String,
        offset: Int,
        limit: Int,
    ): Slice {
        val matched = rows.filter { row ->
            val updated = row.optLong("updated", -1L)
            (start == null || updated >= start) && (end == null || updated in 0 until end)
        }
        val undatedLast = compareBy<JSONObject> { it.optLong("updated", -1L) < 0L }
        val byTime = if (sort == "oldest") {
            compareBy({ it.optLong("updated", -1L) }, { it.optString("id") })
        } else {
            compareByDescending<JSONObject> { it.optLong("updated", -1L) }
        }
        val ordered = matched.sortedWith(undatedLast.then(byTime))
        val page = ordered.drop(offset.coerceAtLeast(0)).take(limit)
        return Slice(page, ordered.size - offset > limit)
    }

    /** 任何要回给模型或写进日志的文本都不能带令牌，异常原文常常把整条请求地址抄出来。 */
    fun redact(value: String?, token: String): String {
        if (value == null) return ""
        if (token.isBlank()) return value
        return value.replace(token, "***")
    }

    /**
     * 一次搜索该撞哪个端点。
     *
     * 文档 §4.5：列表接口只回 `id/title/folder/updated`，**既没有正文也没有摘要**；
     * §4.9：只有搜索接口回 `snippet`。所以关键词命中只能由搜索端点做，列表端点连比什么都不知道。
     */
    enum class SearchSource {
        /** 直接拿搜索端点的前 `offset+limit` 条，切片都由服务端做完。 */
        SERVER_SEARCH,

        /** 没有关键词：排序/时间筛选只能在列表翻页的结果上做。 */
        LIST_SCAN,

        /** 有关键词但要按时间或旧→新筛、或要翻到第 100 条之后：拿搜索端点封顶的 100 条回来自己做。 */
        SEARCH_SCAN,
    }

    fun searchSource(query: String?, start: Long?, end: Long?, sort: String, offset: Int, limit: Int): SearchSource =
        when {
            query.isNullOrBlank() -> SearchSource.LIST_SCAN
            start == null && end == null && sort != "oldest" && offset + limit <= PAGE_LIMIT ->
                SearchSource.SERVER_SEARCH
            else -> SearchSource.SEARCH_SCAN
        }
}
