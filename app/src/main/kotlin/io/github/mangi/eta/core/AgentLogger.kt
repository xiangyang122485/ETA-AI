package io.github.mangi.eta.core

import android.util.Log
import io.github.mangi.eta.BuildConfig

internal interface AgentLogger {
    /**
     * 记录仅用于开发期诊断的信息。
     *
     * supplier 只能构造诊断文本，不能承担程序正确性依赖的副作用；Release 构建会删除整次调用。
     */
    fun debug(message: () -> String)

    fun info(message: String)
    fun warn(message: String)
    fun error(message: String, throwable: Throwable? = null)
}

internal object AndroidAgentLogger : AgentLogger {
    private val logThrottle = LogThrottle()

    override fun debug(message: () -> String) {
        // Release 一律不执行、不落盘、不打 logcat；调试包同时写进诊断文件，方便整段导出。
        if (!BuildConfig.DEBUG) return
        val text = message()
        DiagnosticFileLog.append(text, level = "D")
        // JVM 单测里 android.util.Log 没有实现，忽略即可，不影响真机日志。
        runCatching { Log.d(ModuleConfig.TAG, text) }
    }

    /** info/warn/error 额外落一份到诊断文件；debug 只在调试包里落盘并写 logcat。 */
    override fun info(message: String) {
        DiagnosticFileLog.append(message, level = "I")
        // JVM 单测里 android.util.Log 没有实现，忽略即可，不影响真机日志。
        runCatching { Log.i(ModuleConfig.TAG, message) }
    }

    override fun warn(message: String) {
        DiagnosticFileLog.append(message, level = "W")
        runCatching { Log.w(ModuleConfig.TAG, message) }
    }

    fun warnThrottled(
        key: String,
        windowMs: Long = ModuleConfig.HOT_PATH_LOG_WINDOW_MS,
        message: () -> String
    ) {
        if (logThrottle.shouldLog("warn:$key", windowMs)) {
            warn(message())
        }
    }

    override fun error(message: String, throwable: Throwable?) {
        DiagnosticFileLog.append(message, throwable, "E")
        if (throwable == null) {
            runCatching { Log.e(ModuleConfig.TAG, message) }
        } else {
            runCatching { Log.e(ModuleConfig.TAG, message, throwable) }
        }
    }

    fun errorThrottled(
        key: String,
        throwable: Throwable? = null,
        windowMs: Long = ModuleConfig.HOT_PATH_LOG_WINDOW_MS,
        message: () -> String
    ) {
        if (logThrottle.shouldLog("error:$key", windowMs)) {
            error(message(), throwable)
        }
    }
}
