package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.DisplaySoundControls

/** 设备写入的失败要按"没发出去 / 发出去没生效"分开报，别再一律压成未确认。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DisplaySoundControlsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun dndWithoutChannelCarriesTheExecutorCodeAndTheNextStep() {
        val commands = mutableListOf<String>()
        val controls = DisplaySoundControls(context) {
            commands += it
            BoundedRootCommandExecutor.Result.failed("ADB_KEY_NOT_PAIRED")
        }
        val result = controls.dnd(JSONObject().put("mode", "priority"))
        assertEquals(listOf("cmd notification set_dnd priority"), commands)
        assertEquals("ADB_KEY_NOT_PAIRED", result.getString("code"))
        assertEquals("failed", result.getString("status"))
        assertFalse(result.getBoolean("ok"))
        assertFalse(result.getBoolean("command_accepted"))
        val notice = result.getString("notice")
        assertTrue(notice, "没有发到手机上" in notice)
        assertTrue(notice, "配对" in notice)
    }

    @Test
    fun dndAcceptedButUnchangedKeepsTheUnconfirmedVerdict() {
        val controls = DisplaySoundControls(context) {
            BoundedRootCommandExecutor.Result(0, "", "", false, false)
        }
        val result = controls.dnd(JSONObject().put("mode", "priority"))
        assertTrue(result.getBoolean("command_accepted"))
        assertEquals("STATE_CHANGE_UNCONFIRMED", result.getString("code"))
        assertFalse("命令确实发出去了，不该说成没发", result.has("notice"))
    }

    @Test
    fun screenTimeoutWithoutIdentitySaysSoInsteadOfBlamingTheSystem() {
        val controls = DisplaySoundControls(context) {
            BoundedRootCommandExecutor.Result.failed("ROOT_REQUIRED")
        }
        val result = controls.timeout(JSONObject().put("seconds", 30))
        assertEquals("ROOT_REQUIRED", result.getString("code"))
        assertTrue(result.getString("notice"), "特权执行身份" in result.getString("notice"))
    }
}
