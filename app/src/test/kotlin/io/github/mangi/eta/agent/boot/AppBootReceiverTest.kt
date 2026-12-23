package io.github.mangi.eta.agent.boot

import android.content.Intent
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class AppBootReceiverTest {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun bootCompletedLaunchesMainActivityOnlyWhenEnabled() {
        Prefs.initLocal(context)
        val previous = Prefs.bootAutostartEnabled()
        try {
            Prefs.setBootAutostartEnabled(false)
            AppBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            assertNull(shadowOf(context).nextStartedActivity)

            Prefs.setBootAutostartEnabled(true)
            AppBootReceiver().onReceive(context, Intent(Intent.ACTION_BOOT_COMPLETED))
            val launched = shadowOf(context).nextStartedActivity
            assertNotNull(launched)
            assertEquals(MainActivity::class.java.name, launched.component?.className)
            assertTrue(launched.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            // 只有带这个标记的启动才算自启动生效证据；普通手动启动不写。
            assertTrue(launched.getBooleanExtra(AutostartVerification.EXTRA_FROM_BOOT, false))
        } finally {
            Prefs.setBootAutostartEnabled(previous)
        }
    }

    @Test
    fun otherActionsNeverLaunch() {
        Prefs.initLocal(context)
        val previous = Prefs.bootAutostartEnabled()
        try {
            Prefs.setBootAutostartEnabled(true)
            AppBootReceiver().onReceive(context, Intent(Intent.ACTION_POWER_CONNECTED))
            assertNull(shadowOf(context).nextStartedActivity)
        } finally {
            Prefs.setBootAutostartEnabled(previous)
        }
    }
}
