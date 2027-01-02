package io.github.mangi.eta.agent.terminal

import android.content.Context
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.runtime.AgentExecutionService
import io.github.mangi.eta.agent.runtime.BackgroundJobWakeupCoordinator
import java.io.File
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths

internal enum class LinuxExecutionBackend(val wireName: String) {
    CHROOT("chroot"),
    PROOT("proot"),
}

/**
 * 本地 App 进程该用哪条身份。
 *
 * Android 环境下的特权命令（安装器 preflight、rootfs 解包、挂载）在 root 已授权时必须走 su，
 * 否则 `id -u` 拿到的是 App UID，chroot 安装会以 PREFLIGHT_ROOT_UNAVAILABLE 结束。
 * 这与官方 3.4.4 的 `defaultIdentity` 逐格一致；adb 那条流的身份由 [TerminalRuntime.privilegedIdentity] 另给。
 */
internal fun resolveLocalIdentity(
    environment: TerminalEnvironment,
    backend: LinuxExecutionBackend,
    rootGranted: Boolean,
): ExecutionIdentity = when {
    environment.isLinux ->
        if (backend == LinuxExecutionBackend.PROOT) ExecutionIdentity.USER else ExecutionIdentity.ROOT
    rootGranted -> ExecutionIdentity.ROOT
    else -> ExecutionIdentity.USER
}

/** App 进程的终端运行条件；读取能力不会触发 su 授权。 */
internal object TerminalRuntime {
    const val ROOT_WORKSPACE_PATH = "/data/local/tmp/eta"

    /** adb 用的是 shell 身份，和 root 自己建的目录分开，避免互相挡写入。 */
    const val ADB_WORKSPACE_PATH = "/data/local/tmp/eta-adb"
    const val LINUX_WORKSPACE_PATH = "/workspace"

    @Volatile private var appContext: Context? = null
    private var backgroundJobs: BackgroundTerminalJobs? = null

    @Synchronized
    fun backgroundJobs(context: Context): BackgroundTerminalJobs {
        val app = context.applicationContext
        return backgroundJobs ?: run {
            val supervisor = DetachedTaskSupervisor(AndroidAgentLogger, DetachedTaskSupervisor.defaultRecordsFile(app))
            BackgroundTerminalJobs(
                supervisor = supervisor,
                logger = AndroidAgentLogger,
                acquireLease = { onStop -> AgentExecutionService.acquire(app, "terminal-background-commands", onStop = onStop) },
                releaseLease = { AgentExecutionService.release("terminal-background-commands") },
                onCompleted = { task ->
                    BackgroundCommandNotification.show(app, task)
                    val logs = supervisor.readLogs(task.id, BackgroundJobWakeupCoordinator.INLINE_TAIL_READ_BYTES)
                    BackgroundJobWakeupCoordinator.onTaskCompleted(
                        context = app,
                        task = task,
                        outputPath = supervisor.hostDaemonPath(task, task.logPath),
                        logs = logs,
                    )
                },
                completionNotificationsEnabled = { app.getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled() },
                onActiveChanged = { tasks ->
                    AgentExecutionService.updateBackgroundCommands(
                        tasks.sortedByDescending { it.startedAt }.map { it.description.ifBlank { it.command } },
                    )
                },
            ).also { backgroundJobs = it }
        }
    }

    fun acquireUserTask(id: String, onStop: () -> Unit): Boolean =
        appContext?.let { AgentExecutionService.acquire(it, id, onStop = onStop) } ?: true

    fun releaseUserTask(id: String) {
        if (appContext != null) AgentExecutionService.release(id)
    }

    fun initialize(context: Context) {
        appContext = context.applicationContext
        File(userWorkspacePath).mkdirs()
    }

    val rootAvailable: Boolean get() = RootAccess.isGranted
    val publicStorageGranted: Boolean get() = appContext != null && android.os.Environment.isExternalStorageManager()
    val nativeLibraryDir: File? get() = appContext?.applicationInfo?.nativeLibraryDir?.let(::File)
    val userWorkspacePath: String get() = appContext?.let {
        TerminalPrivateStorage.workspace(it.filesDir).absolutePath
    } ?: File(System.getProperty("java.io.tmpdir"), "eta-terminal-workspace").absolutePath
    val temporaryDirectory: File get() = appContext?.let { File(it.cacheDir, "terminal/proot") }
        ?: File(System.getProperty("java.io.tmpdir"), "eta-proot")

    /**
     * 本机最高可用权限：root 已授权就用 root（官方原本的链路），
     * 否则用无线调试的 adbd（实测 `uid=2000(shell)`），两者都没有才退回 App 身份。
     */
    fun privilegedIdentity(): ExecutionIdentity = when {
        RootAccess.isGranted -> ExecutionIdentity.ROOT
        AdbAccess.isEnabled -> ExecutionIdentity.ADB
        else -> ExecutionIdentity.USER
    }

    /** 有没有一条特权通道可用；工具目录按它决定特权能力要不要摆到模型眼前。 */
    fun hasPrivilegedChannel(): Boolean = RootAccess.isGranted || AdbAccess.isEnabled

    /**
     * 本地 App 进程可用的身份：Linux chroot 需要 root，其余一律普通应用身份。
     *
     * adb 是宿主侧 adbd 那条流的身份，本地进程无法以它启动（[ShellProcessSupervisor.startShellProcess]
     * 对此显式拒绝）。凡经 startShellProcess/runOneShotShell 起进程的调用点取这里；
     * 走 adbd 的一次性命令取 [privilegedIdentity]，由 CommandExecutors 按身份分派执行器。
     */
    fun localIdentity(environment: TerminalEnvironment, rootfsPath: String? = null): ExecutionIdentity =
        resolveLocalIdentity(
            environment = environment,
            backend = LinuxEnvironmentPaths.backendOf(rootfsPath),
            rootGranted = RootAccess.isGranted,
        )

    fun workspace(identity: ExecutionIdentity): String = when (identity) {
        ExecutionIdentity.ROOT -> ROOT_WORKSPACE_PATH
        ExecutionIdentity.ADB -> ADB_WORKSPACE_PATH
        ExecutionIdentity.USER -> userWorkspacePath
    }

    fun nativeExecutable(name: String): File? = nativeLibraryDir?.let { File(it, name) }
        ?.takeIf { it.isFile && it.canExecute() }
}
