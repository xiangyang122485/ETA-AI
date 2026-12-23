package io.github.mangi.eta.ui.navigation

import io.github.mangi.eta.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BuildVariantIsolationGuardTest {
    @Test
    fun buildTypeMatchesItsPackageAndDebuggability() {
        when (BuildConfig.BUILD_TYPE) {
            "debug" -> {
                assertEquals("io.github.mangi.eta.dev", BuildConfig.APPLICATION_ID)
                assertTrue(BuildConfig.DEBUG)
                assertTrue(BuildConfig.VERSION_NAME.substringBefore('+').endsWith("-DEV"))
            }
            "release" -> {
                assertEquals("io.github.mangi.eta", BuildConfig.APPLICATION_ID)
                assertFalse(BuildConfig.DEBUG)
                assertTrue(BuildConfig.VERSION_NAME.substringBefore('+').endsWith("-release"))
            }
            else -> error("Unexpected build type: ${BuildConfig.BUILD_TYPE}")
        }
    }
}
