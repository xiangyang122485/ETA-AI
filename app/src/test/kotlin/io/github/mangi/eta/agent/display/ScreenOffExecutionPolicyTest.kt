package io.github.mangi.eta.agent.display

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenOffExecutionPolicyTest {
    @Test
    fun screenOffExecutionRequiresRootIdentity() {
        assertFalse(ScreenOffExecutionPolicy.shouldEnable(allowSetting = true, rootGranted = false))
        assertFalse(ScreenOffExecutionPolicy.shouldEnable(allowSetting = false, rootGranted = true))
        assertTrue(ScreenOffExecutionPolicy.shouldEnable(allowSetting = true, rootGranted = true))
    }

    @Test
    fun screenToolsOnlyOpenWhenHelperActuallyActive() {
        assertFalse(
            ScreenOffExecutionPolicy.allowsScreenTools(
                rootGranted = true,
                allowSetting = true,
                helperActive = false,
            ),
        )
        assertTrue(
            ScreenOffExecutionPolicy.allowsScreenTools(
                rootGranted = true,
                allowSetting = true,
                helperActive = true,
            ),
        )
        assertFalse(
            ScreenOffExecutionPolicy.allowsScreenTools(
                rootGranted = false,
                allowSetting = true,
                helperActive = true,
            ),
        )
    }
}
