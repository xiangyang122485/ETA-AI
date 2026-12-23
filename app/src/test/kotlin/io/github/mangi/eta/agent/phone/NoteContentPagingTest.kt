package io.github.mangi.eta.agent.phone

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NoteContentPagingTest {
    @Test
    fun longContentIsSplitIntoPagesThatStitchBackTogether() {
        val content = "甲".repeat(NoteContentPaging.PAGE_CHARS + 1_000)

        val pages = walk(content)

        assertEquals(2, pages.size)
        assertEquals(NoteContentPaging.PAGE_CHARS, pages[0].length)
        assertEquals(1_000, pages[1].length)
        assertEquals(content, pages.joinToString(""))
    }

    @Test
    fun everyPageNamesItsOwnCursorUntilTheLastOne() {
        val content = "乙".repeat(NoteContentPaging.PAGE_CHARS * 2 + 10)

        val first = pageOf(content, 0)
        assertTrue("第一页必须自报被截断", first.getBoolean("content_truncated"))
        assertEquals(content.length, first.getInt("content_chars"))
        assertEquals(0, first.getInt("content_offset"))
        assertEquals(NoteContentPaging.PAGE_CHARS, first.getInt("content_next_offset"))

        val second = pageOf(content, first.getInt("content_next_offset"))
        assertEquals(NoteContentPaging.PAGE_CHARS, second.getInt("content_offset"))
        assertTrue(second.getBoolean("content_truncated"))
        assertEquals(NoteContentPaging.PAGE_CHARS * 2, second.getInt("content_next_offset"))

        val third = pageOf(content, second.getInt("content_next_offset"))
        assertEquals(10, third.getString("content").length)
        assertFalse(third.getBoolean("content_truncated"))
        assertFalse(third.has("content_next_offset"))
        assertEquals(content, listOf(first, second, third).joinToString("") { it.getString("content") })
    }

    @Test
    fun contentThatFitsInOnePageKeepsItsOriginalShape() {
        val note = JSONObject().put("note_id", "note-1").put("content", "只有一句话")

        val page = NoteContentPaging.page(note, 0)

        assertSame(note, page)
        assertEquals("只有一句话", page.getString("content"))
        assertFalse(page.has("content_chars"))
        assertFalse(page.has("content_offset"))
        assertFalse(page.has("content_truncated"))
        assertFalse(page.has("content_next_offset"))
    }

    @Test
    fun offsetPastTheEndReturnsAnEmptyPageInsteadOfRepeatingTheLastOne() {
        val page = pageOf("短正文", 999)

        assertEquals("", page.getString("content"))
        assertEquals(3, page.getInt("content_chars"))
        assertEquals(3, page.getInt("content_offset"))
        assertFalse(page.getBoolean("content_truncated"))
        assertFalse(page.has("content_next_offset"))
    }

    @Test
    fun pageBoundaryNeverSplitsASurrogatePair() {
        val content = "甲".repeat(NoteContentPaging.PAGE_CHARS - 1) + "😀" + "乙".repeat(10)

        val first = pageOf(content, 0)
        val second = pageOf(content, first.getInt("content_next_offset"))

        assertEquals(NoteContentPaging.PAGE_CHARS - 1, first.getString("content").length)
        assertEquals(NoteContentPaging.PAGE_CHARS - 1, first.getInt("content_next_offset"))
        assertFalse(first.getString("content").last().isHighSurrogate())
        assertEquals("😀" + "乙".repeat(10), second.getString("content"))
        assertFalse(second.has("content_next_offset"))
        assertEquals(content, first.getString("content") + second.getString("content"))
    }

    private fun pageOf(content: String, offset: Int): JSONObject =
        NoteContentPaging.page(
            JSONObject().put("note_id", "note-1").put("content", content),
            offset,
        )

    /** 按生产用法一页页读到末页；分页不收敛时直接失败，避免静默循环。 */
    private fun walk(content: String): List<String> {
        val pages = mutableListOf<String>()
        var offset = 0
        repeat(8) {
            val page = pageOf(content, offset)
            pages += page.getString("content")
            if (!page.optBoolean("content_truncated", false)) return pages
            offset = page.getInt("content_next_offset")
        }
        error("分页没有在 8 页内读完，cursor 可能原地不动")
    }
}
