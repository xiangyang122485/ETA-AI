package io.github.mangi.eta.agent.display

import android.content.Context
import io.github.mangi.eta.agent.device.DeviceToolContract
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Root 息屏执行的进程桥。
 *
 * 代理运行期间，如果用户打开了「允许息屏执行」且当前是 Root 身份，就在 su 下拉起一个短命
 * app_process（[ScreenOffCommandMain]）：它只做两件事——把物理屏幕背光关掉、持续给系统喂
 * 逻辑用户活动，让 WindowManager 与无障碍窗口树以为屏幕仍亮着。这样虚拟屏、主屏 GUI、终端
 * 等全部照常执行，而用户看到的是黑屏；本轮结束后助手恢复背光并退出，不留常驻进程。
 */
internal object RootScreenOffBridge {

    private const val READY_PREFIX = "ETA_SCREEN_OFF_READY"
    private const val OK_PREFIX = "ETA_SCREEN_OFF_OK"
    private const val ERROR_PREFIX = "ETA_SCREEN_OFF_ERR"

    @Volatile
    var isActive: Boolean = false
        private set

    private val starting = AtomicBoolean(false)
    private val lock = Any()
    private var process: Process? = null

    /**
     * 异步启动。启动失败或超时回调 false，由调用方退回原有亮屏策略，绝不让屏幕停在半残状态。
     */
    fun start(context: Context, onResult: (Boolean) -> Unit) {
        if (isActive) {
            onResult(true)
            return
        }
        if (!starting.compareAndSet(false, true)) {
            onResult(isActive)
            return
        }
        val appContext = context.applicationContext
        thread(name = "eta-screen-off-start", isDaemon = true) {
            val ok = runCatching { launchAndEnable(appContext) }.getOrElse { throwable ->
                AndroidAgentLogger.warn("Root screen-off bridge start failed: type=${throwable.safeLogType()}")
                false
            }
            isActive = ok
            starting.set(false)
            onResult(ok)
        }
    }

    fun stop() {
        if (!isActive && process == null) return
        synchronized(lock) {
            val running = process
            process = null
            isActive = false
            if (running != null) {
                runCatching {
                    running.outputStream.write("disable\n".toByteArray(Charsets.UTF_8))
                    running.outputStream.flush()
                }
                runCatching {
                    running.outputStream.write("quit\n".toByteArray(Charsets.UTF_8))
                    running.outputStream.flush()
                    running.outputStream.close()
                }
                runCatching {
                    if (!running.waitFor(600, TimeUnit.MILLISECONDS)) running.destroy()
                }
                runCatching { if (running.isAlive) running.destroyForcibly() }
            }
        }
    }

    private fun launchAndEnable(context: Context): Boolean {
        val apkPath = context.applicationInfo.sourceDir
        val command = "CLASSPATH=${DeviceToolContract.quote(apkPath)} app_process /system/bin " +
            "io.github.mangi.eta.agent.display.ScreenOffCommandMain"
        val started = ProcessBuilder(RootAccess.suBinary, "-c", command)
            .redirectErrorStream(true)
            .start()
        synchronized(lock) { process = started }

        val lines = LinkedBlockingQueue<String>()
        thread(name = "eta-screen-off-stdout", isDaemon = true) {
            try {
                BufferedReader(InputStreamReader(started.inputStream, Charsets.UTF_8)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        lines.offer(line)
                    }
                }
            } catch (_: Exception) {
                // 进程退出或管道关闭都按启动失败处理。
            } finally {
                lines.offer(EOF_MARKER)
            }
        }

        val ready = awaitLine(lines, READY_PREFIX, 3_000L) != null
        if (!ready) {
            cleanupFailed(started)
            AndroidAgentLogger.warn("Root screen-off bridge not ready within timeout")
            return false
        }
        runCatching {
            started.outputStream.write("enable\n".toByteArray(Charsets.UTF_8))
            started.outputStream.flush()
        }.onFailure { throwable ->
            cleanupFailed(started)
            AndroidAgentLogger.warn("Root screen-off bridge command failed: type=${throwable.safeLogType()}")
            return false
        }
        val enabledLine = awaitLine(lines, OK_PREFIX, 4_000L)
            ?: awaitLine(lines, ERROR_PREFIX, 200L)
        val ok = enabledLine?.startsWith(OK_PREFIX) == true
        if (!ok) {
            cleanupFailed(started)
            AndroidAgentLogger.warn("Root screen-off bridge enable rejected: ${enabledLine.orEmpty().take(120)}")
        }
        return ok
    }

    private fun awaitLine(lines: LinkedBlockingQueue<String>, prefix: String, timeoutMs: Long): String? {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return null
            val line = lines.poll(remaining, TimeUnit.NANOSECONDS) ?: return null
            if (line == EOF_MARKER) return null
            if (line.startsWith(prefix)) return line
            // 其它前缀（READY 等）不是本次要等的回执，继续往后读。
            if (line.startsWith(ERROR_PREFIX) && prefix != ERROR_PREFIX) return line
        }
    }

    private fun cleanupFailed(process: Process) {
        synchronized(lock) {
            if (this.process === process) this.process = null
            isActive = false
        }
        runCatching { process.outputStream.close() }
        runCatching { if (!process.waitFor(400, TimeUnit.MILLISECONDS)) process.destroy() }
        runCatching { if (process.isAlive) process.destroyForcibly() }
    }

    private const val EOF_MARKER = "__ETA_SCREEN_OFF_EOF__"
}