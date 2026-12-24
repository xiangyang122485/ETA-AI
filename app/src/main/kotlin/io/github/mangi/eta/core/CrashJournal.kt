package io.github.mangi.eta.core

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 记录主进程最近一次未捕获异常，供 Doctor 页面展示与自救。 */
internal data class CrashRecord(
    val timestamp: String,
    val thread: String,
    val detail: String,
)

internal object CrashJournal {
    private const val PREFS_NAME = "eta_crash_journal"
    private const val KEY_TIMESTAMP = "timestamp"
    private const val KEY_THREAD = "thread"
    private const val KEY_DETAIL = "detail"
    private const val MAX_DETAIL_CHARS = 32_000

    @Volatile
    private var prefs: SharedPreferences? = null

    fun initialize(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun recordFatal(thread: Thread, error: Throwable) {
        val store = prefs ?: return
        val detail = buildString {
            append(error::class.java.name)
            error.message?.let { append(": ").append(it) }
            append('\n')
            append(error.stackTraceToString())
        }.take(MAX_DETAIL_CHARS)
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            store.edit()
                .putString(KEY_TIMESTAMP, timestamp)
                .putString(KEY_THREAD, thread.name)
                .putString(KEY_DETAIL, detail)
                .commit()
        }
    }

    fun lastFatal(): CrashRecord? {
        val store = prefs ?: return null
        return runCatching {
            val detail = store.getString(KEY_DETAIL, null)?.takeIf { it.isNotBlank() } ?: return null
            CrashRecord(
                timestamp = store.getString(KEY_TIMESTAMP, null).orEmpty(),
                thread = store.getString(KEY_THREAD, null).orEmpty(),
                detail = detail,
            )
        }.getOrNull()
    }

    fun clear() {
        prefs?.edit()?.remove(KEY_TIMESTAMP)?.remove(KEY_THREAD)?.remove(KEY_DETAIL)?.apply()
    }
}
