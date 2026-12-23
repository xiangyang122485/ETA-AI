package io.github.mangi.eta.agent.tool.personal

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.HealthConnectAccess
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.AlarmDumpTools

/** 读取经过真机验证的固定数据库；路径、表、字段与查询均不接受模型输入。 */
internal class AgentPrivateDatabaseTools(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
) {
    private val alarmDump = AlarmDumpTools(root)

    fun execute(name: String, args: JSONObject): AgentModelClient.ToolResult? = when (name) {
        // 时钟库只有 OPPO 那份读得到；本机（vivo）路径根本不存在，改走系统闹钟登记表。
        "list_alarms" -> sensitive(
            readDatabase(CLOCK_DATABASE, "CLOCK_DATA_UNAVAILABLE", fallback = { alarmDump.listAlarms(args) }) {
                listAlarms(it, args)
            },
        )
        "list_active_timers" -> sensitive(readDatabase(CLOCK_DATABASE, "CLOCK_DATA_UNAVAILABLE") { listTimers(it, args) })
        "search_clipboard_history" -> sensitive(readDatabase(CLIPBOARD_DATABASE, "CLIPBOARD_HISTORY_UNAVAILABLE") { searchClipboard(it, args) })
        "get_health_summary" -> sensitive(
            // 本机 healthconnect.db 在 /data/system_ce 下、uid 2000 读不到；读不到时改由 App 自己
            // 带用户授予的 READ_STEPS/READ_SLEEP/READ_HEART_RATE 去问 Health Connect。
            readDatabase(HEALTH_DATABASE, "HEALTH_DATA_UNAVAILABLE", fallback = { healthConnectSummary(args) }) {
                healthSummary(it, args)
            },
        )
        else -> null
    }

    private fun listAlarms(database: SQLiteDatabase, args: JSONObject): String {
        if (!database.hasColumns("alarms", setOf("_id", "hour", "minutes", "enabled"))) {
            return error("CLOCK_SCHEMA_UNSUPPORTED", "当前时钟数据库结构暂不受支持")
        }
        rejectedListArgs(args, Bound("hour", 0, 23), Bound("minute", 0, 59))?.let { return it }
        val keyword = args.optString("query").trim()
        if (keyword.isNotEmpty() && !database.hasColumns("alarms", setOf("message"))) {
            // 没有标签字段却说"按关键词筛选后一条没有"，模型会照着报"没有这个标签的闹钟"。
            return error("CLOCK_FILTER_UNSUPPORTED", "这份时钟库的闹钟表里没有标签字段，按关键词筛选做不到；请去掉 query 再列一次全部闹钟")
        }
        val window = DeviceListPaging.window(args, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT)
        val selection = mutableListOf<String>()
        val selectionArgs = mutableListOf<String>()
        if (args.optBoolean("enabled_only", true)) selection += "enabled=1"
        if (args.has("hour")) {
            selection += "hour=?"
            selectionArgs += args.optInt("hour").toString()
        }
        if (args.has("minute")) {
            selection += "minutes=?"
            selectionArgs += args.optInt("minute").toString()
        }
        if (keyword.isNotEmpty()) {
            // 标签多是用户手打的英文，大小写不该影响命中；写法与下面剪贴板历史那条保持一致。
            // 这条在离机沙箱里造不出红（Robolectric 的 sqlite-jdbc 默认 LIKE 就不区分大小写），只有装机才是差分项。
            selection += "message LIKE ? ESCAPE '\\' COLLATE NOCASE"
            selectionArgs += "%${keyword.escapeLike()}%"
        }
        val (items, missingColumns) = database.rows(
            table = "alarms",
            columns = listOf(
                "_id", "hour", "minutes", "daysofweek", "alarmtime", "enabled", "message",
                "vibrate", "deleteAfterUse", "workdaySwitch", "holidaySwitch", "snoozeTime",
            ),
            selection = selection.joinToString(" AND ").takeIf(String::isNotEmpty),
            selectionArgs = selectionArgs.toTypedArray().takeIf { it.isNotEmpty() },
            order = "enabled DESC, alarmtime ASC",
            limit = window.limit + 1,
            offset = window.offset,
        )
        val hasMore = DeviceListPaging.trimOverfetch(items, window.limit)
        return DeviceListPaging.page("list_alarms", items, window, hasMore)
            .put("result_shape", "vendor_clock_table_rows")
            .put("backend", "coloros_alarms_db")
            .put("column_unit_note", RAW_TABLE_COLUMNS_NOTE)
            .putMissingColumns(missingColumns)
            .toString()
    }

    private fun listTimers(database: SQLiteDatabase, args: JSONObject): String {
        if (!database.hasColumns("timer_schedule", setOf("_id", "duration", "state"))) {
            return error("CLOCK_SCHEMA_UNSUPPORTED", "当前时钟数据库结构暂不受支持")
        }
        rejectedListArgs(args)?.let { return it }
        val window = DeviceListPaging.window(args, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT)
        val (items, missingColumns) = database.rows(
            table = "timer_schedule",
            columns = listOf(
                "_id", "description", "duration", "state", "first_start_time", "start_time",
                "remain_time", "pause_remain_time", "alert_time",
            ),
            selection = "state<>0",
            order = "alert_time ASC",
            limit = window.limit + 1,
            offset = window.offset,
        )
        val hasMore = DeviceListPaging.trimOverfetch(items, window.limit)
        return DeviceListPaging.page("list_active_timers", items, window, hasMore)
            .put("result_shape", "vendor_timer_table_rows")
            .put("backend", "coloros_alarms_db")
            .put("column_unit_note", RAW_TABLE_COLUMNS_NOTE)
            .putMissingColumns(missingColumns)
            .toString()
    }

    private fun searchClipboard(database: SQLiteDatabase, args: JSONObject): String {
        if (!database.hasColumns("CLIPBOARD_ITEM", setOf("TIME", "CONTENT"))) {
            return error("CLIPBOARD_SCHEMA_UNSUPPORTED", "当前剪贴板历史结构暂不受支持")
        }
        rejectedListArgs(args)?.let { return it }
        val window = DeviceListPaging.window(args, DEFAULT_LIST_LIMIT, MAX_LIST_LIMIT)
        val query = args.optString("query").trim()
        val (items, missingColumns) = database.rows(
            table = "CLIPBOARD_ITEM",
            columns = listOf("TIME", "CONTENT"),
            selection = query.takeIf(String::isNotBlank)?.let { "CONTENT LIKE ? ESCAPE '\\' COLLATE NOCASE" },
            selectionArgs = query.takeIf(String::isNotBlank)?.let { arrayOf("%${it.escapeLike()}%") },
            order = "TIME DESC",
            limit = window.limit + 1,
            offset = window.offset,
        )
        val hasMore = DeviceListPaging.trimOverfetch(items, window.limit)
        return DeviceListPaging.page("search_clipboard_history", items, window, hasMore)
            .put("result_shape", "vendor_clipboard_table_rows")
            .put("backend", "sogou_oem_clipboard_db")
            .put("column_unit_note", RAW_TABLE_COLUMNS_NOTE)
            .putMissingColumns(missingColumns)
            .toString()
    }

    private fun healthSummary(database: SQLiteDatabase, args: JSONObject): String {
        val days = args.optInt("days", 7).coerceIn(1, 30)
        val cutoff = System.currentTimeMillis() - days * DAY_MS
        val summary = JSONObject()
        // 少一个键有三种成因（这张表不在这版库里 / 查询没跑通 / 窗口内确实没有记录），
        // 并成"没有这一项"会让模型把读不到讲成用户没数据（同 #144/#147 那一族）。
        val unreadable = JSONObject()
        val withoutRecords = JSONArray()
        fun aggregateMetric(name: String, table: String, query: String, put: (LongArray) -> Unit) {
            if (database.tableColumns(table).isEmpty()) {
                unreadable.put(name, "本机这份库里没有 $table 表")
                return
            }
            val value = runCatching { database.aggregate(table, query, cutoff) }.getOrNull()
            if (value == null) unreadable.put(name, "$table 的聚合查询没有返回结果") else put(value)
        }
        fun measurementMetric(name: String, table: String, timeColumn: String, valueColumn: String, put: (Double) -> Unit) {
            if (!database.hasColumns(table, setOf(timeColumn, valueColumn))) {
                unreadable.put(name, "本机这份库里 $table 没有 $timeColumn、$valueColumn 这两列")
                return
            }
            val value = runCatching { database.latestMeasurement(table, timeColumn, valueColumn, cutoff) }.getOrNull()
            if (value == null) withoutRecords.put(name) else put(value)
        }
        aggregateMetric(
            "steps",
            "steps_record_table",
            "SELECT COUNT(*), COALESCE(SUM(count),0) FROM steps_record_table WHERE end_time>=?",
        ) { summary.put("steps", JSONObject().put("records", it[0]).put("count", it[1])) }
        aggregateMetric(
            "sleep",
            "sleep_session_record_table",
            "SELECT COUNT(*), COALESCE(SUM(end_time-start_time),0) FROM sleep_session_record_table WHERE end_time>=?",
        ) { summary.put("sleep", JSONObject().put("sessions", it[0]).put("duration_ms", it[1])) }
        aggregateMetric(
            "exercise",
            "exercise_session_record_table",
            "SELECT COUNT(*), COALESCE(SUM(end_time-start_time),0) FROM exercise_session_record_table WHERE end_time>=?",
        ) { summary.put("exercise", JSONObject().put("sessions", it[0]).put("duration_ms", it[1])) }
        val heartRateTablesReady =
            database.hasColumns("heart_rate_record_table", setOf("row_id", "end_time")) &&
                database.hasColumns("heart_rate_record_series_table", setOf("parent_key", "beats_per_minute"))
        if (!heartRateTablesReady) {
            unreadable.put(
                "heart_rate",
                "本机这份库里心率的两张表（heart_rate_record_table、heart_rate_record_series_table）列不齐",
            )
        } else {
            // first<0 表示聚合查询连一行都没返回（读不到），samples=0 表示这个窗口内确实没有心率记录，两回事。
            val reading = runCatching {
                database.rawQuery(
                    "SELECT COUNT(*), MIN(beats_per_minute), MAX(beats_per_minute), AVG(beats_per_minute) " +
                        "FROM heart_rate_record_series_table WHERE parent_key IN " +
                        "(SELECT row_id FROM heart_rate_record_table WHERE end_time>=?)",
                    arrayOf(cutoff.toString()),
                ).use { cursor ->
                    if (!cursor.moveToFirst()) {
                        -1L to null
                    } else {
                        val samples = cursor.getLong(0)
                        // 计数为 0 时那三个统计列是 NULL，按 getLong 读出来是 0，等于凭空造出"心率 0 次/分"。
                        samples to samples.takeIf { it > 0 }?.let {
                            JSONObject()
                                .put("samples", it)
                                .put("min_bpm", cursor.getLong(1))
                                .put("max_bpm", cursor.getLong(2))
                                .put("avg_bpm", cursor.getDouble(3))
                        }
                    }
                }
            }.getOrNull()
            val stats = reading?.second
            when {
                reading == null || reading.first < 0L -> unreadable.put("heart_rate", "心率聚合查询没有返回结果")
                stats != null -> summary.put("heart_rate", stats)
                else -> withoutRecords.put("heart_rate")
            }
        }
        measurementMetric("latest_weight_kg", "weight_record_table", "time", "weight") {
            summary.put("latest_weight_kg", it / 1_000.0)
        }
        measurementMetric("latest_oxygen_saturation", "oxygen_saturation_record_table", "time", "percentage") {
            summary.put("latest_oxygen_saturation", it)
        }
        return JSONObject()
            .put("ok", true)
            .put("tool", "get_health_summary")
            .put("window_days", days)
            // 同一个工具两条来源（厂商健康库 / Health Connect）给出的形状不一样，照 #145 的规矩标明是哪种；
            // 这条工具的来源列跟 Health Connect 那一支用同一个键名 `source`，模型在一个工具里只学一种问法。
            .put("result_shape", "vendor_health_db_summary")
            .put("source", "coloros_health_db")
            .put("summary_unit_note", HEALTH_SUMMARY_UNIT_NOTE)
            .put("summary", summary)
            .apply {
                if (unreadable.length() > 0) {
                    put("metrics_unreadable", unreadable)
                    put(
                        "metrics_unreadable_note",
                        "这些指标本次没有读数，原因按指标名列在左侧的键值里。" +
                            "summary 里缺少某个键时，先看这张表：列在这里的是没读到，" +
                            "列进 metrics_without_records 的是查询跑通但窗口内没有记录，两者都不等于本机没有这项数据。",
                    )
                }
                if (withoutRecords.length() > 0) {
                    put("metrics_without_records", withoutRecords)
                    put(
                        "metrics_without_records_note",
                        "这些指标的表读得到、查询也完成，只在 window_days 这个窗口内没有任何记录。" +
                            "窗口外的记录不在本次统计范围，这个结果不说明该设备上从来没有过这项记录。",
                    )
                }
            }
            .toString()
    }

    private fun healthConnectSummary(args: JSONObject): String {
        val days = args.optInt("days", 7).coerceIn(1, 30)
        val result = runCatching {
            runBlocking {
                withTimeout(HEALTH_CONNECT_TIMEOUT_MS) { HealthConnectAccess.summary(context, days) }
            }
        }.getOrElse {
            // 超时/异常不带原文：健康接口的报错里可能带记录标识。
            JSONObject()
                .put("ok", false)
                .put("tool", "get_health_summary")
                .put("code", "HEALTH_CONNECT_READ_FAILED")
                .put("message", "健康数据读取超时或失败，本次没有拿到数据")
        }
        return result.toString()
    }

    private fun readDatabase(
        source: DatabaseSource,
        unavailableCode: String,
        fallback: () -> String = { error(unavailableCode, source.unavailableMessage) },
        block: (SQLiteDatabase) -> String,
    ): String {
        // 快照读写要串行（临时文件同名），但兜底不许排在锁里等：
        // Health Connect 最长要等 12 秒，锁着它，同一轮的 list_alarms、剪贴板历史都得跟着排在这儿。
        val attempt = synchronized(snapshotLock) {
            val userId = context.dataDir.parentFile?.name?.toIntOrNull()
            val snapshot = createSnapshot(source.path.replace("{user}", userId.toString()), source.maxBytes)
            when (snapshot) {
                is SnapshotAttempt.Failed -> null to snapshot.reason
                is SnapshotAttempt.Ready -> try {
                    runCatching {
                        SQLiteDatabase.openDatabase(
                            snapshot.file.absolutePath,
                            null,
                            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                        ).use(block)
                    }.fold({ it to null }) { failure ->
                        // 快照已经复制到本机缓存，读不出来的原因就是打开/查询本身；
                        // 这种情况讲成「这台机器上没有那份库」是错的归因（同 #160 那一族）。
                        null to "库已复制到临时快照，但打开或查询未能完成（${failure.javaClass.simpleName}）"
                    }
                } finally {
                    deleteSnapshot(snapshot.file)
                }
            }
        }
        val (content, reason) = attempt
        return content ?: withReason(fallback(), reason)
    }

    /** 兜底那条路讲的是"这份库只存在于某个厂商"这类通用口径，快照真正卡住的那一步要一并带回去。 */
    private fun withReason(payload: String, reason: String?): String =
        if (reason.isNullOrBlank()) {
            payload
        } else {
            runCatching { JSONObject(payload).put("source_read_reason", reason).toString() }.getOrDefault(payload)
        }

    private fun createSnapshot(source: String, maxBytes: Long): SnapshotAttempt {
        cleanupStaleSnapshots()
        val snapshot = runCatching { File.createTempFile(SNAPSHOT_PREFIX, ".db", context.cacheDir) }.getOrNull()
            ?: return SnapshotAttempt.Failed("本机缓存目录里创建不出临时快照文件")
        val command = buildString {
            append("[ -f ").append(shellQuote(source)).append(" ] || exit 21; ")
            append("[ ! -L ").append(shellQuote(source)).append(" ] || exit 22; ")
            append("[ \"\$(stat -c %s ").append(shellQuote(source)).append(")\" -le ").append(maxBytes).append(" ] || exit 23; ")
            append("cp ").append(shellQuote(source)).append(' ').append(shellQuote(snapshot.absolutePath)).append(" || exit 24; ")
            listOf("-wal", "-shm", "-journal").forEach { suffix ->
                val extraSource = source + suffix
                val extraTarget = snapshot.absolutePath + suffix
                append("if [ -f ").append(shellQuote(extraSource)).append(" ]; then ")
                append("[ ! -L ").append(shellQuote(extraSource)).append(" ] || exit 25; ")
                append("[ \"\$(stat -c %s ").append(shellQuote(extraSource)).append(")\" -le ").append(maxBytes).append(" ] || exit 26; ")
                append("cp ").append(shellQuote(extraSource)).append(' ').append(shellQuote(extraTarget)).append(" || exit 24; fi; ")
            }
        }
        val result = runCatching {
            root.execute(command, timeoutMillis = 30_000L, maxOutputBytes = 8 * 1024)
        }.getOrNull()
        if (result?.ok == true) return SnapshotAttempt.Ready(snapshot)
        deleteSnapshot(snapshot)
        return SnapshotAttempt.Failed(
            when {
                result == null -> "特权执行通道没有返回结果（执行器已关闭或未能建立连接）"
                result.timedOut -> "复制 $source 的命令超过 30 秒没有返回"
                result.errorCode.isNotBlank() -> "特权执行通道返回 ${result.errorCode}"
                result.exitCode == 21 -> "本机不存在 $source 这个文件"
                result.exitCode == 22 -> "$source 本身是指向别处的链接，本次未复制"
                result.exitCode == 23 -> "$source 超过 ${maxBytes / (1024L * 1024L)} MB 上限，本次未复制"
                result.exitCode == 24 -> "复制 $source（含 -wal/-shm/-journal）到临时快照这一步失败"
                result.exitCode == 25 -> "$source 的附属文件（-wal/-shm/-journal）是指向别处的链接，本次未复制"
                result.exitCode == 26 -> "$source 的附属文件超过 ${maxBytes / (1024L * 1024L)} MB 上限，本次未复制"
                else -> "复制 $source 的命令以退出码 ${result.exitCode} 结束" +
                    result.stderr.take(160).let { if (it.isBlank()) "" else "：$it" }
            },
        )
    }

    /** 快照这一步的四种卡点（没有这份文件、太大、是链接、通道没回执）在模型那边是不同的下一步，不许并成一句。 */
    private sealed interface SnapshotAttempt {
        class Ready(val file: File) : SnapshotAttempt
        class Failed(val reason: String) : SnapshotAttempt
    }

    /**
     * 按请求的列查一行一批。返回的 `missingColumns` 是**这张表根本没有**的那些请求列：
     * `toJson` 对 NULL 也跳键，所以行里少一个键既可能是"这列在本机这版库里不存在"，也可能是"这行的值是 NULL"。
     * 不分开发出去，模型就只能猜是哪一种（同 #144/#147 那一族）。
     */
    private fun SQLiteDatabase.rows(
        table: String,
        columns: List<String>,
        selection: String?,
        selectionArgs: Array<String>? = null,
        order: String,
        limit: Int,
        offset: Int = 0,
    ): Pair<JSONArray, List<String>> {
        val available = tableColumns(table)
        val projection = columns.filter(available::contains)
        val missingColumns = columns.filterNot(available::contains)
        // 显式写 `LIMIT n OFFSET m`：`LIMIT m, n` 那条例外写法的两个数字顺序反过来才成立，留给下一个人猜迟早翻车。
        val limitClause = if (offset > 0) "$limit OFFSET $offset" else limit.toString()
        return JSONArray().also { rows ->
            query(table, projection.toTypedArray(), selection, selectionArgs, null, null, order, limitClause).use { cursor ->
                while (cursor.moveToNext()) rows.put(cursor.toJson())
            }
        } to missingColumns
    }

    /** 三家厂商表的列名单不同，缺列要在结果里点名，不能只让行里少一个键。 */
    private fun JSONObject.putMissingColumns(missing: List<String>): JSONObject = apply {
        if (missing.isNotEmpty()) {
            put("requested_columns_missing", JSONArray(missing))
            put(
                "requested_columns_missing_note",
                "这些列在本机这张表里不存在，所以每一行都不会出现这些键；" +
                    "行里缺少其它键时，那是该行的值为 NULL，两者不是同一件事。",
            )
        }
    }

    private fun SQLiteDatabase.aggregate(table: String, query: String, cutoff: Long): LongArray? {
        if (tableColumns(table).isEmpty()) return null
        return runCatching {
            rawQuery(query, arrayOf(cutoff.toString())).use { cursor ->
                if (!cursor.moveToFirst()) null else longArrayOf(cursor.getLong(0), cursor.getLong(1))
            }
        }.getOrNull()
    }

    private fun SQLiteDatabase.latestMeasurement(table: String, timeColumn: String, valueColumn: String, cutoff: Long): Double? {
        if (!hasColumns(table, setOf(timeColumn, valueColumn))) return null
        return rawQuery(
            "SELECT $valueColumn FROM $table WHERE $timeColumn>=? ORDER BY $timeColumn DESC LIMIT 1",
            arrayOf(cutoff.toString()),
        ).use { cursor -> if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getDouble(0) else null }
    }

    private fun SQLiteDatabase.hasColumns(table: String, required: Set<String>): Boolean =
        tableColumns(table).containsAll(required)

    private fun SQLiteDatabase.tableColumns(table: String): Set<String> = runCatching {
        rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            val name = cursor.getColumnIndex("name")
            buildSet { while (cursor.moveToNext()) add(cursor.getString(name)) }
        }
    }.getOrDefault(emptySet())

    private fun Cursor.toJson(): JSONObject = JSONObject().also { row ->
        val clipped = mutableListOf<String>()
        val clippedChars = JSONObject()
        for (index in 0 until columnCount) {
            if (isNull(index)) continue
            val columnName = getColumnName(index)
            val value: Any = when (getType(index)) {
                Cursor.FIELD_TYPE_INTEGER -> getLong(index)
                Cursor.FIELD_TYPE_FLOAT -> getDouble(index)
                Cursor.FIELD_TYPE_STRING -> getString(index).also { text ->
                    // 剪了要点名：正文看起来完整，模型就把前 4000 字讲成全文（同 #144 那一族）。
                    if (text.length > MAX_FIELD_CHARS) {
                        clipped += columnName
                        clippedChars.put(columnName, text.length)
                    }
                }.take(MAX_FIELD_CHARS)
                else -> continue
            }
            row.put(columnName, value)
        }
        if (clipped.isNotEmpty()) {
            row.put("truncated_fields", JSONArray(clipped))
            row.put("truncated_field_chars", clippedChars)
        }
    }

    private fun cleanupStaleSnapshots() {
        context.cacheDir.listFiles()?.filter { it.name.startsWith(SNAPSHOT_PREFIX) }?.forEach(File::delete)
    }

    private fun deleteSnapshot(snapshot: File) {
        listOf("", "-wal", "-shm", "-journal").forEach { File(snapshot.absolutePath + it).delete() }
    }

    private fun String.escapeLike(): String = replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun error(code: String, message: String): String = JSONObject().put("ok", false).put("code", code).put("message", message).toString()
    private fun sensitive(content: String) = AgentModelClient.ToolResult(content = content, sensitive = true)

    /** offset 每条列表都有；hour/minute 这类筛选由调用方按自己的目录补上。 */
    private fun rejectedListArgs(args: JSONObject, vararg bounds: Bound): String? {
        val all = buildList {
            add(Bound("offset", 0, DeviceListPaging.MAX_OFFSET))
            addAll(bounds)
        }
        return DeviceListPaging.rejectOutOfRange(args, *all.toTypedArray())?.let { error("INVALID_ARGUMENT", it) }
    }

    private data class DatabaseSource(val path: String, val maxBytes: Long, val unavailableMessage: String)

    private companion object {
        const val DEFAULT_LIST_LIMIT = 20
        const val MAX_LIST_LIMIT = 50
        val snapshotLock = Any()
        const val SNAPSHOT_PREFIX = "eta-private-data-"
        const val MAX_FIELD_CHARS = 4_000
        const val DAY_MS = 24L * 60 * 60 * 1_000

        // 这几条路只在厂商库读得到的机器上走得通（本机读不到那份库），列名习惯是那一家的，
        // 单位没在任何一台跑过的机上核对过。按 #147 的口径：值照给，只许写进说明，不许换算、不许删列。
        const val RAW_TABLE_COLUMNS_NOTE =
            "rows 为这些表的原始列，未经换算。TIME、alarmtime、start_time、first_start_time、alert_time、" +
                "remain_time、pause_remain_time、snoozeTime 这类整数形似时刻或时长，但单位（秒 / 毫秒 / 自开机起算）" +
                "未在本机核对；不得作为时刻报给用户；需要说明某个闹钟的响铃时间时，使用带 next_fire 的 list_alarms 来源，" +
                "或由用户在时钟应用中核对。" +
                "daysofweek 与 workdaySwitch、holidaySwitch 从列名看是位标志或开关整数，不是可累加或可比大小的数量；" +
                "enabled、vibrate、deleteAfterUse 是 0/1 整数。"

        const val HEALTH_SUMMARY_UNIT_NOTE =
            "steps.records 是这段时间里的记录条数，steps.count 是累加后的总步数；sessions、samples 也是条数；" +
                "duration_ms 由 end_time-start_time 得出，前提是这张表这两列以毫秒计。" +
                "latest_weight_kg 是按这张表以克存储换算的，这条换算没在本机核对过；" +
                "min_bpm、max_bpm、avg_bpm 是次/分，latest_oxygen_saturation 是百分比。"
        const val HEALTH_CONNECT_TIMEOUT_MS = 30_000L
        val CLOCK_DATABASE = DatabaseSource(
            "/data/user_de/{user}/com.coloros.alarmclock/databases/alarms.db",
            32L * 1024 * 1024,
            "读不到时钟数据库（这条 alarms.db 路径只存在于 ColorOS；其它厂商的时钟在别处）",
        )
        val CLIPBOARD_DATABASE = DatabaseSource(
            "/data/user/{user}/com.sohu.inputmethod.sogouoem/databases/clipboard_db",
            32L * 1024 * 1024,
            // 2026-10-29 在本机枚举 IClipboard 的 30 个方法：没有 getHistory，厂商面板的数据不在系统服务里，
            // 而在 com.vivo.ai.ime.nex / com.vivo.frameworkui / com.android.notes 的私有目录，uid 2000 逐个 Permission denied。
            "读不到剪贴板历史：这条 clipboard_db 属于搜狗 OEM 输入法，本机默认输入法不是它；本机系统剪贴板服务" +
                "也没有历史接口，厂商剪贴板面板的数据存在其它应用自己的私有目录，adb 身份读不到。" +
                "读取失败不等于没有历史记录，当前那一条剪贴板内容用 get_clipboard 读。",
        )
        val HEALTH_DATABASE = DatabaseSource(
            "/data/system_ce/{user}/healthconnect/healthconnect.db",
            256L * 1024 * 1024,
            "系统健康数据暂时不可访问",
        )
    }
}
