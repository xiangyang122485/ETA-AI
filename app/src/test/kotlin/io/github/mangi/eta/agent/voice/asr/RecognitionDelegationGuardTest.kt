package io.github.mangi.eta.agent.voice.asr

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecognitionDelegationGuardTest {
    @Test fun rejectsReentrantDelegationUntilActiveSessionEnds() {
        val guard = RecognitionDelegationGuard()
        assertTrue(guard.tryBegin())
        assertFalse(guard.tryBegin())
        guard.end()
        assertTrue(guard.tryBegin())
        guard.end()
    }
}
