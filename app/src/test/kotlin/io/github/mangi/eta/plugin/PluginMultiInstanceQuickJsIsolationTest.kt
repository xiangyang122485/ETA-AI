package io.github.mangi.eta.plugin

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginMultiInstanceQuickJsIsolationTest {
    @Test
    fun `same implementation owners cancel only their own quickjs calls`() {
        val firstCancelled = AtomicInteger()
        val secondCancelled = AtomicInteger()
        val firstOwner = "demo.shared.quickjs.first"
        val secondOwner = "demo.shared.quickjs.second"

        IsolatedQuickJsCalls.activate(firstOwner, 1L)
        IsolatedQuickJsCalls.activate(secondOwner, 1L)
        assertTrue(IsolatedQuickJsCalls.register(firstOwner, 1L, "call") { firstCancelled.incrementAndGet() })
        assertTrue(IsolatedQuickJsCalls.register(secondOwner, 1L, "call") { secondCancelled.incrementAndGet() })

        IsolatedQuickJsCalls.cancelPlugin(firstOwner, 1L)

        assertEquals(1, firstCancelled.get())
        assertEquals(0, secondCancelled.get())
        assertFalse(IsolatedQuickJsCalls.register(firstOwner, 1L, "stale") { firstCancelled.incrementAndGet() })
        assertTrue(IsolatedQuickJsCalls.register(secondOwner, 1L, "current") { secondCancelled.incrementAndGet() })

        IsolatedQuickJsCalls.cancelPlugin(secondOwner, 1L)
        assertEquals(2, secondCancelled.get())
    }
}
