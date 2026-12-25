package io.github.mangi.eta.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedV8ProtocolTest {
    @Test
    fun acceptsValidRequest() {
        assertNull(IsolatedV8Protocol.validateRequest("return args.value".toByteArray(), "{\"value\":1}"))
    }

    @Test
    fun rejectsOversizedScriptAndArguments() {
        val oversizedScript = ByteArray(EtapRuntimeQuotas.V8.maxScriptBytes + 1)
        assertEquals("SCRIPT_TOO_LARGE", IsolatedV8Protocol.validateRequest(oversizedScript, "{}"))
        val arguments = "{\"value\":\"" + "x".repeat(IsolatedV8Protocol.MAX_ARGUMENT_BYTES) + "\"}"
        assertEquals("ARGUMENTS_TOO_LARGE", IsolatedV8Protocol.validateRequest("x".toByteArray(), arguments))
    }

    @Test
    fun rejectsInvalidArguments() {
        assertEquals("ARGUMENTS_INVALID", IsolatedV8Protocol.validateRequest("x".toByteArray(), "[]"))
        assertEquals("ARGUMENTS_INVALID", IsolatedV8Protocol.validateRequest("x".toByteArray(), "not json"))
    }

    @Test
    fun generationRegistryCancelsOnlyMatchingGeneration() {
        val pluginId = "test.v8.protocol"
        var first = 0
        var second = 0
        IsolatedJsCalls.activate(pluginId, 1L)
        assertTrue(IsolatedJsCalls.register(pluginId, 1L, "call-1") { first++ })
        IsolatedJsCalls.cancelPlugin(pluginId, 1L)
        assertEquals(1, first)
        IsolatedJsCalls.activate(pluginId, 2L)
        assertFalse(IsolatedJsCalls.register(pluginId, 1L, "late-call") { first++ })
        assertTrue(IsolatedJsCalls.register(pluginId, 2L, "call-2") { second++ })
        IsolatedJsCalls.cancelPlugin(pluginId, 1L)
        assertEquals(0, second)
        IsolatedJsCalls.cancelPlugin(pluginId, 2L)
        assertEquals(1, second)
    }
}
