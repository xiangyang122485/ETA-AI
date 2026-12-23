package io.github.mangi.eta.agent.terminal

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 「结果超载不许丢内容」在终端这一侧的契约：一次给不完，剩下的必须还能读回来。
 */
class TerminalOutputPagerTest {
    private companion object {
        const val PAGE = 100
        val STREAMS = setOf("stdout", "stderr")

        /** 从第一页起一路读完；任何一页没交出去的正文都要能在这里找回来。 */
        fun readAll(first: JSONObject, key: String, pageChars: Int): String {
            val builder = StringBuilder(first.getString(key))
            var offset = first.optInt("next_${key}_offset", -1)
            var guard = 0
            while (offset >= 0 && guard < 500) {
                val page = JSONObject(
                    TerminalOutputPager.readJson(first.getString("output_id"), key, offset, pageChars, STREAMS),
                )
                builder.append(page.getString(key))
                offset = page.optInt("next_${key}_offset", -1)
                guard++
            }
            return builder.toString()
        }
    }

    @Before
    fun clearRetainedOutputs() {
        TerminalOutputPager.clear()
    }

    @Test
    fun anOversizedStdoutKeepsItsTailReachable() {
        val full = "行".repeat(PAGE * 4)
        val first = TerminalOutputPager.attach(JSONObject().put("ok", true), mapOf("stdout" to full), PAGE)

        assertEquals(PAGE, first.getString("stdout").length)
        assertEquals("整段长度要认账，不许只报交出去的那页", PAGE * 4, first.getInt("stdout_chars"))
        assertEquals(0, first.getInt("stdout_offset"))
        assertTrue(first.getBoolean("stdout_has_more"))
        assertTrue(first.getBoolean("stdout_truncated"))
        assertEquals(PAGE, first.getInt("next_stdout_offset"))

        val last = JSONObject(TerminalOutputPager.readJson(first.getString("output_id"), "stdout", PAGE * 3, PAGE, STREAMS))
        assertEquals(PAGE, last.getString("stdout").length)
        assertFalse(last.getBoolean("stdout_has_more"))
        assertFalse("翻到头就不许再留一个假的下一步", last.has("next_stdout_offset"))
        assertEquals(full, readAll(first, "stdout", PAGE))
    }

    /** 这一条才是主题本身：把各页接起来必须等于原文，不多不少、不重不漏。 */
    @Test
    fun pagesStitchedBackTogetherAreTheOriginalText() {
        val full = (0 until 3_000).joinToString("-") { "chunk$it" }
        val first = TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to full), PAGE)

        assertTrue("样例本身要够长，否则这条断言什么都没测", full.length > PAGE)
        assertEquals(full, readAll(first, "stdout", PAGE))
    }

    @Test
    fun nothingIsRetainedWhenEverythingFitsInOnePage() {
        val json = TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to "短输出"), PAGE)

        assertFalse("装得下就不要凭空造一个编号占内存", json.has("output_id"))
        assertEquals("短输出", json.getString("stdout"))
        assertFalse(json.getBoolean("stdout_has_more"))
        assertFalse(json.getBoolean("stdout_truncated"))
        assertEquals(3, json.getInt("stdout_chars"))
    }

    /** 抓取阶段被字节上限削掉的那一段确实没了，这个必须和「还没翻页」分开说。 */
    @Test
    fun aStreamTheCaptureThrewAwayIsFlaggedApartFromPaging() {
        val json = TerminalOutputPager.attach(
            JSONObject(),
            mapOf("stdout" to "就这么点"),
            PAGE,
            capped = setOf("stdout"),
        )

        assertFalse(json.getBoolean("stdout_has_more"))
        assertTrue("抓丢了要认", json.getBoolean("stdout_truncated"))
        assertTrue(json.getBoolean("output_capped"))
        assertEquals("stdout", json.getJSONArray("output_capped_streams").getString(0))
        assertFalse("被削掉的那段没法翻页，所以不该给游标", json.has("next_stdout_offset"))
        assertFalse(json.has("output_id"))
    }

    @Test
    fun aPageBoundaryInTheMiddleOfAnEmojiGivesTheWholeCharacterToOnePage() {
        val full = "🙂".repeat(PAGE)
        val first = TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to full), PAGE - 1)

        val page = first.getString("stdout")
        assertEquals("页宽只许为配对让路，不许切成半个字符", PAGE - 2, page.length)
        assertFalse(page.last().isHighSurrogate())
        assertEquals(full, readAll(first, "stdout", PAGE - 1))
    }

    @Test
    fun anEvictedOutputSaysSoInsteadOfReturningAnEmptyPage() {
        val full = "长".repeat(PAGE + 1)
        val ids = (0 until 8).map { index ->
            TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to "$index-" + full), PAGE).getString("output_id")
        }

        val expired = JSONObject(TerminalOutputPager.readJson(ids.first(), "stdout", 0, PAGE, STREAMS))
        assertFalse(expired.getBoolean("ok"))
        assertEquals("OUTPUT_EXPIRED", expired.getString("code"))
        assertTrue("失效要给可行的下一步：${expired.getString("message")}", expired.getString("message").contains("terminal_job"))

        val alive = JSONObject(TerminalOutputPager.readJson(ids.last(), "stdout", 0, PAGE, STREAMS))
        assertTrue(alive.getBoolean("ok"))
    }

    /** 合并了 stderr 就只有一路正文，不能凭空答出一个从没存在过的 stderr 页。 */
    @Test
    fun readingAStreamThatWasNeverSeparateNamesTheOnesThatExist() {
        val json = TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to "x".repeat(PAGE * 2)), PAGE)

        assertFalse("合并时压根没有 stderr 这一路", json.has("stderr"))

        val missed = JSONObject(
            TerminalOutputPager.readJson(json.getString("output_id"), "stderr", 0, PAGE, STREAMS),
        )
        assertFalse(missed.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", missed.getString("code"))
        assertTrue(missed.getString("message").contains("stdout"))
    }

    @Test
    fun readOutputWithoutAnIdIsRefused() {
        val json = JSONObject(TerminalOutputPager.readJson("", "stdout", 0, PAGE, STREAMS))

        assertFalse(json.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", json.getString("code"))
    }

    @Test
    fun stderrKeepsItsOwnCursor() {
        val out = "o".repeat(PAGE * 3)
        val err = "e".repeat(PAGE * 2)
        val first = TerminalOutputPager.attach(JSONObject(), mapOf("stdout" to out, "stderr" to err), PAGE)

        assertEquals(PAGE, first.getInt("next_stdout_offset"))
        assertEquals(PAGE, first.getInt("next_stderr_offset"))
        assertEquals(out, readAll(first, "stdout", PAGE))
        assertEquals(err, readAll(first, "stderr", PAGE))
    }

    @Test
    fun aFileWindowReportsBothDirections() {
        val tail = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", "结尾那段"),
            key = "log",
            window = TerminalOutputPager.FileWindow(offsetBytes = 90_000L, hasEarlier = true, nextOffsetBytes = null),
            totalBytes = 94_000L,
        )

        assertTrue("读到结尾了，但前面还有一段没给看", tail.getBoolean("log_has_earlier"))
        assertFalse(tail.getBoolean("log_has_more"))
        assertFalse(tail.has("next_log_offset_bytes"))
        assertTrue(tail.getBoolean("log_truncated"))
        assertEquals(94_000L, tail.getLong("log_bytes"))

        val middle = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", "中间那段"),
            key = "log",
            window = TerminalOutputPager.FileWindow(offsetBytes = 1_024L, hasEarlier = true, nextOffsetBytes = 1_032L),
            totalBytes = 94_000L,
        )
        assertTrue(middle.getBoolean("log_has_more"))
        assertTrue(middle.getBoolean("log_has_earlier"))
        assertEquals(1_032L, middle.getLong("next_log_offset_bytes"))

        val whole = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", "全文"),
            key = "log",
            window = TerminalOutputPager.FileWindow(offsetBytes = 0L, hasEarlier = false, nextOffsetBytes = null),
            totalBytes = 6L,
        )
        assertFalse("整段都给了就不许再说截断", whole.getBoolean("log_truncated"))
    }

    /** 设备侧的 tail 窗口会切进一个汉字中间：页首那半个必须是上一页的，不能在这里变成乱码方块。 */
    @Test
    fun aWindowCutInsideACharacterPushesItsHeadOntoThePreviousPage() {
        val bytes = "汉字测试".toByteArray(Charsets.UTF_8)
        assertEquals(12, bytes.size)

        val raw = bytes.copyOfRange(2, bytes.size)
        val page = TerminalOutputPager.filePage(totalBytes = bytes.size.toLong(), startBytes = 2L, raw = raw)

        assertEquals("第二个字节是上一个字的尾巴，只能退回上一页", "字测试", page.text)
        assertEquals("起点要跟着让过那半个字，否则游标和正文错位", 3L, page.window.offsetBytes)
        assertTrue(page.window.hasEarlier)
        assertNull("这一段本来就读到了文件尾，不许凭空留一个下一步", page.window.nextOffsetBytes)
    }

    /** 主题在文件这一侧的落点：按字节一页页走到底，拼起来必须是整份日志。 */
    @Test
    fun pagingAFileByBytesHandsBackTheWholeText() {
        val full = (0 until 400).joinToString("，") { "第${it}行" }
        val bytes = full.toByteArray(Charsets.UTF_8)
        val limit = 37

        val builder = StringBuilder()
        var start = 0L
        var pages = 0
        while (pages < 5_000) {
            val from = start.toInt()
            val raw = bytes.copyOfRange(from, minOf(from + limit, bytes.size))
            val page = TerminalOutputPager.filePage(bytes.size.toLong(), start, raw)
            builder.append(page.text)
            pages++
            val next = page.window.nextOffsetBytes ?: break
            assertTrue("游标停在原地就是把余下内容当没了", next > start)
            start = next
        }

        assertTrue("样例本身要够长，否则这条断言什么都没测", pages > 20)
        assertEquals(full, builder.toString())
    }

    /** 偏移越过文件尾时设备侧会夹住：夹完是个空窗口，但文件并不空，这一条必须还看得出来。 */
    @Test
    fun aWindowPastTheEndOfTheFileStillSaysThereIsEarlierContent() {
        val page = TerminalOutputPager.filePage(totalBytes = 100L, startBytes = 100L, raw = ByteArray(0))
        val json = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", page.text),
            key = "log",
            window = page.window,
            totalBytes = 100L,
        )

        assertEquals("", page.text)
        assertEquals(100L, json.getLong("log_bytes"))
        assertTrue("空窗口不许冒充「日志本来就是空的」", json.getBoolean("log_has_earlier"))
        assertFalse(json.getBoolean("log_has_more"))
        assertTrue(json.getBoolean("log_truncated"))
    }

    /**
     * 真机上模型烧掉一轮推理的地方：`seq 1 20000` 续读到 offset 16000，开头拿到的是 "22\n3423\n…"，
     * 它把半行当成了工具切错、反复重算字节数，最后还编了一次"我调了两次 read_output"。
     * 切点落在行中间本来就该由返回里说清楚，不该留给模型猜。
     */
    @Test
    fun aContinuationPageCutMidLineSaysSoInsteadOfLeavingItToGuess() {
        val full = "0123456789abcdefg\n".repeat(30)
        val first = TerminalOutputPager.attach(JSONObject().put("ok", true), mapOf("stdout" to full), PAGE)
        assertFalse("第一页不从行中间开始，不该带旗标", first.has("stdout_starts_midline"))
        assertFalse(first.has("page_note"))
        val id = first.getString("output_id")

        // 每行 18 个字符：100 落在行里，108 正好是行首。
        val midLine = JSONObject(TerminalOutputPager.readJson(id, "stdout", 100, PAGE, STREAMS))
        assertTrue("切在行里就必须报半行", midLine.has("stdout_starts_midline"))
        assertTrue(midLine.getBoolean("stdout_starts_midline"))
        assertTrue(midLine.getString("page_note"), midLine.getString("page_note").contains("行中间"))
        assertTrue(
            "旗标不许顺手改动正文：这一页第一个字符仍得是 offset 处那个",
            midLine.getString("stdout").startsWith(full.substring(100, 103)),
        )

        val atLineStart = JSONObject(TerminalOutputPager.readJson(id, "stdout", 108, PAGE, STREAMS))
        assertFalse("切在换行之后就是整行开头，不该报半行", atLineStart.has("stdout_starts_midline"))
        assertFalse(atLineStart.has("page_note"))
    }

    /** 按字节开窗的那两路（后台命令日志、守护任务日志）同理：前面有内容就等于这页可能从半行开始。 */
    @Test
    fun aByteWindowWithEarlierContentCarriesTheSamePageNote() {
        val text = "第一行是完整的\n第二行也是完整的\n"
        val bytes = text.toByteArray(Charsets.UTF_8)

        val fromStart = TerminalOutputPager.filePage(bytes.size.toLong(), 0L, bytes)
        val firstPage = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", fromStart.text),
            key = "log",
            window = fromStart.window,
            totalBytes = bytes.size.toLong(),
        )
        assertFalse("从头给的整页不该说有半行", firstPage.has("page_note"))

        val later = TerminalOutputPager.filePage(bytes.size.toLong(), 3L, bytes.copyOfRange(3, bytes.size))
        val continuation = TerminalOutputPager.attachBytePage(
            JSONObject().put("log", later.text),
            key = "log",
            window = later.window,
            totalBytes = bytes.size.toLong(),
        )
        assertTrue(continuation.getBoolean("log_has_earlier"))
        assertTrue("前面有内容就要带说明", continuation.has("page_note"))
        assertTrue(continuation.getString("page_note"), continuation.getString("page_note").contains("行中间"))
    }
}
