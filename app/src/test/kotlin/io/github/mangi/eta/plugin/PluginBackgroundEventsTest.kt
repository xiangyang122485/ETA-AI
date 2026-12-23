package io.github.mangi.eta.plugin

import android.app.Application
import android.os.PowerManager
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventRegistry
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import io.github.mangi.eta.agent.scheduler.ScheduledTaskRunner
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.datastore.SettingsDataStore
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.ScheduledTask
import io.github.mangi.eta.data.model.ScheduledTaskCapabilities
import io.github.mangi.eta.data.model.ScheduledTaskSchedule
import io.github.mangi.eta.data.model.ScheduledTaskTriggerKind
import io.github.mangi.eta.data.repository.ProviderRepository
import io.github.mangi.eta.data.repository.ScheduledTaskRepository
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 后台事件扩展面的验收用例。
 *
 * 订阅登记处、插件能力句柄与真实 [PluginHost] 一起跑：绑定判定走 Host 自己的
 * `isCurrentEventBinding`，撤销走 Host 既有的租约撤销路径，不引入测试专用的放行分支。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PluginBackgroundEventsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        context.deleteDatabase("eta.db")
        Prefs.initLocal(context)
        SettingsDataStore.init(context)
        ScheduledTaskRepository.init(context)
        ProviderRepository.init(context)
        val powerManager = context.getSystemService(PowerManager::class.java)
        org.robolectric.Shadows.shadowOf(powerManager).setIgnoringBatteryOptimizations(context.packageName, true)
    }

    @After
    fun tearDown() {
        EtaDatabase.closeForTests()
    }

    private class CapturingPlugin : EtaPlugin {
        @Volatile
        var captured: PluginContext? = null

        override fun enable(context: PluginContext) {
            captured = context
        }
    }

    /** 一个共享登记处 + 多个真实 Host：跨 owner 隔离必须在同一个登记处里才测得出来。 */
    private class EventFixture {
        private val hosts = ConcurrentHashMap<String, PluginHost>()
        val failures = CopyOnWriteArrayList<Pair<String, Throwable>>()
        val failureRecorded = CountDownLatch(1)

        @Volatile
        var attributeFailuresToHost: Boolean = false

        @Volatile
        var gateEntered: CountDownLatch? = null

        @Volatile
        var releaseGate: CountDownLatch? = null

        val bus = PluginBackgroundEventBus(
            bindingGate = { ownerId, generation ->
                gateEntered?.countDown()
                releaseGate?.await(5, TimeUnit.SECONDS)
                hosts[ownerId]?.isCurrentEventBinding(ownerId, generation) == true
            },
            failureHandler = { ownerId, generation, failure ->
                failures += ownerId to failure
                if (attributeFailuresToHost) hosts[ownerId]?.recordCrash(ownerId, generation, failure)
                failureRecorded.countDown()
            },
        )

        fun host(
            ownerId: String,
            declared: Set<String> = setOf(PluginCapability.BACKGROUND_EVENTS),
            granted: Set<String> = setOf(PluginCapability.BACKGROUND_EVENTS),
            hostCeiling: Set<String> = setOf(PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS),
            maxCrashes: Int = 1,
            plugin: EtaPlugin,
        ): PluginHost {
            val host = PluginHost(
                store = MemoryPluginStateStore(),
                grantedCapabilities = hostCeiling,
                requireExplicitCapabilityGrants = true,
                pluginBackgroundEventsFactory = { owner, generation, grants, isCurrent ->
                    PluginBackgroundEventAccess(owner, generation, grants, isCurrent, bus)
                },
            )
            hosts[ownerId] = host
            host.register(
                PluginManifest(
                    id = ownerId,
                    name = ownerId,
                    version = "1.0.0",
                    runtime = PluginRuntime.BUILTIN,
                    defaultEnabled = false,
                    capabilities = declared,
                    maxCrashes = maxCrashes,
                ),
                plugin,
            )
            if (granted.isNotEmpty()) host.grantCapabilities(ownerId, granted)
            return host
        }
    }

    @Test
    fun defaultPluginContextBackgroundEventsRemainUnavailableWithoutPluginHost() {
        val defaultContext = object : PluginContext {
            override val manifest = PluginManifest(
                id = "events.no-plugin",
                name = "events.no-plugin",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = false,
            )
            override val activationGeneration = 0L
            override fun <T : Any> provide(type: Class<T>, instance: T) = Unit
            override fun <T : Any> service(type: Class<T>): T? = null
            override fun <T : Any> contribute(point: ExtensionPoint<T>, value: T) = Unit
            override fun config() = org.json.JSONObject()
            override fun saveConfig(config: org.json.JSONObject) = Unit
            override fun terminalRootfsDirectory(profileId: String) = java.io.File(profileId)
            override fun log(message: String) = Unit
        }
        val unavailable = runCatching { defaultContext.backgroundEvents }.exceptionOrNull()
        assertTrue(unavailable is PluginException)
        assertEquals("CAPABILITY_NOT_DECLARED", (unavailable as PluginException).code)
    }

    @Test
    fun backgroundEventsRequireDeclaredAndExplicitlyGrantedCapability() {
        val ungrantedPlugin = CapturingPlugin()
        val ungranted = EventFixture().host("events.ungranted", granted = emptySet(), plugin = ungrantedPlugin)
        val denied = runCatching { ungranted.enable("events.ungranted", manual = true) }.exceptionOrNull()
        assertTrue(denied is PluginException)
        assertEquals("CAPABILITY_DENIED", (denied as PluginException).code)
        assertNull(ungrantedPlugin.captured)

        val schedulerOnlyPlugin = CapturingPlugin()
        val schedulerOnly = EventFixture().host(
            ownerId = "events.scheduleronly",
            declared = setOf(PluginCapability.SCHEDULER),
            granted = setOf(PluginCapability.SCHEDULER),
            plugin = schedulerOnlyPlugin,
        )
        schedulerOnly.enable("events.scheduleronly", manual = true)
        val notDeclared = runCatching { requireNotNull(schedulerOnlyPlugin.captured).backgroundEvents }.exceptionOrNull()
        assertTrue(notDeclared is PluginException)
        assertEquals("CAPABILITY_NOT_DECLARED", (notDeclared as PluginException).code)

        val revokedPlugin = CapturingPlugin()
        val revokedFixture = EventFixture()
        val revokedHost = revokedFixture.host("events.revoked-before-enable", plugin = revokedPlugin)
        revokedHost.revokeCapabilities(
            "events.revoked-before-enable",
            setOf(PluginCapability.BACKGROUND_EVENTS),
        )
        val revokedEnable = runCatching {
            revokedHost.enable("events.revoked-before-enable", manual = true)
        }.exceptionOrNull()
        assertTrue(revokedEnable is PluginException)
        assertEquals("CAPABILITY_DENIED", (revokedEnable as PluginException).code)
        assertNull(revokedPlugin.captured)
    }

    @Test
    fun subscriptionSurfaceRejectsUnsupportedKeysAndBlankNotificationPackage() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        fixture.host("events.shape", plugin = plugin).enable("events.shape", manual = true)
        val access = requireNotNull(plugin.captured).backgroundEvents

        val unsupported = runCatching { access.subscribe("not_implemented", null) {} }.exceptionOrNull()
        assertTrue(unsupported is PluginException)
        assertEquals("BACKGROUND_EVENT_UNSUPPORTED", (unsupported as PluginException).code)

        val blankPackage = runCatching {
            access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, null) {}
        }.exceptionOrNull()
        assertTrue(blankPackage is PluginException)
        assertEquals("BACKGROUND_EVENT_PACKAGE_REQUIRED", (blankPackage as PluginException).code)

        val packageOnSystemEvent = runCatching {
            access.subscribe(ScheduledTaskEvents.POWER_CONNECTED, "com.example.app") {}
        }.exceptionOrNull()
        assertTrue(packageOnSystemEvent is PluginException)
        assertEquals("BACKGROUND_EVENT_PACKAGE_NOT_APPLICABLE", (packageOnSystemEvent as PluginException).code)
    }

    @Test
    fun subscriptionsAreIsolatedPerOwner() {
        val fixture = EventFixture()
        val firstPlugin = CapturingPlugin()
        val secondPlugin = CapturingPlugin()
        fixture.host("events.one", plugin = firstPlugin).enable("events.one", manual = true)
        fixture.host("events.two", plugin = secondPlugin).enable("events.two", manual = true)
        val first = requireNotNull(firstPlugin.captured).backgroundEvents
        val second = requireNotNull(secondPlugin.captured).backgroundEvents

        val firstEvents = CopyOnWriteArrayList<PluginBackgroundEvent>()
        val secondEvents = CopyOnWriteArrayList<PluginBackgroundEvent>()
        val firstLatch = CountDownLatch(1)
        val secondLatch = CountDownLatch(1)
        val firstId = first.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.first.app") { event ->
            firstEvents += event
            firstLatch.countDown()
        }
        val secondId = second.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.second.app") { event ->
            secondEvents += event
            secondLatch.countDown()
        }

        fixture.bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.first.app", 1_000L)
        fixture.bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.second.app", 1_000L)

        assertTrue(firstLatch.await(5, TimeUnit.SECONDS))
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("com.first.app"), firstEvents.map { it.sourcePackageName })
        assertEquals(listOf("com.second.app"), secondEvents.map { it.sourcePackageName })

        // 跨 owner 撤销必须失败：第一个插件不能摘掉第二个插件的订阅。
        assertFalse(first.unsubscribe(secondId))
        assertTrue(second.activeSubscriptions().contains(secondId))
        assertTrue(first.unsubscribe(firstId))
    }

    @Test
    fun disableRevokesSubscriptionsAndStaleGenerationNeverCallbacks() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        val host = fixture.host("events.disable", plugin = plugin)
        host.enable("events.disable", manual = true)
        val generation = requireNotNull(host.activationGeneration("events.disable"))
        val access = requireNotNull(plugin.captured).backgroundEvents

        val delivered = CountDownLatch(1)
        access.subscribe(ScheduledTaskEvents.BATTERY_LOW) { delivered.countDown() }
        fixture.bus.dispatch(ScheduledTaskEvents.BATTERY_LOW, null, 1_000L)
        assertTrue(delivered.await(5, TimeUnit.SECONDS))
        assertEquals(1, fixture.bus.subscriptionIds("events.disable", generation).size)

        host.disable("events.disable")
        assertTrue(fixture.bus.subscriptionIds("events.disable", generation).isEmpty())

        val afterDisable = CountDownLatch(1)
        fixture.bus.dispatch(ScheduledTaskEvents.BATTERY_LOW, null, 2_000L)
        assertFalse(afterDisable.await(300, TimeUnit.MILLISECONDS))

        // 重新启用是新一代：旧代际的订阅 id 不在新 lease 里，也不可能再回调。
        host.enable("events.disable", manual = true)
        val newGeneration = requireNotNull(host.activationGeneration("events.disable"))
        assertTrue(newGeneration != generation)
        assertTrue(fixture.bus.subscriptionIds("events.disable", generation).isEmpty())
        assertTrue(requireNotNull(plugin.captured).backgroundEvents.activeSubscriptions().isEmpty())
    }

    @Test
    fun revokingCapabilityRevokesSubscriptions() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        val host = fixture.host("events.revoke", plugin = plugin)
        host.enable("events.revoke", manual = true)
        val generation = requireNotNull(host.activationGeneration("events.revoke"))
        requireNotNull(plugin.captured).backgroundEvents.subscribe(ScheduledTaskEvents.BOOT_COMPLETED) {}
        assertEquals(1, fixture.bus.subscriptionIds("events.revoke", generation).size)

        host.revokeCapabilities("events.revoke", setOf(PluginCapability.BACKGROUND_EVENTS))

        assertFalse(host.isEnabled("events.revoke"))
        assertTrue(fixture.bus.subscriptionIds("events.revoke", generation).isEmpty())
    }

    @Test
    fun safeModeAndCrashThresholdRevokeEventLeases() {
        val safeFixture = EventFixture()
        val safePlugin = CapturingPlugin()
        val safeHost = safeFixture.host("events.safe-mode", plugin = safePlugin)
        safeHost.enable("events.safe-mode", manual = true)
        val safeGeneration = requireNotNull(safeHost.activationGeneration("events.safe-mode"))
        requireNotNull(safePlugin.captured).backgroundEvents.subscribe(ScheduledTaskEvents.BOOT_COMPLETED) {}
        safeHost.setSafeMode(true)
        assertTrue(safeFixture.bus.subscriptionIds("events.safe-mode", safeGeneration).isEmpty())
        assertFalse(safeHost.isEnabled("events.safe-mode"))
        val safeFailure = runCatching {
            requireNotNull(safePlugin.captured).backgroundEvents.subscribe(ScheduledTaskEvents.POWER_CONNECTED) {}
        }.exceptionOrNull()
        assertTrue(safeFailure is PluginException)
        assertEquals("PLUGIN_DISABLED", (safeFailure as PluginException).code)

        val crashFixture = EventFixture()
        val crashPlugin = CapturingPlugin()
        val crashHost = crashFixture.host("events.crash-threshold", maxCrashes = 1, plugin = crashPlugin)
        crashHost.enable("events.crash-threshold", manual = true)
        val crashGeneration = requireNotNull(crashHost.activationGeneration("events.crash-threshold"))
        requireNotNull(crashPlugin.captured).backgroundEvents.subscribe(ScheduledTaskEvents.BOOT_COMPLETED) {}
        crashHost.recordCrash("events.crash-threshold", IllegalStateException("threshold"))
        assertTrue(crashFixture.bus.subscriptionIds("events.crash-threshold", crashGeneration).isEmpty())
        assertFalse(crashHost.isEnabled("events.crash-threshold"))
        val crashFailure = runCatching {
            requireNotNull(crashPlugin.captured).backgroundEvents.activeSubscriptions()
        }.exceptionOrNull()
        assertTrue(crashFailure is PluginException)
        assertEquals("PLUGIN_DISABLED", (crashFailure as PluginException).code)
    }

    @Test
    fun closeAndHostRevocationRemoveSubscriptionsOnlyOnceInEitherOrder() {
        for (closeFirst in listOf(true, false)) {
            val bus = PluginBackgroundEventBus(bindingGate = { _, _ -> true }, failureHandler = { _, _, _ -> })
            val revokeCalls = AtomicInteger()
            val registry = object : PluginBackgroundEventRegistry by bus {
                override fun revokeOwner(ownerId: String, activationGeneration: Long): Int {
                    revokeCalls.incrementAndGet()
                    return bus.revokeOwner(ownerId, activationGeneration)
                }
            }
            val ownerId = "events.close"
            val access = PluginBackgroundEventAccess(
                ownerId, 1L, { setOf(PluginCapability.BACKGROUND_EVENTS) }, { true }, registry,
            )
            access.subscribe(ScheduledTaskEvents.POWER_CONNECTED) {}
            val retainedId = bus.register(ownerId, 2L, ScheduledTaskEvents.POWER_CONNECTED, null) {}

            if (closeFirst) access.close() else access.revokePersistentSubscriptions()
            access.close()
            access.revokePersistentSubscriptions()
            access.close()

            assertEquals(1, revokeCalls.get())
            assertTrue(bus.subscriptionIds(ownerId, 1L).isEmpty())
            assertEquals(listOf(retainedId), bus.subscriptionIds(ownerId, 2L))
        }
    }

    @Test
    fun closeDuringGrantCheckPreventsRegistrationAfterRevocation() {
        val bus = PluginBackgroundEventBus(bindingGate = { _, _ -> true }, failureHandler = { _, _, _ -> })
        val registrationCalls = AtomicInteger()
        val registry = object : PluginBackgroundEventRegistry by bus {
            override fun register(
                ownerId: String,
                activationGeneration: Long,
                eventKey: String,
                sourcePackageName: String?,
                listener: PluginBackgroundEventListener,
            ): String {
                registrationCalls.incrementAndGet()
                return bus.register(ownerId, activationGeneration, eventKey, sourcePackageName, listener)
            }
        }
        lateinit var access: PluginBackgroundEventAccess
        access = PluginBackgroundEventAccess(
            "events.close-during-subscribe", 1L,
            {
                // 确定性地把关闭放在首次活性检查与登记之间；Host 绑定本身仍然有效。
                access.close()
                setOf(PluginCapability.BACKGROUND_EVENTS)
            },
            { true }, registry,
        )

        val failure = runCatching { access.subscribe(ScheduledTaskEvents.POWER_CONNECTED) {} }.exceptionOrNull()

        assertEquals("PLUGIN_DISABLED", (failure as? PluginException)?.code)
        assertEquals(0, registrationCalls.get())
    }

    @Test
    fun hostCanRevokeWhileSubscribeRechecksBinding() {
        val bus = PluginBackgroundEventBus(bindingGate = { _, _ -> true }, failureHandler = { _, _, _ -> })
        val ownerId = "events.close-during-binding-check"
        val bindingChecks = AtomicInteger()
        val revokeDone = CountDownLatch(1)
        lateinit var access: PluginBackgroundEventAccess
        access = PluginBackgroundEventAccess(
            ownerId, 1L, { setOf(PluginCapability.BACKGROUND_EVENTS) },
            {
                if (bindingChecks.incrementAndGet() == 2) {
                    Thread {
                        access.revokePersistentSubscriptions()
                        revokeDone.countDown()
                    }.start()
                    assertTrue("binding lookup must not hold the lease lock", revokeDone.await(5, TimeUnit.SECONDS))
                }
                true
            },
            bus,
        )

        val failure = runCatching { access.subscribe(ScheduledTaskEvents.POWER_CONNECTED) {} }.exceptionOrNull()

        assertEquals("PLUGIN_DISABLED", (failure as? PluginException)?.code)
        assertTrue(bus.subscriptionIds(ownerId, 1L).isEmpty())
    }

    @Test
    fun staleSubscriptionIsDroppedInsteadOfCallingBack() {
        val fixture = EventFixture()
        val called = CountDownLatch(1)
        // 登记处里留下一个没有任何 Host 认领的代际：派发时必须自愈摘除，而不是回调。
        fixture.bus.register("events.orphan", 999L, ScheduledTaskEvents.BOOT_COMPLETED, null) { called.countDown() }

        fixture.bus.dispatch(ScheduledTaskEvents.BOOT_COMPLETED, null, 1_000L)

        assertFalse(called.await(300, TimeUnit.MILLISECONDS))
        assertTrue(fixture.bus.subscriptionIds("events.orphan", 999L).isEmpty())
    }

    @Test
    fun queuedDispatchRejectsOldGenerationAfterReenable() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        val host = fixture.host("events.queued-stale", plugin = plugin)
        host.enable("events.queued-stale", manual = true)
        val oldGeneration = requireNotNull(host.activationGeneration("events.queued-stale"))
        val oldAccess = requireNotNull(plugin.captured).backgroundEvents
        val called = CountDownLatch(1)
        oldAccess.subscribe(ScheduledTaskEvents.POWER_CONNECTED) { called.countDown() }

        fixture.gateEntered = CountDownLatch(1)
        fixture.releaseGate = CountDownLatch(1)
        val dispatchDone = CountDownLatch(1)
        Thread {
            try {
                fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
            } finally {
                dispatchDone.countDown()
            }
        }.start()

        assertTrue("dispatch must reach the binding barrier", requireNotNull(fixture.gateEntered).await(5, TimeUnit.SECONDS))
        host.disable("events.queued-stale")
        host.enable("events.queued-stale", manual = true)
        val newGeneration = requireNotNull(host.activationGeneration("events.queued-stale"))
        assertTrue(newGeneration != oldGeneration)
        fixture.releaseGate!!.countDown()
        assertTrue("dispatch thread should leave the barrier", dispatchDone.await(5, TimeUnit.SECONDS))
        assertFalse("queued old-generation callback must be rejected", called.await(300, TimeUnit.MILLISECONDS))
        assertTrue(fixture.bus.subscriptionIds("events.queued-stale", oldGeneration).isEmpty())
    }

    @Test
    fun revokeBeforeCallbackAdmissionRejectsEvenAnAlreadyValidatedBinding() {
        var gateCalls = 0
        var callbackCalls = 0
        val ownerId = "events.revoke-before-admission"
        runBlocking {
            lateinit var bus: PluginBackgroundEventBus
            bus = PluginBackgroundEventBus(
                bindingGate = { owner, generation ->
                    if (++gateCalls == 2) bus.revokeOwner(owner, generation)
                    true
                },
                failureHandler = { _, _, _ -> },
                scope = this,
            )
            bus.register(ownerId, 1L, ScheduledTaskEvents.POWER_CONNECTED, null) { callbackCalls++ }
            bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
        }

        assertEquals(2, gateCalls)
        assertEquals(0, callbackCalls)
    }

    @Test
    fun revokeDoesNotWaitForAlreadyAdmittedCallbackAndRejectsLaterDispatch() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        val host = fixture.host("events.admitted", plugin = plugin)
        host.enable("events.admitted", manual = true)
        val generation = requireNotNull(host.activationGeneration("events.admitted"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val completed = CountDownLatch(1)
        val calls = AtomicInteger()
        requireNotNull(plugin.captured).backgroundEvents
            .subscribe(ScheduledTaskEvents.POWER_CONNECTED) {
                calls.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                completed.countDown()
            }

        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
        assertTrue("callback must reach admission", entered.await(5, TimeUnit.SECONDS))
        host.disable("events.admitted")
        assertTrue(fixture.bus.subscriptionIds("events.admitted", generation).isEmpty())

        release.countDown()
        assertTrue("admitted callback may finish after revocation", completed.await(5, TimeUnit.SECONDS))
        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 61_000L)
        Thread.sleep(200)
        assertEquals(1, calls.get())
    }

    @Test
    fun eventPayloadCarriesOnlyKeyPackageAndTimestamp() {
        assertEquals(
            setOf("eventKey", "sourcePackageName", "occurredAtEpochMs"),
            payloadPropertyNames(),
        )

        val dispatch = PluginBackgroundEventBus::class.java.methods.first { it.name == "dispatch" }
        assertEquals(3, dispatch.parameterCount)

        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        fixture.host("events.payload", plugin = plugin).enable("events.payload", manual = true)
        val events = CopyOnWriteArrayList<PluginBackgroundEvent>()
        val delivered = CountDownLatch(1)
        requireNotNull(plugin.captured).backgroundEvents
            .subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.app") { event ->
                events += event
                delivered.countDown()
            }

        fixture.bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.app", 4_242L)

        assertTrue(delivered.await(5, TimeUnit.SECONDS))
        val event = events.single()
        assertEquals(ScheduledTaskEvents.NOTIFICATION_POSTED, event.eventKey)
        assertEquals("com.example.app", event.sourcePackageName)
        assertEquals(4_242L, event.occurredAtEpochMs)
    }

    @Test
    fun listenerFailureIsIsolatedToItsOwnPlugin() {
        val fixture = EventFixture()
        val badPlugin = CapturingPlugin()
        val goodPlugin = CapturingPlugin()
        val badHost = fixture.host("events.bad", maxCrashes = 5, plugin = badPlugin)
        val goodHost = fixture.host("events.good", maxCrashes = 5, plugin = goodPlugin)
        badHost.enable("events.bad", manual = true)
        goodHost.enable("events.good", manual = true)
        requireNotNull(badPlugin.captured).backgroundEvents
            .subscribe(ScheduledTaskEvents.POWER_CONNECTED) { throw IllegalStateException("plugin blew up") }
        val delivered = CountDownLatch(1)
        requireNotNull(goodPlugin.captured).backgroundEvents
            .subscribe(ScheduledTaskEvents.POWER_CONNECTED) { delivered.countDown() }

        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)

        assertTrue(delivered.await(5, TimeUnit.SECONDS))
        assertTrue(fixture.failureRecorded.await(5, TimeUnit.SECONDS))
        assertEquals(listOf("events.bad"), fixture.failures.map { it.first })
        assertTrue(goodHost.isEnabled("events.good"))
        assertTrue(badHost.isEnabled("events.bad"))
    }

    @Test
    fun crashInListenerTearsDownSubscriptions() {
        val fixture = EventFixture()
        fixture.attributeFailuresToHost = true
        val plugin = CapturingPlugin()
        val host = fixture.host("events.crash", maxCrashes = 1, plugin = plugin)
        host.enable("events.crash", manual = true)
        val generation = requireNotNull(host.activationGeneration("events.crash"))
        requireNotNull(plugin.captured).backgroundEvents
            .subscribe(ScheduledTaskEvents.POWER_CONNECTED) { throw IllegalStateException("plugin blew up") }

        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)

        assertTrue(fixture.failureRecorded.await(5, TimeUnit.SECONDS))
        assertTrue(fixture.bus.subscriptionIds("events.crash", generation).isEmpty())
        assertFalse(host.isEnabled("events.crash"))
    }

    @Test
    fun subscriptionCountLimitsAreEnforced() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        val host = fixture.host("events.limits", plugin = plugin)
        host.enable("events.limits", manual = true)
        val access = requireNotNull(plugin.captured).backgroundEvents

        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.a.app") {}
        val duplicate = runCatching {
            access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.a.app") {}
        }.exceptionOrNull()
        assertTrue(duplicate is PluginException)
        assertEquals("BACKGROUND_EVENT_DUPLICATE", (duplicate as PluginException).code)

        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.b.app") {}
        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.c.app") {}
        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.d.app") {}
        val perKey = runCatching {
            access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.e.app") {}
        }.exceptionOrNull()
        assertTrue(perKey is PluginException)
        assertEquals("BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED", (perKey as PluginException).code)
        assertTrue(perKey.message!!.contains("4 subscriptions for"))

        access.subscribe(ScheduledTaskEvents.POWER_CONNECTED) {}
        access.subscribe(ScheduledTaskEvents.POWER_DISCONNECTED) {}
        val perOwner = runCatching { access.subscribe(ScheduledTaskEvents.BATTERY_LOW) {} }.exceptionOrNull()
        assertTrue(perOwner is PluginException)
        assertEquals("BACKGROUND_EVENT_SUBSCRIPTION_LIMIT_EXCEEDED", (perOwner as PluginException).code)
        assertTrue(perOwner.message!!.contains("already holds 6"))

        val generation = requireNotNull(host.activationGeneration("events.limits"))
        assertEquals(6, fixture.bus.subscriptionIds("events.limits", generation).size)
    }

    @Test
    fun cooldownSuppressesRepeatedCallbacks() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        fixture.host("events.cooldown", plugin = plugin).enable("events.cooldown", manual = true)
        val access = requireNotNull(plugin.captured).backgroundEvents
        val delivered = AtomicInteger()
        access.subscribe(ScheduledTaskEvents.POWER_CONNECTED) { delivered.incrementAndGet() }

        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 2_000L)
        awaitCount(delivered, 1)
        Thread.sleep(200)
        assertEquals(1, delivered.get())

        fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L + 61_000L)
        awaitCount(delivered, 2)
    }

    @Test
    fun ownerCallbackBudgetIsEnforcedWithinTheWindow() {
        val fixture = EventFixture()
        val plugin = CapturingPlugin()
        fixture.host("events.budget", plugin = plugin).enable("events.budget", manual = true)
        val access = requireNotNull(plugin.captured).backgroundEvents
        val delivered = AtomicInteger()
        val listener = PluginBackgroundEventListener { delivered.incrementAndGet() }
        access.subscribe(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.app", listener)
        access.subscribe(ScheduledTaskEvents.POWER_CONNECTED, null, listener)
        access.subscribe(ScheduledTaskEvents.POWER_DISCONNECTED, null, listener)
        access.subscribe(ScheduledTaskEvents.BATTERY_LOW, null, listener)
        access.subscribe(ScheduledTaskEvents.BOOT_COMPLETED, null, listener)

        // 一个 5 分钟窗口内共 21 次命中：通知 1 次 + 其余四个键各 5 次。
        fixture.bus.dispatch(ScheduledTaskEvents.NOTIFICATION_POSTED, "com.example.app", 0L)
        for (step in 0 until 5) {
            val at = step * 61_000L
            fixture.bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, at)
            fixture.bus.dispatch(ScheduledTaskEvents.POWER_DISCONNECTED, null, at)
            fixture.bus.dispatch(ScheduledTaskEvents.BATTERY_LOW, null, at)
            fixture.bus.dispatch(ScheduledTaskEvents.BOOT_COMPLETED, null, at)
        }

        awaitCount(delivered, PluginBackgroundEventBus.MAX_CALLBACKS_PER_OWNER_WINDOW)
        Thread.sleep(200)
        assertEquals(PluginBackgroundEventBus.MAX_CALLBACKS_PER_OWNER_WINDOW, delivered.get())
    }

    @Test
    fun hostEventPathIsUnchangedWithoutSubscriptions() = runBlocking {
        var gateCalls = 0
        val emptyBus = PluginBackgroundEventBus(
            bindingGate = { _, _ ->
                gateCalls += 1
                true
            },
            failureHandler = { _, _, _ -> },
        )
        emptyBus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
        assertEquals(0, gateCalls)

        // 生产单例没有任何订阅时，宿主事件入口照常跑完且不产生副作用。
        ScheduledTaskRunner.onEventFired(context, ScheduledTaskEvents.POWER_CONNECTED)
        assertTrue(ScheduledTaskRunner.activeTaskIds.value.isEmpty())
        assertTrue(ScheduledTaskRepository.allTasks(context).isEmpty())
        assertNull(ScheduledTaskRepository.getTask("missing", context))
    }

    @Test
    fun runnerEntryDispatchesSanitizedNotificationAndContinuesHostTaskPath() = runBlocking {
        val fixture = EventFixture()
        val goodPlugin = CapturingPlugin()
        val failingPlugin = CapturingPlugin()
        fixture.host("events.runner.good", plugin = goodPlugin).enable("events.runner.good", manual = true)
        fixture.host("events.runner.failing", plugin = failingPlugin).enable("events.runner.failing", manual = true)

        val goodEvents = CopyOnWriteArrayList<PluginBackgroundEvent>()
        val listenerFailure = AtomicReference<Throwable?>(null)
        val delivered = CountDownLatch(1)
        val callStartedAt = System.currentTimeMillis()
        requireNotNull(goodPlugin.captured).backgroundEvents.subscribe(
            eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
            sourcePackageName = "com.example.app",
        ) { event ->
            try {
                assertEquals(ScheduledTaskEvents.NOTIFICATION_POSTED, event.eventKey)
                assertEquals("com.example.app", event.sourcePackageName)
                assertTrue(event.occurredAtEpochMs in callStartedAt..System.currentTimeMillis())
                assertEquals(
                    setOf("eventKey", "sourcePackageName", "occurredAtEpochMs"),
                    payloadPropertyNames(),
                )
                assertFalse(event.toString().contains("private title marker"))
                assertFalse(event.toString().contains("private-body-marker"))
                goodEvents += event
            } catch (failure: Throwable) {
                listenerFailure.set(failure)
            } finally {
                delivered.countDown()
            }
        }
        requireNotNull(failingPlugin.captured).backgroundEvents.subscribe(
            eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
            sourcePackageName = "com.example.app",
        ) {
            throw IllegalStateException("isolated listener failure")
        }

        // This stale plugin event task is a visible marker that Runner continued into its host-side
        // task reconciliation after dispatching the plugin notification event.
        val staleTaskId = "runner-stale-notification-task"
        ScheduledTaskRepository.savePluginTask(
            task = ScheduledTask(
                id = staleTaskId,
                name = "stale notification task",
                prompt = "must not run",
                schedule = ScheduledTaskSchedule(
                    kind = ScheduledTaskTriggerKind.EVENT,
                    eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
                    eventPackage = "com.example.app",
                    eventKeyword = "private-body-marker",
                ),
                capabilities = ScheduledTaskCapabilities(
                    browserTools = false,
                    deviceReadTools = false,
                    deviceActionTools = false,
                    terminalTools = false,
                    mcpTools = false,
                    guiTools = false,
                ),
            ),
            ownerId = "events.stale.runner",
            activationGeneration = 1L,
            grantedCapabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS),
            isCurrent = { true },
            rescheduleAlarm = false,
            context = context,
        )

        ScheduledTaskRunner.onEventFired(
            context = context,
            eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
            packageName = "com.example.app",
            title = "private title marker",
            text = "private-body-marker",
            eventRegistry = fixture.bus,
        )
        assertTrue("runner dispatch should deliver to the active host lease", delivered.await(5, TimeUnit.SECONDS))

        assertNull("listener assertions must run on the callback thread", listenerFailure.get())
        assertEquals(1, goodEvents.size)

        val deadline = System.nanoTime() + 5_000_000_000L
        var staleTask = ScheduledTaskRepository.getTask(staleTaskId, context)
        while (staleTask?.enabled == true && System.nanoTime() < deadline) {
            Thread.sleep(20)
            staleTask = ScheduledTaskRepository.getTask(staleTaskId, context)
        }
        assertNotNull(staleTask)
        assertFalse("host-side event reconciliation must still revoke stale plugin tasks", staleTask!!.enabled)

        val failureDeadline = System.nanoTime() + 5_000_000_000L
        while (fixture.failures.none { it.first == "events.runner.failing" } && System.nanoTime() < failureDeadline) {
            Thread.sleep(10)
        }
        assertTrue(fixture.failures.any { it.first == "events.runner.failing" })
        assertTrue("the listener failure is isolated from the successful listener", goodEvents.size == 1)
    }

    @Test
    fun eventTaskCreationIsGatedByBackgroundEventsCapability() = runBlocking {
        val base = ScheduledTask(
            id = "event-task",
            name = "事件任务",
            prompt = "处理事件",
            schedule = ScheduledTaskSchedule(
                kind = ScheduledTaskTriggerKind.EVENT,
                eventKey = ScheduledTaskEvents.NOTIFICATION_POSTED,
                eventPackage = "com.example.app",
            ),
            capabilities = ScheduledTaskCapabilities(
                browserTools = false,
                deviceReadTools = false,
                deviceActionTools = false,
                terminalTools = false,
                mcpTools = false,
                guiTools = false,
            ),
        )
        val schedulerOnly = runCatching {
            ScheduledTaskRepository.savePluginTask(
                task = base,
                ownerId = "event.plugin",
                activationGeneration = 1L,
                grantedCapabilities = setOf(PluginCapability.SCHEDULER),
                isCurrent = { true },
                rescheduleAlarm = false,
                context = context,
            )
        }.exceptionOrNull()
        assertTrue(schedulerOnly is IllegalArgumentException)
        assertTrue(schedulerOnly!!.message!!.contains("SCHEDULER_EVENT_CAPABILITY_DENIED"))

        val unimplemented = runCatching {
            ScheduledTaskRepository.savePluginTask(
                task = base.copy(
                    id = "event-unimplemented",
                    schedule = base.schedule.copy(eventKey = "not_implemented"),
                ),
                ownerId = "event.plugin",
                activationGeneration = 1L,
                grantedCapabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS),
                isCurrent = { true },
                rescheduleAlarm = false,
                context = context,
            )
        }.exceptionOrNull()
        assertTrue(unimplemented!!.message!!.contains("SCHEDULER_EVENT_TRIGGERS_UNAVAILABLE"))

        val stale = runCatching {
            ScheduledTaskRepository.savePluginTask(
                task = base.copy(id = "event-stale"),
                ownerId = "event.plugin",
                activationGeneration = 1L,
                grantedCapabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS),
                isCurrent = { false },
                rescheduleAlarm = false,
                context = context,
            )
        }.exceptionOrNull()
        assertTrue(stale!!.message!!.contains("PLUGIN_DISABLED"))

        val created = ScheduledTaskRepository.savePluginTask(
            task = base.copy(id = "event-allowed"),
            ownerId = "event.plugin",
            activationGeneration = 1L,
            grantedCapabilities = setOf(PluginCapability.SCHEDULER, PluginCapability.BACKGROUND_EVENTS),
            isCurrent = { true },
            rescheduleAlarm = false,
            context = context,
        )
        assertEquals(ScheduledTaskTriggerKind.EVENT, created.schedule.kind)
        assertEquals("event.plugin", created.pluginOwnerId)
        assertNull(created.nextRunAt)
    }

    /** 只核验 DTO 的公开属性 getter；不把 Compose 编译器合成的 $stable 字段算作载荷。 */
    private fun payloadPropertyNames(): Set<String> = PluginBackgroundEvent::class.java.declaredMethods
        .asSequence()
        .filter { it.parameterCount == 0 && it.name.startsWith("get") }
        .map { method -> method.name.removePrefix("get").replaceFirstChar { it.lowercase() } }
        .toSet()

    private fun awaitCount(counter: AtomicInteger, expected: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (counter.get() < expected && System.nanoTime() < deadline) {
            Thread.sleep(10)
        }
        assertEquals(expected, counter.get())
    }
}
