package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BrowserConsoleLogTest {
    @Test
    fun `keeps every level and drops the oldest at the limit`() {
        val log = BrowserConsoleLog(limit = 3)
        log.record("log", "one")
        log.record("warning", "two")
        log.record("error", "three")
        log.record("log", "four")

        assertEquals(
            listOf("two", "three", "four"),
            log.snapshot().map { it.message },
        )
        assertEquals(
            listOf("warning", "error", "log"),
            log.snapshot().map { it.level },
        )
    }

    @Test
    fun `blank messages are ignored and entries keep source and line`() {
        val log = BrowserConsoleLog()
        assertNull(log.record("log", "   "))
        log.record("error", "boom", "https://a/app.js", 42)

        val entry = log.snapshot().single()
        assertEquals("boom", entry.message)
        assertEquals("https://a/app.js", entry.source)
        assertEquals(42, entry.line)
    }

    @Test
    fun `clear empties the history`() {
        val log = BrowserConsoleLog()
        log.record("log", "one")
        log.clear()
        assertEquals(emptyList<BrowserConsoleLog.Entry>(), log.snapshot())
    }

    @Test
    fun `console results are decoded from the JSON callback form`() {
        assertEquals("hello", decodeConsoleResult("\"hello\""))
        assertEquals("undefined", decodeConsoleResult("null"))
        assertEquals("undefined", decodeConsoleResult(null))
        assertEquals("undefined", decodeConsoleResult("  "))
        assertEquals("{\"a\":1}", decodeConsoleResult("{\"a\":1}"))
        assertEquals("42", decodeConsoleResult("42"))
    }

    @Test
    fun `unparseable results are shown as they came`() {
        assertEquals("{broken", decodeConsoleResult("{broken"))
    }
}
