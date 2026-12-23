package io.github.mangi.eta.agent.boot

import android.Manifest
import android.content.Intent
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class AutostartVerificationTest {
    private val context = RuntimeEnvironment.getApplication()

    /**
     * 只有开关打开才拉起界面，但开机广播的到达时间必须无条件记录——
     * 否则「系统是否放行」在下次检测时没有任何证据。
     */
    @Test
    fun bootMarkerIsRecordedEvenWhenAutostartIsOff() {
        Prefs.initLocal(context)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousMarker = Prefs.lastBootCompletedAt()
        try {
            Prefs.setBootAutostartEnabled(false)
            AppBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertTrue("取消开关后开机广播也必须留下时间戳", Prefs.lastBootCompletedAt() > previousMarker)
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(0)
            Prefs.localAgentPreferences()?.edit()
                ?.putLong(Prefs.Keys.APP_BOOT_LAST_COMPLETED_AT, previousMarker)?.commit()
        }
    }

    @Test
    fun switchIsOnlyOnWhenThisBootLaunchedTheUi() {
        assertTrue(AutostartVerification.verifiedThisBoot(5_000, 5_000))
        assertTrue(AutostartVerification.verifiedThisBoot(5_500, 5_000))
        assertFalse("上次开机的记录不能算本次生效", AutostartVerification.verifiedThisBoot(4_000, 5_000))
        // 收到了开机广播但界面没被拉起（vivo 等系统会这样拦）：不算生效。
        assertFalse("只有广播不算生效", AutostartVerification.verifiedThisBoot(0, 5_000))
    }

    @Test
    fun rebootWithoutBootLaunchTurnsTheSwitchOff() {
        // 打开于 t=1s，t=2s 重启，重启后没有收到广播：系统拦下了启动。
        assertTrue(
            AutostartVerification.shouldDisable(
                enabled = true,
                enabledAtMs = 1_000,
                bootStartedAtMs = 2_000,
                verifiedAtMs = 0,
            ),
        )
        // 广播早于本次开机，等于本次没收到。
        assertTrue(
            AutostartVerification.shouldDisable(
                enabled = true,
                enabledAtMs = 1_000,
                bootStartedAtMs = 5_000,
                verifiedAtMs = 2_000,
            ),
        )
    }

    @Test
    fun verifiedBootKeepsTheSwitchOn() {
        assertFalse(
            AutostartVerification.shouldDisable(
                enabled = true,
                enabledAtMs = 1_000,
                bootStartedAtMs = 5_000,
                verifiedAtMs = 5_500,
            ),
        )
        // 打开之后还没重启过：无从验证，不许误关。
        assertFalse(
            AutostartVerification.shouldDisable(
                enabled = true,
                enabledAtMs = 9_000,
                bootStartedAtMs = 5_000,
                verifiedAtMs = 0,
            ),
        )
        // 已经关掉的开关不会被这条逻辑改动。
        assertFalse(
            AutostartVerification.shouldDisable(
                enabled = false,
                enabledAtMs = 1_000,
                bootStartedAtMs = 5_000,
                verifiedAtMs = 0,
            ),
        )
    }

    @Test
    fun firstSettleStampsTheEnableTimeInsteadOfGuessing() {
        Prefs.initLocal(context)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousEnabledAt = Prefs.bootAutostartEnabledAt()
        try {
            Prefs.setBootAutostartEnabled(true)
            Prefs.setBootAutostartEnabledAt(0)
            val reverted = AutostartVerification.settle(nowMs = 10_000, elapsedMs = 4_000)
            assertFalse("没有打开时间时不该直接关闭", reverted)
            assertEquals(10_000, Prefs.bootAutostartEnabledAt())
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(previousEnabledAt)
        }
    }

    @Test
    fun settleClosesTheSwitchAfterASilentReboot() {
        Prefs.initLocal(context)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousEnabledAt = Prefs.bootAutostartEnabledAt()
        val previousVerified = Prefs.bootVerifiedAt()
        try {
            Prefs.setBootAutostartEnabled(true)
            Prefs.setBootAutostartEnabledAt(1_000)
            Prefs.localAgentPreferences()?.edit()
                ?.putLong(Prefs.Keys.APP_BOOT_VERIFIED_AT, 0)?.commit()
            // 当前开机于 t=5s（now 10s - elapsed 5s 前开机）。
            assertTrue(AutostartVerification.settle(nowMs = 10_000, elapsedMs = 5_000))
            assertFalse(Prefs.bootAutostartEnabled())
            assertEquals(0, Prefs.bootAutostartEnabledAt())
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(previousEnabledAt)
            Prefs.localAgentPreferences()?.edit()
                ?.putLong(Prefs.Keys.APP_BOOT_VERIFIED_AT, previousVerified)?.commit()
        }
    }

    /** 设置页开关与权限健康页共用这个入口：先落请求，再打开系统页面。 */
    @Test
    fun requestEnabledStoresTheRequestBeforeOpeningTheSystemPage() {
        Prefs.initLocal(context)
        // 真机上 RECEIVE_BOOT_COMPLETED 是安装即授予的普通权限；Robolectric 默认不给，这里补上。
        shadowOf(context).grantPermissions(Manifest.permission.RECEIVE_BOOT_COMPLETED)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousEnabledAt = Prefs.bootAutostartEnabledAt()
        try {
            Prefs.setBootAutostartEnabled(false)
            Prefs.setBootAutostartEnabledAt(0)
            val result = AutostartVerification.requestEnabled(context, nowMs = 42_000)
            assertEquals(
                "结果=$result，权限=${context.checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED)}",
                AutostartVerification.RequestResult.Opened,
                result,
            )
            assertTrue("请求必须写入，否则系统放行了也没有开关去拉起", Prefs.bootAutostartEnabled())
            assertEquals(42_000, Prefs.bootAutostartEnabledAt())
            assertNotNull(shadowOf(context).nextStartedActivity)
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(previousEnabledAt)
        }
    }

    @Test
    fun requestEnabledRefusesWhenBootBroadcastPermissionIsMissing() {
        Prefs.initLocal(context)
        val previousEnabled = Prefs.bootAutostartEnabled()
        val previousEnabledAt = Prefs.bootAutostartEnabledAt()
        shadowOf(context).denyPermissions(Manifest.permission.RECEIVE_BOOT_COMPLETED)
        try {
            Prefs.setBootAutostartEnabled(false)
            Prefs.setBootAutostartEnabledAt(0)
            assertEquals(
                AutostartVerification.RequestResult.ReceiverBlocked,
                AutostartVerification.requestEnabled(context, nowMs = 42_000),
            )
            assertFalse("缺少开机广播权限时不许留下请求", Prefs.bootAutostartEnabled())
            assertEquals(0, Prefs.bootAutostartEnabledAt())
        } finally {
            Prefs.setBootAutostartEnabled(previousEnabled)
            Prefs.setBootAutostartEnabledAt(previousEnabledAt)
            shadowOf(context).grantPermissions(Manifest.permission.RECEIVE_BOOT_COMPLETED)
        }
    }
}
