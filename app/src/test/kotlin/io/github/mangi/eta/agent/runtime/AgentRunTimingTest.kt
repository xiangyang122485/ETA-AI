package io.github.mangi.eta.agent.runtime

import io.github.mangi.eta.core.AgentLogger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.runtime.ipc.AgentEvent

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentRunTimingTest {
    private class Recorder : AgentLogger {
        val lines = mutableListOf<String>()

        override fun debug(message: () -> String) = Unit
        override fun info(message: String) { lines += message }
        override fun warn(message: String) { lines += message }
        override fun error(message: String, throwable: Throwable?) { lines += message }
    }

    @Test
    fun toolFinishedLineCarriesSuccessSoAcceptanceDoesNotDependOnSummaryLength() {
        // 便签那次装机验收只能拿摘要长度去反推"是成功还是效果未确认"，
        // 那是推断不是证据；诊断行本来就有 success 这个字段，写出来就不必再猜。
        // 结果正文一律不写：摘要里可能带终端输出或搜索词。
        listOf(true to "success=true", false to "success=false", null to "success=unknown").forEach { (success, marker) ->
            val recorder = Recorder()
            AgentRunTiming(recorder).accept(
                AgentEvent.ToolFinished(
                    round = 1,
                    toolCallId = "call-1",
                    name = "search_notes",
                    resultSummary = "完成",
                    imageCount = 0,
                    imageBytes = 0,
                    success = success,
                ),
            )
            val line = recorder.lines.single()
            assertTrue(line, line.contains(marker))
        }
    }

    /**
     * 真机上撞过的一格：`exec` 那行日志写 result_chars=27，而同一次调用模型实际读到 108 893 字符。
     * 摘要长度被当成了"模型看到多少"，据此会把「分页还没读完」读成「工具没输出」。
     */
    @Test
    fun summaryLengthAndModelPayloadLengthAreLoggedApart() {
        val summary = "终端 · 执行命令 · Android · adb"
        val recorder = Recorder()
        AgentRunTiming(recorder).accept(
            AgentEvent.ToolFinished(
                round = 1,
                toolCallId = "call-1",
                name = "terminal",
                resultSummary = summary,
                imageCount = 0,
                imageBytes = 0,
                resultChars = 108_893,
                success = true,
            ),
        )

        val line = recorder.lines.single()
        assertTrue(line, line.contains("summary_chars=${summary.length}"))
        assertTrue(line, line.contains("payload_chars=108893"))
    }

    /** 旧版本 Runtime 不带这个数：只能写 unknown，不许拿 0 冒充「模型什么也没收到」。 */
    @Test
    fun missingPayloadLengthStaysUnknownInsteadOfCollapsingToZero() {
        val recorder = Recorder()
        AgentRunTiming(recorder).accept(
            AgentEvent.ToolFinished(
                round = 1,
                toolCallId = "call-1",
                name = "terminal",
                resultSummary = "终端",
                imageCount = 0,
                imageBytes = 0,
            ),
        )

        val line = recorder.lines.single()
        assertTrue(line, line.contains("payload_chars=unknown"))
        assertFalse(line, line.contains("payload_chars=0"))
    }
}
