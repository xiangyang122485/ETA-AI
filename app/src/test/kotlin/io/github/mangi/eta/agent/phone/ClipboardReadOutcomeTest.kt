package io.github.mangi.eta.agent.phone

import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTextSystemToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `clipboard_read` 的判据测试。
 *
 * 要紧的不是"能不能读出文本"，而是**读不到的时候它说什么**。这台 vivo 上 binder 会安静地返回 null
 * 而系统同时说剪贴板里有东西——把它讲成"剪贴板为空"就是把不知道当成确定结论，而模型接下来会据此
 * 告诉他"你剪贴板里没东西"。所以三态必须分开：读到了 / 系统自己说没有 / 读不到。
 */
class ClipboardReadOutcomeTest {

    @Test
    fun readTextReportsCharsSourceAndKeepsTheFullLengthWhenCutting() {
        val result = ClipboardReadOutcome.build("abcdefghij", hasClip = true, source = "com.tencent.mm", null, 4)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertEquals("abcd", result.getString("text"))
        // chars 是原始长度：截断只发生在返回内容上，不许顺手把长度也说小。
        assertEquals(10, result.getInt("chars"))
        assertTrue(result.getBoolean("truncated"))
        assertEquals("com.tencent.mm", result.getString("source_package"))
    }

    @Test
    fun onlyTheSystemSayingNoClipIsAllowedToSayEmpty() {
        val result = ClipboardReadOutcome.build(null, hasClip = false, source = null, failure = null, limit = 100)
        assertTrue(result.toString(), result.getBoolean("ok"))
        assertTrue("系统自己说没有，才允许报空", result.getBoolean("empty"))
        assertEquals(0, result.getInt("chars"))
    }

    @Test
    fun maskedReadNeverBecomesAnEmptyClipboard() {
        // 真机形态：hasPrimaryClip=true，但 getPrimaryClip 返回 null。
        val result = ClipboardReadOutcome.build(null, hasClip = true, source = null, failure = null, limit = 100)
        assertFalse("系统说里有、内容被抹平，不许报 ok", result.getBoolean("ok"))
        assertEquals("CLIPBOARD_READ_MASKED", result.getString("code"))
        assertFalse("不许带 empty 字段冒充系统做过空判断", result.has("empty"))
        assertTrue(result.getString("message"), result.getString("message").contains("不等于剪贴板为空"))
    }

    @Test
    fun unknownStateIsUnconfirmedRatherThanEmpty() {
        val result = ClipboardReadOutcome.build(null, hasClip = null, source = null, failure = null, limit = 100)
        assertFalse(result.getBoolean("ok"))
        assertEquals("CLIPBOARD_READ_UNCONFIRMED", result.getString("code"))
    }

    @Test
    fun everyFailureSaysReadingFailedRatherThanGuessing() {
        listOf(
            ClipboardReadOutcome.build(null, true, null, "SecurityException: denied", 100),
            ClipboardReadOutcome.build(null, false, null, "SecurityException: denied", 100),
            ClipboardReadOutcome.serviceMissing(),
        ).forEach { failure ->
            assertFalse(failure.toString(), failure.getBoolean("ok"))
            // binder 抛异常时 hasClip 也可能恰好是 false：那时"空"是猜的，不许写成结论。
            assertTrue(failure.toString(), failure.getString("message").contains("读不到不等于"))
        }
        val denied = ClipboardReadOutcome.build(null, false, null, "SecurityException: denied", 100)
        assertEquals("CLIPBOARD_READ_DENIED", denied.getString("code"))
    }

    @Test
    fun unwrappedCauseSurvivesTheReflectionLayer() {
        val root = IllegalStateException("Package android does not belong to 2000")
        val message = ClipboardReadOutcome.cause(java.lang.reflect.InvocationTargetException(root))
        assertTrue(message, message.contains("Package android does not belong to 2000"))
        assertFalse(message, message.contains("InvocationTargetException"))
    }

    @Test
    fun currentClipIsAReadAndHistoryIsStillNotAdvertised() {
        // clipboard_read 是只读：进 writes 会让审批档按写入处理，也让"读剪贴板"变成要点头的动作。
        assertTrue(PhoneOperation.reads.contains("clipboard_read"))
        assertFalse(PhoneOperation.writes.contains("clipboard_read"))
        // 这台 ROM 的 IClipboard 没有历史接口（2026-10-29 方法面全量列过）：目录里不许出现"读历史"的承诺。
        val history = description("search_clipboard_history")
        assertTrue(history, history.contains("not the system clipboard"))
        assertTrue(history, history.contains("does not mean there is no history"))
        val current = description("get_clipboard")
        assertTrue(current, current.contains("empty=true"))
        assertTrue(current, current.contains("CLIPBOARD_READ_"))
    }

    /** 分页不是内部实现细节：目录里必须把"怎么接着读"讲清楚，否则模型只能拿第一页当全部。 */
    @Test
    fun theCatalogTellsTheModelHowToContinueReading() {
        val entry = function("get_clipboard")
        assertTrue(entry.toString(), entry.getString("description").contains("next_offset"))
        val properties = entry.getJSONObject("parameters").getJSONObject("properties")
        assertTrue(properties.toString(), properties.has("max_chars"))
        assertTrue(properties.toString(), properties.has("offset"))
    }

    /** 一页给不完时，剩下的必须有下一步；整段长度不许跟着页宽缩水。 */
    @Test
    fun pagesWalkedInOrderStitchBackTheWholeClipboard() {
        val full = "甲".repeat(30) + "乙".repeat(30)
        val builder = StringBuilder()
        var offset = 0
        var pages = 0
        while (pages < 100) {
            val page = ClipboardReadOutcome.build(full, hasClip = true, source = null, failure = null, limit = 25, offset = offset)
            builder.append(page.getString("text"))
            assertEquals("每页都要照报整段长度", 60, page.getInt("chars"))
            val next = page.optInt("next_offset", -1)
            if (next < 0) break
            assertTrue("游标停在原地就是把余下内容当没了", next > offset)
            offset = next
            pages++
        }
        assertEquals(full, builder.toString())

        val past = ClipboardReadOutcome.build(full, hasClip = true, source = null, failure = null, limit = 25, offset = 90)
        assertEquals("", past.getString("text"))
        assertEquals("越界那页也要报整段长度，不能冒充剪贴板是空的", 60, past.getInt("chars"))
        assertFalse(past.getBoolean("truncated"))
    }

    /** 终端那侧真机上烧掉一轮推理的毛病，剪贴板同样会有：续读的开头是上一行剩下的半截。 */
    @Test
    fun aClipboardPageCutMidLineSaysSoAndTheFirstPageDoesNot() {
        val text = "0123456789ab\n".repeat(6)

        val first = ClipboardReadOutcome.build(text, hasClip = true, source = null, failure = null, limit = 25, offset = 0)
        assertFalse("第一页不是续读，不该带半行旗标", first.has("starts_midline"))
        assertFalse(first.has("page_note"))

        val midline = ClipboardReadOutcome.build(text, hasClip = true, source = null, failure = null, limit = 25, offset = 25)
        assertTrue("切在行里就必须报半行", midline.has("starts_midline"))
        assertTrue(midline.getBoolean("starts_midline"))
        assertTrue(midline.getString("page_note"), midline.getString("page_note").contains("行中间"))

        val atLineStart = ClipboardReadOutcome.build(text, hasClip = true, source = null, failure = null, limit = 25, offset = 26)
        assertFalse("切在换行之后就是整行开头，不该报半行", atLineStart.has("starts_midline"))

        val past = ClipboardReadOutcome.build(text, hasClip = true, source = null, failure = null, limit = 25, offset = 900)
        assertFalse("偏移越界夹出来的空页没有正文可看，不该说有半行", past.has("starts_midline"))
    }

    private fun description(name: String): String = function(name).getString("description")

    private fun function(name: String): JSONObject {
        val tools = JSONArray()
        AgentDeviceToolCatalog.appendTo(
            tools,
            directTools = true,
            sensitiveReadTools = true,
            sensitiveActionTools = true,
        )
        AgentTextSystemToolCatalog.appendTo(tools)
        val functions = (0 until tools.length()).map { tools.getJSONObject(it).getJSONObject("function") }
        functions.firstOrNull { it.optString("name") == name }?.let { return it }
        val parent = AgentConsolidatedTools.parentOf(name)?.name
        return functions.firstOrNull { it.optString("name") == parent }
            ?: error("目录里没有 $name 这条工具")
    }
}
