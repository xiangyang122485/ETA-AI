package io.github.mangi.eta.plugin

import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IsolatedQuickJsProtocolTest {
    @Test
    fun `accepts bounded script with object arguments`() {
        assertNull(IsolatedQuickJsProtocol.validateRequest("return args.value", "{\"value\":1}"))
    }

    @Test
    fun `rejects script larger than IPC budget`() {
        val script = "x".repeat(IsolatedQuickJsProtocol.MAX_SCRIPT_BYTES + 1)
        assertEquals("SCRIPT_TOO_LARGE", IsolatedQuickJsProtocol.validateRequest(script, "{}"))
    }

    @Test
    fun `rejects argument value larger than IPC budget`() {
        val arguments = "{\"value\":\"${"x".repeat(IsolatedQuickJsProtocol.MAX_ARGUMENT_BYTES)}\"}"
        assertEquals("ARGUMENTS_TOO_LARGE", IsolatedQuickJsProtocol.validateRequest("", arguments))
    }

    @Test
    fun `rejects combined request larger than Binder budget`() {
        val script = "x".repeat(300 * 1024)
        val arguments = "{\"value\":\"${"x".repeat(250 * 1024)}\"}"
        assertEquals("REQUEST_TOO_LARGE", IsolatedQuickJsProtocol.validateRequest(script, arguments))
    }

    @Test
    fun `rejects arguments unless they are a JSON object`() {
        assertEquals("ARGUMENTS_INVALID", IsolatedQuickJsProtocol.validateRequest("x", "[]"))
        assertEquals("ARGUMENTS_INVALID", IsolatedQuickJsProtocol.validateRequest("x", "not json"))
    }

    @Test
    fun `disabling plugin cancels only its active generation`() {
        val first = AtomicInteger()
        val second = AtomicInteger()
        IsolatedQuickJsCalls.activate("test.plugin", 1L)
        assertTrue(IsolatedQuickJsCalls.register("test.plugin", 1L, "call-1") { first.incrementAndGet() })

        IsolatedQuickJsCalls.cancelPlugin("test.plugin", 1L)
        IsolatedQuickJsCalls.activate("test.plugin", 2L)
        assertFalse(IsolatedQuickJsCalls.register("test.plugin", 1L, "late-call") { first.incrementAndGet() })
        assertTrue(IsolatedQuickJsCalls.register("test.plugin", 2L, "call-2") { second.incrementAndGet() })

        IsolatedQuickJsCalls.cancelPlugin("test.plugin", 1L)
        assertEquals(1, first.get())
        assertEquals(0, second.get())
        IsolatedQuickJsCalls.cancelPlugin("test.plugin", 2L)
        assertEquals(1, second.get())
    }
}
