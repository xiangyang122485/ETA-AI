package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.document.DocumentPlan
import io.github.mangi.eta.agent.media.MediaFramePlan
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentFileVisionToolCatalogTest {
    @Test
    fun readImageFollowsFileToolsInsteadOfPersonalDataReads() {
        assertFalse("read_image" in names(terminalTools = false, sensitiveReads = true))
        assertTrue("read_image" in names(terminalTools = true, sensitiveReads = false))
        assertTrue(readImageDescription().contains("at most once per turn"))
        assertTrue(readImageDescription().contains("read the next one in a later turn"))
    }

    /**
     * 抽帧与读图共用文件工具这道闸：个人数据开关只管相册类检索，不该顺手把媒体解码也关掉，
     * 也不该在文件工具关掉后还留在目录里让模型调用一条没有实现的路。
     */
    @Test
    fun mediaFramesFollowFileToolsAndAdvertiseTheSameResumeContract() {
        assertFalse("read_media_frames" in names(terminalTools = false, sensitiveReads = true))
        assertTrue("read_media_frames" in names(terminalTools = true, sensitiveReads = false))
        val function = function("read_media_frames")
        val description = function.getString("description")
        assertTrue(description.contains("at most once per turn"))
        assertTrue(description.contains("next_start_ms"))
        assertTrue(description.contains("result_shape"))
        val properties = function.getJSONObject("parameters").getJSONObject("properties")
        assertEquals("required only the path", setOf("path"), function.getJSONObject("parameters").requiredNames())
        assertEquals(
            MediaFramePlan.MIN_FRAME_COUNT,
            properties.getJSONObject("max_frames").getInt("minimum"),
        )
        assertEquals(
            MediaFramePlan.MAX_FRAME_COUNT,
            properties.getJSONObject("max_frames").getInt("maximum"),
        )
        assertTrue(properties.getJSONObject("max_frames").getString("description").contains("1–12"))
        assertEquals("integer", properties.getJSONObject("start_ms").getString("type"))
        assertEquals("integer", properties.getJSONObject("end_ms").getString("type"))
    }

    /**
     * PDF 正文有文字与画面两条路，目录必须两条都报，并且说清哪一条按本机情况自动选。
     *
     * 只报画面等于宣布「读 PDF 需要视觉能力」：只有文字通道的模型拿到这份目录就只能猜，
     * 而按页取文字本来就在系统接口里。
     */
    @Test
    fun documentAdvertisesBothPdfRoutesAndTheSameResumeContract() {
        val function = function("read_document")
        val description = function.getString("description")
        listOf("document_page_text", "document_pages", "document_text", "pdf_content", "at most once per turn").forEach { promised ->
            assertTrue("说明里少了「$promised」", promised in description)
        }
        val properties = function.getJSONObject("parameters").getJSONObject("properties")
        assertEquals(
            "PDF 取正文的方式只有三种",
            listOf("auto", "pages", "text"),
            properties.getJSONObject("pdf_content").getJSONArray("enum").stringValues(),
        )
        assertEquals("required only the path", setOf("path"), function.getJSONObject("parameters").requiredNames())
        assertEquals(DocumentPlan.MIN_PAGES, properties.getJSONObject("max_pages").getInt("minimum"))
        assertEquals(DocumentPlan.MAX_PAGES, properties.getJSONObject("max_pages").getInt("maximum"))
        // 页号与页数两条路共用；位图尺寸与段落游标各管一条，指错了模型就会往没有这一列的结果里找。
        listOf("start_page", "max_pages").forEach { shared ->
            val text = properties.getJSONObject(shared).getString("description")
            assertTrue("$shared 要说清两条 PDF 路都用", "document_page_text" in text && "document_pages" in text)
        }
        assertTrue(
            "start_char 现在两条正文路都用得上",
            "document_page_text" in properties.getJSONObject("start_char").getString("description"),
        )
        assertTrue(
            "long_edge_px 仍然只管画面那一条路",
            "document_pages only" in properties.getJSONObject("long_edge_px").getString("description"),
        )
    }

    private fun JSONArray.stringValues(): List<String> = (0 until length()).map(::getString)

    private fun readImageDescription(): String = function("read_image").getString("description")

    private fun function(name: String): JSONObject =
        (0 until CATALOG.length())
            .map(CATALOG::getJSONObject)
            .first { it.getJSONObject("function").getString("name") == name }
            .getJSONObject("function")

    private fun JSONObject.requiredNames(): Set<String> =
        optJSONArray("required")?.let { required -> (0 until required.length()).map(required::getString).toSet() }
            ?: emptySet()

    private fun names(terminalTools: Boolean, sensitiveReads: Boolean): Set<String> =
        AgentToolCatalog.build(
            terminalTools = terminalTools,
            browserTools = false,
            deviceDirectTools = false,
            deviceSensitiveReadTools = sensitiveReads,
            deviceSensitiveActionTools = false,
        ).toolNames()

    private fun JSONArray.toolNames(): Set<String> =
        (0 until length()).mapTo(mutableSetOf()) { index ->
            getJSONObject(index).getJSONObject("function").getString("name")
        }

    private companion object {
        val CATALOG = AgentToolCatalog.build(terminalTools = true, browserTools = false)
    }
}
