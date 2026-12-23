package io.github.mangi.eta.ui.app

import android.content.Intent
import android.provider.Settings
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.model.PermissionStatusUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.ui.state.promotedNotificationsPermissionHealthItem

@RunWith(RobolectricTestRunner::class)
class PromotedNotificationAccessTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Test
    @Config(sdk = [34])
    fun legacySystemsNeitherOfferTheEntryNorClaimTheSwitchIsOn() {
        assertFalse(PromotedNotificationAccess.supported)
        assertFalse(PromotedNotificationAccess.isEnabled(context))
        assertNull(promotedNotificationsPermissionHealthItem(context, enabled = true))
    }

    @Test
    @Config(sdk = [36])
    fun theHealthEntrySaysMissingAndOffersTheWayToTurnItOn() {
        assertTrue(PromotedNotificationAccess.supported)
        val item = promotedNotificationsPermissionHealthItem(context, enabled = false)!!

        assertEquals(PromotedNotificationAccess.PERMISSION_ITEM_ID, item.id)
        assertEquals(context.getString(R.string.promoted_notifications_title), item.title)
        assertEquals(PermissionStatusUi.Missing, item.status)
        assertEquals(context.getString(R.string.state_ui_to_open_13ec17), item.primaryActionLabel)
    }

    @Test
    @Config(sdk = [36])
    fun anEnabledSwitchShowsAvailableWithoutAnAction() {
        val item = promotedNotificationsPermissionHealthItem(context, enabled = true)!!

        assertEquals(PermissionStatusUi.Available, item.status)
        assertNull(item.primaryActionLabel)
    }

    @Test
    @Config(sdk = [37])
    fun theEntryOpensThePerAppPromotionPage() {
        val intent = PromotedNotificationAccess.settingsIntent(context)

        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, intent.action)
        assertEquals(context.packageName, intent.getStringExtra(Settings.EXTRA_APP_PACKAGE))
        assertNotEquals(0, intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
