package io.github.mangi.eta.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppearanceSettingsTest {
    @Test
    fun defaultsPreserveExistingAppearanceBehavior() {
        val settings = AppearanceSettings()

        assertEquals(AppearanceThemeMode.SYSTEM, settings.themeMode)
        assertFalse(settings.monetEnabled)
        assertTrue(settings.progressiveBlurEnabled)
        assertTrue(settings.swipeDismissEnabled)
        assertTrue(settings.predictiveBackEnabled)
        assertEquals(DEFAULT_INTERFACE_SCALE, settings.interfaceScale)
        assertEquals(DEFAULT_TEXT_SCALE, settings.textScale)
        assertEquals(null, settings.chatBackgroundPath)
    }

    @Test
    fun invalidPersistedEnumsFallBackToStableDefaults() {
        assertEquals(AppearanceThemeMode.SYSTEM, AppearanceThemeMode.fromPersistedValue("unknown"))
        assertEquals(AppearancePaletteStyle.TONAL_SPOT, AppearancePaletteStyle.fromPersistedValue(null))
        assertEquals(AppearancePaletteStyle.CMF, AppearancePaletteStyle.fromPersistedValue("cmf"))
        assertEquals(AppearanceAccentColor.SYSTEM, AppearanceAccentColor.fromPersistedValue(""))
    }

    @Test
    fun textScaleIsFiniteAndClampedToSupportedRange() {
        assertEquals(MIN_TEXT_SCALE, normalizeTextScale(0.2f))
        assertEquals(MAX_TEXT_SCALE, normalizeTextScale(2f))
        assertEquals(DEFAULT_TEXT_SCALE, normalizeTextScale(Float.NaN))
        assertEquals(DEFAULT_TEXT_SCALE, normalizeTextScale(Float.NEGATIVE_INFINITY))
        assertEquals(1.12f, normalizeTextScale(1.12f))
        assertEquals(
            MAX_TEXT_SCALE,
            AppearanceSettings(textScale = 5f).normalized().textScale,
        )
    }
}
