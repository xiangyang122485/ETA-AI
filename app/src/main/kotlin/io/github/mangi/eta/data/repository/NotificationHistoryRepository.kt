package io.github.mangi.eta.data.repository

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.mangi.eta.core.Android17OtpDelay
import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject

/** 仅在用户授予通知访问后保存有限期通知，内容不进入 Agent 会话持久记录。 */
internal class NotificationHistoryRepository(context: Context) {
    private val database = Database(context.applicationContext)

    fun record(
        key: String,
        packageName: String,
        title: String?,
        text: String?,
        subText: String?,
        postedAt: Long,
    ) {
        if (title.isNullOrBlank() && text.isNullOrBlank() && subText.isNullOrBlank()) return
        val values = ContentValues().apply {
            put("notification_key", key.take(MAX_KEY_CHARS))
            put("package_name", packageName.take(MAX_PACKAGE_CHARS))
            put("title", title.bounded())
            put("text", text.bounded())
            put("sub_text", subText.bounded())
            put("posted_at", postedAt)
        }
        database.writableDatabase.transaction {
            insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            delete(TABLE, "posted_at<?", arrayOf((System.currentTimeMillis() - RETENTION_MS).toString()))
            execSQL(
                "DELETE FROM $TABLE WHERE notification_key NOT IN " +
                    "(SELECT notification_key FROM $TABLE ORDER BY posted_at DESC LIMIT $MAX_RECORDS)",
            )
        }
    }

    fun search(query: String, packageName: String, maxAgeHours: Int, limit: Int, offset: Int = 0): String {
        if (offset < 0) {
            return JSONObject()
                .put("ok", false)
                .put("tool", "search_notification_history")
                .put("code", "INVALID_ARGUMENT")
                .put("message", "offset 不能为负；从 0 开始，按上一页的 next_offset 往后翻")
                .toString()
        }
        val pageSize = limit.coerceAtLeast(1)
        val clauses = mutableListOf("posted_at>=?")
        val args = mutableListOf((System.currentTimeMillis() - maxAgeHours * HOUR_MS).toString())
        if (packageName.isNotBlank()) {
            clauses += "package_name=?"
            args += packageName
        }
        if (query.isNotBlank()) {
            clauses += "(title LIKE ? ESCAPE '\\' OR text LIKE ? ESCAPE '\\' OR sub_text LIKE ? ESCAPE '\\')"
            val pattern = "%${query.escapeLike()}%"
            repeat(3) { args += pattern }
        }
        val items = JSONArray()
        database.readableDatabase.query(
            TABLE,
            arrayOf("package_name", "title", "text", "sub_text", "posted_at"),
            clauses.joinToString(" AND "),
            args.toTypedArray(),
            null,
            null,
            "posted_at DESC",
            "${pageSize + 1} OFFSET $offset",
        ).use { cursor ->
            while (cursor.moveToNext()) {
                items.put(
                    JSONObject()
                        .put("package_name", cursor.getString(0))
                        .put("title", cursor.getString(1))
                        .put("text", cursor.getString(2))
                        .put("sub_text", cursor.getString(3))
                        .put("posted_at", cursor.getLong(4))
                        .also { DeviceLocalTime.attachMillis(it, "posted_at") },
                )
            }
        }
        val hasMore = items.length() > pageSize
        while (items.length() > pageSize) items.remove(items.length() - 1)
        val payload =
            JSONObject()
                .put("ok", true)
                .put("tool", "search_notification_history")
                .put("items", items)
                .put("count", items.length())
                .put("offset", offset)
                .put("has_more", hasMore)
                .put("truncated", hasMore)
                .put("retention_days", RETENTION_DAYS)
                .also {
                    if (hasMore) it.put("next_offset", offset + items.length())
                    if (Android17OtpDelay.applies) it.put("notice", ANDROID17_OTP_NOTICE)
                }
        return payload.toString()
    }

    /** 每一轮 Agent 工具链新建本类，轮末要交回连接；SQLiteOpenHelper 在下次访问时自行重开。 */
    fun close() {
        database.close()
    }

    private fun SQLiteDatabase.transaction(block: SQLiteDatabase.() -> Unit) {
        beginTransaction()
        try {
            block()
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    private fun String?.bounded(): String? = this?.take(MAX_FIELD_CHARS)

    private fun String.escapeLike(): String =
        replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

    private class Database(context: Context) : SQLiteOpenHelper(context, DATABASE_NAME, null, 1) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE $TABLE (" +
                    "notification_key TEXT PRIMARY KEY NOT NULL," +
                    "package_name TEXT NOT NULL," +
                    "title TEXT,text TEXT,sub_text TEXT,posted_at INTEGER NOT NULL)",
            )
            db.execSQL("CREATE INDEX notification_history_posted_at ON $TABLE(posted_at DESC)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
    }

    internal companion object {
        /**
         * Android 17 起系统对含动态密码的短信延迟约 3 小时才放行（官方行为变更，不分 targetSdk），
         * 通知访问这条路上还可能被脱敏。读通知的工具必须把这句话带给模型，
         * 否则"没搜到验证码"会被读成"没收到验证码"。
         * 另一半同样重要：**非空不等于拿到最新一条**——被扣住的那条根本不在返回窗口里，
         * 所以提示不许挂在"结果为空"上（§九十五(六) 的守卫 `theNoticeNeverDependsOnTheResultBeingEmpty` 钉住这一点）。
         */
        const val ANDROID17_OTP_NOTICE =
            "Android 17 起系统会把含动态密码的短信延迟约 3 小时才允许应用读取，" +
                "通知内容也可能被延迟或脱敏；没看到验证码，不等于没有收到，" +
                "读到的也可能不是最新一条，请按每行带 _local 的时间字段判断新旧"

        const val DATABASE_NAME = "eta_notification_history.db"
        const val TABLE = "notification_history"
        const val MAX_RECORDS = 1_000
        const val RETENTION_DAYS = 7
        const val HOUR_MS = 60L * 60 * 1_000
        const val RETENTION_MS = RETENTION_DAYS * 24L * HOUR_MS
        const val MAX_FIELD_CHARS = 4_000
        const val MAX_KEY_CHARS = 1_000
        const val MAX_PACKAGE_CHARS = 255
    }
}
