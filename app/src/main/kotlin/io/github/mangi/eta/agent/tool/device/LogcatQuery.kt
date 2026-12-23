package io.github.mangi.eta.agent.tool.device

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.core.DeviceLocalTime
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.agent.tool.Bound

/** 日志是环形缓冲区中的有界样本，返回范围不能被理解成设备全部历史。 */
internal class LogcatQuery(
    private val executeRoot: (String) -> BoundedRootCommandExecutor.Result,
) {
    fun execute(args: JSONObject): JSONObject {
        // 三个数量参数都先按"收得回来"核一遍：`optInt` 把 `"abc"`、`"2"` 当成缺席，
        // 于是模型要的那一页被换成默认页，而下面的范围检查看不见这次替换（同 #177 那一族）。
        // 上界给到 Int.MAX_VALUE：越界的偏移只原样回显，不夹掉——夹掉等于悄悄改变要的那一页。
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("max_lines", 1, 500),
            Bound("scan_lines", 1, 50_000),
            Bound("offset_lines", 0, Int.MAX_VALUE),
        )?.let { return DeviceToolContract.failure("INVALID_ARGUMENT", it) }
        val maxLines = args.optInt("max_lines", 200)
        val scanLines = args.optInt("scan_lines", 2_000)
        val offsetLines = args.optInt("offset_lines", 0).coerceAtLeast(0)
        val pid = if (args.has("pid")) args.optInt("pid", -1) else null
        val uid = if (args.has("uid")) args.optInt("uid", -1) else null
        val tag = args.optString("tag")
        val level = args.optString("level", "V")
        val buffer = args.optString("buffer", "default")
        val query = args.optString("query").trim()
        val sinceText = args.optString("since")
        val excludeTags = excludedTags(args.optString("exclude_tags")) ?: return invalidExclusions()
        val excludePids = excludedPids(args.optString("exclude_pids")) ?: return invalidExclusions()
        val withStats = args.optBoolean("stats", false)
        if (maxLines !in 1..500 || scanLines !in 1..50_000 || (pid != null && pid <= 0) || (uid != null && uid <= 0) ||
            (tag.isNotEmpty() && !TAG.matches(tag)) || level !in LEVELS || buffer !in BUFFERS || query.length > 200 || sinceText.length > 64
        ) return DeviceToolContract.failure(
            "INVALID_ARGUMENT",
            "日志数量、PID、UID、tag、level、buffer 或排除条件参数无效",
        )
        if (args.has("user_id")) {
            return DeviceToolContract.failure("USER_SCOPE_UNSUPPORTED", "系统日志按设备采集，不支持用 user_id 隔离；请按 PID 或 tag 筛选")
        }
        val since = if (sinceText.isEmpty()) null else DeviceLocalTime.parse(sinceText)
            ?: return DeviceToolContract.failure(
                "INVALID_ARGUMENT",
                "since 认「${DeviceLocalTime.EXAMPLE}」这种写法，也认带时区偏移的 ISO 8601，例如 2026-10-05T08:00:00Z",
            )
        val filter = if (tag.isEmpty()) "*:$level" else "$tag:$level"
        // 采集一律按时间窗口，不再让 `-t <行数>` 决定深度：
        // ① 本机（vivo Android 17）实测 `-t 5` 经常回 0 行、`-t 200` 只回 21–38 行——计数线在活环形缓冲上不稳；
        // ② 输入法刷屏时"最近 2000 行"只覆盖几十秒，等于把更早的真实事故挡在窗外。
        // 给了 since 就只捞这个窗口；没给就把整个环形缓冲交给设备侧 tail 留下最新的 scan_lines 行。
        // 再套一层 tail -c：按字节保留最新那段，既不会把最新的日志截掉，也守住 executor 的 2 MB 上限。
        // logcat 的 -t 认设备本地时间；按调用当时解析时区，系统改时区后同一串不会被钉在旧偏移上。
        val boundary = since?.let { LOGCAT_TIME.format(it.atZone(ZoneId.systemDefault())) }
            ?: WHOLE_RING_BOUNDARY
        val command = buildString {
            append("logcat -d -v epoch")
            // -t 只作用于它之前已经选好的缓冲区；写在本机实测那种顺序会一条都不返回。
            append(" -b ").append(DeviceToolContract.quote(buffer))
            append(" -t ").append(DeviceToolContract.quote(boundary))
            pid?.let { append(" --pid=").append(it) }
            uid?.let { append(" --uid=").append(it) }
            append(' ').append(DeviceToolContract.quote(filter))
            if (tag.isNotEmpty()) append(" '*:S'")
            append(" | tail -n ").append(scanLines)
            append(" | tail -c ").append(MAX_CAPTURE_BYTES)
        }
        val result = executeRoot(command)
        if (!result.ok) return DeviceToolContract.failure(
            result.errorCode.ifBlank { if (result.timedOut) "COMMAND_TIMEOUT" else "LOGCAT_QUERY_FAILED" },
            "日志采集失败；设备可能不支持此筛选参数，或当前执行身份无权读取",
        ).put("exit_code", result.exitCode)
        val rawLines = result.stdout.lineSequence().filter { it.isNotBlank() && !it.startsWith("---------") }.toList()
        if (rawLines.isEmpty()) {
            /**
             * 空输出有两种完全不同的意思，本机实测过前者：adb 通道刚建立或设备限流时 logcat 回 rc=0 但零字节。
             * 不加这一层判据，模型会把"这次没读到"报成"设备上没有相关日志"。
             *
             * 探活故意不带任何筛选条件：缓冲区读得到却说这次零行，才说明是筛选没命中。
             */
            val probe = runCatching { executeRoot(livenessProbe(buffer)) }.getOrNull()
            val readable = probe != null && probe.ok &&
                probe.stdout.lineSequence().any { it.isNotBlank() && !it.startsWith("---------") }
            if (!readable) return DeviceToolContract.failure(
                "LOGCAT_SAMPLE_UNREADABLE",
                "这次没有读到任何日志样本：设备可能限流，或特权通道刚建立。不能据此判断没有相关日志，请重试一次，" +
                    "必要时换 buffer 或按 pid 缩小范围。",
            ).put("buffer", buffer).put("exit_code", probe?.exitCode ?: JSONObject.NULL)
        }
        val parsed = rawLines.mapNotNull(::parseLine)
        // 排除是调用方明确的筛选意图，不是截断：单独报数，别让它混进 complete_within_scan。
        val excludedLines = parsed.count { it.tag in excludeTags || it.pid in excludePids }
        val matches = parsed.filter { line ->
            line.tag !in excludeTags && line.pid !in excludePids &&
                (pid == null || line.pid == pid) && (tag.isEmpty() || line.tag == tag) &&
                LEVELS.indexOf(line.level) >= LEVELS.indexOf(level) &&
                (since == null || line.instant >= since) &&
                (query.isEmpty() || line.raw.contains(query, ignoreCase = true))
        }
        var textChars = 0
        var clippedLines = 0
        val selected = mutableListOf<Line>()
        // 日志按"最新在前"翻页。报了 has_more 就得同时给出接着读的路径：
        // 只旗标不给游标，等于承认样本里还有匹配却没法取回，跟把内容丢掉没有区别。
        val newestFirst = matches.asReversed().drop(offsetLines)
        for (line in newestFirst) {
            if (selected.size >= maxLines) break
            val visible = line.raw.take(MAX_LINE_CHARS)
            if (textChars + visible.length > MAX_RESULT_CHARS) break
            if (visible.length < line.raw.length) clippedLines++
            selected += line.copy(raw = visible)
            textChars += visible.length
        }
        selected.reverse()
        val unparsed = rawLines.size - parsed.size
        // tail -c 命中上限时，被砍掉的是窗口里更旧的那头；据此把 scan_limited 说完整。
        val byteCapped = result.stdout.toByteArray(Charsets.UTF_8).size >= MAX_CAPTURE_BYTES - 8
        val scanLimited = rawLines.size >= scanLines || byteCapped
        val hasMore = selected.size < newestFirst.size
        val stats = if (withStats) executeRoot("logcat -g -b ${DeviceToolContract.quote(buffer)}") else null
        return JSONObject()
            .put("ok", true).put("tool", "get_logcat").put("scope", "device").put("format", "epoch")
            .put("buffer", buffer).put("pid", pid ?: JSONObject.NULL).put("uid", uid ?: JSONObject.NULL)
            .put("tag", tag.ifEmpty { null } ?: JSONObject.NULL).put("level", level)
            // 回显按本家写法：这里发 UTC 的 ISO，模型下一轮照抄回来虽然也认，但同一轮里两种写法
            // 会让它以为"筛选起点"和"结果里的时间"是两回事。
            .put("since", since?.let(DeviceLocalTime::of) ?: JSONObject.NULL)
            .put("capture_mode", if (since == null) "count" else "since")
            .put("exclude_tags", JSONArray(excludeTags.toList()))
            .put("exclude_pids", JSONArray(excludePids.toList()))
            .put("scan_limit", scanLines).put("scanned_lines", parsed.size).put("excluded_lines", excludedLines)
            .put("capture_byte_limit", MAX_CAPTURE_BYTES).put("capture_byte_capped", byteCapped)
            .put("matched_lines", matches.size).put("count", selected.size)
            .put("lines", JSONArray(selected.map(Line::raw)))
            .put("offset_lines", offsetLines).put("has_more", hasMore).put("scan_limited", scanLimited)
            .put("capture_truncated", result.truncated)
            .put("unparsed_lines", unparsed).put("clipped_lines", clippedLines)
            .put("truncated", result.truncated || scanLimited || hasMore || clippedLines > 0 || unparsed > 0)
            .put("complete_within_scan", !result.truncated && !hasMore && clippedLines == 0 && unparsed == 0)
            .put("history_complete", false)
            .put("scan_start", parsed.firstOrNull()?.let { DeviceLocalTime.of(it.instant) } ?: JSONObject.NULL)
            .put("scan_end", parsed.lastOrNull()?.let { DeviceLocalTime.of(it.instant) } ?: JSONObject.NULL)
            .put("returned_start", selected.firstOrNull()?.let { DeviceLocalTime.of(it.instant) } ?: JSONObject.NULL)
            .put("returned_end", selected.lastOrNull()?.let { DeviceLocalTime.of(it.instant) } ?: JSONObject.NULL)
            .put(
                "buffer_stats",
                if (stats?.ok == true) {
                    JSONArray(stats.stdout.lineSequence().filter { it.isNotBlank() }.toList())
                } else {
                    JSONObject.NULL
                },
            )
            .apply {
                if (stats != null && !stats.ok) {
                    put("buffer_stats_code", stats.errorCode.ifBlank { if (stats.timedOut) "COMMAND_TIMEOUT" else "LOGCAT_STATS_FAILED" })
                }
            }
            .put(
                "range_note",
                "只查询日志环形缓冲区的有界样本；无匹配不代表更早记录不存在。" +
                    (if (since != null) {
                        "since 已交给设备按时间在环形缓冲里回溯，但更早的部分可能已被缓冲覆盖：scan_start 是样本实际能读到的最早时刻。"
                    } else {
                        ""
                    }) +
                    "has_more 仅表示样本内仍有匹配未返回，用 offset_lines=next_offset_lines 从更旧的接着读。",
            )
            .apply { if (hasMore) put("next_offset_lines", offsetLines + selected.size) }
    }

    /** 排除名单是模型给的逗号分隔 tag，只收合法 tag；空串等于不排除。 */
    private fun excludedTags(text: String): Set<String>? {
        val tags = text.split(',').map(String::trim).filter(String::isNotEmpty)
        if (tags.size > MAX_EXCLUDE) return null
        return if (tags.all(TAG::matches)) tags.toSet() else null
    }

    private fun excludedPids(text: String): Set<Int>? {
        val pids = text.split(',').map(String::trim).filter(String::isNotEmpty)
        if (pids.size > MAX_EXCLUDE) return null
        val parsed = pids.map { it.toIntOrNull()?.takeIf { pid -> pid > 0 } ?: return null }
        return parsed.toSet()
    }

    private fun invalidExclusions(): JSONObject = DeviceToolContract.failure(
        "INVALID_ARGUMENT",
        "exclude_tags 最多 $MAX_EXCLUDE 个合法 tag，exclude_pids 最多 $MAX_EXCLUDE 个正整数，用逗号分隔",
    )

    /**
     * 探活用与本工具实测能出行的同一条命令形状，只是去掉筛选条件。
     *
     * 不再用 `-t 20`：计数线在活环形缓冲上不稳（本机实测会回 0 行），那会让"读得到但这次没样本"
     * 被误报成"通道不可读"。按时间取整段再留最新 20 行是稳定的。
     */
    private fun livenessProbe(buffer: String): String =
        "logcat -d -v epoch -b ${DeviceToolContract.quote(buffer)} -t ${DeviceToolContract.quote(WHOLE_RING_BOUNDARY)}" +
            " '*:V' | tail -n 20"

    private fun parseLine(raw: String): Line? {
        val groups = EPOCH_LINE.matchEntire(raw)?.groupValues ?: return null
        val seconds = groups[1].toLongOrNull() ?: return null
        val nanos = groups[2].take(9).padEnd(9, '0').toLongOrNull() ?: return null
        val instant = try {
            Instant.ofEpochSecond(seconds, nanos)
        } catch (_: java.time.DateTimeException) {
            return null
        }
        return Line(raw, instant, groups[3].toIntOrNull() ?: return null, groups[4], groups[5].trim())
    }

    private data class Line(val raw: String, val instant: Instant, val pid: Int, val level: String, val tag: String)

    private companion object {
        val LOGCAT_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

        /** 早于任何一条日志的时间点：等价于"整个环形缓冲"。logcat 拒收 0，且 epoch 秒写法老版本不认，所以用年月日。 */
        const val WHOLE_RING_BOUNDARY = "2000-01-01 00:00:00.000"
        const val MAX_CAPTURE_BYTES = 1_900_000
        const val MAX_EXCLUDE = 8
        val TAG = Regex("[A-Za-z0-9_.-]{1,100}")
        val LEVELS = listOf("V", "D", "I", "W", "E", "F", "A")
        val BUFFERS = setOf("main", "system", "crash", "events", "radio", "all", "default")
        val EPOCH_LINE = Regex("^\\s*(\\d+)\\.(\\d+)\\s+(\\d+)\\s+\\d+\\s+([VDIWEFA])\\s+([^:]+):\\s?.*$")
        const val MAX_LINE_CHARS = 4_000
        const val MAX_RESULT_CHARS = 32_000
    }
}
