package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.runtime.AgentRuntimeRunExecutor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EtapPackageLifecycleHostRegressionTest {
    @Test
    fun `external manifest dependencies resolve through the composition registration plan`() {
        val providerManifest = PluginManifest(
            id = "test.dependency.provider",
            name = "Dependency provider",
            version = "1",
            runtime = PluginRuntime.BUILTIN,
        )
        val loaded = EtapPackageLoader.load(sampleArchive()).let { packageDefinition ->
            packageDefinition.copy(manifest = packageDefinition.manifest.copy(requires = setOf(providerManifest.id)))
        }
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }
        host.register(providerManifest, object : EtaPlugin {})
        host.registerInstalledPackages(listOf(loaded))
        host.startAll()

        host.grantCapabilities(loaded.manifest.id, loaded.manifest.capabilities)
        val missing = runCatching { host.enable(loaded.manifest.id, manual = true) }.exceptionOrNull() as PluginException
        assertEquals("DEPENDENCY_MISSING", missing.code)

        host.enable(providerManifest.id, manual = true)
        host.enable(loaded.manifest.id, manual = true)
        assertTrue(host.isEnabled(loaded.manifest.id))
    }

    @Test
    fun `external implementation can run as two independently owned instances`() {
        val loaded = EtapPackageLoader.load(sampleArchive())
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }

        host.registerInstalledPackage(loaded, ownerId = "test.external.instance.one")
        host.registerInstalledPackage(loaded, ownerId = "test.external.instance.two")

        assertEquals(
            setOf("test.external.instance.one", "test.external.instance.two"),
            host.status().map { it.ownerId }.toSet(),
        )
        assertTrue(host.status().all { it.implementationId == loaded.manifest.id })
    }

    @Test
    fun `batch external registration accepts distinct owners for one implementation`() {
        val sample = EtapPackageLoader.load(sampleArchive())
        val implementationId = sample.manifest.id
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }

        host.registerInstalledInstances(
            listOf(
                EtapRegistrationCandidate(sample, PluginInstanceIdentity("test.external.instance.one", implementationId)),
                EtapRegistrationCandidate(sample, PluginInstanceIdentity("test.external.instance.two", implementationId)),
            ),
        )

        assertEquals(
            setOf("test.external.instance.one", "test.external.instance.two"),
            host.status().map { it.ownerId }.toSet(),
        )
        assertTrue(host.status().all { it.implementationId == implementationId })
    }

    @Test
    fun `batch external registration resolves dependencies across installed packages`() {
        val sample = EtapPackageLoader.load(sampleArchive())
        val providerId = "test.external.provider"
        val provider = sample.copy(
            manifest = sample.manifest.copy(id = providerId, name = "External provider", requires = emptySet()),
        )
        val consumer = sample.copy(
            manifest = sample.manifest.copy(
                id = "test.external.consumer",
                name = "External consumer",
                requires = setOf(providerId),
            ),
        )
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }

        host.registerInstalledPackages(listOf(consumer, provider))

        assertEquals(setOf(providerId, consumer.manifest.id), host.status().map { it.ownerId }.toSet())
    }

    @Test
    fun `dependency binding restores the selected provider owner after host recreation`() {
        val sample = EtapPackageLoader.load(sampleArchive())
        val providerId = "test.external.provider"
        val providerManifest = PluginManifest(
            id = providerId,
            name = "Dependency provider",
            version = "1",
            runtime = PluginRuntime.BUILTIN,
            capabilities = setOf(PluginCapability.PROMPT),
        )
        val consumerOwner = "test.external.consumer.owner"
        val consumer = sample.copy(
            manifest = sample.manifest.copy(
                id = "test.external.consumer",
                name = "External consumer",
                requires = setOf(providerId),
            ),
        )
        val store = MemoryPluginStateStore()
        val firstHost = newHost(store) { _, _, _, _, _ -> "{}" }
        listOf(
            PluginInstanceIdentity("test.provider.blue", providerId) to "blue",
            PluginInstanceIdentity("test.provider.green", providerId) to "green",
        ).forEach { (identity, label) ->
            firstHost.register(identity, providerManifest, object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment(label, label))
                }
            })
        }
        firstHost.registerInstalledInstances(
            listOf(EtapRegistrationCandidate(consumer, PluginInstanceIdentity(consumerOwner, consumer.manifest.id))),
            dependencyBindingsByOwner = mapOf(consumerOwner to mapOf(providerId to "test.provider.blue")),
        )
        firstHost.startAll()
        firstHost.grantCapabilities("test.provider.blue", providerManifest.capabilities)
        firstHost.grantCapabilities("test.provider.green", providerManifest.capabilities)
        firstHost.grantCapabilities(consumerOwner, consumer.manifest.capabilities)
        firstHost.enable("test.provider.blue", manual = true)
        firstHost.enable("test.provider.green", manual = true)
        firstHost.enable(consumerOwner, manual = true)

        val restartedHost = newHost(store) { _, _, _, _, _ -> "{}" }
        listOf(
            PluginInstanceIdentity("test.provider.green", providerId) to "green",
            PluginInstanceIdentity("test.provider.blue", providerId) to "blue",
        ).forEach { (identity, label) ->
            restartedHost.register(identity, providerManifest, object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.PROMPT_SEGMENTS, PromptSegment(label, label))
                }
            })
        }
        restartedHost.registerInstalledInstances(
            listOf(EtapRegistrationCandidate(consumer, PluginInstanceIdentity(consumerOwner, consumer.manifest.id))),
        )
        assertEquals(mapOf(providerId to "test.provider.blue"), store.dependencyOwners(consumerOwner))
        restartedHost.startAll()
        restartedHost.disable(consumerOwner)
        restartedHost.disable("test.provider.blue")
        restartedHost.grantCapabilities("test.provider.blue", providerManifest.capabilities)
        restartedHost.grantCapabilities("test.provider.green", providerManifest.capabilities)
        restartedHost.grantCapabilities(consumerOwner, consumer.manifest.capabilities)
        restartedHost.enable("test.provider.green", manual = true)
        val boundProviderUnavailable = runCatching {
            restartedHost.enable(consumerOwner, manual = true)
        }.exceptionOrNull() as PluginException
        assertEquals("DEPENDENCY_MISSING", boundProviderUnavailable.code)

        restartedHost.enable("test.provider.blue", manual = true)
        restartedHost.enable(consumerOwner, manual = true)
        assertEquals(mapOf(providerId to "test.provider.blue"), store.dependencyOwners(consumerOwner))
    }

    @Test
    fun `ambiguous external dependencies are rejected before registration`() {
        val sample = EtapPackageLoader.load(sampleArchive())
        val providerId = "test.external.provider"
        val providerManifest = PluginManifest(
            id = providerId,
            name = "External provider",
            version = "1",
            runtime = PluginRuntime.BUILTIN,
        )
        val consumer = sample.copy(
            manifest = sample.manifest.copy(requires = setOf(providerId)),
        )
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }
        host.register(PluginInstanceIdentity("test.provider.one", providerId), providerManifest, object : EtaPlugin {})
        host.register(PluginInstanceIdentity("test.provider.two", providerId), providerManifest, object : EtaPlugin {})

        val failure = runCatching { host.registerInstalledPackages(listOf(consumer)) }.exceptionOrNull()

        assertTrue(failure?.message.orEmpty().contains("DEPENDENCY_AMBIGUOUS"))
        assertEquals(2, host.status().size)
    }

    @Test
    fun `invalid external dependency composition leaves host unchanged`() {
        val sample = EtapPackageLoader.load(sampleArchive())
        val consumer = sample.copy(
            manifest = sample.manifest.copy(requires = setOf("test.external.missing")),
        )
        val host = newHost(MemoryPluginStateStore()) { _, _, _, _, _ -> "{}" }

        val failure = runCatching { host.registerInstalledPackages(listOf(consumer)) }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
        assertTrue(host.status().isEmpty())
    }

    @Test
    fun `real archive host lifecycle revokes stale execution and does not restore imported grants`() {
        val loaded = EtapPackageLoader.load(sampleArchive())
        val store = MemoryPluginStateStore()
        val executionEntered = CountDownLatch(1)
        val finishExecution = CountDownLatch(1)
        val executionFailure = AtomicReference<Throwable?>()
        val executionResult = AtomicReference<AgentModelClient.ToolResult?>()
        val host = newHost(store) { _, _, _, _, isCancelled ->
            executionEntered.countDown()
            check(finishExecution.await(5, TimeUnit.SECONDS))
            """{"ok":true,"characters":25,"words":4,"uppercase":"OLD EXECUTION RESULT"}"""
        }
        val id = loaded.manifest.id
        host.registerInstalledPackage(loaded, imported = true)
        host.startAll()
        assertNull(host.activationGeneration(id))
        assertTrue(EtaKernel.agentToolBindings(host).isEmpty())
        assertTrue(loaded.manifest.capabilities.contains(PluginCapability.AGENT_TOOLS))
        assertEquals("CAPABILITY_DENIED", (runCatching { host.enable(id, manual = true) }.exceptionOrNull() as PluginException).code)

        host.grantCapabilities(id, loaded.manifest.capabilities)
        host.enable(id, manual = true)
        val oldBinding = EtaKernel.agentToolBindings(host).single()
        val oldGeneration = oldBinding.activationGeneration
        val call = AgentModelClient.ToolCall("controlled-etap-call", oldBinding.modelName, """{"text":"fixture"}""")
        val execution = Thread {
            runCatching { EtaKernel.executeAgentTool(call, oldBinding, source = host) }
                .onSuccess(executionResult::set)
                .onFailure(executionFailure::set)
        }
        execution.start()
        assertTrue(executionEntered.await(5, TimeUnit.SECONDS))

        host.revokeCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))
        assertFalse(host.isActive(id, oldGeneration))
        assertTrue(EtaKernel.agentToolBindings(host).isEmpty())
        finishExecution.countDown()
        execution.join(5_000)
        assertFalse(execution.isAlive)
        assertNull(executionFailure.get())
        val lateResult = requireNotNull(executionResult.get())
        assertTrue(lateResult.content.contains("OLD EXECUTION RESULT"))
        val rejected = AgentRuntimeRunExecutor.commitPluginToolResult(call.name, oldBinding, lateResult, host)
        assertEquals("PLUGIN_TOOL_UNAVAILABLE", JSONObject(rejected.content).getString("code"))
        assertFalse(rejected.content.contains("OLD EXECUTION RESULT"))

        host.grantCapabilities(id, loaded.manifest.capabilities)
        host.enable(id, manual = true)
        val currentBinding = EtaKernel.agentToolBindings(host).single()
        assertNotEquals(oldGeneration, currentBinding.activationGeneration)
        host.recordCrash(id, currentBinding.activationGeneration, IllegalStateException("fixture crash"))
        assertEquals(1, loaded.manifest.maxCrashes)
        assertEquals(loaded.manifest.maxCrashes, host.status().single().crashCount)
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertFalse(host.isEnabled(id))
        host.revokeCapabilities(id, setOf(PluginCapability.AGENT_TOOLS))

        val restartedHost = newHost(store) { _, _, _, _, _ -> "{}" }
        restartedHost.registerInstalledPackage(EtapPackageLoader.load(sampleArchive()))
        restartedHost.startAll()
        assertFalse(store.grantedCapabilities(id).contains(PluginCapability.AGENT_TOOLS))
        assertFalse(restartedHost.isEnabled(id))
        assertTrue(EtaKernel.agentToolBindings(restartedHost).isEmpty())
    }

    private fun newHost(
        store: MemoryPluginStateStore,
        executor: (String, Long, String, String, () -> Boolean) -> String,
    ) = PluginHost(
        store = store,
        grantedCapabilities = PluginCapability.all,
        requireExplicitCapabilityGrants = true,
        isolatedScriptExecutor = executor,
    )

    private fun sampleArchive(): File = generateSequence(File(requireNotNull(System.getProperty("user.dir"))).canonicalFile) {
        it.parentFile
    }.map { File(it, "samples/plugins/eta-demo-kit.etap") }.first { it.isFile }
}
