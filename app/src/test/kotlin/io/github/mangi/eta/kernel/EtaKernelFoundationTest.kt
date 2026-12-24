package io.github.mangi.eta.kernel

import java.util.ArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EtaKernelFoundationTest {
    private class Dependency : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class Consumer(val dependency: Dependency) : AutoCloseable {
        var closed = false
        override fun close() {
            closed = true
        }
    }

    private class CycleA(val b: CycleB)
    private class CycleB(val a: CycleA)

    @Test
    fun containerResolvesDependenciesLazilyAndClosesInReverseOrder() {
        val container = EtaServiceContainer("test")
        val dependencyKey = etaServiceKey<Dependency>("test.dependency")
        val consumerKey = etaServiceKey<Consumer>("test.consumer")
        var dependencyBuilds = 0
        var consumerBuilds = 0
        container.bind(dependencyKey) { dependencyBuilds++; Dependency() }
        container.bind(consumerKey, dependsOn = listOf(dependencyKey)) { scope ->
            consumerBuilds++
            Consumer(scope.get(dependencyKey))
        }
        container.start()

        assertEquals(0, dependencyBuilds)
        assertEquals(0, consumerBuilds)

        val consumer = container.get(consumerKey)
        assertTrue(consumer === container.get(consumerKey))
        assertEquals(1, dependencyBuilds)
        assertEquals(1, consumerBuilds)

        container.close()
        assertTrue(consumer.closed)
        assertTrue(consumer.dependency.closed)
    }

    @Test
    fun childScopeReadsParentButParentCannotReadChild() {
        val parent = EtaServiceContainer("parent")
        val parentKey = etaServiceKey<String>("test.parent")
        parent.provide(parentKey, "parent")
        val child = parent.child("child")
        val childKey = etaServiceKey<Int>("test.child")
        child.provide(childKey, 42)

        assertEquals("parent", child.get(parentKey))
        assertEquals(42, child.get(childKey))
        try {
            parent.get(childKey)
            fail("parent must not resolve child services")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("not registered"))
        }
        child.close()
        assertEquals("parent", parent.get(parentKey))
    }

    @Test
    fun dependencyCycleIsRejectedAtResolution() {
        val container = EtaServiceContainer("cycle")
        val aKey = etaServiceKey<CycleA>("test.a")
        val bKey = etaServiceKey<CycleB>("test.b")
        container.bind(aKey, dependsOn = listOf(bKey)) { CycleA(it.get(bKey)) }
        container.bind(bKey, dependsOn = listOf(aKey)) { CycleB(it.get(aKey)) }
        try {
            container.get(aKey)
            fail("cycle must fail")
        } catch (expected: IllegalStateException) {
            assertTrue(expected.message.orEmpty().contains("cyclic"))
        }
    }

    @Test
    fun registryKeepsOwnerIsolation() {
        val registry = EtaServiceRegistry()
        registry.put(String::class.java, "plugin-value", "plugin.one")
        assertEquals("plugin-value", registry.get(String::class.java))
        assertEquals("plugin.one", registry.find(String::class.java)?.ownerId)
        try {
            registry.put(String::class.java, "other-value", "plugin.two")
            fail("different owner must not replace a service")
        } catch (expected: EtaServiceConflictException) {
            assertTrue(expected.message.orEmpty().contains("plugin.one"))
        }
        registry.put(String::class.java, "plugin-updated", "plugin.one")
        assertEquals("plugin-updated", registry.get(String::class.java))
        assertTrue(registry.removeOwner("plugin.one"))
        assertEquals(null, registry.get(String::class.java))
    }

    @Test
    fun eventBusOrdersByPriorityAndIsolatesFailures() {
        val failures = ArrayList<String>()
        val bus = EtaEventBus { owner, _ -> failures.add(owner) }
        val received = ArrayList<String>()
        val low = bus.subscribe(String::class.java, priority = 0) { received.add("low:$it") }
        bus.subscribe(String::class.java, priority = 10) { received.add("high:$it") }
        bus.subscribe(String::class.java, ownerId = "broken") { throw IllegalStateException("boom") }
        val temporary = bus.subscribe(String::class.java, priority = 5) { received.add("temp:$it") }
        temporary.close()

        assertEquals(2, bus.publish("ok"))
        assertEquals(listOf("high:ok", "low:ok"), received)
        assertEquals(listOf("broken"), failures)
        assertFalse(temporary.active)
        assertNotNull(low)
    }
}