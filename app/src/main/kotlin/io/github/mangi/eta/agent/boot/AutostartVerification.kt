package io.github.mangi.eta.agent.boot

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import io.github.mangi.eta.config.Prefs

/**
 * 开机自启动的实际效果校验。
 *
 * 厂商自启动白名单没有可查询的接口，开机广播本身也不等于放行——部分系统照样送达广播，
 * 只是拦下随后拉起界面的动作。所以唯一证据是「主界面确实被开机广播拉起来过」：
 * 接收器带着 [EXTRA_FROM_BOOT] 启动界面，MainActivity 收到后记录时间戳。
 * 开关打开后经历过一次重启却没有这条记录，就回落到关闭，不把「已请求」当成「已生效」。
 */
internal object AutostartVerification {
    const val EXTRA_FROM_BOOT = "io.github.mangi.eta.extra.FROM_BOOT"

    fun bootStartedAtMs(nowMs: Long, elapsedMs: Long): Long = nowMs - elapsedMs

    /** 本次开机是否真的被开机广播拉起过界面；只有它为真才说明系统放行了自启动。 */
    fun verifiedThisBoot(verifiedAtMs: Long, bootStartedAtMs: Long): Boolean =
        verifiedAtMs > 0 && verifiedAtMs >= bootStartedAtMs

    fun verifiedThisBoot(): Boolean = verifiedThisBoot(
        verifiedAtMs = Prefs.bootVerifiedAt(),
        bootStartedAtMs = bootStartedAtMs(System.currentTimeMillis(), SystemClock.elapsedRealtime()),
    )

    fun shouldDisable(
        enabled: Boolean,
        enabledAtMs: Long,
        bootStartedAtMs: Long,
        verifiedAtMs: Long,
    ): Boolean =
        enabled && enabledAtMs > 0 &&
            bootStartedAtMs > enabledAtMs && verifiedAtMs < bootStartedAtMs

    /** 应用自身能查到的前置条件：开机广播权限与接收器是否可用。 */
    fun receiverAllowed(context: Context): Boolean {
        val granted = context.checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) return false
        val component = ComponentName(context, AppBootReceiver::class.java)
        val state = context.packageManager.getComponentEnabledSetting(component)
        return state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED &&
            state != PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }

    /** 只看不写：是否已经历过一次没被系统拉起的重启。 */
    fun silentRebootObserved(
        nowMs: Long = System.currentTimeMillis(),
        elapsedMs: Long = SystemClock.elapsedRealtime(),
    ): Boolean = shouldDisable(
        enabled = Prefs.bootAutostartEnabled(),
        enabledAtMs = Prefs.bootAutostartEnabledAt(),
        bootStartedAtMs = bootStartedAtMs(nowMs, elapsedMs),
        verifiedAtMs = Prefs.bootVerifiedAt(),
    )

    /** 设置页与权限健康页共用的「请求开启」入口；返回给调用方决定怎么提示。 */
    enum class RequestResult { Opened, OpenFailed, ReceiverBlocked, SaveFailed }

    fun requestEnabled(context: Context, nowMs: Long = System.currentTimeMillis()): RequestResult {
        if (!receiverAllowed(context)) return RequestResult.ReceiverBlocked
        if (!Prefs.bootAutostartEnabled() && !Prefs.setBootAutostartEnabled(true)) {
            return RequestResult.SaveFailed
        }
        Prefs.setBootAutostartEnabledAt(nowMs)
        return if (AutoStartSettings.open(context)) RequestResult.Opened else RequestResult.OpenFailed
    }

    /** 设置页打开时调用：开启后经历过重启却没被拉起，就关闭开关。返回是否被关闭。 */
    fun settle(nowMs: Long, elapsedMs: Long): Boolean {
        if (!Prefs.bootAutostartEnabled()) return false
        val enabledAt = Prefs.bootAutostartEnabledAt()
        if (enabledAt <= 0) {
            Prefs.setBootAutostartEnabledAt(nowMs)
            return false
        }
        val bootStart = bootStartedAtMs(nowMs, elapsedMs)
        if (!shouldDisable(true, enabledAt, bootStart, Prefs.bootVerifiedAt())) return false
        Prefs.setBootAutostartEnabled(false)
        Prefs.setBootAutostartEnabledAt(0)
        return true
    }

    fun settle(): Boolean = settle(System.currentTimeMillis(), SystemClock.elapsedRealtime())
}
