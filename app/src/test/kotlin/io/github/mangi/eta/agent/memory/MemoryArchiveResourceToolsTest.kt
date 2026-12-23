package io.github.mangi.eta.agent.memory

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONObject

/**
 * 模型看到的资源口径：待确认的不算召回结果、回执里给得出"还有几条等你"，
 * 确认后才带路径和读法回来；副本丢了就如实说不可用，不许继续暗示"记住的图还在"。
 */
class MemoryArchiveResourceToolsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val now = 1_700_000_000_000L

    @Test
    fun aPendingResourceIsCountedButNeverRecalledUntilConfirmed() {
        val archive = store()
        val tools = MemoryArchiveTools(archive) { now }
        val manual = File(temporaryFolder.root, "router-manual.pdf").apply { writeText("manual") }

        val written = JSONObject(
            tools.remember(
                JSONObject()
                    .put("text", "这份路由器手册以后调端口映射会反复查")
                    .put(
                        "resource",
                        JSONObject()
                            .put("type", "file")
                            .put("path", manual.absolutePath)
                            .put("mime", "application/pdf"),
                    ),
            ),
        )

        assertTrue("资源要先收下再等确认：" + written.opt("message"), written.getBoolean("ok"))
        assertEquals("pending", written.getJSONObject("entry").getString("status"))
        assertEquals(1, written.getInt("pending_resources"))
        assertTrue(
            "回执必须说明确认前不参与召回：" + written.optString("notice"),
            written.getString("notice").contains("待确认"),
        )

        val before = JSONObject(tools.recall(JSONObject()))
        assertEquals("待确认条目不许出现在召回结果里", 0, before.getInt("matched_total"))
        assertEquals(1, before.getInt("pending_resources"))

        val entryId = written.getJSONObject("entry").getString("id")
        archive.confirmPending(entryId, now + 1)

        val after = JSONObject(tools.recall(JSONObject().put("query", "路由器")))
        assertEquals(1, after.getInt("matched_total"))
        assertEquals(0, after.getInt("pending_resources"))
        val resource = after.getJSONArray("entries").getJSONObject(0).getJSONObject("resource")
        assertEquals("file", resource.getString("type"))
        assertEquals("router-manual.pdf", resource.getString("title"))
        assertEquals("application/pdf", resource.getString("mime"))
        assertTrue("确认后副本应当可读：" + resource, resource.getBoolean("available"))
        assertEquals("read_document or read_file", resource.getString("how_to_read"))
        assertTrue(
            "索引给的是私有副本路径",
            resource.getString("path").replace('\\', '/').contains("memory/resources"),
        )
    }

    @Test
    fun aMissingCopyIsReportedAsUnavailable() {
        val archive = store()
        val tools = MemoryArchiveTools(archive) { now }
        val source = File(temporaryFolder.root, "photo.png").apply {
            writeBytes(pngBytes())
        }
        val written = JSONObject(
            tools.remember(
                JSONObject()
                    .put("text", "这张照片是包装盒上的型号标签，以后核对参数会看")
                    .put(
                        "resource",
                        JSONObject()
                            .put("type", "image")
                            .put("path", source.absolutePath),
                    ),
            ),
        )
        val entryId = written.getJSONObject("entry").getString("id")
        archive.confirmPending(entryId, now + 1)
        val storedPath = archive.entries().single().resource!!.locator
        assertTrue(File(storedPath).isFile)

        assertTrue(File(storedPath).delete())

        val recalled = JSONObject(tools.recall(JSONObject().put("query", "包装盒")))
        val resource = recalled.getJSONArray("entries").getJSONObject(0).getJSONObject("resource")
        assertFalse("副本没了就不许再说可用", resource.getBoolean("available"))
        assertEquals("read_image", resource.getString("how_to_read"))
    }

    @Test
    fun aFileThatIsNotReallyAnImageIsRefusedByItsHeader() {
        val archive = store()
        val tools = MemoryArchiveTools(archive) { now }
        val fake = File(temporaryFolder.root, "fake.png").apply {
            writeText("actually plain text")
        }

        val result = JSONObject(
            tools.remember(
                JSONObject()
                    .put("text", "这张图是接口返回的示例响应")
                    .put(
                        "resource",
                        JSONObject()
                            .put("type", "image")
                            .put("path", fake.absolutePath),
                    ),
            ),
        )

        assertFalse("扩展名是 png 不代表它是图：" + result.opt("message"), result.getBoolean("ok"))
        assertEquals("MEMORY_RESOURCE_NOT_IMAGE", result.getString("code"))
        assertEquals(0, archive.entries().size)
        assertFalse(
            "被拒的资源不许留在私有目录里",
            File(temporaryFolder.root, "memory/resources").listFiles()?.any { it.isFile } == true,
        )
    }

    @Test
    fun inconsistentResourceArgumentsComeBackAsInvalidArgument() {
        val tools = MemoryArchiveTools(store()) { now }
        val local = File(temporaryFolder.root, "local.txt").apply { writeText("local") }
        val invalid = listOf(
            "链接却给了 path" to JSONObject()
                .put("type", "link")
                .put("url", "https://example.com")
                .put("path", local.absolutePath),
            "本地文件却给了 url" to JSONObject()
                .put("type", "file")
                .put("path", local.absolutePath)
                .put("url", "https://example.com"),
            "相对路径" to JSONObject()
                .put("type", "file")
                .put("path", "relative/local.txt"),
            "没有 type" to JSONObject().put("path", local.absolutePath),
            "未知 type" to JSONObject().put("type", "video").put("path", local.absolutePath),
        )

        invalid.forEach { (what, resource) ->
            val result = JSONObject(
                tools.remember(JSONObject().put("text", "这张图以后改版还要再看").put("resource", resource)),
            )
            assertFalse("$what 不该被收下：" + result.opt("message"), result.optBoolean("ok", true))
            assertEquals("$what 该报参数无效", "INVALID_ARGUMENT", result.getString("code"))
        }
        assertEquals(0, store().entries().size)
    }

    @Test
    fun aSensitiveReasonNeverBecomesAResourceEntry() {
        val archive = store()
        val tools = MemoryArchiveTools(archive) { now }
        val file = File(temporaryFolder.root, "config.txt").apply { writeText("config") }

        val result = JSONObject(
            tools.remember(
                JSONObject()
                    .put("text", "接口示例里的密钥是 sk-abcdefgh12345678，以后照着填")
                    .put(
                        "resource",
                        JSONObject()
                            .put("type", "file")
                            .put("path", file.absolutePath),
                    ),
            ),
        )

        assertEquals("MEMORY_SENSITIVE_CONTENT", result.getString("code"))
        assertEquals(0, archive.entries().size)
    }

    private fun store(): MemoryArchiveStore = MemoryArchiveStore(File(temporaryFolder.root, "case"))

    private fun pngBytes(): ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) +
            "fake-body".toByteArray()
}
