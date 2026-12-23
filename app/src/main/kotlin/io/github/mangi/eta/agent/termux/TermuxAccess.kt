package io.github.mangi.eta.agent.termux

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.io.File
import java.util.UUID

/**
 * Termux 的一次性命令通道。
 *
 * 只走 `RUN_COMMAND` Intent：没有 PTY、没有 stdin，也不适合常驻服务。
 * 输出写在公共下载目录，由本进程轮询回收；Termux 未安装、未授权或没开
 * `allow-external-apps` 时返回 [Outcome.Unavailable]，调用方自行降级。
 */
internal object TermuxAccess {
    const val PACKAGE_NAME = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"

    private const val SERVICE_CLASS = "com.termux.app.RunCommandService"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"
    private const val EXTRA_COMMAND_LABEL = "com.termux.RUN_COMMAND_COMMAND_LABEL"

    private const val TERMUX_HOME = "/data/data/com.termux/files/home"
    private const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"
    private const val OUTPUT_ROOT = "/sdcard/Download/Eta/termux"

    /** Termux 真正开始执行的等待窗口；超时视为它没接受这次调用。 */
    private const val START_ACK_MS = 5_000L
    private const val MAX_OUTPUT_CHARS = 16_000

    private val requests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Agent 侧请求授权时发出；前台界面收到后拉起系统权限弹窗。 */
    val permissionRequests: SharedFlow<Unit> = requests

    fun requestPermission() {
        requests.tryEmit(Unit)
    }

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE_NAME, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun hasPermission(context: Context): Boolean =
        context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun run(
        context: Context,
        command: String,
        cwd: String?,
        timeoutMs: Long,
        /** root 可用时由特权通道直接 am 起服务，绕开后台 FGS 限制；返回是否成功。 */
        privilegedExec: ((String) -> Boolean)? = null,
    ): Outcome {
        if (!isInstalled(context)) return Outcome.Unavailable("termux_not_installed")
        if (!hasPermission(context)) return Outcome.PermissionRequired

        val root = File(OUTPUT_ROOT, UUID.randomUUID().toString())
        if (!root.mkdirs() && !root.isDirectory) {
            return Outcome.Unavailable("termux_output_unavailable")
        }
        val started = File(root, "started")
        val stdoutFile = File(root, "stdout")
        val stderrFile = File(root, "stderr")
        val exitFile = File(root, "exit")

        // 命令原样交给 Termux 的 bash；重定向与退出码由脚本自己写，避免依赖 RUN_COMMAND 的回包。
        val script = buildString {
            append("printf 1 > ").append(shellQuote(started.absolutePath)).append('\n')
            if (!cwd.isNullOrBlank()) {
                append("cd ").append(shellQuote(cwd)).append(" || exit 96\n")
            }
            append("{ ").append(command).append("\n} > ")
                .append(shellQuote(stdoutFile.absolutePath))
                .append(" 2> ")
                .append(shellQuote(stderrFile.absolutePath))
                .append('\n')
            append("printf '%s' \"\$?\" > ").append(shellQuote(exitFile.absolutePath)).append('\n')
        }
        val scriptFile = File(root, "run.sh")
        val written = runCatching {
            scriptFile.writeText(script)
            scriptFile.setReadable(true, false)
            true
        }.getOrDefault(false)
        if (!written) {
            root.deleteRecursively()
            return Outcome.Unavailable("termux_script_unwritable")
        }

        val intent = Intent(ACTION_RUN_COMMAND).apply {
            component = ComponentName(PACKAGE_NAME, SERVICE_CLASS)
            putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
            putExtra(EXTRA_ARGUMENTS, arrayOf(scriptFile.absolutePath))
            putExtra(EXTRA_WORKDIR, TERMUX_HOME)
            putExtra(EXTRA_BACKGROUND, true)
            // 不改用户当前会话，后台跑完即走。
            putExtra(EXTRA_SESSION_ACTION, "0")
            putExtra(EXTRA_COMMAND_LABEL, "Eta")
        }
        // 布置任务到等结果的这段不能睡：唤醒锁只保护派发与回收，Termux 自己的前台服务负责它那侧活着。
        val wakeLock = runCatching {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Eta:TermuxRun")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(timeoutMs.coerceAtLeast(1_000L) + 10_000L)
                }
        }.getOrNull()
        try {
            val launchErrors = mutableListOf<String>()
            var launched = false
            // 有 root 时优先走 am：后台起服务不受前台服务启动限制，也不需要拉起 Termux 界面。
            if (privilegedExec != null) {
                val startedByRoot = runCatching {
                    privilegedExec(amStartCommand(scriptFile.absolutePath))
                }.getOrDefault(false)
                if (startedByRoot) launched = true else launchErrors += "privileged"
            }
            if (!launched) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                    launched = true
                } catch (failure: Throwable) {
                    launchErrors += failure.javaClass.simpleName
                }
            }
            // 后台 FGS 被系统拦住时，再试普通 startService；Termux 服务自己会转前台。
            if (!launched) {
                try {
                    context.startService(intent)
                    launched = true
                } catch (failure: Throwable) {
                    launchErrors += failure.javaClass.simpleName
                }
            }
            if (!launched) {
                root.deleteRecursively()
                return Outcome.Unavailable("termux_start_failed:${launchErrors.joinToString("|")}")
            }

            val startAt = System.currentTimeMillis()
            val deadline = startAt + timeoutMs.coerceAtLeast(1_000L)
            while (System.currentTimeMillis() < deadline) {
                if (exitFile.exists()) {
                    val outcome = Outcome.Completed(
                        exitCode = exitFile.readText().trim().toIntOrNull() ?: -1,
                        stdout = readCapped(stdoutFile),
                        stderr = readCapped(stderrFile),
                        truncated = stdoutFile.length() > MAX_OUTPUT_CHARS ||
                            stderrFile.length() > MAX_OUTPUT_CHARS,
                    )
                    root.deleteRecursively()
                    return outcome
                }
                if (!started.exists() && System.currentTimeMillis() - startAt > START_ACK_MS) {
                    root.deleteRecursively()
                    return Outcome.Unavailable("termux_not_ready")
                }
                Thread.sleep(100)
            }
            return Outcome.TimedOut(
                stdout = readCapped(stdoutFile),
                stderr = readCapped(stderrFile),
            )
        } finally {
            if (wakeLock?.isHeld == true) wakeLock.release()
        }
    }

    /** root 通道用：与上面的 Intent 等价，但不经过 Eta 的后台启动限制。 */
    private fun amStartCommand(scriptPath: String): String = buildString {
        append("am start-foreground-service --user 0 -n ")
        append(PACKAGE_NAME).append('/').append(SERVICE_CLASS)
        append(" -a ").append(ACTION_RUN_COMMAND)
        append(" --es ").append(EXTRA_COMMAND_PATH).append(' ').append(shellQuote(TERMUX_BASH))
        append(" --esa ").append(EXTRA_ARGUMENTS).append(' ').append(shellQuote(scriptPath))
        append(" --es ").append(EXTRA_WORKDIR).append(' ').append(shellQuote(TERMUX_HOME))
        append(" --ez ").append(EXTRA_BACKGROUND).append(" true")
        append(" --es ").append(EXTRA_SESSION_ACTION).append(" 0")
    }

    private fun readCapped(file: File): String {
        if (!file.exists()) return ""
        return runCatching {
            file.bufferedReader().use { reader ->
                val buffer = CharArray(MAX_OUTPUT_CHARS)
                val read = reader.read(buffer)
                if (read <= 0) "" else String(buffer, 0, read)
            }
        }.getOrDefault("")
    }

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    sealed interface Outcome {
        data class Completed(
            val exitCode: Int,
            val stdout: String,
            val stderr: String,
            val truncated: Boolean,
        ) : Outcome

        data class TimedOut(
            val stdout: String,
            val stderr: String,
        ) : Outcome

        data class Unavailable(val reason: String) : Outcome

        data object PermissionRequired : Outcome
    }
}
