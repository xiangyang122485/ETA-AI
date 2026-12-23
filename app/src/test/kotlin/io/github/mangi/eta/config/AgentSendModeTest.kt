package io.github.mangi.eta.config

import org.junit.Assert.assertEquals
import org.junit.Test

class AgentSendModeTest {

    @Test
    fun unsetOrUnknownValueFallsBackToSystemDefault() {
        assertEquals(AgentSendMode.SYSTEM, AgentSendMode.resolve(null))
        assertEquals(AgentSendMode.SYSTEM, AgentSendMode.resolve(""))
        assertEquals(AgentSendMode.SYSTEM, AgentSendMode.resolve("legacy-nonsense"))
    }

    @Test
    fun persistedValuesRoundTripForAllFourModes() {
        assertEquals(AgentSendMode.SYSTEM, AgentSendMode.resolve("system"))
        assertEquals(AgentSendMode.INTERRUPT, AgentSendMode.resolve("interrupt"))
        assertEquals(AgentSendMode.QUEUE, AgentSendMode.resolve("queue"))
        assertEquals(AgentSendMode.GUIDE, AgentSendMode.resolve("guide"))
        assertEquals(
            listOf("system", "interrupt", "queue", "guide"),
            AgentSendMode.entries.map { it.persistedValue },
        )
    }
}
