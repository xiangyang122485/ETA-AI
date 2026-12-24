package io.github.mangi.eta.kernel

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EtaMiddlewarePayloadsTest {
    @Test
    fun toolPayloadsKeepSmallArgumentsStructuredAndBoundLargeOnes() {
        val before = JSONObject(EtaMiddlewarePayloads.beforeTool("run-1", 2, "read_file", """{"path":"a.txt"}"""))
        assertEquals("run-1", before.getString("runId"))
        assertEquals("read_file", before.getString("tool"))
        assertEquals("a.txt", before.getJSONObject("arguments").getString("path"))

        val huge = "x".repeat(EtaMiddlewarePayloads.MAX_EMBEDDED_TEXT_CHARS * 8)
        val after = JSONObject(EtaMiddlewarePayloads.afterTool("run-1", 2, "read_file", huge, huge))
        assertTrue(after.has("argumentsPreview"))
        assertTrue(after.getString("resultPreview").endsWith("[truncated]"))
        assertTrue(after.toString().toByteArray().size < 512 * 1024)
    }

    @Test
    fun runAndModelPayloadsStaySmall() {
        val huge = "p".repeat(50_000)
        val beforeRun = JSONObject(EtaMiddlewarePayloads.beforeRun("r", "s", "chat", huge))
        assertTrue(beforeRun.getString("prompt").endsWith("[truncated]"))
        assertTrue(beforeRun.toString().toByteArray().size < 64 * 1024)

        val afterModel = JSONObject(
            EtaMiddlewarePayloads.afterModel("r", 3, "END_TURN", huge, hasToolCalls = false),
        )
        assertEquals("END_TURN", afterModel.getString("stopReason"))
        assertTrue(afterModel.getString("content").endsWith("[truncated]"))
    }
}
