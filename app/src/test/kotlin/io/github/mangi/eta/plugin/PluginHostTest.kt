package io.github.mangi.eta.plugin

import android.content.Context
import android.content.ContextWrapper
import io.github.mangi.eta.agent.model.AgentReflectionGuard
import io.github.mangi.eta.agent.terminal.DetachedTask
import io.github.mangi.eta.agent.terminal.ExecutionIdentity
import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.ResolvedTerminalProfile
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.matchesRootfsBackend
import io.github.mangi.eta.agent.terminal.matchesTerminalProfile
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PluginHostTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val point = ExtensionPoint<String>("test.extension")

    private class Recorder {
        var enabled = 0
        var disabled = 0
    }

    private fun builtin(
        id: String,
        defaultEnabled: Boolean = true,
        essential: Boolean = false,
        requires: Set<String> = emptySet(),
        capabilities: Set<String> = setOf(PluginCapability.SERVICES),
        maxCrashes: Int = 1,
    ) = PluginManifest(
        id = id,
        name = id,
        version = "1.0.0",
        runtime = PluginRuntime.BUILTIN,
        defaultEnabled = defaultEnabled,
        essential = essential,
        requires = requires,
        capabilities = capabilities,
        maxCrashes = maxCrashes,
    )

    private fun host(
        store: PluginStateStore = MemoryPluginStateStore(),
        granted: Set<String> = PluginCapability.all,
    ) = PluginHost(store, granted)

    @Test
    fun `shared plugin state store preserves profile lease across store recreation and revokes atomically`() {
        val application = RuntimeEnvironment.getApplication()
        val context = object : ContextWrapper(application) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(name: String, mode: Int) =
                application.getSharedPreferences("profile-lease-test-$name", mode)
        }
        val first = SharedPreferencesPluginStateStore(context)
        val firstActivation = first.beginActivation("profile.owner", resumePersistedProfileLease = false)
        first.completeActivation("profile.owner")
        val firstProfileGeneration = first.profileGeneration("profile.owner")
        assertEquals(firstActivation, first.activationGeneration("profile.owner"))
        assertTrue(firstActivation > 0L)
        assertTrue(first.activationResumable("profile.owner"))

        val recreated = SharedPreferencesPluginStateStore(context)
        assertEquals(firstProfileGeneration, recreated.profileGeneration("profile.owner"))
        val secondActivation = recreated.beginActivation("profile.owner", resumePersistedProfileLease = true)
        assertEquals(firstActivation + 1L, secondActivation)
        assertEquals(secondActivation, recreated.activationGeneration("profile.owner"))
        assertEquals(firstProfileGeneration, recreated.profileGeneration("profile.owner"))
        recreated.completeActivation("profile.owner")

        val revokedActivation = recreated.revokeActivation("profile.owner", disablePreference = true)
        assertFalse(recreated.activationResumable("profile.owner"))
        assertFalse(recreated.isEnabled("profile.owner", true))
        assertTrue(recreated.profileGeneration("profile.owner") > firstProfileGeneration)
        assertTrue(revokedActivation > secondActivation)
    }

    @Test
    fun `runtime requirement blocks activation before generation is created`() {
        val store = MemoryPluginStateStore()
        var enableCalls = 0
        val host = PluginHost(
            store = store,
            grantedCapabilities = PluginCapability.all,
            runtimeResolutionContextProvider = {
                PluginRuntimeResolutionContext("android", "arm64-v8a", emptyList())
            },
        )
        val id = "runtime.requirement.gate"
        host.register(
            builtin(id).copy(runtimeRequirements = listOf(PluginRuntimeRequirement("node", "=24", source = "eta_runtime"))),
            object : EtaPlugin {
                override fun enable(context: PluginContext) { enableCalls++ }
            },
        )

        val failure = runCatching { host.enable(id, manual = true) }.exceptionOrNull()

        assertEquals("PLUGIN_RUNTIME_REQUIREMENT_UNAVAILABLE", (failure as PluginException).code)
        assertEquals(0, enableCalls)
        assertEquals(0L, store.activationGeneration(id))
        assertEquals(PluginHost.PluginState.UNAVAILABLE, host.status().single().state)
    }

    @Test
    fun `runtime requirement accepts an active profile from another provider and fails after revocation`() {
        var providerActive = false
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            runtimeResolutionContextProvider = {
                PluginRuntimeResolutionContext(
                    "android", "arm64-v8a", emptyList(),
                    etaRuntimesByProfile = if (providerActive) mapOf("provider.ubuntu" to listOf(
                        PluginRuntimeAvailability("node", "24.22.2", "node", "linux", "aarch64"),
                    )) else emptyMap(),
                )
            },
        )
        val providerId = "runtime.provider.ubuntu"
        val profile = TerminalProfileContribution(
            id = "provider.ubuntu",
            label = "Ubuntu",
            executionEnvironmentId = "environment.ubuntu",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "ubuntu",
            rootfsBackend = TerminalRootfsBackend.PROOT,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        host.register(
            builtin(providerId, capabilities = setOf(
                PluginCapability.EXECUTION_ENVIRONMENT,
                PluginCapability.TERMINAL,
                PluginCapability.STORAGE,
            )),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    providerActive = true
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution("environment.ubuntu", "Ubuntu", shellPayload = { "" }, terminalProfiles = listOf(profile)),
                    )
                }

                override fun disable(context: PluginContext) {
                    providerActive = false
                }
            },
        )
        val consumerId = "runtime.consumer.plugin"
        host.register(
            builtin(consumerId).copy(runtimeRequirements = listOf(
                PluginRuntimeRequirement("node", ">=24", source = "eta_runtime", terminalProfileId = profile.id),
            )),
            object : EtaPlugin {},
        )
        host.startAll()
        host.enable(providerId, manual = true)
        assertTrue(providerActive)

        host.enable(consumerId, manual = true)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single { it.id == consumerId }.state)
        host.disable(consumerId)
        host.disable(providerId)
        val failure = runCatching { host.enable(consumerId, manual = true) }.exceptionOrNull()
        assertEquals("PLUGIN_RUNTIME_REQUIREMENT_UNAVAILABLE", (failure as PluginException).code)
    }

    @Test
    fun `runtime requirement fails closed when host has no resolver`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, PluginCapability.all)
        val id = "runtime.no.resolver"
        host.register(
            builtin(id).copy(runtimeRequirements = listOf(PluginRuntimeRequirement("python", source = "eta_runtime"))),
            object : EtaPlugin {},
        )

        val failure = runCatching { host.enable(id, manual = true) }.exceptionOrNull()

        assertEquals("PLUGIN_RUNTIME_REQUIREMENT_UNAVAILABLE", (failure as PluginException).code)
        assertEquals(0L, store.activationGeneration(id))
        assertEquals(PluginRuntimeRequirementState.MISSING, host.runtimeRequirementResults(id).single().state)
    }

    @Test
    fun `plugin host denies requested capabilities unless explicitly granted`() {
        val host = PluginHost(MemoryPluginStateStore())
        host.register(
            builtin("needs.network", capabilities = setOf(PluginCapability.NETWORK)),
            object : EtaPlugin {},
        )

        val report = host.startAll()

        assertEquals("CAPABILITY_DENIED", report.failed["needs.network"])
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
    }

    @Test
    fun `scheduler capability requires explicit grant before contribution is available`() {
        val store = MemoryPluginStateStore()
        val schedulerPoint = ExtensionPoint<String>("test.scheduler", setOf(PluginCapability.SCHEDULER))
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.SCHEDULER),
            requireExplicitCapabilityGrants = true,
        )
        host.register(builtin("scheduled.plugin", capabilities = setOf(PluginCapability.SCHEDULER)), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(schedulerPoint, "task")
            }
        })

        assertEquals("CAPABILITY_DENIED", host.startAll().failed["scheduled.plugin"])
        assertTrue(host.extensions(schedulerPoint).isEmpty())

        host.grantCapabilities("scheduled.plugin", setOf(PluginCapability.SCHEDULER))
        host.enable("scheduled.plugin", manual = true)

        assertEquals(listOf("task"), host.extensions(schedulerPoint))
        host.revokeCapabilities("scheduled.plugin", setOf(PluginCapability.SCHEDULER))
        assertTrue(host.extensions(schedulerPoint).isEmpty())
    }

    @Test
    fun `scheduler lease is capability gated and closed on plugin disable`() {
        val store = MemoryPluginStateStore()
        var closed = 0
        var current = true
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.SCHEDULER),
            requireExplicitCapabilityGrants = true,
            pluginTaskSchedulerFactory = { factoryOwner, factoryGeneration, _, _ ->
                object : PluginTaskSchedulerLease {
                    private var leaseClosed = false
                    override val ownerId = factoryOwner
                    override val activationGeneration = factoryGeneration
                    override suspend fun listTasks() = emptyList<io.github.mangi.eta.data.model.ScheduledTask>()
                    override suspend fun saveTask(task: io.github.mangi.eta.data.model.ScheduledTask) = task
                    override suspend fun deleteTask(taskId: String) = false
                    override suspend fun triggerTask(taskId: String) = PluginTaskScheduler.TriggerResult.NOT_FOUND
                    override fun close() {
                        if (!leaseClosed) { leaseClosed = true; closed++; current = false }
                    }
                    override fun revokePersistentTasks() = close()
                }
            },
        )
        val owner = "scheduled.plugin"
        host.register(builtin(owner, capabilities = setOf(PluginCapability.SCHEDULER)), object : EtaPlugin {
            override fun enable(context: PluginContext) { context.scheduler }
        })

        assertEquals("CAPABILITY_DENIED", host.startAll().failed[owner])
        assertEquals(0, closed)
        host.grantCapabilities(owner, setOf(PluginCapability.SCHEDULER))
        host.enable(owner, manual = true)
        assertTrue(host.isCurrentSchedulerBinding(owner, host.activationGeneration(owner)!!))
        host.revokeCapabilities(owner, setOf(PluginCapability.SCHEDULER))
        assertEquals(1, closed)
        assertFalse(current)
        assertFalse(host.isEnabled(owner))
    }

    @Test
    fun `startAll enables default plugins and disables contributions on demand`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val recorder = Recorder()
        host.register(builtin("dep"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "dep-service")
            }
        })
        host.register(builtin("main", requires = setOf("dep")), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                recorder.enabled += 1
                context.contribute(point, "from-main")
            }

            override fun disable(context: PluginContext) {
                recorder.disabled += 1
            }
        })

        val report = host.startAll()

        assertEquals(listOf("dep", "main"), report.enabled)
        assertTrue(report.failed.isEmpty())
        assertEquals("dep-service", host.service(String::class.java))
        assertEquals(listOf("from-main"), host.extensions(point))
        assertEquals(1, recorder.enabled)

        host.disable("main")

        assertEquals(1, recorder.disabled)
        assertTrue(host.extensions(point).isEmpty())
        assertEquals("dep-service", host.service(String::class.java))
        assertFalse(store.isEnabled("main", true))
    }

    @Test
    fun `service access requires the services capability`() {
        val host = host()
        host.register(builtin("service.provider"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "provided")
            }
        })
        host.register(builtin("service.client", requires = setOf("service.provider"), capabilities = emptySet()), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.service(String::class.java)
            }
        })

        val report = host.startAll()

        assertEquals("CAPABILITY_NOT_DECLARED", report.failed["service.client"])
    }

    @Test
    fun `service registration requires an effective services grant`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
        )
        host.register(builtin("service.ungranted"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "must-not-register")
            }
        })

        val report = host.startAll()

        assertEquals("CAPABILITY_DENIED", report.failed["service.ungranted"])
        assertNull(host.service(String::class.java))
    }

    @Test
    fun `service lookup requires an effective services grant`() {
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = emptySet(),
            requireExplicitCapabilityGrants = true,
        )
        host.register(builtin("service.ungranted.client"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.service(String::class.java)
            }
        })

        val report = host.startAll()

        assertEquals("CAPABILITY_DENIED", report.failed["service.ungranted.client"])
    }

    @Test
    fun `services are visible only to the provider and declared dependents`() {
        val host = host()
        var unrelatedService: String? = "not-run"
        var dependentService: String? = null
        host.register(builtin("service.provider"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "provided")
            }
        })
        host.register(builtin("service.unrelated"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                unrelatedService = context.service(String::class.java)
            }
        })
        host.register(builtin("service.dependent", requires = setOf("service.provider")), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                dependentService = context.service(String::class.java)
            }
        })

        host.startAll()

        assertNull(unrelatedService)
        assertEquals("provided", dependentService)
    }

    @Test
    fun `stale plugin context cannot mutate services contributions or config after reenable`() {
        val store = MemoryPluginStateStore()
        val host = PluginHost(store, grantedCapabilities = setOf(PluginCapability.SERVICES))
        val owner = "stale.context.owner"
        var oldContext: PluginContext? = null
        host.register(builtin(owner), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                oldContext = context
                context.provide(String::class.java, "current")
                context.contribute(point, "current")
            }
        })
        host.startAll()
        val firstGeneration = host.activationGeneration(owner)
        host.disable(owner)
        val staleContext = oldContext!!
        host.enable(owner, manual = true)
        assertTrue(host.activationGeneration(owner) != firstGeneration)

        val staleWrites = listOf<() -> Unit>(
            { staleContext.provide(String::class.java, "stale") },
            { staleContext.contribute(point, "stale") },
            { staleContext.saveConfig(org.json.JSONObject().put("stale", true)) },
        )
        staleWrites.forEach { write ->
            val failure = runCatching(write).exceptionOrNull()
            assertEquals("PLUGIN_DISABLED", (failure as? PluginException)?.code)
        }
        assertEquals("current", host.service(String::class.java))
        assertEquals(listOf("current"), host.activeExtensions(point))
        assertNull(store.config(owner))
    }

    @Test
    fun `service bindings identify the active owner and generation and become stale on disable`() {
        val host = host()
        val owner = "service.binding.owner"
        host.register(builtin(owner), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "bound-service")
            }
        })
        host.startAll()

        val binding = host.serviceBinding(String::class.java)!!
        assertEquals(owner, binding.ownerId)
        assertTrue(binding.activationGeneration > 0L)
        assertEquals("bound-service", binding.instance)
        assertTrue(host.isCurrentServiceBinding(binding))

        host.disable(owner)

        assertFalse(host.isCurrentServiceBinding(binding))
        assertNull(host.serviceBinding(String::class.java))
    }

    @Test
    fun `service bindings become stale when the services capability is revoked`() {
        val owner = "service.binding.revoke"
        val store = MemoryPluginStateStore()
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.SERVICES),
            requireExplicitCapabilityGrants = true,
        )
        host.register(builtin(owner), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "bound-service")
            }
        })
        host.grantCapabilities(owner, setOf(PluginCapability.SERVICES))
        host.startAll()
        val binding = host.serviceBinding(String::class.java)!!

        host.revokeCapabilities(owner, setOf(PluginCapability.SERVICES))

        assertFalse(host.isCurrentServiceBinding(binding))
        assertNull(host.serviceBinding(String::class.java))
    }

    @Test
    fun `failed enable cleans partial contributions below crash threshold`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val point = ExtensionPoint<String>("partial.enable")
        host.register(builtin("partial.enable", maxCrashes = 3), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(point, "partial")
                error("enable failed after contribution")
            }
        })

        val report = host.startAll()

        assertEquals("IllegalStateException", report.failed["partial.enable"])
        assertTrue(host.extensions(point).isEmpty())
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
        assertTrue(store.activationGeneration("partial.enable") > 0L)
    }

    @Test
    fun `failed activation completion rolls back partial enable and allows retry`() {
        val owner = "activation.commit.failure"
        val state = MemoryPluginStateStore()
        val writeFailure = IllegalStateException("PLUGIN_STATE_WRITE_FAILED")
        val store = object : PluginStateStore by state {
            private var failNextCompletion = true

            override fun completeActivation(id: String) {
                state.completeActivation(id)
                if (failNextCompletion) {
                    failNextCompletion = false
                    throw writeFailure
                }
            }
        }
        val host = host(store)
        val capabilities = setOf(PluginCapability.SERVICES)
        val contexts = mutableListOf<PluginContext>()
        val closedGenerations = mutableListOf<Long>()
        host.register(builtin(owner, capabilities = capabilities, maxCrashes = 3), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                contexts += context
                val generation = context.activationGeneration
                context.provide(String::class.java, "service-$generation")
                context.contribute(point, "contribution-$generation")
                val resource = AutoCloseable { closedGenerations += generation }
                assertNotNull(host.registerOwnedResource(owner, generation, capabilities, resource))
            }
        })

        assertSame(writeFailure, runCatching { host.enable(owner) }.exceptionOrNull())

        val failedContext = contexts.single()
        val failedGeneration = failedContext.activationGeneration
        val revokedGeneration = state.activationGeneration(owner)
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
        assertNull(host.activationGeneration(owner))
        assertTrue(revokedGeneration > failedGeneration)
        assertFalse(state.activationResumable(owner))
        assertNull(host.service(String::class.java))
        assertTrue(host.extensions(point).isEmpty())
        assertEquals(listOf(failedGeneration), closedGenerations)

        val staleWrite = runCatching { failedContext.contribute(point, "stale") }.exceptionOrNull()
        assertEquals("PLUGIN_DISABLED", (staleWrite as? PluginException)?.code)
        var rejectedResourceClosed = false
        val staleResource = AutoCloseable { rejectedResourceClosed = true }
        // Unlike context writes, registration also accepts enablingGeneration without checking the current generation.
        assertNull(host.registerOwnedResource(owner, failedGeneration, capabilities, staleResource))
        assertTrue(rejectedResourceClosed)

        host.enable(owner)

        val recoveredGeneration = contexts.last().activationGeneration
        assertEquals(2, contexts.size)
        assertTrue(recoveredGeneration > revokedGeneration)
        assertEquals(recoveredGeneration, host.activationGeneration(owner))
        assertTrue(state.activationResumable(owner))
        assertEquals("service-$recoveredGeneration", host.service(String::class.java))
        assertEquals(listOf("contribution-$recoveredGeneration"), host.extensions(point))
        assertEquals(listOf(failedGeneration), closedGenerations)
    }

    @Test
    fun `single crash disables plugin, removes partial services and records last crash`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        host.register(builtin("boom"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "half-registered")
                error("enable exploded")
            }
        })

        val report = host.startAll()

        assertEquals(mapOf("boom" to "IllegalStateException"), report.failed)
        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertNull(host.service(String::class.java))
        assertFalse(store.isEnabled("boom", true))
        assertNotNull(host.lastCrash())
        assertTrue(host.lastCrash()!!.contains("boom"))
    }

    @Test
    fun `crash below threshold keeps plugin enabled until limit`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        val calls = Recorder()
        host.register(builtin("flaky", maxCrashes = 2), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                calls.enabled += 1
                if (calls.enabled <= 2) error("flaky $calls.enabled")
            }
        })

        repeat(2) { assertNull(runCatching { host.startAll() }.exceptionOrNull()) }

        val status = host.status().single()
        assertEquals(PluginHost.PluginState.CRASHED, status.state)
        assertEquals(2, status.crashCount)
    }

    @Test
    fun `crash threshold persists across host recreation`() {
        val store = MemoryPluginStateStore()
        val first = host(store)
        first.register(builtin("persistent.crash", maxCrashes = 2), object : EtaPlugin {
            override fun enable(context: PluginContext) = error("first process crash")
        })
        first.startAll()
        assertEquals(1, store.crashCount("persistent.crash"))
        assertEquals(1, first.status().single().crashCount)

        val second = host(store)
        second.register(builtin("persistent.crash", maxCrashes = 2), object : EtaPlugin {
            override fun enable(context: PluginContext) = error("second process crash")
        })
        assertEquals(1, second.status().single().crashCount)
        second.startAll()

        assertEquals(PluginHost.PluginState.CRASHED, second.status().single().state)
        assertEquals(2, store.crashCount("persistent.crash"))
    }

    @Test
    fun `crashed plugin stays disabled on next boot until user enables manually`() {
        val store = MemoryPluginStateStore()
        val first = host(store)
        first.register(builtin("boom"), object : EtaPlugin {
            override fun enable(context: PluginContext) = error("boom")
        })
        first.startAll()
        assertFalse(store.isEnabled("boom", true))

        val second = host(store)
        val recorder = Recorder()
        second.register(builtin("boom"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                recorder.enabled += 1
            }
        })
        val report = second.startAll()
        assertTrue(report.enabled.isEmpty())
        assertEquals("DISABLED", report.skipped["boom"])
        assertEquals(0, recorder.enabled)

        second.enable("boom", manual = true)
        assertEquals(1, recorder.enabled)
        assertEquals(0, store.crashCount("boom"))
    }

    @Test
    fun `safe mode loads no plugins and reports every id`() {
        val store = MemoryPluginStateStore().apply { setSafeMode(true) }
        val host = host(store)
        val recorder = Recorder()
        host.register(builtin("core", essential = true), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                recorder.enabled += 1
            }
        })

        val report = host.startAll()

        assertTrue(report.safeMode)
        assertTrue(report.enabled.isEmpty())
        assertEquals("SAFE_MODE", report.skipped["core"])
        assertEquals(0, recorder.enabled)
        assertTrue(host.safeModeActive)
    }

    @Test
    fun `manual enable is refused while safe mode is on`() {
        val store = MemoryPluginStateStore().apply { setSafeMode(true) }
        val host = host(store)
        host.register(builtin("core"), object : EtaPlugin {})
        host.startAll()

        val failure = runCatching { host.enable("core", manual = true) }.exceptionOrNull()

        assertTrue(failure is PluginException)
        assertEquals("SAFE_MODE", (failure as PluginException).code)
        assertEquals(PluginHost.PluginState.REGISTERED, host.status().single().state)
    }

    @Test
    fun `three crashes in one session switch next boot to safe mode`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        repeat(3) { index ->
            host.register(builtin("boom$index"), object : EtaPlugin {
                override fun enable(context: PluginContext) = error("boom$index")
            })
        }

        host.startAll()

        assertTrue(store.safeMode())
        assertTrue(host.safeModeActive)
    }

    @Test
    fun `third session crash immediately tears down remaining enabled plugins`() {
        val store = MemoryPluginStateStore()
        val host = host(store)
        host.register(builtin("survivor"), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.provide(String::class.java, "active")
            }
        })
        repeat(3) { index ->
            host.register(builtin("safe.mode.crash$index"), object : EtaPlugin {
                override fun enable(context: PluginContext) = error("crash$index")
            })
        }

        val report = host.startAll()

        assertTrue(store.safeMode())
        assertTrue(host.safeModeActive)
        assertTrue(report.safeMode)
        assertTrue(report.enabled.isEmpty())
        assertEquals(PluginHost.PluginState.DISABLED, host.status().first { it.id == "survivor" }.state)
        assertNull(host.serviceBinding(String::class.java))
    }

    @Test
    fun `runtime without loader is refused explicitly`() {
        val host = host()
        host.register(
            PluginManifest(
                id = "js.plugin",
                name = "js",
                version = "1.0.0",
                runtime = PluginRuntime.V8,
                defaultEnabled = true,
            ),
            object : EtaPlugin {},
        )

        val report = host.startAll()

        assertEquals("RUNTIME_UNAVAILABLE", report.failed["js.plugin"])
        assertEquals(PluginHost.PluginState.UNAVAILABLE, host.status().single().state)
    }

    @Test
    fun `missing dependency and denied capability fail before enable runs`() {
        val host = host(granted = setOf(PluginCapability.NETWORK))
        val recorder = Recorder()
        host.register(builtin("orphan", requires = setOf("absent")), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                recorder.enabled += 1
            }
        })
        host.register(builtin("greedy", capabilities = setOf(PluginCapability.TERMINAL)), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                recorder.enabled += 1
            }
        })

        val report = host.startAll()

        assertEquals("DEPENDENCY_MISSING", report.failed["orphan"])
        assertEquals("CAPABILITY_DENIED", report.failed["greedy"])
        assertEquals(0, recorder.enabled)
    }

    @Test
    fun `manifest rejects unknown runtime id and capability`() {
        assertTrue(
            runCatching {
                PluginManifest.fromJson(org.json.JSONObject("""{"id":"x.plugin","version":"1","runtime":"MAGIC"}"""))
            }.isFailure,
        )
        assertTrue(
            runCatching {
                PluginManifest.fromJson(org.json.JSONObject("""{"id":"Bad Id","version":"1","runtime":"BUILTIN"}"""))
            }.isFailure,
        )
        assertTrue(
            runCatching {
                PluginManifest.fromJson(
                    org.json.JSONObject("""{"id":"x.plugin","version":"1","runtime":"BUILTIN","capabilities":["root"]}"""),
                )
            }.isFailure,
        )
    }

    @Test
    fun `manifest roundtrip keeps declared fields`() {
        val manifest = PluginManifest(
            id = "repo.plugin",
            name = "Repo Plugin",
            version = "0.2.0",
            runtime = PluginRuntime.PROCESS,
            entry = "bin/plugin.exe",
            capabilities = setOf(PluginCapability.NETWORK, PluginCapability.MCP),
            requires = setOf("core.reflection"),
            maxCrashes = 2,
        )

        val parsed = PluginManifest.fromJson(manifest.toJson())

        assertEquals(manifest, parsed)
    }

    @Test
    fun `MCP environment options expose only active authorized process hosts`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android native",
            aliases = setOf("native"),
            shellPayload = { "payload" },
            mcpProcessStarter = { ExecutionProcessStarter { _, _ -> error("not started") } },
            mcpDefaultForCommands = true,
            mcpPreferredExecutables = setOf("sh"),
        )
        host.register(
            builtin(
                "environment.android",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.MCP),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )
        assertTrue(host.mcpExecutionEnvironmentOptions().isEmpty())
        host.startAll()

        val option = host.mcpExecutionEnvironmentOptions().single()
        assertEquals("android", option.id)
        assertEquals(setOf("native"), option.aliases)
        assertTrue(option.defaultForCommands)
        assertEquals(setOf("sh"), option.preferredExecutables)

        host.disable("environment.android")

        assertTrue(host.mcpExecutionEnvironmentOptions().isEmpty())
    }

    @Test
    fun `terminal profiles are visible only while their terminal provider is active`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "linux",
            label = "Linux",
            aliases = setOf("alpine", "debian"),
            shellPayload = { "payload" },
            terminalProfiles = listOf(
                TerminalProfileContribution(
                    id = "alpine",
                    label = "Alpine",
                    executionEnvironmentId = "linux",
                    kind = TerminalProfileKind.LINUX_ROOTFS,
                    rootfsKey = "alpine",
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
                ),
                TerminalProfileContribution(
                    id = "debian",
                    label = "Debian",
                    executionEnvironmentId = "linux",
                    kind = TerminalProfileKind.LINUX_ROOTFS,
                    rootfsKey = "debian",
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
                ),
            ),
        )
        host.register(
            builtin(
                "environment.linux",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )

        assertTrue(host.terminalProfiles().isEmpty())
        assertTrue(host.runtimeProfileBindings().isEmpty())
        host.startAll()
        assertEquals(listOf("alpine", "debian"), host.terminalProfiles().map { it.id })
        assertEquals(listOf("alpine", "debian"), host.runtimeProfileBindings("environment.linux").map { it.profile.id })
        assertTrue(host.runtimeProfileBindings("other.plugin").isEmpty())

        host.disable("environment.linux")

        assertTrue(host.terminalProfiles().isEmpty())
        assertTrue(host.runtimeProfileBindings().isEmpty())
    }

    @Test
    fun `duplicate terminal profile ids reject the later provider`() {
        val host = host()
        fun plugin(environmentId: String) = object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.EXECUTION_ENVIRONMENTS,
                    ExecutionEnvironmentContribution(
                        id = environmentId,
                        label = environmentId,
                        shellPayload = { "payload" },
                        terminalProfiles = listOf(
                            TerminalProfileContribution(
                                id = "shared-profile",
                                label = environmentId,
                                executionEnvironmentId = environmentId,
                                kind = TerminalProfileKind.ANDROID_NATIVE,
                                workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
                            ),
                        ),
                    ),
                )
            }
        }
        val capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)
        host.register(builtin("environment.one", capabilities = capabilities), plugin("environment.one"))
        host.register(builtin("environment.two", capabilities = capabilities), plugin("environment.two"))

        val report = host.startAll()

        assertEquals(listOf("environment.one"), report.enabled)
        assertEquals("TERMINAL_PROFILE_DUPLICATE", report.failed["environment.two"])
        assertEquals(listOf("shared-profile"), host.terminalProfiles().map { it.id })
    }

    @Test
    fun `expected MCP process start failure does not count as plugin crash`() {
        val host = host()
        host.register(
            builtin(
                "environment.unavailable",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.MCP),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = "unavailable",
                            label = "Unavailable",
                            shellPayload = { "payload" },
                            mcpProcessStarter = {
                                ExecutionProcessStarter { _, _ ->
                                    throw ExecutionProcessStartException("Linux rootfs not installed")
                                }
                            },
                        ),
                    )
                }
            },
        )
        host.startAll()

        val failure = runCatching {
            host.executionProcessStarter("unavailable").start(emptyList(), emptyMap())
        }.exceptionOrNull()

        assertEquals("EXECUTION_PROCESS_START_FAILED", (failure as PluginException).code)
        assertEquals(PluginHost.PluginState.ENABLED, host.status().single().state)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `asynchronous MCP child failures are attributed once to their activation generation`() {
        val host = host()
        val owner = "environment.async-failure"
        val child = object : ExecutionManagedProcess {
            override val stdin = java.io.ByteArrayOutputStream()
            override val stdout = java.io.ByteArrayInputStream(byteArrayOf())
            override fun stderrTail(): String = throw IllegalStateException("stderr failed")
            override fun isAlive(): Boolean = throw IllegalStateException("liveness failed")
            override fun waitForExit(timeoutMs: Long): Int? = throw IllegalStateException("wait failed")
            override fun close() = Unit
        }
        host.register(
            builtin(
                owner,
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.MCP),
                maxCrashes = 5,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = "async-failure",
                            label = "Async failure",
                            shellPayload = { "payload" },
                            mcpProcessStarter = { ExecutionProcessStarter { _, _ -> child } },
                        ),
                    )
                }
            },
        )
        host.startAll()
        val oldGeneration = requireNotNull(host.activationGeneration(owner))
        val process = host.executionProcessStarter("async-failure").start(emptyList(), emptyMap())
        assertTrue(runCatching { process.waitForExit(10) }.isFailure)
        assertTrue(runCatching { process.isAlive() }.isFailure)
        assertTrue(runCatching { process.stderrTail() }.isFailure)
        assertEquals(1, host.status().single().crashCount)

        host.disable(owner)
        host.enable(owner, manual = true)
        assertTrue(runCatching { process.waitForExit(10) }.isFailure)
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun `MCP child returned after environment disable is immediately closed`() {
        val host = host()
        val startupEntered = CountDownLatch(1)
        val finishStartup = CountDownLatch(1)
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        val child = object : ExecutionManagedProcess {
            override val stdin = java.io.ByteArrayOutputStream()
            override val stdout = java.io.ByteArrayInputStream(byteArrayOf())
            override fun stderrTail(): String = ""
            override fun isAlive(): Boolean = closeCount.get() == 0
            override fun waitForExit(timeoutMs: Long): Int? = null
            override fun close() { closeCount.incrementAndGet() }
        }
        host.register(
            builtin(
                "environment.racing",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.MCP),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = "racing",
                            label = "Racing",
                            shellPayload = { "payload" },
                            mcpProcessStarter = {
                                ExecutionProcessStarter { _, _ ->
                                    startupEntered.countDown()
                                    check(finishStartup.await(5, TimeUnit.SECONDS))
                                    child
                                }
                            },
                        ),
                    )
                }
            },
        )
        host.startAll()
        val starter = host.executionProcessStarter("racing")
        val result = AtomicReference<Throwable?>()
        val thread = Thread {
            runCatching { starter.start(emptyList(), emptyMap()) }.exceptionOrNull()?.let(result::set)
        }
        thread.start()
        assertTrue(startupEntered.await(5, TimeUnit.SECONDS))

        host.disable("environment.racing")
        finishStartup.countDown()
        thread.join(5_000)

        assertFalse(thread.isAlive)
        assertEquals(1, closeCount.get())
        assertTrue(result.get() is PluginException)
    }

    @Test
    fun `kernel falls back to built-in policies without any plugin host`() {
        assertSame(
            io.github.mangi.eta.plugin.policy.DefaultReflectionPolicy,
            EtaKernel.reflectionPolicy,
        )
        assertEquals(AgentReflectionGuard.MAX_INJECTIONS, EtaKernel.reflectionPolicy.maxInjections)
        assertEquals(AgentReflectionGuard.FAILURE_STREAK_THRESHOLD, EtaKernel.reflectionPolicy.failureStreakThreshold)
        assertEquals(12_000, EtaKernel.compactionPolicy.maxSummaryChars)
        assertEquals(40, EtaKernel.compactionPolicy.toolLedgerMaxEntries)
        assertEquals(600, EtaKernel.compactionPolicy.compactLedgerBudgetChars)
        assertSame(
            io.github.mangi.eta.plugin.policy.DefaultPromptPolicy,
            EtaKernel.promptPolicy,
        )
        assertNull(EtaKernel.promptPolicy.overrideCoreBody(roleplay = false))
        assertNull(EtaKernel.promptPolicy.overrideCoreBody(roleplay = true))
    }

    @Test
    fun `explicit grants persist without persisting trusted built in grants`() {
        val store = MemoryPluginStateStore()
        val manifest = builtin("user.network", capabilities = setOf(PluginCapability.NETWORK))
        val firstHost = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
        )
        firstHost.register(manifest, object : EtaPlugin {})
        firstHost.grantCapabilities(manifest.id, setOf(PluginCapability.NETWORK))

        assertEquals(setOf(PluginCapability.NETWORK), store.grantedCapabilities(manifest.id))

        val secondHost = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
        )
        secondHost.register(manifest, object : EtaPlugin {})
        assertEquals(listOf(manifest.id), secondHost.startAll().enabled)

        val trustedStore = MemoryPluginStateStore()
        val trustedId = "core.environment"
        val trustedHost = PluginHost(
            store = trustedStore,
            grantedCapabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT),
            builtInCapabilityGrants = mapOf(trustedId to setOf(PluginCapability.EXECUTION_ENVIRONMENT)),
            requireExplicitCapabilityGrants = true,
        )
        trustedHost.register(
            builtin(trustedId, capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT)),
            object : EtaPlugin {},
        )

        assertEquals(listOf(trustedId), trustedHost.startAll().enabled)
        assertTrue(trustedStore.grantedCapabilities(trustedId).isEmpty())
    }

    @Test
    fun `revoking an explicit capability disables plugin and removes its contributions`() {
        val store = MemoryPluginStateStore()
        val gatedPoint = ExtensionPoint<String>("test.network", setOf(PluginCapability.NETWORK))
        val host = PluginHost(
            store = store,
            grantedCapabilities = setOf(PluginCapability.NETWORK),
            requireExplicitCapabilityGrants = true,
        )
        val manifest = builtin("network.plugin", capabilities = setOf(PluginCapability.NETWORK))
        host.register(manifest, object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(gatedPoint, "active")
            }
        })
        host.grantCapabilities(manifest.id, setOf(PluginCapability.NETWORK))
        host.startAll()

        host.revokeCapabilities(manifest.id, setOf(PluginCapability.NETWORK))

        assertFalse(host.isEnabled(manifest.id))
        assertTrue(host.extensions(gatedPoint).isEmpty())
        assertTrue(store.grantedCapabilities(manifest.id).isEmpty())
    }

    @Test
    fun `execution environment aliases resolve and disable removes provider`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "linux",
            label = "Linux",
            aliases = setOf("alpine", "debian"),
            shellPayload = { "payload:${it.environmentId}" },
        )
        host.register(
            builtin(
                "environment.linux",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )
        assertEquals(listOf("environment.linux"), host.startAll().enabled)

        assertEquals("environment.linux", host.executionEnvironment("alpine")?.first)
        assertEquals("payload:alpine", host.executionShellPayload("alpine", ExecutionShellRequest(
            environmentId = "alpine",
            identity = "user",
            command = null,
            rootfsPath = null,
            sharedMounts = emptyList(),
            interactivePty = false,
            termType = "dumb",
        )))

        host.disable("environment.linux")
        assertNull(host.executionEnvironment("linux"))
        val failure = runCatching {
            host.executionShellPayload("linux", ExecutionShellRequest(
                environmentId = "linux",
                identity = "user",
                command = null,
                rootfsPath = null,
                sharedMounts = emptyList(),
                interactivePty = false,
                termType = "dumb",
            ))
        }.exceptionOrNull()
        assertEquals("EXECUTION_ENVIRONMENT_UNAVAILABLE", (failure as PluginException).code)
    }

    @Test
    fun `terminal profile activation generation survives host restart and advances after revocation`() {
        val store = MemoryPluginStateStore()
        val profile = TerminalProfileContribution(
            id = "generation-native",
            label = "Generation native",
            executionEnvironmentId = "android",
            kind = TerminalProfileKind.ANDROID_NATIVE,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
        )
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android profile provider",
            shellPayload = { "profile:${it.environmentId}" },
            terminalProfiles = listOf(profile),
        )
        fun newHost() = host(store).apply {
            register(
                builtin("environment.generation", capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)),
                object : EtaPlugin {
                    override fun enable(context: PluginContext) {
                        context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                    }
                },
            )
        }

        val firstHost = newHost()
        firstHost.startAll()
        val firstProfileGeneration = firstHost.terminalProfileBindings("generation-native")!!.profileGeneration
        firstHost.stopAll()
        assertTrue(store.activationResumable("environment.generation"))

        val restartedHost = newHost()
        restartedHost.startAll()
        assertEquals(firstProfileGeneration, restartedHost.terminalProfileBindings("generation-native")!!.profileGeneration)
        restartedHost.disable("environment.generation")
        restartedHost.enable("environment.generation", manual = true)
        val renewedProfileGeneration = restartedHost.terminalProfileBindings("generation-native")!!.profileGeneration
        assertTrue(renewedProfileGeneration > firstProfileGeneration)
        restartedHost.setSafeMode(true)
        assertFalse(store.activationResumable("environment.generation"))
        val revokedProfileGeneration = store.profileGeneration("environment.generation")
        assertTrue(revokedProfileGeneration > renewedProfileGeneration)

        store.setSafeMode(true)
        val safeModeRestart = newHost()
        val report = safeModeRestart.startAll()
        assertTrue(report.safeMode)
        assertFalse(store.activationResumable("environment.generation"))
        assertEquals(revokedProfileGeneration, store.profileGeneration("environment.generation"))
    }

    @Test
    fun `terminal profile payload uses its provider and rejects a disabled profile`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android profile provider",
            shellPayload = { "profile:${it.environmentId}:${it.command}" },
            terminalProfiles = listOf(
                TerminalProfileContribution(
                    id = "custom-native",
                    label = "Custom native shell",
                    executionEnvironmentId = "android",
                    kind = TerminalProfileKind.ANDROID_NATIVE,
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
                ),
            ),
        )
        host.register(
            builtin("environment.profile", capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )
        host.startAll()
        val binding = host.terminalProfileBindings("custom-native")!!
        assertEquals(1L, binding.profileGeneration)
        val request = ExecutionShellRequest(
            environmentId = "android",
            identity = "user",
            command = "printf profile",
            rootfsPath = null,
            sharedMounts = emptyList(),
            interactivePty = false,
            termType = "dumb",
        )
        val payload = host.withTerminalProfilePayload("custom-native", request) { it }
        assertEquals("profile:android:printf profile", payload)

        val revoked = CountDownLatch(1)
        val revokeCount = java.util.concurrent.atomic.AtomicInteger()
        val processLease = host.registerTerminalProfileProcess(binding) {
            revokeCount.incrementAndGet()
            revoked.countDown()
        }
        assertNotNull(processLease)
        host.disable("environment.profile")
        assertTrue("profile-bound processes must be revoked on disable", revoked.await(5, TimeUnit.SECONDS))
        assertEquals(1, revokeCount.get())
        val failure = runCatching { host.withTerminalProfilePayload("custom-native", request) { it } }.exceptionOrNull()
        assertEquals("TERMINAL_PROFILE_UNAVAILABLE", (failure as PluginException).code)
        host.enable("environment.profile", manual = true)
        val reenabledBinding = host.terminalProfileBindings("custom-native")!!
        assertTrue(reenabledBinding.profileGeneration > binding.profileGeneration)
        val staleBindingFailure = runCatching {
            host.withTerminalProfilePayload(binding, request) { "must-not-launch" }
        }.exceptionOrNull()
        assertEquals("TERMINAL_PROFILE_UNAVAILABLE", (staleBindingFailure as PluginException).code)
    }

    @Test
    fun `host stop revokes interactive leases but preserves durable profile leases until disable`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android profile provider",
            shellPayload = { "sh" },
            terminalProfiles = listOf(
                TerminalProfileContribution(
                    id = "durable-native",
                    label = "Durable native shell",
                    executionEnvironmentId = "android",
                    kind = TerminalProfileKind.ANDROID_NATIVE,
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
                ),
            ),
        )
        host.register(
            builtin("environment.durable", capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )
        host.startAll()
        val binding = host.terminalProfileBindings("durable-native")!!
        val interactiveRevoked = CountDownLatch(1)
        val durableRevoked = CountDownLatch(1)
        assertNotNull(host.registerTerminalProfileProcess(binding, surviveHostStop = false) { interactiveRevoked.countDown() })
        assertNotNull(host.registerTerminalProfileProcess(binding, surviveHostStop = true) { durableRevoked.countDown() })

        host.stopAll()
        assertTrue(interactiveRevoked.await(5, TimeUnit.SECONDS))
        assertEquals("normal host stop must leave durable tasks alive", 1L, durableRevoked.count)

        host.startAll()
        host.disable("environment.durable")
        assertTrue("explicit disable must revoke durable tasks", durableRevoked.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `keyed terminal profile leases remain active until every supervisor releases them`() {
        val host = host()
        val contribution = ExecutionEnvironmentContribution(
            id = "android",
            label = "Android profile provider",
            shellPayload = { "sh" },
            terminalProfiles = listOf(
                TerminalProfileContribution(
                    id = "shared-native",
                    label = "Shared native shell",
                    executionEnvironmentId = "android",
                    kind = TerminalProfileKind.ANDROID_NATIVE,
                    workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.ANDROID_IDENTITY_WORKSPACE,
                ),
            ),
        )
        host.register(
            builtin("environment.shared", capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL)),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            },
        )
        host.startAll()
        val binding = host.terminalProfileBindings("shared-native")!!
        val revoked = CountDownLatch(1)
        val count = java.util.concurrent.atomic.AtomicInteger()
        val first = host.registerTerminalProfileProcess(binding, surviveHostStop = true, processKey = "daemon:shared") {
            count.incrementAndGet()
            revoked.countDown()
        }
        val second = host.registerTerminalProfileProcess(binding, surviveHostStop = true, processKey = "daemon:shared") {
            count.incrementAndGet()
        }
        assertNotNull(first)
        assertNotNull(second)

        first!!.close()
        host.disable("environment.shared")
        assertTrue("remaining owner must be revoked on disable", revoked.await(5, TimeUnit.SECONDS))
        second!!.close()
        assertEquals(1, count.get())
    }

    @Test
    fun `custom Linux profiles use owner scoped backend paths and payload binding`() {
        val filesDir = temporaryFolder.newFolder("plugin-rootfs")
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            pluginFilesDir = filesDir,
        )
        val capabilities = setOf(
            PluginCapability.EXECUTION_ENVIRONMENT,
            PluginCapability.TERMINAL,
            PluginCapability.STORAGE,
        )
        val contexts = mutableMapOf<String, PluginContext>()
        val requests = mutableMapOf<String, ExecutionShellRequest>()

        fun profile(id: String, environmentId: String, backend: TerminalRootfsBackend) =
            TerminalProfileContribution(
                id = id,
                label = id,
                executionEnvironmentId = environmentId,
                kind = TerminalProfileKind.LINUX_ROOTFS,
                rootfsKey = id,
                rootfsBackend = backend,
                workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
            )

        fun register(ownerId: String, environmentId: String, profiles: List<TerminalProfileContribution>) {
            host.register(builtin(ownerId, capabilities = capabilities), object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    contexts[ownerId] = context
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = environmentId,
                            label = environmentId,
                            shellPayload = { request ->
                                requests[ownerId] = request
                                "${request.terminalProfileId}:${request.rootfsPath}"
                            },
                            terminalProfiles = profiles,
                        ),
                    )
                }
            })
        }

        val chroot = profile("custom-chroot", "environment.rootfs", TerminalRootfsBackend.CHROOT)
        val proot = profile("custom-proot", "environment.rootfs", TerminalRootfsBackend.PROOT)
        val otherOwnerProot = profile("other-proot", "environment.other-rootfs", TerminalRootfsBackend.PROOT)
        register("plugin.rootfs.owner", "environment.rootfs", listOf(chroot, proot))
        register("plugin.other.owner", "environment.other-rootfs", listOf(otherOwnerProot))

        val report = host.startAll()
        assertEquals(emptyMap<String, String>(), report.failed)

        val firstContext = contexts.getValue("plugin.rootfs.owner")
        val storageContext = object : ContextWrapper(null) {
            override fun getFilesDir() = filesDir
        }
        val chrootRootfs = firstContext.terminalRootfsDirectory(chroot.id)
        val prootRootfs = firstContext.terminalRootfsDirectory(proot.id)
        val chrootPath = chrootRootfs.canonicalPath.replace('\\', '/')
        val prootPath = prootRootfs.canonicalPath.replace('\\', '/')
        val chrootBinding = host.terminalProfileBindings().single { it.profile.id == chroot.id }
        val prootBinding = host.terminalProfileBindings().single { it.profile.id == proot.id }
        assertFalse(LinuxEnvironmentPaths.rootfsReady(storageContext, chrootBinding))
        assertFalse(LinuxEnvironmentPaths.rootfsReady(storageContext, prootBinding))
        prootRootfs.mkdirs()
        File(prootRootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("ready")
        assertFalse(LinuxEnvironmentPaths.rootfsReady(storageContext, chrootBinding))
        assertTrue(LinuxEnvironmentPaths.rootfsReady(storageContext, prootBinding))
        val otherOwnerPath = contexts.getValue("plugin.other.owner")
            .terminalRootfsDirectory(otherOwnerProot.id).canonicalPath.replace('\\', '/')
        assertTrue(chrootPath.endsWith("terminal-user/chroot/plugins/plugin.rootfs.owner/${chroot.id}/rootfs"))
        assertTrue(prootPath.endsWith("terminal-user/proot/plugins/plugin.rootfs.owner/${proot.id}/rootfs"))
        assertTrue(otherOwnerPath.endsWith("terminal-user/proot/plugins/plugin.other.owner/${otherOwnerProot.id}/rootfs"))
        assertTrue(prootPath != otherOwnerPath)
        assertEquals(LinuxExecutionBackend.CHROOT, LinuxEnvironmentPaths.backendOf(chrootPath))
        assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentPaths.backendOf(prootPath))
        assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentPaths.backendOf(otherOwnerPath))
        val resolvedChroot = ResolvedTerminalProfile(chrootBinding, TerminalEnvironment.CUSTOM_LINUX)
        val resolvedProot = ResolvedTerminalProfile(prootBinding, TerminalEnvironment.CUSTOM_LINUX)
        assertTrue(resolvedChroot.matchesRootfsBackend(chrootPath))
        assertFalse(resolvedChroot.matchesRootfsBackend(prootPath))
        assertTrue(resolvedProot.matchesRootfsBackend(prootPath))
        assertFalse(resolvedProot.matchesRootfsBackend(chrootPath))
        val prootTask = DetachedTask(
            id = "dm_custom01",
            pid = 1234,
            token = "token",
            command = "id",
            cwd = "/workspace",
            identity = ExecutionIdentity.USER,
            environment = TerminalEnvironment.CUSTOM_LINUX,
            logPath = "/workspace/daemon/dm_custom01.log",
            startedAt = 0,
            backend = LinuxExecutionBackend.PROOT,
            terminalProfileId = proot.id,
            terminalProfileOwnerId = prootBinding.ownerId,
            terminalProfileGeneration = prootBinding.profileGeneration,
        )
        assertTrue(prootTask.matchesTerminalProfile(resolvedProot))
        assertFalse(prootTask.copy(terminalProfileGeneration = prootTask.terminalProfileGeneration!! - 1L)
            .matchesTerminalProfile(resolvedProot))
        assertFalse(prootTask.copy(backend = LinuxExecutionBackend.CHROOT).matchesTerminalProfile(resolvedProot))
        val chrootTask = prootTask.copy(
            identity = ExecutionIdentity.ROOT,
            terminalProfileId = chroot.id,
            backend = LinuxExecutionBackend.CHROOT,
        )
        assertTrue(chrootTask.matchesTerminalProfile(resolvedChroot))
        assertFalse(chrootTask.copy(backend = LinuxExecutionBackend.PROOT).matchesTerminalProfile(resolvedChroot))
        assertEquals(
            "TERMINAL_PROFILE_UNAVAILABLE",
            (runCatching { contexts.getValue("plugin.other.owner").terminalRootfsDirectory(proot.id) }
                .exceptionOrNull() as PluginException).code,
        )

        val request = ExecutionShellRequest(
            environmentId = proot.executionEnvironmentId,
            identity = "user",
            command = "id",
            rootfsPath = prootPath,
            sharedMounts = emptyList(),
            interactivePty = false,
            termType = "dumb",
        )
        val payload = host.withTerminalProfilePayload(proot.id, request) { it }

        assertEquals("${proot.id}:$prootPath", payload)
        assertEquals(proot.id, requests.getValue("plugin.rootfs.owner").terminalProfileId)
        assertEquals(prootPath, requests.getValue("plugin.rootfs.owner").rootfsPath)

        val activeProfileResult = host.withActiveTerminalProfile(
            ownerId = prootBinding.ownerId,
            profileId = prootBinding.profile.id,
        ) { "active" }
        assertEquals("active", activeProfileResult)
        host.disable("plugin.rootfs.owner")
        assertNull(
            host.withActiveTerminalProfile(
                ownerId = prootBinding.ownerId,
                profileId = prootBinding.profile.id,
            ) { "must not run" },
        )
        assertEquals(
            "TERMINAL_PROFILE_UNAVAILABLE",
            (runCatching { host.withTerminalProfilePayload(proot.id, request) { it } }.exceptionOrNull() as PluginException).code,
        )
        assertEquals(
            "PLUGIN_DISABLED",
            (runCatching { firstContext.terminalRootfsDirectory(proot.id) }.exceptionOrNull() as PluginException).code,
        )
        assertTrue(contexts.getValue("plugin.other.owner").terminalRootfsDirectory(otherOwnerProot.id).isAbsolute)
    }

    @Test
    fun `active profile action is serialized with plugin disable`() {
        val ownerId = "plugin.concurrent.rootfs"
        val profile = TerminalProfileContribution(
            id = "concurrent-rootfs",
            label = "Concurrent rootfs",
            executionEnvironmentId = "environment.concurrent.rootfs",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "concurrent-rootfs",
            rootfsBackend = TerminalRootfsBackend.PROOT,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        val host = host()
        host.register(
            builtin(
                ownerId,
                capabilities = setOf(
                    PluginCapability.EXECUTION_ENVIRONMENT,
                    PluginCapability.TERMINAL,
                    PluginCapability.STORAGE,
                ),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = profile.executionEnvironmentId,
                            label = profile.label,
                            shellPayload = { "" },
                            terminalProfiles = listOf(profile),
                        ),
                    )
                }
            },
        )
        host.startAll()
        val actionEntered = CountDownLatch(1)
        val releaseAction = CountDownLatch(1)
        val disableStarted = CountDownLatch(1)
        val disableFinished = CountDownLatch(1)
        val actionResult = AtomicReference<String?>()
        val failure = AtomicReference<Throwable?>()
        val actionThread = Thread {
            try {
                actionResult.set(host.withActiveTerminalProfile(ownerId, profile.id) {
                    actionEntered.countDown()
                    check(releaseAction.await(5, TimeUnit.SECONDS))
                    "activated"
                })
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        val disableThread = Thread {
            disableStarted.countDown()
            host.disable(ownerId)
            disableFinished.countDown()
        }

        actionThread.start()
        assertTrue(actionEntered.await(5, TimeUnit.SECONDS))
        disableThread.start()
        assertTrue(disableStarted.await(5, TimeUnit.SECONDS))
        assertFalse(disableFinished.await(100, TimeUnit.MILLISECONDS))
        releaseAction.countDown()
        actionThread.join(5_000)
        disableThread.join(5_000)

        assertFalse(actionThread.isAlive)
        assertFalse(disableThread.isAlive)
        assertNull(failure.get())
        assertEquals("activated", actionResult.get())
        assertNull(host.withActiveTerminalProfile(ownerId, profile.id) { "must not run" })
    }

    @Test
    fun `plugin rootfs paths reject owner and profile traversal`() {
        val filesDir = temporaryFolder.newFolder("rootfs-path-boundary")

        assertTrue(
            runCatching {
                PluginStoragePaths.terminalRootfs(
                    filesDir,
                    ownerId = "../../../../outside",
                    rootfsKey = "valid-profile",
                    backend = TerminalRootfsBackend.PROOT,
                )
            }.isFailure,
        )
        assertTrue(
            runCatching {
                PluginStoragePaths.terminalRootfs(
                    filesDir,
                    ownerId = "valid.owner",
                    rootfsKey = "../../../../outside",
                    backend = TerminalRootfsBackend.CHROOT,
                )
            }.isFailure,
        )
    }

    @Test
    fun `custom Linux profiles require storage declaration and grant`() {
        val profile = TerminalProfileContribution(
            id = "custom-proot",
            label = "Custom PRoot",
            executionEnvironmentId = "environment.custom",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "custom-proot",
            rootfsBackend = TerminalRootfsBackend.PROOT,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        val contribution = ExecutionEnvironmentContribution(
            id = profile.executionEnvironmentId,
            label = "Custom Linux",
            shellPayload = { "payload" },
            terminalProfiles = listOf(profile),
        )
        fun register(host: PluginHost, id: String, capabilities: Set<String>) {
            host.register(builtin(id, capabilities = capabilities), object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(ExtensionPoints.EXECUTION_ENVIRONMENTS, contribution)
                }
            })
        }

        val undeclaredHost = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            pluginFilesDir = temporaryFolder.root,
        )
        register(
            undeclaredHost,
            "plugin.rootfs.undeclared",
            setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
        )
        assertEquals(
            "CAPABILITY_NOT_DECLARED",
            undeclaredHost.startAll().failed["plugin.rootfs.undeclared"],
        )

        val deniedHost = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL),
            pluginFilesDir = temporaryFolder.root,
        )
        register(
            deniedHost,
            "plugin.rootfs.denied",
            setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.TERMINAL, PluginCapability.STORAGE),
        )
        assertEquals("CAPABILITY_DENIED", deniedHost.startAll().failed["plugin.rootfs.denied"])
        assertTrue(deniedHost.terminalProfileBindings().isEmpty())
    }

    @Test
    fun `execution environment alias collision is rejected`() {
        val host = host()
        fun plugin(id: String, aliases: Set<String>) = object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(
                    ExtensionPoints.EXECUTION_ENVIRONMENTS,
                    ExecutionEnvironmentContribution(id, id, aliases, shellPayload = { "payload" }),
                )
            }
        }
        val capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT)
        host.register(builtin("environment.android", capabilities = capabilities), plugin("android", setOf("native")))
        host.register(builtin("environment.native", capabilities = capabilities), plugin("native", emptySet()))

        val report = host.startAll()

        assertEquals("EXECUTION_ENVIRONMENT_DUPLICATE", report.failed["environment.native"])
        assertEquals("environment.android", host.executionEnvironment("native")?.first)
    }

    @Test
    fun `disabling plugin closes registered MCP client resource`() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = capabilities,
        )
        val owner = "plugin.mcp.owner"
        host.register(builtin(owner, capabilities = capabilities), object : EtaPlugin {})
        host.startAll()
        val generation = host.activationGeneration(owner) ?: error("plugin was not enabled")
        var closed = 0
        val client = AutoCloseable { closed++ }
        val lease = host.registerOwnedResource(owner, generation, capabilities, client)

        assertNotNull(lease)
        assertEquals(0, closed)
        host.disable(owner)

        assertEquals("host revocation must close the MCP client", 1, closed)
        assertNull("stale generations cannot register after disable", host.registerOwnedResource(owner, generation, capabilities, AutoCloseable { closed++ }))
        assertEquals(2, closed)
    }

    @Test
    fun `safe mode closes owned MCP clients and removes server contributions`() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val owner = "plugin.mcp.safe-mode"
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val contribution = McpServerContribution(
            "remote",
            org.json.JSONObject("""{"id":"remote","name":"Remote","url":"https://example.com/mcp"}"""),
        )
        host.register(builtin(owner, capabilities = capabilities), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.MCP_SERVERS, contribution)
            }
        })
        host.startAll()
        val generation = requireNotNull(host.activationGeneration(owner))
        var closed = 0
        assertNotNull(host.registerOwnedResource(owner, generation, capabilities, AutoCloseable { closed++ }))

        host.setSafeMode(true)

        assertEquals(1, closed)
        assertFalse(host.isActiveContribution(owner, generation, ExtensionPoints.MCP_SERVERS, contribution))
        assertTrue(host.extensionsWithOwner(ExtensionPoints.MCP_SERVERS).isEmpty())
    }

    @Test
    fun `crash teardown closes owned MCP clients and removes server contributions`() {
        val capabilities = setOf(PluginCapability.MCP, PluginCapability.NETWORK)
        val owner = "plugin.mcp.crash"
        val host = PluginHost(MemoryPluginStateStore(), capabilities)
        val contribution = McpServerContribution(
            "remote",
            org.json.JSONObject("""{"id":"remote","name":"Remote","url":"https://example.com/mcp"}"""),
        )
        host.register(builtin(owner, capabilities = capabilities), object : EtaPlugin {
            override fun enable(context: PluginContext) {
                context.contribute(ExtensionPoints.MCP_SERVERS, contribution)
            }
        })
        host.startAll()
        val generation = requireNotNull(host.activationGeneration(owner))
        var closed = 0
        assertNotNull(host.registerOwnedResource(owner, generation, capabilities, AutoCloseable { closed++ }))

        host.recordCrash(owner, IllegalStateException("simulated plugin crash"))

        assertEquals(PluginHost.PluginState.CRASHED, host.status().single().state)
        assertEquals(1, closed)
        assertFalse(host.isActiveContribution(owner, generation, ExtensionPoints.MCP_SERVERS, contribution))
        assertTrue(host.extensionsWithOwner(ExtensionPoints.MCP_SERVERS).isEmpty())
    }

    @Test
    fun `disabling execution environment closes its owned MCP child process`() {
        val host = host()
        var closeCount = 0
        var alive = true
        val process = object : ExecutionManagedProcess {
            override val stdin = java.io.ByteArrayOutputStream()
            override val stdout = java.io.ByteArrayInputStream(byteArrayOf())
            override fun stderrTail(): String = ""
            override fun isAlive(): Boolean = alive
            override fun waitForExit(timeoutMs: Long): Int? = if (alive) null else 0
            override fun close() {
                closeCount += 1
                alive = false
            }
        }
        host.register(
            builtin(
                "environment.android",
                capabilities = setOf(PluginCapability.EXECUTION_ENVIRONMENT, PluginCapability.MCP),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.EXECUTION_ENVIRONMENTS,
                        ExecutionEnvironmentContribution(
                            id = "android",
                            label = "Android",
                            aliases = setOf("native"),
                            mcpProcessStarter = { ExecutionProcessStarter { _, _ -> process } },
                            shellPayload = { "payload" },
                        ),
                    )
                }
            },
        )
        host.startAll()
        val child = host.executionProcessStarter("native").start(emptyList(), emptyMap())
        assertTrue(child.isAlive())

        host.disable("environment.android")

        assertEquals(1, closeCount)
        assertFalse(child.isAlive())
    }
}
