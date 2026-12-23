package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginCompositionPersistenceTest {
    @Before fun clearCompositionState() {
        EtaKernel.shutdown()
        RuntimeEnvironment.getApplication()
            .getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun `codec round trips supported declaration fields without manifest authority`() {
        val spec = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map { entry ->
                if (entry.implementationId == "core.compaction") {
                    entry.copy(enabled = false, config = mapOf("maxSummaryChars" to 321))
                } else entry
            },
        )
        assertEquals(spec, PluginCompositionCodec.decode(PluginCompositionCodec.encode(spec)))
    }

    @Test fun `store persists composition in plugin state preferences`() {
        val context = RuntimeEnvironment.getApplication()
        val store = SharedPreferencesPluginStateStore(context)
        val spec = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map {
                if (it.implementationId == "core.prompt") it.copy(enabled = false) else it
            },
        )
        store.setBuiltinComposition(spec)
        assertEquals(spec, PluginCompositionCodec.decode(requireNotNull(store.builtinCompositionJson())))
        assertTrue(context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).contains("builtin_composition"))
    }

    @Test fun `store preserves a disabled secondary singleton declaration`() {
        val context = RuntimeEnvironment.getApplication()
        val store = SharedPreferencesPluginStateStore(context)
        val first = BuiltinPlugins.defaultComposition.base.first { it.implementationId == "core.reflection" }
        val spec = BuiltinPlugins.defaultComposition.copy(base = BuiltinPlugins.defaultComposition.base +
            first.copy(instanceId = PluginCompositionId("reflection.secondary"), enabled = false))
        store.setBuiltinComposition(spec)
        assertEquals(spec, PluginCompositionCodec.decode(requireNotNull(store.builtinCompositionJson())))
    }

    @Test fun `kernel loads persisted composition when no explicit composition is supplied`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit().clear().commit()
        EtaKernel.shutdown()
        val persisted = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map {
                if (it.implementationId == "core.prompt") it.copy(enabled = false) else it
            },
        )
        SharedPreferencesPluginStateStore(context).setBuiltinComposition(persisted)
        try {
            assertTrue(EtaKernel.install(context) != null)
            assertTrue(EtaKernel.pluginHost()?.status()?.none { it.implementationId == "core.prompt" } == true)
        } finally {
            EtaKernel.shutdown()
            context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun `startup falls back to the full default composition for a persisted singleton conflict`() {
        val context = RuntimeEnvironment.getApplication()
        val defaults = BuiltinPlugins.defaultComposition
        val original = defaults.base.first { it.implementationId == "core.reflection" }
        val secondary = original.copy(instanceId = PluginCompositionId("reflection.secondary"), enabled = false)
        val spec = defaults.copy(base = defaults.base.map {
            if (it.implementationId == "core.prompt") it.copy(enabled = false) else it
        } + secondary)
        val raw = org.json.JSONObject(PluginCompositionCodec.encode(spec)).apply {
            getJSONArray("base").getJSONObject(spec.base.lastIndex).put("enabled", true)
        }.toString()
        val prefs = context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("builtin_composition", raw).commit())
        try {
            assertTrue(EtaKernel.install(context) != null)
            assertEquals(defaults.base.map { it.instanceId.value },
                EtaKernel.pluginHost()?.status()?.map { it.ownerId })
            assertEquals(raw, prefs.getString("builtin_composition", null))
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test fun `explicit composition overrides persisted composition`() {
        val context = RuntimeEnvironment.getApplication()
        val persisted = BuiltinPlugins.defaultComposition.copy(base = emptyList())
        SharedPreferencesPluginStateStore(context).setBuiltinComposition(persisted)
        val explicit = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.filterNot { it.implementationId == "core.prompt" },
        )
        try {
            assertTrue(EtaKernel.install(context, explicit) != null)
            assertEquals(explicit.base.map { it.implementationId },
                EtaKernel.pluginHost()?.status()?.map { it.implementationId })
        } finally {
            EtaKernel.shutdown()
        }
    }

    @Test fun `corrupt persisted composition falls back to static defaults`() {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit()
            .putString("builtin_composition", "not-json").commit()
        EtaKernel.shutdown()
        try {
            assertTrue(EtaKernel.install(context) != null)
            assertEquals(BuiltinPlugins.defaultComposition.base.map { it.implementationId },
                EtaKernel.pluginHost()?.status()?.map { it.implementationId })
        } finally {
            EtaKernel.shutdown()
            context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    @Test fun `codec round trips multiple instances config and binding declarations`() {
        val original = BuiltinPlugins.defaultComposition.base
        val reflection = original.first { it.implementationId == "core.reflection" }
        val compaction = original.first { it.implementationId == "core.compaction" }
        val spec = PluginCompositionSpec(
            base = listOf(
                reflection.copy(instanceId = PluginCompositionId("reflection.primary")),
                reflection.copy(instanceId = PluginCompositionId("reflection.secondary"), enabled = false),
                compaction.copy(
                    instanceId = PluginCompositionId("compaction.primary"),
                    config = mapOf("maxSummaryChars" to 777),
                ),
            ),
            layers = listOf(PluginCompositionLayer("user-overrides", emptyList())),
        )
        assertEquals(spec, PluginCompositionCodec.decode(PluginCompositionCodec.encode(spec)))
    }

    @Test fun `restricted editor rejects authority fields and unknown implementations`() {
        val valid = PluginCompositionCodec.encode(BuiltinPlugins.defaultComposition)
        assertThrows(Exception::class.java) {
            PluginCompositionCodec.decode(valid.dropLast(1) + ",\"capabilities\":[]}")
        }
        for (field in listOf("capability", "grant", "runtime", "manifest")) {
            val config = "\"config\":{\"$field\":true}"
            val unauthorized = valid.replace("\"config\":{}", config)
            assertThrows("$field", Exception::class.java) { PluginCompositionCodec.decode(unauthorized) }
        }
        val unknown = valid.replace("core.prompt", "unknown.core")
        assertThrows(Exception::class.java) { PluginCompositionCodec.decode(unknown) }
    }

    @Test fun `invalid editor input does not replace last valid persisted composition`() {
        val context = RuntimeEnvironment.getApplication()
        val store = SharedPreferencesPluginStateStore(context)
        val original = PluginCompositionCodec.encode(BuiltinPlugins.defaultComposition)
        store.setBuiltinComposition(BuiltinPlugins.defaultComposition)
        val invalid = original.replace("core.prompt", "unknown.core")
        assertThrows(Exception::class.java) { store.setBuiltinCompositionJson(invalid) }
        assertEquals(BuiltinPlugins.defaultComposition, PluginCompositionCodec.decode(requireNotNull(store.builtinCompositionJson())))
    }
}
