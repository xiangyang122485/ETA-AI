package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserPageDiagnosticsTest {
    @Test
    fun `console errors keep the newest entries and drop exact repeats`() {
        val diagnostics = BrowserPageDiagnostics(consoleLimit = 3)
        diagnostics.recordConsoleError("boom 0", "https://a/app.js", 1)
        diagnostics.recordConsoleError("boom 1", "https://a/app.js", 2)
        diagnostics.recordConsoleError("boom 1", "https://a/app.js", 2)
        diagnostics.recordConsoleError("boom 2", "https://a/app.js", 3)
        diagnostics.recordConsoleError("boom 3", "https://a/app.js", 4)

        assertEquals(
            listOf(
                "boom 1 · https://a/app.js:2",
                "boom 2 · https://a/app.js:3",
                "boom 3 · https://a/app.js:4",
            ),
            diagnostics.snapshot().consoleErrors,
        )
    }

    @Test
    fun `only http subresource failures are kept and favicons do not use a slot`() {
        val diagnostics = BrowserPageDiagnostics(failureLimit = 2)
        diagnostics.recordNetworkFailure("data:text/plain,x", -2)
        diagnostics.recordNetworkFailure("https://a/favicon.ico?cache=1", -2)
        diagnostics.recordHttpFailure("https://a/app.js", 404)
        diagnostics.recordHttpFailure("https://a/app.js", 404)
        diagnostics.recordNetworkFailure("https://a/api?x=1", -2)

        assertEquals(
            listOf(
                "https://a/app.js · HTTP 404",
                "https://a/api?x=1 · 网络错误 -2",
            ),
            diagnostics.snapshot().failedResources,
        )
    }

    @Test
    fun `each list stops at its own limit`() {
        val diagnostics = BrowserPageDiagnostics(consoleLimit = 2, failureLimit = 1)
        diagnostics.recordConsoleError("one", "", 1)
        diagnostics.recordConsoleError("two", "", 1)
        diagnostics.recordConsoleError("three", "", 1)
        diagnostics.recordNetworkFailure("https://a/one.js", -6)
        diagnostics.recordNetworkFailure("https://a/two.js", -6)

        val snapshot = diagnostics.snapshot()
        assertEquals(listOf("two", "three"), snapshot.consoleErrors)
        assertEquals(listOf("https://a/two.js · 网络错误 -6"), snapshot.failedResources)
    }

    @Test
    fun `clear drops everything the previous document reported`() {
        val diagnostics = BrowserPageDiagnostics()
        diagnostics.recordConsoleError("boom", "https://a/app.js", 9)
        diagnostics.recordHttpFailure("https://a/app.js", 500)

        diagnostics.clear()

        assertEquals(emptyList<String>(), diagnostics.snapshot().consoleErrors)
        assertEquals(emptyList<String>(), diagnostics.snapshot().failedResources)
    }

    @Test
    fun `page info always carries both diagnostics lists`() {
        val diagnostics = BrowserPageDiagnostics()
        val envelope = org.json.JSONObject()
        diagnostics.appendTo(envelope)
        assertEquals(0, envelope.getJSONArray("console_errors").length())
        assertEquals(0, envelope.getJSONArray("failed_resources").length())

        diagnostics.recordConsoleError("boom", "", 3)
        diagnostics.recordHttpFailure("https://a/x.js", 502)
        diagnostics.appendTo(envelope)

        assertEquals("boom", envelope.getJSONArray("console_errors").getString(0))
        assertEquals("https://a/x.js · HTTP 502", envelope.getJSONArray("failed_resources").getString(0))
    }
}
