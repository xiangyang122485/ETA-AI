package io.github.mangi.eta.plugin

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SidecarPluginConfigRepositoryTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun `saved override replaces package config and blank input restores default`() {
        val owner = "com.acme.config"
        val plugin = "demo.config"
        SidecarPluginConfigRepository.clearOverride(context, owner, plugin)
        val packageConfig = """{"prefix":"DEFAULT","nested":{"enabled":true}}"""
        assertEquals(packageConfig, SidecarPluginConfigRepository.effectiveConfig(context, owner, plugin, packageConfig))
        assertFalse(SidecarPluginConfigRepository.hasOverride(context, owner, plugin))

        assertNull(SidecarPluginConfigRepository.saveOverride(context, owner, plugin, """ { "prefix" : "OVERRIDE" , "count": 3 } """))
        assertTrue(SidecarPluginConfigRepository.hasOverride(context, owner, plugin))
        val effective = JSONObject(SidecarPluginConfigRepository.effectiveConfig(context, owner, plugin, packageConfig))
        assertEquals("OVERRIDE", effective.getString("prefix"))
        assertEquals(3, effective.getInt("count"))

        assertNull(SidecarPluginConfigRepository.saveOverride(context, owner, plugin, "   "))
        assertFalse(SidecarPluginConfigRepository.hasOverride(context, owner, plugin))
        assertEquals(packageConfig, SidecarPluginConfigRepository.effectiveConfig(context, owner, plugin, packageConfig))
    }

    @Test
    fun `invalid ids json shapes and oversized payloads are rejected without persisting`() {
        val context: Context = RuntimeEnvironment.getApplication()
        val owner = "com.acme.invalid"
        val plugin = "demo.invalid"
        SidecarPluginConfigRepository.clearOverride(context, owner, plugin)
        assertEquals(
            SidecarPluginConfigRepository.ConfigError.NOT_OBJECT,
            SidecarPluginConfigRepository.saveOverride(context, owner, plugin, "[1,2,3]"),
        )
        assertEquals(
            SidecarPluginConfigRepository.ConfigError.INVALID_JSON,
            SidecarPluginConfigRepository.saveOverride(context, owner, plugin, "{not-json"),
        )
        assertEquals(
            SidecarPluginConfigRepository.ConfigError.TOO_LARGE,
            SidecarPluginConfigRepository.saveOverride(context, owner, plugin, """{"blob":"${"x".repeat(9000)}"}"""),
        )
        assertEquals(
            SidecarPluginConfigRepository.ConfigError.INVALID_ID,
            SidecarPluginConfigRepository.saveOverride(context, "bad owner", plugin, "{}"),
        )
        assertFalse(SidecarPluginConfigRepository.hasOverride(context, owner, plugin))
    }
}
