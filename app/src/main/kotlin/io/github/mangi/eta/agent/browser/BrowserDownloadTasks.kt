package io.github.mangi.eta.agent.browser

import android.content.Context
import android.net.Uri
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call

/**
 * 宿主侧的网页媒体下载任务：开在独立线程里跑，不占浏览器操作锁。
 *
 * 模型拿到的是任务号，之后用 `download_status` 查进度、`download_cancel` 停下；
 * 用户在通知栏也能停。终态保留最近若干条，供模型和用户回看结果。
 */
internal object BrowserDownloadTasks {

    data class Snapshot(
        val id: String,
        val kind: String,
        val state: String,
        val name: String,
        val path: String,
        val bytes: Long,
        val segments: Int,
        val totalSegments: Int,
        val live: Boolean,
        val extraName: String,
        val extraPath: String,
        val warning: String,
        val code: String,
        val message: String,
        val startedAtMs: Long,
        val updatedAtMs: Long,
    )

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "eta-web-download").apply { isDaemon = true }
    }
    private val tasks = CopyOnWriteArrayList<BrowserDownloadTask>()
    private val sequence = AtomicLong(0L)

    fun startHls(
        context: Context,
        manifestUrl: String,
        fileName: String,
        userAgent: String,
        referer: String,
    ): BrowserDownloadTask = start(context, "hls", fileName) { task ->
        BrowserHlsDownloader(context.applicationContext).download(
            manifestUrl = manifestUrl,
            fileName = fileName,
            userAgent = userAgent,
            referer = referer,
            control = task,
        )
    }

    fun startDash(
        context: Context,
        manifestUrl: String,
        fileName: String,
        userAgent: String,
        referer: String,
    ): BrowserDownloadTask = start(context, "dash", fileName) { task ->
        BrowserDashDownloader(context.applicationContext).download(
            manifestUrl = manifestUrl,
            fileName = fileName,
            userAgent = userAgent,
            referer = referer,
            control = task,
        )
    }

    fun snapshots(): List<Snapshot> =
        tasks.sortedByDescending { it.startedAtMs }.map { it.toSnapshot() }

    fun find(id: String): BrowserDownloadTask? = tasks.firstOrNull { it.matches(id) }

    fun cancel(id: String): Boolean {
        val task = find(id) ?: return false
        task.cancel()
        return true
    }

    private fun start(
        context: Context,
        kind: String,
        name: String,
        work: (BrowserDownloadTask) -> MediaDownloadResult,
    ): BrowserDownloadTask {
        val task = BrowserDownloadTask(
            id = "dl-${sequence.incrementAndGet()}",
            kind = kind,
            context = context.applicationContext,
            initialName = name,
        )
        tasks.add(task)
        prune()
        executor.execute {
            try {
                val result = work(task)
                task.complete(result)
            } catch (failure: MediaDownloadFailure) {
                task.fail(failure.code, failure.message)
            } catch (failure: MediaDownloadCancelled) {
                task.cancelled()
            } catch (throwable: Throwable) {
                task.fail("DOWNLOAD_FAILED", throwable.message.orEmpty().take(200).ifBlank { "下载线程异常退出" })
            }
        }
        return task
    }

    /** 终态最多留 12 条；正在跑的永不淘汰。 */
    private fun prune() {
        val finished = tasks.filter { it.state != BrowserDownloadTask.STATE_RUNNING }
            .sortedByDescending { it.updatedAtMs }
        finished.drop(MAX_FINISHED).forEach { tasks.remove(it) }
    }

    private const val MAX_FINISHED = 12
}

/** 下载引擎要用的最小控制面：取消判断、请求登记、进度回报。 */
internal interface DownloadControl {
    val cancelled: Boolean
    fun track(call: Call)
    fun untrack(call: Call)
    fun onProgress(done: Int, total: Int, bytes: Long)
    fun onPhase(title: String, detail: String)
}

internal class BrowserDownloadTask internal constructor(
    val id: String,
    val kind: String,
    private val context: Context,
    initialName: String,
) : DownloadControl {

    @Volatile var state: String = STATE_RUNNING
        private set
    @Volatile var name: String = initialName
        private set
    @Volatile var path: String = ""
        private set
    @Volatile var bytes: Long = 0L
        private set
    @Volatile var segments: Int = 0
        private set
    @Volatile var totalSegments: Int = 0
        private set
    @Volatile var live: Boolean = false
        private set
    @Volatile var extraName: String = ""
        private set
    @Volatile var extraPath: String = ""
        private set
    @Volatile var warning: String = ""
        private set
    @Volatile var code: String = ""
        private set
    @Volatile var message: String = ""
        private set
    @Volatile var contentUri: Uri? = null
        private set
    @Volatile var mimeType: String = "video/*"
        private set
    @Volatile var phase: String = "准备下载"
        private set
    val startedAtMs: Long = System.currentTimeMillis()

    @Volatile var updatedAtMs: Long = startedAtMs
        private set

    private val cancelFlag = AtomicBoolean(false)
    private val calls = CopyOnWriteArrayList<Call>()
    private val lastNotifyMs = AtomicLong(0L)
    private val lastNotifyPercent = AtomicLong(-1L)

    override val cancelled: Boolean get() = cancelFlag.get()

    override fun track(call: Call) {
        if (cancelled) {
            runCatching { call.cancel() }
            return
        }
        calls.add(call)
    }

    override fun untrack(call: Call) {
        calls.remove(call)
    }

    override fun onProgress(done: Int, total: Int, bytes: Long) {
        segments = done
        totalSegments = total
        this.bytes = bytes
        updatedAtMs = System.currentTimeMillis()
        val percent = if (total > 0) done * 100L / total else -1L
        val now = System.currentTimeMillis()
        if (now - lastNotifyMs.get() >= NOTIFY_INTERVAL_MS || percent != lastNotifyPercent.get()) {
            lastNotifyMs.set(now)
            lastNotifyPercent.set(percent)
            BrowserDownloadNotification.update(this)
        }
    }

    override fun onPhase(title: String, detail: String) {
        phase = if (detail.isBlank()) title else "$title · $detail"
        updatedAtMs = System.currentTimeMillis()
        BrowserDownloadNotification.update(this)
    }

    fun cancel() {
        if (state != STATE_RUNNING) return
        cancelFlag.set(true)
        calls.forEach { runCatching { it.cancel() } }
        calls.clear()
    }

    internal fun complete(result: MediaDownloadResult) {
        name = result.name
        path = result.relativePath
        bytes = result.bytes
        segments = result.segments
        totalSegments = if (result.live) result.segments else result.totalSegments
        live = result.live
        extraName = result.extraName
        extraPath = result.extraPath
        warning = result.warning
        contentUri = result.contentUri
        mimeType = result.mimeType
        state = if (result.cancelled) STATE_CANCELLED else STATE_COMPLETED
        updatedAtMs = System.currentTimeMillis()
        BrowserDownloadNotification.update(this)
    }

    internal fun fail(errorCode: String, errorMessage: String) {
        code = errorCode
        message = errorMessage
        state = STATE_FAILED
        updatedAtMs = System.currentTimeMillis()
        BrowserDownloadNotification.update(this)
    }

    internal fun cancelled() {
        state = STATE_CANCELLED
        warning = "已停止；文件只包含停止前已经下载的部分。"
        updatedAtMs = System.currentTimeMillis()
        BrowserDownloadNotification.update(this)
    }

    fun matches(rawId: String): Boolean {
        val value = rawId.trim()
        return value.isNotEmpty() && (value == id || id.endsWith(value))
    }

    fun toSnapshot(): BrowserDownloadTasks.Snapshot = BrowserDownloadTasks.Snapshot(
        id = id,
        kind = kind,
        state = state,
        name = name,
        path = path,
        bytes = bytes,
        segments = segments,
        totalSegments = totalSegments,
        live = live,
        extraName = extraName,
        extraPath = extraPath,
        warning = warning,
        code = code,
        message = message,
        startedAtMs = startedAtMs,
        updatedAtMs = updatedAtMs,
    )

    internal val appContext: Context get() = context

    internal fun snapshotNotificationKey(): String = "$id/$state/$segments"

    companion object {
        const val STATE_RUNNING = "running"
        const val STATE_COMPLETED = "completed"
        const val STATE_FAILED = "failed"
        const val STATE_CANCELLED = "cancelled"

        private const val NOTIFY_INTERVAL_MS = 1_200L
    }
}
