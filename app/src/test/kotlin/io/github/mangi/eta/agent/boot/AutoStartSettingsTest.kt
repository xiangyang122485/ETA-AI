package io.github.mangi.eta.agent.boot

import android.content.Intent
import android.provider.Settings
import io.github.mangi.eta.EtaApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = EtaApp::class, sdk = [36])
class AutoStartSettingsTest {
    @Test
    fun unknownManufacturerFallsBackToAppDetailsPage() {
        val context = RuntimeEnvironment.getApplication()

        assertTrue(AutoStartSettings.open(context))

        val started = shadowOf(context).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, started.action)
        assertEquals("package:${context.packageName}", started.data.toString())
        assertTrue(started.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }
}
