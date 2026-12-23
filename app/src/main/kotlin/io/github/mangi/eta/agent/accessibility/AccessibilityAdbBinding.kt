package io.github.mangi.eta.agent.accessibility

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.adb.AdbAccessStatus
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.hook.system.appendAccessibilityServiceIfMissing
import io.github.mangi.eta.hook.system.containsAccessibilityService
import io.github.mangi.eta.hook.system.removeAccessibilityServiceIfPresent
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * adb 身份连上后，把本包的无障碍服务写进系统启用列表。
 *
 * 只追加自己这一条，设备上原本启用的其它服务原样保留；写完必须靠回读确认——
 * 有的 ROM 会静默吞掉 `settings put`（rc=0 但值不变），不看读回就会报假成功。
 *
 * 服务在启用列表里、却被系统标成 Crashed 时，重复写同一个值不会触发重新绑定；
 * 这里先把本组件摘掉再放回去，逼 AMS 重新评估一次。
 */
internal object AccessibilityAdbBinding {
    private const val PREFERENCES = "accessibility_adb_binding"
    private const val PREFERENCE_LAST_OUTCOME = "last_outcome"
    private const val BIND_WAIT_ATTEMPTS = 40
    private const val BIND_WAIT_INTERVAL_MS = 200L
    private const val WATCHDOG_INTERVAL_MS = 15_000L
    private const val WATCHDOG_RETRY_MS = 60_000L
    private const val WATCHDOG_RECONNECT_MS = 60_000L
    private const val WATCHDOG_RECONNECT_MAX_MS = 15 * 60_000L
    private const val REBIND_SETTLE_MS = 800L

    private val inFlight = AtomicBoolean(false)

    /** 跟随 adb 连接状态：每次从"未连接"变成"已连接"时尝试一次补绑；进程活着期间持续看护。 */
    fun follow(context: Context, scope: CoroutineScope) {
        val appContext = context.applicationContext
        scope.launch {
            AdbAccess.state
                .map { it.status == AdbAccessStatus.CONNECTED }
                .distinctUntilChanged()
                .collect { connected ->
                    if (connected) {
                        withContext(Dispatchers.IO) { ensureBound(appContext) }
                    }
                }
        }
        scope.launch { watch(appContext) }
    }

    /**
     * 进程内看护：服务掉线但仍在系统启用列表里时补绑。
     * 只看"启用列表里还有本组件"的情况——用户手动关掉的服务不去抢回来。
     */
    private suspend fun watch(context: Context) {
        var lastReconnectAt = 0L
        var reconnectDelay = WATCHDOG_RECONNECT_MS
        while (currentCoroutineContext().isActive) {
            delay(WATCHDOG_INTERVAL_MS)
            try {
                if (!AdbAccess.isEnabled) continue
                if (!AdbAccess.isConnected) {
                    // 无线调试关一次就会换端口；只等状态变成"已连接"会让看护永远停在断开那一刻。
                    // 每次发现要听 15 秒 mDNS，连续失败就退避，别让关掉的无线调试一直空转。
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastReconnectAt >= reconnectDelay) {
                        lastReconnectAt = now
                        reconnectDelay = (reconnectDelay * 2).coerceAtMost(WATCHDOG_RECONNECT_MAX_MS)
                        AdbAccess.retry()
                    }
                    continue
                }
                reconnectDelay = WATCHDOG_RECONNECT_MS
                if (AgentAccessibilityService.isAvailable()) continue
                val component = componentName(context)
                val stillEnabled = withContext(Dispatchers.IO) {
                    readServices()?.let { containsAccessibilityService(it, component) }
                }
                if (!shouldWatchdogRebind(adbConnected = true, serviceAvailable = false, enabledInSettings = stillEnabled == true)) {
                    continue
                }
                AndroidAgentLogger.info("Agent accessibility action=adb_watchdog state=missing_enabled component=$component")
                val result = withContext(Dispatchers.IO) { ensureBound(context) }
                if (result is Result.Failed) delay(WATCHDOG_RETRY_MS)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // 一次 adb 写失败不能让看护协程永久退出；下一轮再试。
                AndroidAgentLogger.warn("Agent accessibility action=adb_watchdog outcome=failed detail=${failure.message?.take(200)}")
            }
        }
    }

    internal fun ensureBound(context: Context): Result {
        val component = componentName(context)
        if (AgentAccessibilityService.isAvailable()) {
            enableProtectionIfPossible(context)
            return record(context, Result.AlreadyEnabled(component))
        }
        if (!inFlight.compareAndSet(false, true)) {
            return Result.Skipped("另一条补绑正在进行")
        }
        return try {
            val result = bind(component)
            if (result is Result.Bound || result is Result.AlreadyEnabled) {
                enableProtectionIfPossible(context)
            }
            record(context, result)
        } finally {
            inFlight.set(false)
        }
    }

    private fun componentName(context: Context): String =
        ComponentName(context, AgentAccessibilityService::class.java).flattenToString()

    private fun bind(component: String): Result {
        val current = readServices()
            ?: return Result.Failed("ADB_ACCESSIBILITY_READ_FAILED", "读不到系统无障碍启用列表")
        val alreadyListed = containsAccessibilityService(current, component)
        if (!alreadyListed) {
            val merged = appendAccessibilityServiceIfMissing(current, component)
                ?: return Result.AlreadyEnabled(component)
            val write = AdbAccess.execute(accessibilityServiceWriteCommand(merged))
            if (!write.ok) {
                return Result.Failed(
                    "ADB_ACCESSIBILITY_WRITE_FAILED",
                    describe(write.stdout, write.stderr, write.errorCode),
                )
            }
        } else if (!forceRebind(component, current)) {
            return Result.Failed(
                "ADB_ACCESSIBILITY_REBIND_FAILED",
                "服务在启用列表里但没有连接，摘除重写后仍未能恢复启用状态",
            )
        }
        val master = AdbAccess.execute("settings --user 0 put secure accessibility_enabled 1")
        if (!master.ok) {
            return Result.Failed(
                "ADB_ACCESSIBILITY_WRITE_FAILED",
                describe(master.stdout, master.stderr, master.errorCode),
            )
        }
        val after = readServices()
            ?: return Result.Failed("ADB_ACCESSIBILITY_READ_FAILED", "写完读不回系统无障碍启用列表")
        if (!containsAccessibilityService(after, component)) {
            // rc=0 但读回没有本组件：是 ROM 拦了这次写入，不是我们少写了哪一步。
            return Result.Failed(
                "ADB_ACCESSIBILITY_WRITE_REVERTED",
                "系统没有接受这次写入，列表仍是：${after.take(200)}",
            )
        }
        if (!awaitServiceBinding()) {
            return Result.Failed(
                "ADB_ACCESSIBILITY_BIND_TIMEOUT",
                "启用列表已写入，但无障碍服务没有在时限内连接",
            )
        }
        return if (alreadyListed) Result.AlreadyEnabled(component) else Result.Bound(component)
    }

    /** 摘掉自己再放回去，触发 AMS 重新评估；放回去失败会重试一次，仍失败就报错让看护下一轮再试。 */
    private fun forceRebind(component: String, current: String): Boolean {
        val without = removeAccessibilityServiceIfPresent(current, component) ?: return true
        val removal = AdbAccess.execute(accessibilityServiceWriteCommand(without))
        if (!removal.ok) return false
        // 背靠背写回同一个值，AMS 的观察者读到的前后状态可能都是"已启用"，压根不会触发重新绑定；
        // 隔开一小段并让系统先处理完删改，才可能真正走一次解绑→绑定。
        SystemClock.sleep(REBIND_SETTLE_MS)
        repeat(2) {
            val restore = AdbAccess.execute(accessibilityServiceWriteCommand(current))
            if (restore.ok) return true
        }
        return false
    }

    /**
     * 进程被杀后 AMS 会解绑服务，App 自己已经不在，只有 system_server 侧的后端能把服务补回来。
     * 后端是显式开关（默认关），这里只在 adb 身份已经把服务启用成功、且后端确实连上时才打开它；
     * 打不开就算了，服务本身仍由这次写入保证。
     */
    private fun enableProtectionIfPossible(context: Context) {
        if (AccessibilityProtectionClient.isEnabled(context)) return
        if (EtaApp.serviceInstance == null) {
            AndroidAgentLogger.info("Agent accessibility action=protection_skipped reason=backend_absent")
            return
        }
        AccessibilityProtectionClient.setEnabled(context, true) { result ->
            AndroidAgentLogger.info("Agent accessibility action=protection_enable outcome=${result.status}")
        }
    }

    private fun readServices(): String? {
        val read = AdbAccess.execute(accessibilityServiceReadCommand())
        if (!read.ok) return null
        return read.stdout.trim().takeUnless { it.isEmpty() || it == "null" }.orEmpty()
    }

    private fun awaitServiceBinding(): Boolean {
        repeat(BIND_WAIT_ATTEMPTS) {
            if (AgentAccessibilityService.isAvailable()) return true
            SystemClock.sleep(BIND_WAIT_INTERVAL_MS)
        }
        return AgentAccessibilityService.isAvailable()
    }

    private fun describe(stdout: String, stderr: String, errorCode: String): String {
        val detail = stderr.ifBlank { stdout }.trim()
        return when {
            detail.isNotEmpty() -> detail.take(200)
            errorCode.isNotEmpty() -> errorCode
            else -> "命令返回非零退出码"
        }
    }

    private fun record(context: Context, result: Result): Result {
        val text = result.logLine()
        AndroidAgentLogger.info("Agent accessibility action=adb_bind $text")
        context.applicationContext
            .getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .putString(PREFERENCE_LAST_OUTCOME, text)
            .apply()
        return result
    }

    internal sealed interface Result {
        fun logLine(): String

        data class Bound(val component: String) : Result {
            override fun logLine(): String = "outcome=bound component=$component"
        }

        data class AlreadyEnabled(val component: String) : Result {
            override fun logLine(): String = "outcome=already_enabled component=$component"
        }

        data class Skipped(val reason: String) : Result {
            override fun logLine(): String = "outcome=skipped reason=$reason"
        }

        data class Failed(val code: String, val detail: String) : Result {
            override fun logLine(): String = "outcome=failed code=$code detail=$detail"
        }
    }
}

/**
 * 组件列表和它自己的分隔符都是冒号，只能整体加引号交给 sh；不要按空格或冒号拆开拼命令。
 */
internal fun accessibilityServiceWriteCommand(value: String): String =
    "settings --user 0 put secure enabled_accessibility_services ${shellQuote(value)}"

internal fun accessibilityServiceReadCommand(): String =
    "settings --user 0 get secure enabled_accessibility_services"

/** 看护只在「adb 在线 + 服务没连上 + 启用列表里仍有本组件」时动手，用户手动关掉的不抢回来。 */
internal fun shouldWatchdogRebind(
    adbConnected: Boolean,
    serviceAvailable: Boolean,
    enabledInSettings: Boolean,
): Boolean = adbConnected && !serviceAvailable && enabledInSettings