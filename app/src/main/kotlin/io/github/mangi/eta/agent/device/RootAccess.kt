package io.github.mangi.eta.agent.device

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

internal enum class RootAccessStatus { UNKNOWN, UNAVAILABLE, NOT_GRANTED, GRANTED, DENIED, TIMED_OUT }

internal data class RootAccessState(
    val status: RootAccessStatus = RootAccessStatus.UNKNOWN,
    val suPresent: Boolean = false,
    val isChecking: Boolean = false,
) {
    val isGranted: Boolean get() = status == RootAccessStatus.GRANTED
}

/** Root 探测归 App 进程所有；读取能力不会执行 su 或弹出授权。 */
internal object RootAccess {
    private const val PREFERENCES = "eta_root_access"
    private const val LAST_GRANTED = "last_granted"
    private const val RETRY_COOLDOWN_MS = 5_000L
    private const val FOREGROUND_COOLDOWN_MS = 10_000L

    /** 明确拒绝过之后仍允许回前台复探，但拉长间隔，避免管理器的静默拒绝被频繁执行。 */
    private const val DENIED_FOREGROUND_COOLDOWN_MS = 30_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(RootAccessState())
    val state: StateFlow<RootAccessState> = mutableState.asStateFlow()
    val isGranted: Boolean get() = mutableState.value.isGranted

    /**
     * 实际执行特权命令时用的 su 路径。
     *
     * KernelSU/APatch 不保证把 su 放进 App 进程的 PATH，隐藏模式下甚至会把 PATH 里的 su 摘掉；
     * 只按名字拉起会报"找不到命令"。这里先落到常见绝对路径，都找不到才退回 PATH 的 `su`。
     */
    val suBinary: String get() = resolveSuBinary(::suExecutable, pathDirectories()) ?: "su"
    private var preferences: SharedPreferences? = null
    private var probeJob: Job? = null
    @Volatile
    private var lastAutoRetryAtElapsedMs: Long = 0L
    @Volatile
    private var lastForegroundProbeAtElapsedMs: Long = 0L
    /** 本机是否装了 Root 管理器；KernelSU/APatch 的 su 可能完全不在文件系统里露头。 */
    @Volatile
    private var rootManagerPresent: Boolean = false

    fun initialize(context: Context) {
        synchronized(this) {
            if (preferences != null) return
            preferences = context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        }
        refresh(context)
    }

    /** 首次发现 su 时请求一次；拒绝后只有显式 request 才会再次申请。 */
    fun refresh(context: Context): Job = startProbe(context, explicit = false)

    fun request(context: Context): Job = startProbe(context, explicit = true)

    /**
     * 回到前台时用：只要存在根迹象就真正复探一次。
     *
     * 之前这里把"明确拒绝"永久挡在外面，而 KernelSU/APatch 的授权是在管理器里后补的，
     * 用户授完权回到 App 永远看不到变化。现在拒绝态也会复探，只是间隔拉长：这些管理器对
     * 已有决定是静默返回，不会因此反复弹框。
     */
    fun refreshOnForeground(context: Context) {
        val prefs = preferences ?: context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .also { preferences = it }
        val current = mutableState.value
        if (current.isChecking) return
        val wasGranted = prefs.getBoolean(LAST_GRANTED, false)
        val now = SystemClock.elapsedRealtime()
        val cooldown = if (current.status == RootAccessStatus.DENIED) {
            DENIED_FOREGROUND_COOLDOWN_MS
        } else {
            FOREGROUND_COOLDOWN_MS
        }
        if (!shouldProbeOnForeground(
                status = current.status,
                rootSignal = current.suPresent || rootManagerPresent,
                wasGranted = wasGranted,
                elapsedSinceLastProbeMs = now - lastForegroundProbeAtElapsedMs,
                cooldownMs = cooldown,
            )
        ) return
        lastForegroundProbeAtElapsedMs = now
        request(context)
    }

    /**
     * 工具或 Runtime 启动阶段等待探测完成；若此前已授过权（last_granted=true）但本次探测处于临时失败态
     * （例如重启后 KernelSU 临时 Root 尚未就绪或超时），在冷却时间后自动复检一次，避免整次进程周期失灵。
     */
    fun awaitOrRetryIfPreviouslyGranted(context: Context, maxWaitMs: Long = 3_000L) {
        if (isGranted) return
        val prefs = preferences ?: context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .also { preferences = it }
        val activeJob = synchronized(this) {
            val currentJob = probeJob?.takeIf { it.isActive }
            if (currentJob != null) {
                currentJob
            } else {
                val status = mutableState.value.status
                val wasGranted = prefs.getBoolean(LAST_GRANTED, false)
                val now = SystemClock.elapsedRealtime()
                if (shouldAutoRetryOnUse(status, wasGranted, now - lastAutoRetryAtElapsedMs)) {
                    lastAutoRetryAtElapsedMs = now
                    startProbe(context, explicit = false)
                } else {
                    null
                }
            }
        }
        if (activeJob != null) {
            runBlocking {
                withTimeoutOrNull(maxWaitMs.coerceAtLeast(200L)) {
                    activeJob.join()
                }
            }
        }
    }

    /** 仅由执行器确认 su 拒绝后调用；普通命令失败不代表授权被撤销。 */
    fun markDenied() {
        preferences?.edit()?.putBoolean(LAST_GRANTED, false)?.apply()
        mutableState.update { it.copy(status = RootAccessStatus.DENIED) }
    }

    private fun startProbe(context: Context, explicit: Boolean): Job = synchronized(this) {
        probeJob?.takeIf { it.isActive }?.let { return@synchronized it }
        val prefs = preferences ?: context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .also { preferences = it }
        mutableState.update { it.copy(isChecking = true) }
        scope.launch {
            try {
                val wasGranted = prefs.getBoolean(LAST_GRANTED, false)
                val present = suExists()
                val managerPresent = rootManagerInstalled(context)
                rootManagerPresent = managerPresent
                // KernelSU/APatch 只对被授权的 UID 暴露 su，且不保证它能在 stat/File.exists 里看见。
                // 只看文件会把"已经装了 Root 管理器、也确实授过权"的机器永远判成未授权，
                // 所以管理器本身也算根迹象：真有 root 就执行一次 su 拿结论。
                if (!hasRootSignal(present, managerPresent, wasGranted) && !explicit) {
                    mutableState.value = RootAccessState(RootAccessStatus.UNAVAILABLE)
                    return@launch
                }
                val result = runInterruptible {
                    BoundedRootCommandExecutor(AndroidAgentLogger, rootAvailable = { true }).use {
                        it.execute("id -u", timeoutMillis = 30_000L, maxOutputBytes = 256)
                    }
                }
                val (status, nextLastGranted) = classifyRootProbeOutcome(
                    wasGranted = wasGranted,
                    result = result,
                )
                if (nextLastGranted != wasGranted) {
                    prefs.edit().putBoolean(LAST_GRANTED, nextLastGranted).apply()
                }
                if (status != RootAccessStatus.GRANTED) {
                    AndroidAgentLogger.warn(
                        "Root access probe outcome=${status.name.lowercase()} " +
                            "suPresent=$present exit=${result.exitCode} err=${result.errorCode.ifBlank { "none" }}",
                    )
                }
                mutableState.value = RootAccessState(
                    status = status,
                    suPresent = present || status == RootAccessStatus.GRANTED,
                )
            } finally {
                mutableState.update { it.copy(isChecking = false) }
            }
        }.also { probeJob = it }
    }

    private fun suExists(): Boolean = resolveSuBinary(::suExecutable, pathDirectories()) != null

    /** 装了 Root 管理器至少说明这台机器可能能拿到 su，值得真执行一次；没有它才是普通无根设备。 */
    private fun rootManagerInstalled(context: Context): Boolean = ROOT_MANAGER_PACKAGES.any { pkg ->
        runCatching { context.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }

    private fun pathDirectories(): List<String> = System.getenv("PATH").orEmpty()
        .split(File.pathSeparatorChar)
        .filter(String::isNotBlank)

    private fun suExecutable(path: String): Boolean =
        File(path).let { it.isFile && it.canExecute() }
}

/**
 * su 的常见落点。Magisk 走 /system，KernelSU 与 APatch 各自落在 /data/adb 下，
 * 隐藏模式还会把 su 从 PATH 摘掉，所以绝对路径要排在 PATH 扫描之前。
 */
internal val SU_BINARY_CANDIDATES: List<String> = listOf(
    "/system/bin/su",
    "/system/xbin/su",
    "/sbin/su",
    "/su/bin/su",
    "/debug_ramdisk/su",
    "/data/adb/ksu/bin/su",
    "/data/adb/ap/bin/su",
    "/data/adb/magisk/su",
)

/** Root 管理器的包名：装了它们就说明 su 可能被藏起来，不能只靠文件存在与否下结论。 */
internal val ROOT_MANAGER_PACKAGES: List<String> = listOf(
    "me.weishu.kernelsu", // KernelSU
    "com.rifsxd.ksunext", // KernelSU Next
    "com.topjohnwu.magisk", // Magisk
    "me.bmax.apatch", // APatch
)

/** 先找已知绝对路径，再按 PATH 逐目录找；都没有返回 null，由调用方决定是否退回 "su"。 */
internal fun resolveSuBinary(
    executable: (String) -> Boolean,
    pathDirectories: List<String>,
): String? = SU_BINARY_CANDIDATES.firstOrNull(executable)
    ?: pathDirectories.asSequence()
        .map { File(it, "su").path }
        .firstOrNull(executable)

internal fun hasRootSignal(suPresent: Boolean, managerPresent: Boolean, wasGranted: Boolean): Boolean =
    suPresent || managerPresent || wasGranted

internal fun shouldAutoRetryOnUse(
    status: RootAccessStatus,
    wasGranted: Boolean,
    elapsedSinceLastRetryMs: Long,
    cooldownMs: Long = 5_000L,
): Boolean = wasGranted &&
    status != RootAccessStatus.GRANTED &&
    status != RootAccessStatus.DENIED &&
    elapsedSinceLastRetryMs >= cooldownMs

/**
 * 回前台是否值得再执行一次 su。
 *
 * - 已授权：不探；
 * - 有根迹象（看得见 su、装了 Root 管理器、或授过权）：探，授权可能是在管理器里后补的；
 * - 已拒绝：探（调用方会拉长冷却间隔），管理器里改完开关回到 App 才能立刻生效；
 * - 上次超时：探（用户可能没来得及点允许，而根方案确实存在）；
 * - 纯无根设备：不探，避免每次回前台都白跑一次 su。
 */
internal fun shouldProbeOnForeground(
    status: RootAccessStatus,
    rootSignal: Boolean,
    wasGranted: Boolean,
    elapsedSinceLastProbeMs: Long,
    cooldownMs: Long = 10_000L,
): Boolean = when (status) {
    RootAccessStatus.GRANTED -> false
    else -> (rootSignal || wasGranted || status == RootAccessStatus.TIMED_OUT) &&
        elapsedSinceLastProbeMs >= cooldownMs
}

internal fun classifyRootProbeOutcome(
    wasGranted: Boolean,
    result: BoundedRootCommandExecutor.Result,
): Pair<RootAccessStatus, Boolean> {
    val granted = result.ok && result.stdout.trim() == "0"
    if (granted) return RootAccessStatus.GRANTED to true
    val status = when {
        result.errorCode == "ROOT_UNAVAILABLE" -> RootAccessStatus.UNAVAILABLE
        result.timedOut -> RootAccessStatus.TIMED_OUT
        result.errorCode == "ROOT_INPUT_FAILED" || result.errorCode == "ROOT_OUTPUT_FAILED" -> RootAccessStatus.UNAVAILABLE
        else -> RootAccessStatus.DENIED
    }
    // 临时不可用或超时不擦除历史授权，仅在确认被拒绝时清除 last_granted。
    val keepLastGranted = wasGranted && status != RootAccessStatus.DENIED
    return status to keepLastGranted
}
