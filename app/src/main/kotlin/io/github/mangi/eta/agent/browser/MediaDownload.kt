package io.github.mangi.eta.agent.browser

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/**
 * 分片下载引擎共用的类型与 HTTP 层：HLS 与 DASH 都按同一种结果与错误语义回报。
 *
 * 请求跟着页面走（UA、Cookie、Referer），否则不少站点会回 403；
 * 超时按单次请求算，整条下载没有全局死限。
 */
internal class MediaDownloadFailure(val code: String, override val message: String) : Exception(message)

internal class MediaDownloadCancelled : Exception()

internal data class MediaDownloadResult(
    val name: String,
    val relativePath: String,
    val bytes: Long,
    val segments: Int,
    val totalSegments: Int,
    val mimeType: String,
    val warning: String,
    val live: Boolean,
    val cancelled: Boolean,
    val contentUri: Uri?,
    /** 音轨没能与视频合并时，单独保存的文件；为空表示没有这个文件。 */
    val extraName: String = "",
    val extraPath: String = "",
)

internal fun DownloadControl.throwIfCancelled() {
    if (cancelled) throw MediaDownloadCancelled()
}

/** 睡眠也要能被取消叫醒：被取消时最多 200 ms 就退出。 */
internal fun DownloadControl.sleepCancellable(millis: Long) {
    var remaining = millis
    while (remaining > 0) {
        throwIfCancelled()
        val slice = minOf(remaining, 200L)
        Thread.sleep(slice)
        remaining -= slice
    }
}

/**
 * 取片与写盘分开：固定 4 个线程按窗口取，主线程按原顺序写。
 *
 * 顺序写入是合并文件能播的前提；并行只发生在取片与解密，内存里最多压 4 片。
 */
internal object SegmentPipeline {
    fun run(
        count: Int,
        control: DownloadControl,
        fetch: (Int) -> ByteArray,
        write: (Int, ByteArray) -> Unit,
    ) {
        if (count <= 0) return
        val pool = Executors.newFixedThreadPool(minOf(WORKERS, count)) { runnable ->
            Thread(runnable, "eta-web-download-segment").apply { isDaemon = true }
        }
        try {
            val queue = ArrayDeque<Future<ByteArray>>()
            var submitted = 0
            fun submitNext() {
                val index = submitted++
                queue.addLast(pool.submit(Callable { fetch(index) }))
            }
            repeat(minOf(WINDOW, count)) { submitNext() }
            for (index in 0 until count) {
                control.throwIfCancelled()
                val data = try {
                    queue.removeFirst().get()
                } catch (failure: ExecutionException) {
                    throw (failure.cause ?: failure)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw MediaDownloadCancelled()
                }
                write(index, data)
                if (submitted < count) submitNext()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    private const val WORKERS = 4
    private const val WINDOW = 4
}

internal class MediaHttp(
    private val userAgent: String,
    private val referer: String,
    private val control: DownloadControl,
) {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    fun fetchBytes(url: String, limit: Long, noCache: Boolean = false): ByteArray {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw MediaDownloadFailure("DOWNLOAD_UNSUPPORTED", "清单引用了非 http(s) 地址")
        }
        var lastError: Exception? = null
        repeat(2) { _ ->
            control.throwIfCancelled()
            try {
                val call = client.newCall(request(url, noCache))
                control.track(call)
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                        return readLimited(response, limit)
                    }
                } finally {
                    control.untrack(call)
                }
            } catch (cancelled: MediaDownloadCancelled) {
                throw cancelled
            } catch (failure: MediaDownloadFailure) {
                throw failure
            } catch (failure: IllegalArgumentException) {
                throw MediaDownloadFailure("DOWNLOAD_UNSUPPORTED", "清单里的地址不可用")
            } catch (failure: IOException) {
                if (control.cancelled) throw MediaDownloadCancelled()
                lastError = failure
            }
        }
        throw MediaDownloadFailure("DOWNLOAD_FAILED", "下载请求没有成功：${lastError?.message.orEmpty().take(120)}")
    }

    fun fetchText(url: String, limit: Long, noCache: Boolean = true): String =
        fetchBytes(url, limit, noCache).toString(Charsets.UTF_8)

    /** 整文件下载：按块直接写给调用方，不在内存里攒整份文件。 */
    fun streamTo(url: String, noCache: Boolean = false, sink: (ByteArray, Int) -> Unit) {
        if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
            throw MediaDownloadFailure("DOWNLOAD_UNSUPPORTED", "清单引用了非 http(s) 地址")
        }
        control.throwIfCancelled()
        val call = client.newCall(request(url, noCache))
        control.track(call)
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw MediaDownloadFailure("DOWNLOAD_FAILED", "下载请求没有成功：HTTP ${response.code}")
                }
                val buffer = ByteArray(256 * 1024)
                response.body.byteStream().use { stream ->
                    while (true) {
                        control.throwIfCancelled()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        sink(buffer, read)
                    }
                }
            }
        } catch (cancelled: MediaDownloadCancelled) {
            throw cancelled
        } catch (failure: MediaDownloadFailure) {
            throw failure
        } catch (failure: IllegalStateException) {
            throw MediaDownloadFailure("DOWNLOAD_UNSUPPORTED", "清单里的地址不可用")
        } catch (failure: java.io.IOException) {
            if (control.cancelled) throw MediaDownloadCancelled()
            throw MediaDownloadFailure("DOWNLOAD_FAILED", "下载请求没有成功：${failure.message.orEmpty().take(120)}")
        } finally {
            control.untrack(call)
        }
    }

    private fun request(url: String, noCache: Boolean): Request {
        val builder = Request.Builder().url(url)
        if (userAgent.isNotBlank()) builder.header("User-Agent", userAgent)
        if (referer.startsWith("http", ignoreCase = true)) builder.header("Referer", referer)
        if (noCache) builder.header("Cache-Control", "no-cache")
        runCatching { CookieManager.getInstance().getCookie(url) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { builder.header("Cookie", it) }
        return builder.build()
    }

    private fun readLimited(response: Response, limit: Long): ByteArray {
        val body = response.body
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        body.byteStream().use { stream ->
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                if (output.size() > limit) {
                    throw MediaDownloadFailure("TOO_LARGE", "这一段内容超过 ${sizeLabel(limit)}，当前不会继续下载")
                }
            }
        }
        return output.toByteArray()
    }

    private fun sizeLabel(bytes: Long): String =
        if (bytes >= 1024 * 1024) "${bytes / 1024 / 1024} MB" else "${bytes / 1024} KB"
}

/** 分片落盘前的空间检查：取不到剩余空间时放行，不拦本来能写的设备。 */
internal object DownloadSpace {
    private const val MIN_FREE_RESERVE_BYTES = 128L * 1024 * 1024

    fun hasRoom(context: Context): Boolean {
        val probe = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: context.filesDir
        val usable = probe.usableSpace
        return usable <= 0L || usable > MIN_FREE_RESERVE_BYTES
    }
}
