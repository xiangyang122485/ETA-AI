package io.github.mangi.eta.agent.browser

import android.content.Context
import android.os.Environment
import android.util.Base64
import android.webkit.JavascriptInterface
import java.io.IOException
import java.util.UUID
import org.json.JSONObject

/**
 * Blob 落盘桥：页面把 Blob 切成 base64 分片，宿主决定目录、文件名与上限。
 *
 * 页面拿不到绝对路径，也拿不到写文件的句柄；桥只接受带会话令牌的调用。
 * Blob 先写进公共 `Download/Eta`，完成后清除 pending 标记，系统相册/文件管理器可见；
 * MediaStore 不可用时退回应用自己的下载目录，至少不丢文件。
 */
internal class BrowserBlobBridge(
    private val context: Context,
    private val sessionToken: String,
) {
    private val lock = Any()
    private val transfers = HashMap<String, Pending>()

    @JavascriptInterface
    fun begin(token: String?, size: Long, mimeType: String?, fileName: String?): String {
        if (!authorized(token)) return error("FORBIDDEN", "下载桥令牌无效")
        if (size < 0L || size > MAX_BYTES) {
            return error("TOO_LARGE", "Blob 超过 ${MAX_BYTES / 1024 / 1024} MB 上限")
        }
        if (!hasFreeSpace(size)) return error("NOT_ENOUGH_SPACE", "剩余空间不足")
        val transfer = UUID.randomUUID().toString()
        return synchronized(lock) {
            if (transfers.size >= MAX_TRANSFERS) {
                return@synchronized error("BUSY", "同时进行的 Blob 下载太多")
            }
            val pending = try {
                Pending(BrowserDownloadSink.open(context, fileName, mimeType), size)
            } catch (failure: Exception) {
                return@synchronized error("OPEN_FAILED", "无法创建下载文件")
            }
            transfers[transfer] = pending
            JSONObject()
                .put("ok", true)
                .put("transfer", transfer)
                .put("name", pending.sink.displayName)
                .put("mime", pending.sink.mimeType)
                .put("max_bytes", MAX_BYTES)
                .toString()
        }
    }

    @JavascriptInterface
    fun append(token: String?, transfer: String?, base64: String?): String {
        if (!authorized(token)) return error("FORBIDDEN", "下载桥令牌无效")
        if (base64.isNullOrEmpty()) return ok(written = 0L)
        if (base64.length > MAX_CHUNK_CHARS) return error("TOO_LARGE", "分片超过上限")
        val bytes = try {
            Base64.decode(base64, Base64.NO_WRAP)
        } catch (_: IllegalArgumentException) {
            return error("BAD_CHUNK", "分片不是有效的 base64")
        }
        return synchronized(lock) {
            val pending = transfers[transfer] ?: return@synchronized error("NOT_FOUND", "下载通道已结束")
            val limit = if (pending.declaredBytes > 0L) pending.declaredBytes else MAX_BYTES
            if (pending.written + bytes.size > limit) {
                discardLocked(transfer, pending)
                return@synchronized error("TOO_LARGE", "写入超过 Blob 声明的大小")
            }
            try {
                pending.sink.output.write(bytes)
                pending.written += bytes.size
                ok(written = pending.written)
            } catch (_: IOException) {
                discardLocked(transfer, pending)
                error("WRITE_FAILED", "写入下载文件失败")
            }
        }
    }

    @JavascriptInterface
    fun finish(token: String?, transfer: String?): String {
        if (!authorized(token)) return error("FORBIDDEN", "下载桥令牌无效")
        return synchronized(lock) {
            val pending = transfers.remove(transfer) ?: return@synchronized error("NOT_FOUND", "下载通道已结束")
            try {
                complete(pending)
            } catch (_: Exception) {
                discardLocked(transfer, pending)
                error("FINALIZE_FAILED", "下载文件没有保存成功")
            }
        }
    }

    @JavascriptInterface
    fun abort(token: String?, transfer: String?, reason: String?): String {
        if (!authorized(token)) return error("FORBIDDEN", "下载桥令牌无效")
        synchronized(lock) {
            transfers[transfer]?.let { discardLocked(transfer, it) }
        }
        return ok()
    }

    /** 页面导航或 WebView 销毁时，把没有收尾的通道关掉，避免留下半截文件。 */
    fun closeAll() {
        synchronized(lock) {
            transfers.keys.toList().forEach { transfer ->
                transfers[transfer]?.let { discardLocked(transfer, it) }
            }
        }
    }

    private fun authorized(token: String?): Boolean = token != null && token == sessionToken

    private fun complete(pending: Pending): String {
        pending.sink.complete()
        return JSONObject()
            .put("ok", true)
            .put("name", pending.sink.displayName)
            .put("mime", pending.sink.mimeType)
            .put("bytes", pending.written)
            .put("relative_path", pending.sink.relativePath)
            .toString()
    }

    private fun discardLocked(transfer: String?, pending: Pending) {
        transfers.remove(transfer)
        pending.sink.discard()
    }

    private fun hasFreeSpace(declared: Long): Boolean {
        val probe = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
        return declared <= 0L || probe.usableSpace > declared + MIN_FREE_RESERVE_BYTES
    }

    private fun ok(written: Long? = null): String =
        JSONObject().put("ok", true).also { json ->
            written?.let { json.put("written", it) }
        }.toString()

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("error", message).toString()

    private data class Pending(
        val sink: BrowserDownloadSink,
        val declaredBytes: Long,
        var written: Long = 0L,
    )

    companion object {
        const val JS_NAME = "__etaBlobSink"
        const val MAX_BYTES = 512L * 1024 * 1024
        const val DEFAULT_CHUNK_BYTES = 128 * 1024
        private const val MAX_TRANSFERS = 3
        private const val MAX_CHUNK_CHARS = 2 * 1024 * 1024
        private const val MIN_FREE_RESERVE_BYTES = 32L * 1024 * 1024
    }
}
