package io.github.mangi.eta.ui.app

import android.os.SystemClock
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.model.AUTOSTART_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionStatusUi
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 权限健康页里的自启动条目：状态只能反映已证实的生效情况。
 *
 * 白名单查不到，「已请求」不能显示成「已就绪」；只有本次开机确实被系统拉起才算生效。
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class AutostartPermissionHealthItemTest {
    private val context = RuntimeEnvironment.getApplication()
    private val bootStartedAt = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    @Test
    fun offRequestShowsUnauthorized() =
        withStoredState(enabled = false, enabledAt = 0, verifiedAt = 0) {
            val item = autostartPermissionHealthItem(context)
            assertEquals(AUTOSTART_PERMISSION_ITEM_ID, item.id)
            assertEquals(context.getString(R.string.settings_autostart), item.title)
            assertEquals(PermissionStatusUi.Missing, item.status)
            assertEquals(context.getString(R.string.permission_autostart_summary_off), item.summary)
        }

    @Test
    fun requestMadeThisBootWaitsForNextReboot() =
        withStoredState(enabled = true, enabledAt = bootStartedAt + 5_000, verifiedAt = 0) {
            val item = autostartPermissionHealthItem(context)
            assertEquals("还没经历过重启时只能显示需关注", PermissionStatusUi.Warning, item.status)
            assertEquals(context.getString(R.string.permission_autostart_summary_pending), item.summary)
        }

    @Test
    fun rebootWithoutLaunchAsksForWhitelistConfirmation() =
        withStoredState(enabled = true, enabledAt = bootStartedAt - 5_000, verifiedAt = 0) {
            val item = autostartPermissionHealthItem(context)
            assertEquals("上次开机没被拉起时也要保持需关注", PermissionStatusUi.Warning, item.status)
            assertEquals(context.getString(R.string.permission_autostart_summary_blocked), item.summary)
        }

    @Test
    fun bootLaunchThisBootShowsReady() =
        withStoredState(enabled = true, enabledAt = bootStartedAt - 5_000, verifiedAt = System.currentTimeMillis()) {
            val item = autostartPermissionHealthItem(context)
            assertEquals(PermissionStatusUi.Available, item.status)
            assertEquals(context.getString(R.string.permission_autostart_summary_ready), item.summary)
        }

    private fun withStoredState(enabled: Boolean, enabledAt: Long, verifiedAt: Long, block: () -> Unit) {
        Prefs.initLocal(context)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousEnabledAt = Prefs.bootAutostartEnabledAt()
        val previousVerified = Prefs.bootVerifiedAt()
        try {
            Prefs.setBootAutostartEnabled(enabled)
            Prefs.setBootAutostartEnabledAt(enabledAt)
            Prefs.localAgentPreferences()?.edit()
                ?.putLong(Prefs.Keys.APP_BOOT_VERIFIED_AT, verifiedAt)?.commit()
            block()
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(previousEnabledAt)
            Prefs.localAgentPreferences()?.edit()
                ?.putLong(Prefs.Keys.APP_BOOT_VERIFIED_AT, previousVerified)?.commit()
        }
    }
}
