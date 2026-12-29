package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BuiltinCompositionSingletonServiceTest {
    private val defaults = BuiltinPlugins.defaultComposition

    @Test fun `default composition has unique instance ids and passes startup validation`() {
        val ids = defaults.base.map { it.instanceId }
        assertEquals(ids.size, ids.toSet().size)
        val resolved = BuiltinPlugins.validateComposition(defaults)
        assertEquals(defaults.base.size, resolved.size)
        assertEquals(resolved.size, BuiltinPlugins.catalog(defaults).size)
        assertEquals(resolved.size, PluginCompositionCodec.decode(PluginCompositionCodec.encode(defaults)).base.size)
    }

    @Test fun `new defaults repair duplicate persisted entries without losing user state`() {
        val duplicate = defaults.base.first { it.implementationId == "core.system_prompt" }
        val persisted = defaults.copy(base = listOf(duplicate.copy(enabled = false)) + defaults.base)
        val repaired = BuiltinPlugins.withNewDefaults(persisted)
        val matches = repaired.base.filter { it.implementationId == "core.system_prompt" }
        assertEquals(1, matches.size)
        assertEquals(false, matches.single().enabled)
        assertEquals(repaired.base.size, repaired.base.map { it.instanceId }.toSet().size)
        assertEquals(defaults.base.size, repaired.base.size)
    }

    @Test fun `each core singleton rejects multiple enabled owners before any registration`() {
        val context = RuntimeEnvironment.getApplication()
        for (implementation in listOf("core.reflection", "core.prompt", "core.compaction")) {
            val primary = defaults.base.first { it.implementationId == implementation }
            val secondary = primary.copy(instanceId = PluginCompositionId("$implementation.secondary"))
            val spec = defaults.copy(layers = listOf(PluginCompositionLayer("extra", listOf(
                PluginCompositionOperation.Insert(secondary),
            ))))
            assertConflict(implementation) { PluginCompositionCodec.encode(spec) }

            val host = PluginHost(MemoryPluginStateStore())
            assertConflict(implementation) { BuiltinPlugins.registerAll(host, context, spec) }
            assertTrue(host.status().isEmpty())
        }
    }

    @Test fun `singleton validation uses final enabled entries after layers are applied`() {
        val primary = defaults.base.first { it.implementationId == "core.compaction" }
        val secondary = primary.copy(instanceId = PluginCompositionId("core.compaction.secondary"), enabled = false)
        val base = defaults.copy(base = defaults.base + secondary)
        assertEquals(base, PluginCompositionCodec.decode(PluginCompositionCodec.encode(base)))

        val enable = PluginCompositionOperation.Patch(secondary.instanceId, emptyMap(), enabled = true)
        val conflict = base.copy(layers = listOf(PluginCompositionLayer("enable", listOf(enable))))
        assertConflict(primary.implementationId) { PluginCompositionCodec.encode(conflict) }

        for (retire in listOf(
            PluginCompositionOperation.Patch(primary.instanceId, emptyMap(), enabled = false),
            PluginCompositionOperation.Remove(primary.instanceId),
        )) {
            val replacement = base.copy(layers = listOf(PluginCompositionLayer("replace", listOf(enable, retire))))
            val restored = PluginCompositionCodec.decode(PluginCompositionCodec.encode(replacement))
            assertEquals(listOf(secondary.instanceId), BuiltinPlugins.validateComposition(restored)
                .filter { it.implementationId == primary.implementationId && it.enabled }.map { it.instanceId })
        }
    }

    @Test fun `builtin catalog lists native plugins and toggles them through patch layers`() {
        val catalog = BuiltinPlugins.catalog(defaults)
        assertTrue(catalog.any { it.implementationId == "core.execution.android" && it.enabled })
        assertTrue(catalog.any { it.implementationId == "core.skills" && it.enabled })
        assertTrue(catalog.any { it.implementationId == "core.memory" && it.enabled })
        assertTrue(catalog.any { it.implementationId == "core.mcp" && it.enabled })
        assertTrue(catalog.any { it.implementationId == "core.system_prompt" && it.enabled })
        val target = catalog.first { it.implementationId == "core.compaction" }
        val disabled = BuiltinPlugins.withEnabled(defaults, target.instanceId, false)
        val afterDisable = BuiltinPlugins.catalog(disabled).first { it.instanceId == target.instanceId }
        assertEquals(false, afterDisable.enabled)
        val enabledAgain = BuiltinPlugins.withEnabled(disabled, target.instanceId, true)
        assertEquals(true, BuiltinPlugins.catalog(enabledAgain).first { it.instanceId == target.instanceId }.enabled)
    }

    @Test fun `save rejects conflict without overwriting the last valid composition`() = withCompositionState { context ->
        val store = SharedPreferencesPluginStateStore(context)
        store.setBuiltinComposition(defaults)
        val prior = store.builtinCompositionJson()
        EtaKernel.install(context)

        assertConflict("core.reflection") { EtaKernel.saveBuiltinComposition(conflictingJson()) }
        assertEquals(prior, store.builtinCompositionJson())
    }

    @Test fun `startup rejects explicit conflict and falls back for persisted conflict`() = withCompositionState { context ->
        val first = defaults.base.first { it.implementationId == "core.reflection" }
        val conflicting = defaults.copy(base = defaults.base + first.copy(
            instanceId = PluginCompositionId("core.reflection.secondary"),
        ))
        assertConflict("core.reflection") { EtaKernel.install(context, conflicting) }
        assertNull(EtaKernel.pluginHost())

        val raw = conflictingJson()
        val prefs = context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().putString("builtin_composition", raw).commit())
        assertTrue(EtaKernel.install(context) != null)
        assertEquals(defaults.base.map { it.instanceId.value }, EtaKernel.pluginHost()?.status()?.map { it.ownerId })
        assertEquals(raw, prefs.getString("builtin_composition", null))
    }

    private fun conflictingJson(): String {
        val root = JSONObject(PluginCompositionCodec.encode(defaults))
        val base = root.getJSONArray("base")
        val primary = (0 until base.length()).map { base.getJSONObject(it) }
            .first { it.getString("implementationId") == "core.reflection" }
        base.put(JSONObject(primary.toString()).put("instanceId", "core.reflection.secondary"))
        return root.toString()
    }

    private fun assertConflict(implementation: String, block: () -> Unit) {
        val error = assertThrows(IllegalArgumentException::class.java) { block() }
        val message = error.message.orEmpty()
        assertTrue(message, message.contains("SINGLETON_SERVICE_CONFLICT:$implementation"))
        assertTrue(message, message.contains("$implementation, $implementation.secondary"))
    }

    private fun withCompositionState(block: (Context) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("eta_plugin_state", Context.MODE_PRIVATE)
        EtaKernel.shutdown()
        prefs.edit().clear().commit()
        try {
            block(context)
        } finally {
            EtaKernel.shutdown()
            prefs.edit().clear().commit()
        }
    }
}
