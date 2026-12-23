package io.github.mangi.eta.plugin

import io.github.mangi.eta.plugin.builtin.BuiltinPlugins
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
class PluginInstanceOwnerLifecycleTest {
    @Test
    fun `custom instance owner controls context services contributions and state`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.implementation", setOf(PluginCapability.SERVICES, PluginCapability.PROMPT))
        val identity = PluginInstanceIdentity("demo.instance", manifest.id)
        var contextIdentity: PluginInstanceIdentity? = null
        host.register(identity, manifest, object : EtaPlugin {
            override fun enable(context: PluginContext) {
                contextIdentity = PluginInstanceIdentity(context.ownerId, context.implementationId)
                context.provide(String::class.java, "${context.ownerId}:${context.implementationId}")
                context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment("identity", context.config().getString("label")))
            }
        }, defaultConfig = mapOf("label" to "instance-owned"))

        val report = host.startAll()

        assertEquals(listOf(identity.ownerId), report.enabled)
        assertEquals(identity, contextIdentity)
        assertEquals("${identity.ownerId}:${identity.implementationId}", host.service(String::class.java))
        assertEquals(identity.ownerId, host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).single().first)
        assertEquals(identity.ownerId, host.status().single().id)
        assertEquals(identity.implementationId, host.status().single().implementationId)
        val activeGeneration = requireNotNull(host.activationGeneration(identity.ownerId))

        host.disable(identity.ownerId)

        assertNull(host.service(String::class.java))
        assertTrue(host.activeExtensions(ExtensionPoints.PROMPT_SEGMENTS).isEmpty())
        assertFalse(host.isEnabled(identity.ownerId))
        assertTrue(store.activationGeneration(identity.ownerId) > activeGeneration)
        assertEquals(0L, store.activationGeneration(identity.implementationId))
    }

    @Test
    fun `two different implementations keep owner resources and contributions independent`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val first = manifest("demo.first", setOf(PluginCapability.PROMPT))
        val second = manifest("demo.second", setOf(PluginCapability.PROMPT))
        val firstOwner = "demo.first.instance"
        val secondOwner = "demo.second.instance"
        host.register(PluginInstanceIdentity(firstOwner, first.id), first, promptPlugin("first"))
        host.register(PluginInstanceIdentity(secondOwner, second.id), second, promptPlugin("second"))
        host.startAll()

        assertEquals(setOf(firstOwner, secondOwner), host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).map { it.first }.toSet())
        host.disable(firstOwner)
        assertEquals(listOf(secondOwner), host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).map { it.first })
        assertTrue(host.isEnabled(secondOwner))

        host.disable(secondOwner)
        assertTrue(host.activeExtensions(ExtensionPoints.PROMPT_SEGMENTS).isEmpty())
    }

    @Test
    fun `builtin composition registers a distinct owner and keeps trusted grants`() {
        val compositionEntry = BuiltinPlugins.defaultComposition.base.single { it.implementationId == "core.compaction" }
            .copy(instanceId = PluginCompositionId("core.compaction.instance"))
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            builtInCapabilityGrants = BuiltinPlugins.trustedCapabilities,
        )

        BuiltinPlugins.registerAll(host, RuntimeEnvironment.getApplication(), PluginCompositionSpec(base = listOf(compositionEntry)))
        val report = host.startAll()

        assertEquals(listOf(compositionEntry.instanceId.value), report.enabled)
        assertTrue(host.service(io.github.mangi.eta.plugin.policy.CompactionPolicy::class.java) != null)
        val policy = io.github.mangi.eta.agent.model.AgentPluginPolicyAccess.compaction(host)
        assertEquals(compositionEntry.instanceId.value, policy.binding.ownerId)
        assertTrue(policy.isCurrent())
        host.disable(compositionEntry.instanceId.value)
        assertNull(host.service(io.github.mangi.eta.plugin.policy.CompactionPolicy::class.java))
    }

    @Test
    fun `implementation dependency resolves provider service through custom owner`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val providerManifest = manifest("demo.provider.implementation", setOf(PluginCapability.SERVICES))
        val consumerManifest = PluginManifest(
            id = "demo.consumer.implementation",
            name = "Consumer",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(PluginCapability.SERVICES),
            requires = setOf(providerManifest.id),
        )
        var observed: String? = null
        host.register(PluginInstanceIdentity("demo.provider.instance", providerManifest.id), providerManifest, object : EtaPlugin {
            override fun enable(context: PluginContext) { context.provide(String::class.java, context.ownerId) }
        })
        host.register(PluginInstanceIdentity("demo.consumer.instance", consumerManifest.id), consumerManifest, object : EtaPlugin {
            override fun enable(context: PluginContext) { observed = context.service(String::class.java) }
        })

        val report = host.startAll()

        assertEquals(listOf("demo.provider.instance", "demo.consumer.instance"), report.enabled)
        assertEquals("demo.provider.instance", observed)
    }

    @Test
    fun `shared preferences persist plugin state by owner id`() {
        val context = RuntimeEnvironment.getApplication()
        val ownerId = "demo.persisted.instance.${java.util.UUID.randomUUID()}"
        val implementationId = "demo.persisted.${java.util.UUID.randomUUID()}"
        val firstStore = SharedPreferencesPluginStateStore(context)

        firstStore.setEnabled(ownerId, true)
        firstStore.setConfig(ownerId, "{\"owner\":true}")
        firstStore.setGrantedCapabilities(ownerId, setOf(PluginCapability.PROMPT))
        firstStore.beginActivation(ownerId, resumePersistedProfileLease = false)
        firstStore.completeActivation(ownerId)

        val restartedStore = SharedPreferencesPluginStateStore(context)

        assertTrue(restartedStore.isEnabled(ownerId, false))
        assertEquals("{\"owner\":true}", restartedStore.config(ownerId))
        assertEquals(setOf(PluginCapability.PROMPT), restartedStore.grantedCapabilities(ownerId))
        assertTrue(restartedStore.activationGeneration(ownerId) > 0L)
        assertFalse(restartedStore.isEnabled(implementationId, false))
        assertNull(restartedStore.config(implementationId))
    }

    @Test
    fun `dependency owner bindings survive store recreation independently`() {
        val context = RuntimeEnvironment.getApplication()
        val ownerId = "demo.binding.owner.${java.util.UUID.randomUUID()}"
        val firstStore = SharedPreferencesPluginStateStore(context)
        val bindings = mapOf("demo.provider" to "demo.provider.instance.blue")

        firstStore.setDependencyOwners(ownerId, bindings)

        val restartedStore = SharedPreferencesPluginStateStore(context)
        assertEquals(bindings, restartedStore.dependencyOwners(ownerId))
        assertEquals(bindings, restartedStore.snapshotPluginState(ownerId).dependencyOwners)
        restartedStore.clearPluginState(ownerId)
        assertTrue(restartedStore.dependencyOwners(ownerId).isEmpty())
    }

    @Test
    fun `conflicting imported package is rejected before its state is cleared`() {
        val packageId = "demo.package.conflict"
        val store = MemoryPluginStateStore().apply { setConfig(packageId, "{\"preserve\":true}") }
        val host = PluginHost(store, grantedCapabilities = PluginCapability.all)
        val builtinManifest = manifest(packageId, emptySet())
        host.register(PluginInstanceIdentity("demo.builtin.owner", packageId), builtinManifest, object : EtaPlugin {})
        val externalPackage = LoadedEtapPackage(
            manifest = PluginManifest(
                id = packageId,
                name = "External collision",
                version = "1.0.0",
                runtime = PluginRuntime.JS,
                defaultEnabled = false,
                capabilities = setOf(PluginCapability.AGENT_TOOLS),
                maxCrashes = 1,
            ),
            tools = listOf(
                EtapToolDefinition(
                    name = "echo",
                    schema = org.json.JSONObject("""{"type":"function","function":{"name":"echo","description":"echo","parameters":{"type":"object","properties":{}}}}"""),
                    script = "JSON.stringify(args)",
                    risk = PluginToolRisk.READ_ONLY,
                ),
            ),
        )

        val failure = runCatching { host.registerInstalledPackage(externalPackage, imported = true) }.exceptionOrNull()

        assertEquals("PLUGIN_IMPLEMENTATION_DUPLICATE: implementation $packageId is already registered", failure?.message)
        assertEquals("{\"preserve\":true}", store.config(packageId))
        assertEquals("demo.builtin.owner", host.status().single().ownerId)
    }

    @Test
    fun `crash attribution and generation are isolated to the instance owner`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.crash.implementation", setOf(PluginCapability.PROMPT)).copy(maxCrashes = 1)
        val ownerId = "demo.crash.instance"
        host.register(PluginInstanceIdentity(ownerId, manifest.id), manifest, promptPlugin("active"))
        host.startAll()
        val generation = requireNotNull(host.activationGeneration(ownerId))

        host.recordCrash(ownerId, generation, IllegalStateException("instance failure"))

        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertEquals(1, store.crashCount(ownerId))
        assertEquals(0, store.crashCount(manifest.id))
        assertTrue(store.activationGeneration(ownerId) > generation)
        assertTrue(host.activeExtensions(ExtensionPoints.PROMPT_SEGMENTS).isEmpty())
    }

    @Test
    fun `same implementation custom owners can run and stop independently`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.shared.implementation", setOf(PluginCapability.PROMPT))
        val firstOwner = "demo.shared.first"
        val secondOwner = "demo.shared.second"
        host.register(PluginInstanceIdentity(firstOwner, manifest.id), manifest, promptPlugin("first"))
        host.register(PluginInstanceIdentity(secondOwner, manifest.id), manifest, promptPlugin("second"))

        val report = host.startAll()

        assertEquals(listOf(firstOwner, secondOwner), report.enabled)
        assertEquals(setOf(firstOwner, secondOwner), host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).map { it.first }.toSet())
        host.disable(firstOwner)
        assertEquals(listOf(secondOwner), host.activeExtensionsWithOwner(ExtensionPoints.PROMPT_SEGMENTS).map { it.first })
        assertTrue(host.isEnabled(secondOwner))
        host.disable(secondOwner)
        assertTrue(host.activeExtensions(ExtensionPoints.PROMPT_SEGMENTS).isEmpty())
    }

    @Test
    fun `same implementation owners revoke resources independently`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.shared.resource", setOf(PluginCapability.SERVICES))
        val firstOwner = "demo.shared.resource.first"
        val secondOwner = "demo.shared.resource.second"
        host.register(PluginInstanceIdentity(firstOwner, manifest.id), manifest, object : EtaPlugin {})
        host.register(PluginInstanceIdentity(secondOwner, manifest.id), manifest, object : EtaPlugin {})
        host.startAll()

        val firstClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val secondClosed = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstGeneration = requireNotNull(host.activationGeneration(firstOwner))
        val secondGeneration = requireNotNull(host.activationGeneration(secondOwner))
        assertTrue(host.registerOwnedResource(firstOwner, firstGeneration, emptySet(), AutoCloseable {
            firstClosed.set(true)
        }) != null)
        assertTrue(host.registerOwnedResource(secondOwner, secondGeneration, emptySet(), AutoCloseable {
            secondClosed.set(true)
        }) != null)

        host.disable(firstOwner)

        assertTrue(firstClosed.get())
        assertFalse(secondClosed.get())
        host.disable(secondOwner)
        assertTrue(secondClosed.get())
    }

    @Test
    fun `same implementation owners share namespaced tool names`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.shared.tool", setOf(PluginCapability.AGENT_TOOLS))
        val firstOwner = "demo.shared.tool.first"
        val secondOwner = "demo.shared.tool.second"
        fun plugin() = object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.AGENT_TOOLS,
                    AgentToolContribution(
                        "shared_tool",
                        org.json.JSONObject("""{"type":"function","function":{"name":"shared_tool","parameters":{"type":"object","properties":{}}}}"""),
                    ) { "ok" },
                )
            }
        }
        host.register(PluginInstanceIdentity(firstOwner, manifest.id), manifest, plugin())
        host.register(PluginInstanceIdentity(secondOwner, manifest.id), manifest, plugin())
        host.startAll()

        val bindings = host.activeExtensionsWithOwner(ExtensionPoints.AGENT_TOOLS)

        assertEquals(setOf(firstOwner, secondOwner), bindings.map { it.first }.toSet())
        assertTrue(host.isEnabled(firstOwner))
        assertTrue(host.isEnabled(secondOwner))
        assertEquals(2, io.github.mangi.eta.plugin.EtaKernel.agentToolBindings(host).map { it.modelName }.toSet().size)
    }

    @Test
    fun `same implementation dependencies use explicit provider owner`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val providerManifest = manifest("demo.shared.provider", setOf(PluginCapability.SERVICES))
        val consumerManifest = PluginManifest(
            id = "demo.shared.consumer",
            name = "Consumer",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(PluginCapability.SERVICES),
            requires = setOf(providerManifest.id),
        )
        val providerA = "demo.shared.provider.a"
        val providerB = "demo.shared.provider.b"
        var observed: String? = null
        host.register(PluginInstanceIdentity(providerA, providerManifest.id), providerManifest, object : EtaPlugin {
            override fun enable(context: PluginContext) { context.provide(Int::class.java, 1) }
        })
        host.register(PluginInstanceIdentity(providerB, providerManifest.id), providerManifest, object : EtaPlugin {
            override fun enable(context: PluginContext) { context.provide(String::class.java, providerB) }
        })
        host.register(
            PluginInstanceIdentity("demo.shared.consumer.instance", consumerManifest.id),
            consumerManifest,
            object : EtaPlugin {
                override fun enable(context: PluginContext) { observed = context.service(String::class.java) }
            },
            defaultConfig = emptyMap(),
            dependencyOwners = mapOf(providerManifest.id to providerB),
        )

        val report = host.startAll()

        assertEquals("$providerB", observed)
        assertTrue(report.enabled.contains("demo.shared.consumer.instance"))
    }

    @Test
    fun `invalid explicit dependency owner does not fall back to a unique provider`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val provider = manifest("demo.binding.provider", setOf(PluginCapability.SERVICES))
        val consumer = PluginManifest(
            id = "demo.binding.consumer",
            name = "Consumer",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(PluginCapability.SERVICES),
            requires = setOf(provider.id),
        )
        host.register(PluginInstanceIdentity("demo.binding.provider.owner", provider.id), provider, object : EtaPlugin {})
        host.register(
            PluginInstanceIdentity("demo.binding.consumer.owner", consumer.id),
            consumer,
            object : EtaPlugin {},
            defaultConfig = emptyMap(),
            dependencyOwners = mapOf(provider.id to "demo.binding.provider.missing"),
        )

        val report = host.startAll()

        assertTrue(report.enabled.contains("demo.binding.provider.owner"))
        assertEquals("DEPENDENCY_MISSING", report.failed["demo.binding.consumer.owner"])
        assertFalse(host.isEnabled("demo.binding.consumer.owner"))
    }

    @Test
    fun `legacy implementation owner still rejects duplicate registration`() {
        val host = PluginHost(MemoryPluginStateStore(), grantedCapabilities = PluginCapability.all)
        val manifest = manifest("demo.single", emptySet())
        host.register(manifest, object : EtaPlugin {})

        val failure = org.junit.Assert.assertThrows(PluginException::class.java) {
            host.register(PluginInstanceIdentity("demo.second", manifest.id), manifest, object : EtaPlugin {})
        }

        assertEquals("PLUGIN_IMPLEMENTATION_DUPLICATE", failure.code)
        assertEquals(listOf(manifest.id), host.status().map { it.ownerId })
    }

    private fun promptPlugin(text: String) = object : EtaPlugin {
        override fun enable(context: PluginContext) {
            context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment(text, text))
        }
    }

    private fun manifest(id: String, capabilities: Set<String>) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = true,
        capabilities = capabilities,
    )
}
