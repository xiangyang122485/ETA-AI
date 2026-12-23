package io.github.mangi.eta.plugin

import io.github.mangi.eta.agent.scheduler.PluginBackgroundEventBus
import io.github.mangi.eta.agent.scheduler.ScheduledTaskEvents
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginMultiInstanceBackgroundEventIsolationTest {
    @Test
    fun `disabling one same implementation owner preserves other background subscription`() {
        val ownerA = "demo.shared.events.a"
        val ownerB = "demo.shared.events.b"
        val manifest = PluginManifest(
            id = "demo.shared.events.implementation",
            name = "Shared events implementation",
            version = "1.0.0",
            runtime = PluginRuntime.BUILTIN,
            defaultEnabled = true,
            capabilities = setOf(PluginCapability.BACKGROUND_EVENTS),
        )
        lateinit var host: PluginHost
        val bus = PluginBackgroundEventBus(
            bindingGate = { owner, generation -> host.isCurrentEventBinding(owner, generation) },
            failureHandler = { _, _, _ -> },
        )
        val accessByOwner = mutableMapOf<String, PluginBackgroundEvents>()
        val hostGrants = mapOf(
            ownerA to setOf(PluginCapability.BACKGROUND_EVENTS),
            ownerB to setOf(PluginCapability.BACKGROUND_EVENTS),
        )
        host = PluginHost(
            store = MemoryPluginStateStore(),
            grantedCapabilities = PluginCapability.all,
            builtInCapabilityGrants = hostGrants,
            pluginBackgroundEventsFactory = { owner, generation, grants, isCurrent ->
                PluginBackgroundEventAccess(owner, generation, grants, isCurrent, bus)
            },
        )
        listOf(ownerA, ownerB).forEach { owner ->
            host.register(PluginInstanceIdentity(owner, manifest.id), manifest, object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    accessByOwner[owner] = context.backgroundEvents
                }
            })
        }
        host.startAll()

        val deliveredA = AtomicInteger()
        val deliveredB = AtomicInteger()
        val secondDelivery = java.util.concurrent.atomic.AtomicReference<CountDownLatch?>(null)
        val initialDeliveries = CountDownLatch(2)
        accessByOwner.getValue(ownerA).subscribe(ScheduledTaskEvents.POWER_CONNECTED) {
            deliveredA.incrementAndGet()
            initialDeliveries.countDown()
        }
        accessByOwner.getValue(ownerB).subscribe(ScheduledTaskEvents.POWER_CONNECTED) {
            deliveredB.incrementAndGet()
            initialDeliveries.countDown()
            secondDelivery.get()?.countDown()
        }
        bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000L)
        assertTrue(initialDeliveries.await(5, TimeUnit.SECONDS))

        host.disable(ownerA)

        val secondDeliveryLatch = CountDownLatch(1)
        secondDelivery.set(secondDeliveryLatch)
        bus.dispatch(ScheduledTaskEvents.POWER_CONNECTED, null, 1_000_000L)
        assertTrue(secondDeliveryLatch.await(5, TimeUnit.SECONDS))
        assertEquals(1, deliveredA.get())
        assertEquals(2, deliveredB.get())
        host.disable(ownerB)
    }
}
