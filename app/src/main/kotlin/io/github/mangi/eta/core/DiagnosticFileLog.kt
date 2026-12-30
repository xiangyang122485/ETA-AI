package io.github.mangi.eta.core

import android.content.Context
import io.github.mangi.eta.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 诊断日志：把 info/warn/error 另存一份到文件。
 *
 * logcat 会截断长消息、还会把带换行的异常正文拆成多条记录，最需要的细节反而丢在现场外；
 * 这里原样按行落盘并滚动截断。debug 写入 App 私有目录（run-as 可读）；
 * release 写入外部私有目录（`Android/data/<包名>/files`），无需 root 也能用 adb 拉取现场。
 */
internal object DiagnosticFileLog {
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_BYTES = 256 * 1024
    private const val FILE_NAME = "eta-diagnostic.log"
    private const val RELEASE_FILE_NAME = "eta-telemetry.log"

    private val lock = Any()
    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null

    val path: String get() = file?.absolutePath ?: ""

    fun initialize(context: Context) {
        val target = if (BuildConfig.DEBUG) {
            File(context.applicationContext.filesDir, FILE_NAME)
        } else {
            val base = context.applicationContext.getExternalFilesDir(null) ?: return
            File(base, RELEASE_FILE_NAME)
        }
        target.parentFile?.mkdirs()
        file = target
        append("==== 诊断日志开始 ${target.absolutePath} pid=${android.os.Process.myPid()} ====")
    }

    /**
     * 导出日志的分享 Intent：设置页点一下就能把现场日志发出去，不必连 adb。
     * 两个构建都会落文件（见 [initialize]），文件不存在（未初始化或外部存储不可用）时返回 null。
     */
    fun exportIntent(context: Context): android.content.Intent? {
        val target = file?.takeIf(File::isFile) ?: return null
        return runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context,
                "${context.packageName}.diagnostics",
                target,
            )
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                putExtra(android.content.Intent.EXTRA_SUBJECT, "Eta diagnostic log")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrNull()
    }

    /** 清空诊断日志文件，供 Doctor 页的“清空诊断”使用。 */
    fun clear() {
        synchronized(lock) {
            runCatching { file?.writeText("") }
        }
    }

    /** 读取最近一段诊断日志，避免把整个文件塞进页面。 */
    fun tail(maxChars: Int = 6000): String = synchronized(lock) {
        runCatching {
            file?.takeIf(File::isFile)?.readText()?.takeLast(maxChars).orEmpty()
        }.getOrDefault("")
    }

    fun sizeBytes(): Long = synchronized(lock) {
        runCatching { file?.takeIf(File::isFile)?.length() ?: 0L }.getOrDefault(0L)
    }

    fun lineCount(): Int = synchronized(lock) {
        runCatching {
            file?.takeIf(File::isFile)?.useLines { lines -> lines.count { it.isNotBlank() } } ?: 0
        }.getOrDefault(0)
    }

    fun append(message: String, throwable: Throwable? = null, level: String = "I") {
        val target = file ?: return
        synchronized(lock) {
            runCatching {
                val bytes = target.length()
                if (bytes > MAX_BYTES) {
                    val all = target.readBytes()
                    target.writeBytes(all.copyOfRange(all.size - KEEP_BYTES, all.size))
                }
                target.appendText(render(message, throwable, level))
            }
        }
    }

    private fun render(message: String, throwable: Throwable?, level: String): String = buildString {
        append(stamp.format(Date())).append(' ').append(level).append(' ')
        // 一条记录占一行，否则 grep 出来的上下文会被自己撕碎。
        append(message.replace('\n', ' ').replace('\r', ' ')).append('\n')
        var cause = throwable
        val seen = mutableSetOf<Throwable>()
        while (cause != null && seen.add(cause)) {
            append("        原因 ").append(cause::class.java.name)
            cause.message?.let { append(": ").append(it.replace('\n', ' ').replace('\r', ' ')) }
            append('\n')
            cause = cause.cause
        }
    }
}
