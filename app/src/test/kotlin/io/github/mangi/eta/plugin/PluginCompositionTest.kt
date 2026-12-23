package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import io.github.mangi.eta.agent.model.AgentPluginPolicyAccess
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginCompositionTest {
    @Test fun `plugin context reads composition defaults until persistent config is saved`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store)
        val manifest = PluginManifest(
            id = "config.test",
            name = "config test",
            version = "1.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = false,
        )
        val observed = mutableListOf<org.json.JSONObject>()
        var context: PluginContext? = null
        host.register(manifest, object : EtaPlugin {
            override fun enable(pluginContext: PluginContext) {
                context = pluginContext
                observed += pluginContext.config()
            }
        }, defaultConfig = mapOf("mode" to "composed", "limit" to 3))

        host.startAll()
        host.enable(manifest.id, manual = true)
        assertEquals("composed", observed.last().getString("mode"))
        assertEquals(3, observed.last().getInt("limit"))

        context!!.saveConfig(org.json.JSONObject().put("mode", "user"))
        host.disable(manifest.id)
        host.enable(manifest.id, manual = true)
        assertEquals("user", observed.last().getString("mode"))
        assertFalse(observed.last().has("limit"))
    }

    @Test fun `builtin registration defaults to every original plugin in exact order`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication())
        assertEquals(
            listOf(
                "core.reflection",
                "core.compaction",
                "core.prompt",
                "core.execution.android",
                "core.execution.linux",
            ),
            host.status().map { it.id },
        )
        assertEquals(5, host.startAll().enabled.size)
    }

    @Test fun `composition config changes a bounded builtin compaction policy`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val spec = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map { entry ->
                if (entry.implementationId == "core.compaction") {
                    entry.copy(config = mapOf("toolLedgerMaxEntries" to 73))
                } else entry
            },
        )

        BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication(), spec)
        host.startAll()

        val settings = AgentPluginPolicyAccess.compaction(host)
        assertEquals(73, settings.toolLedgerMaxEntries)
        host.disable("core.compaction")
        assertEquals(40, settings.toolLedgerMaxEntries)
    }

    @Test fun `disabled builtins are not registered or enabled and defaults remain available`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val spec = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.map {
                if (it.implementationId == "core.reflection") it.copy(enabled = false) else it
            },
        )
        BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication(), spec)
        assertFalse(host.status().any { it.id == "core.reflection" })
        val report = host.startAll()
        assertEquals(4, report.enabled.size)
        val reflection = AgentPluginPolicyAccess.reflection(host)
        val fallback = reflection.fallbackValue()
        assertNull(reflection.ownerId)
        assertSame(fallback, reflection.invoke { it })
        assertEquals(fallback.maxInjections, reflection.invoke { it.maxInjections })
        val disabledCompactionHost = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val compactionOnly = BuiltinPlugins.defaultComposition.copy(
            base = BuiltinPlugins.defaultComposition.base.filter { it.implementationId == "core.compaction" }
                .map { it.copy(enabled = false) },
        )
        BuiltinPlugins.registerAll(disabledCompactionHost, RuntimeEnvironment.getApplication(), compactionOnly)
        disabledCompactionHost.startAll()
        assertNull(disabledCompactionHost.service(io.github.mangi.eta.plugin.policy.CompactionPolicy::class.java))
    }

    @Test fun `invalid composition is rejected before any builtin registration`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val duplicate = BuiltinPlugins.defaultComposition.copy(
            layers = listOf(PluginCompositionLayer("duplicate", listOf(
                PluginCompositionOperation.Insert(BuiltinPlugins.defaultComposition.base.first()),
            ))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication(), duplicate)
        }
        assertTrue(host.status().isEmpty())

        val unknown = BuiltinPlugins.defaultComposition.copy(
            layers = listOf(PluginCompositionLayer("unknown", listOf(
                PluginCompositionOperation.Insert(
                    PluginCompositionEntry(PluginCompositionId("missing"), "missing", core),
                ),
            ))),
        )
        assertThrows(IllegalArgumentException::class.java) {
            BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication(), unknown)
        }
        assertTrue(host.status().isEmpty())
    }

    private val core = manifest("core")
    private val dependent = manifest("dependent", requires = setOf("core"))
    private val implementations = mapOf(core.id to core, dependent.id to dependent)
    private fun entry(
        id: String,
        implementation: String = id,
        enabled: Boolean = true,
        config: Map<String, Any?> = emptyMap(),
        dependencyBindings: Map<String, PluginCompositionId> = emptyMap(),
    ) = PluginCompositionEntry(
        PluginCompositionId(id),
        implementation,
        manifest(implementation),
        enabled,
        config,
        dependencyBindings,
    )

    @Test fun `empty layers preserve base registration order and default enabled state`() {
        val base = listOf(entry("first", "core", enabled = core.defaultEnabled), entry("second", "dependent", enabled = dependent.defaultEnabled))
        val result = PluginComposition.resolve(PluginCompositionSpec(base), implementations)
        assertTrue(result.valid)
        assertEquals(listOf("first", "second"), result.entries.map { it.instanceId.value })
        assertEquals(listOf(false, false), result.entries.map { it.enabled })
    }

    @Test fun `insert patch replaces full config and remove retain deterministic order`() {
        val inserted = entry("third", "dependent", config = mapOf("new" to true))
        val result = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(entry("first", "core", config = mapOf("old" to true)), entry("second", "core", enabled = false)),
                listOf(PluginCompositionLayer("overrides", listOf(
                    PluginCompositionOperation.Insert(inserted),
                    PluginCompositionOperation.Patch(PluginCompositionId("first"), mapOf("replacement" to 2)),
                    PluginCompositionOperation.Remove(PluginCompositionId("second")),
                ))),
            ), implementations,
        )
        assertEquals(listOf("first", "third"), result.entries.map { it.instanceId.value })
        assertEquals(mapOf("replacement" to 2), result.entries.first().config)
        assertTrue(result.valid)
    }

    @Test fun `duplicate ids unknown implementations and missing targets are diagnosed`() {
        val result = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(entry("same"), entry("same"), entry("unknown", "absent")),
                listOf(PluginCompositionLayer("bad", listOf(
                    PluginCompositionOperation.Patch(PluginCompositionId("absent"), emptyMap()),
                    PluginCompositionOperation.Remove(PluginCompositionId("same")),
                    PluginCompositionOperation.Remove(PluginCompositionId("same")),
                ))),
            ), implementations,
        )
        assertEquals(1, result.diagnostics.count { it.code == PluginCompositionDiagnostic.Code.DUPLICATE_ID })
        assertTrue(result.diagnostics.any { it.code == PluginCompositionDiagnostic.Code.IMPLEMENTATION_UNKNOWN })
        assertEquals(3, result.diagnostics.count { it.code == PluginCompositionDiagnostic.Code.TARGET_UNKNOWN })
    }

    @Test fun `same implementation instances are composable when dependencies are unambiguous`() {
        val result = PluginComposition.resolve(
            PluginCompositionSpec(listOf(entry("first", "core"), entry("second", "core"))),
            implementations,
        )

        assertTrue(result.valid)
        assertEquals(listOf("first", "second"), result.entries.map { it.instanceId.value })
    }

    @Test fun `dependency bindings must target declared enabled implementations`() {
        val invalid = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(
                    entry(
                        "dependent",
                        "dependent",
                        dependencyBindings = mapOf("missing" to PluginCompositionId("absent")),
                    ),
                    entry("core"),
                ),
            ),
            implementations,
        )

        assertFalse(invalid.valid)
        assertTrue(invalid.diagnostics.any {
            it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_BINDING_INVALID
        })

        val valid = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(
                    entry(
                        "dependent",
                        "dependent",
                        dependencyBindings = mapOf("core" to PluginCompositionId("core")),
                    ),
                    entry("core"),
                ),
            ),
            implementations,
        )
        assertTrue(valid.valid)
    }

    @Test fun `ambiguous implementation dependencies require an explicit instance binding`() {
        val provider = manifest("provider", requires = emptySet())
        val consumer = manifest("consumer", requires = setOf("provider"))
        val result = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(
                    PluginCompositionEntry(PluginCompositionId("provider.a"), provider.id, provider, enabled = true),
                    PluginCompositionEntry(PluginCompositionId("provider.b"), provider.id, provider, enabled = true),
                    PluginCompositionEntry(PluginCompositionId("consumer"), consumer.id, consumer, enabled = true),
                ),
            ),
            mapOf(provider.id to provider, consumer.id to consumer),
        )

        assertTrue(result.diagnostics.any {
            it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_AMBIGUOUS &&
                it.subject == "consumer"
        })

        val bound = PluginComposition.resolve(
            PluginCompositionSpec(
                listOf(
                    PluginCompositionEntry(PluginCompositionId("provider.a"), provider.id, provider, enabled = true),
                    PluginCompositionEntry(PluginCompositionId("provider.b"), provider.id, provider, enabled = true),
                    PluginCompositionEntry(
                        PluginCompositionId("consumer"), consumer.id, consumer, enabled = true,
                        dependencyBindings = mapOf("provider" to PluginCompositionId("provider.b")),
                    ),
                ),
            ),
            mapOf(provider.id to provider, consumer.id to consumer),
        )
        assertTrue(bound.valid)
    }

    @Test fun `enabled dependencies must be composed and enabled`() {
        val absent = PluginComposition.resolve(PluginCompositionSpec(listOf(entry("dependent"))), implementations)
        assertTrue(absent.diagnostics.any { it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_MISSING })
        val disabled = PluginComposition.resolve(
            PluginCompositionSpec(listOf(entry("dependent"), entry("core", enabled = false))), implementations,
        )
        assertTrue(disabled.diagnostics.any { it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_DISABLED })
        val satisfied = PluginComposition.resolve(PluginCompositionSpec(listOf(entry("dependent"), entry("core"))), implementations)
        assertTrue(satisfied.valid)
    }

    @Test fun `enabled dependency cycles are diagnosed`() {
        val left = manifest("left", setOf("right"))
        val right = manifest("right", setOf("left"))
        val result = PluginComposition.resolve(
            PluginCompositionSpec(listOf(entry("left", "left"), entry("right", "right"))),
            mapOf("left" to left, "right" to right),
        )
        assertTrue(result.diagnostics.any { it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_CYCLE })
    }

    @Test fun `disabled dependent does not require its dependencies`(){
        val result = PluginComposition.resolve(
            PluginCompositionSpec(listOf(entry("dependent", enabled = false))), implementations,
        )
        assertFalse(result.diagnostics.any { it.code == PluginCompositionDiagnostic.Code.DEPENDENCY_MISSING })
    }

    private fun manifest(id: String, requires: Set<String> = emptySet()) = PluginManifest(
        id = id, name = id, version = "1.0", runtime = PluginRuntime.BUILTIN,
        defaultEnabled = false, requires = requires,
    )
}
