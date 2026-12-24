package io.github.mangi.eta.kernel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaResourceArbiterTest {
    @Test
    fun multiResourceAcquireIsAtomic() {
        val arbiter = EtaResourceArbiter()
        val first = arbiter.acquire(
            EtaResourceRequest("camera.app", setOf("camera", "mic"), priority = 5),
        ) as EtaLeaseResult.Acquired
        val second = arbiter.acquire(
            EtaResourceRequest("tts.plugin", setOf("mic", "speaker"), priority = 1),
        )
        assertTrue(second is EtaLeaseResult.Deferred)
        assertEquals(setOf("mic"), (second as EtaLeaseResult.Deferred).busyResources)
        assertNull(arbiter.holderOf("speaker"))
        assertEquals("camera.app", arbiter.holderOf("camera"))
        first.lease.close()
        assertNull(arbiter.holderOf("camera"))
        assertNull(arbiter.holderOf("mic"))
        assertEquals(0, arbiter.activeLeaseCount())
    }

    @Test
    fun higherPriorityCanInterruptAndStaleLeaseCannotReleaseNewHolder() {
        val arbiter = EtaResourceArbiter()
        val low = arbiter.acquire(
            EtaResourceRequest("low", setOf("overlay"), priority = 1, busyDisposition = EtaBusyDisposition.DISCARD),
        ) as EtaLeaseResult.Acquired
        val high = arbiter.acquire(
            EtaResourceRequest("high", setOf("overlay"), priority = 10, busyDisposition = EtaBusyDisposition.INTERRUPT),
        ) as EtaLeaseResult.Acquired
        assertFalse(low.lease.active)
        assertEquals("high", arbiter.holderOf("overlay"))
        low.lease.close()
        assertEquals("high", arbiter.holderOf("overlay"))
        assertTrue(high.lease.active)
        high.lease.close()
        assertNull(arbiter.holderOf("overlay"))
    }

    @Test
    fun discardPolicyLeavesRequesterWithoutLease() {
        val arbiter = EtaResourceArbiter()
        val holder = arbiter.acquire(EtaResourceRequest("a", setOf("speaker"), priority = 2)) as EtaLeaseResult.Acquired
        val outcome = arbiter.acquire(
            EtaResourceRequest("b", setOf("speaker"), priority = 3, busyDisposition = EtaBusyDisposition.DISCARD),
        )
        assertTrue(outcome is EtaLeaseResult.Discarded)
        assertEquals("a", arbiter.holderOf("speaker"))
        holder.lease.close()
    }

    @Test
    fun releaseOwnerRevokesAllLeasesOfPlugin() {
        val arbiter = EtaResourceArbiter()
        arbiter.acquire(EtaResourceRequest("p1", setOf("camera", "mic")))
        arbiter.acquire(EtaResourceRequest("p2", setOf("overlay")))
        arbiter.releaseOwner("p1")
        assertNull(arbiter.holderOf("camera"))
        assertNull(arbiter.holderOf("mic"))
        assertEquals("p2", arbiter.holderOf("overlay"))
        assertEquals(1, arbiter.activeLeaseCount())
    }
}