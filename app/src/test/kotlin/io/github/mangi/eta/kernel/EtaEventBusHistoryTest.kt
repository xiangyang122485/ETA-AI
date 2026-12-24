package io.github.mangi.eta.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaEventBusHistoryTest {
    private data class Alpha(val value: Int)
    private data class Beta(val value: String)

    @Test
    fun `publish records bounded chronological history and filters by type`() {
        val bus = EtaEventBus(historyLimit = 3)
        val received = mutableListOf<Any>()
        bus.subscribe(Any::class.java) { received += it }

        (1..5).forEach { bus.publish(Alpha(it)) }
        bus.publish(Beta("last"))

        assertEquals(6, received.size)
        assertEquals(3, bus.historySize())
        val all = bus.recent(10)
        assertEquals(listOf(4L, 5L, 6L), all.map { it.sequence })
        assertTrue(all[0].event is Alpha && (all[0].event as Alpha).value == 4)
        assertEquals(1, all[0].delivered)
        assertEquals("last", (all[2].event as Beta).value)
        val betas = bus.recent(10, Beta::class.java)
        assertEquals(1, betas.size)
        assertEquals("last", (betas.single().event as Beta).value)
        assertEquals(listOf(6L), bus.recent(1).map { it.sequence })
        assertTrue(bus.recent(0).isEmpty())
    }

    @Test
    fun `replay redelivers in order without adding history entries`() {
        val bus = EtaEventBus(historyLimit = 4)
        bus.publish(Alpha(1))
        bus.publish(Alpha(2))
        bus.publish(Beta("x"))

        val redelivered = mutableListOf<Any>()
        bus.subscribe(Any::class.java) { redelivered += it }
        val calls = bus.replay(limit = 2)

        assertEquals(2, calls)
        assertEquals(listOf(1L, 2L, 3L), bus.recent(10).map { it.sequence })
        assertEquals(listOf(Alpha(2), Beta("x")), redelivered)
        assertEquals(3, bus.historySize())
    }

    @Test
    fun `clear and history limit zero behave safely`() {
        val bus = EtaEventBus(historyLimit = 0)
        bus.publish(Alpha(1))
        assertEquals(0, bus.historySize())
        assertTrue(bus.recent(5).isEmpty())
        assertEquals(0, bus.replay())

        val limited = EtaEventBus(historyLimit = 2)
        limited.publish(Alpha(1))
        limited.publish(Alpha(2))
        limited.clearHistory()
        assertEquals(0, limited.historySize())
        assertTrue(limited.recent(5).isEmpty())
    }

    @Test
    fun `listener failures still record delivered count and history`() {
        val bus = EtaEventBus(historyLimit = 2)
        bus.subscribe(Alpha::class.java) { throw IllegalStateException("boom") }
        bus.subscribe(Alpha::class.java) { }
        bus.publish(Alpha(7))
        val record = bus.recent(1).single()
        assertEquals(1, record.delivered)
        assertEquals(Alpha(7), record.event)
    }
}
