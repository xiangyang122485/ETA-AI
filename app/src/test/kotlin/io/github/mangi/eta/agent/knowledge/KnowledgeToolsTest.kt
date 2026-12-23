package io.github.mangi.eta.agent.knowledge

import java.io.File
import java.io.FileInputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 知识库四条工具动作的口径：非数字、越界、没登记的形状一律折成 INVALID_ARGUMENT，不悄悄换默认值。
 *
 * 最要紧的两条诚实性约束在这里钉死：待确认的资料确认前不参与召回、也不许被说成"已经收录"；
 * 查询词整库从没出现过时，要如实报"知识库未收录"，而不是让模型把"库里没有"讲成"世上没有"。
 */
class KnowledgeToolsTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val at = 1_700_000_000_000L

    private class Harness(val store: KnowledgeStore, val ingest: KnowledgeIngest, val tools: KnowledgeTools)

    private fun harness(
        webFetch: (JSONObject) -> JSONObject = {
            throw KnowledgeException("KNOWLEDGE_WEB_UNAVAILABLE", "本轮没有可用的网页抓取通道")
        },
    ): Harness {
        val store = KnowledgeStore(temporaryFolder.root)
        val ingest = KnowledgeIngest(store, webFetch) { at }
        return Harness(store, ingest, KnowledgeTools(store, ingest) { at })
    }

    private fun textFile(name: String, content: String): File =
        temporaryFolder.newFile(name).apply { writeText(content, Charsets.UTF_8) }

    private fun Harness.seedActive(name: String, content: String): KnowledgeDocument {
        val file = textFile(name, content)
        return ingest.file(name, "text/plain", file.absolutePath, KnowledgeOrigin.User) { FileInputStream(file) }
    }

    @Test
    fun searchFindsActiveChunksWithACitation() {
        val h = harness()
        h.seedActive("notes.txt", "路由器型号 XR500 的端口转发配置")

        val result = JSONObject(h.tools.search(JSONObject().put("query", "路由器")))

        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getInt("matched_total") >= 1)
        val hit = result.getJSONArray("hits").getJSONObject(0)
        assertTrue(hit.getString("text").contains("路由器"))
        assertTrue(hit.getString("title").isNotEmpty())
        assertTrue(hit.has("locator"))
        assertTrue(hit.has("document_id"))
    }

    @Test
    fun pendingDocumentsAreNotSearchableUntilConfirmed() {
        val h = harness()
        val file = textFile("agent.txt", "待确认的关键词内容")
        val ingested = JSONObject(h.tools.ingest(JSONObject().put("path", file.absolutePath)))
        assertTrue(ingested.getBoolean("ok"))
        val document = ingested.getJSONObject("document")
        assertEquals("pending", document.getString("status"))
        val docId = document.getString("id")

        val global = JSONObject(h.tools.search(JSONObject().put("query", "关键词")))
        assertEquals(0, global.getInt("matched_total"))
        assertEquals(1, global.getInt("knowledge_pending"))

        val scoped = JSONObject(h.tools.search(JSONObject().put("query", "关键词").put("document_id", docId)))
        assertEquals(0, scoped.getInt("matched_total"))
        assertTrue(scoped.getString("notice").contains("待确认"))

        h.store.confirmPending(docId, at)
        val after = JSONObject(h.tools.search(JSONObject().put("query", "关键词")))
        assertTrue("确认后必须能召回", after.getInt("matched_total") >= 1)
    }

    @Test
    fun searchScopedToADocumentOnlyReturnsThatDocument() {
        val h = harness()
        val a = h.seedActive("a.txt", "苹果是一种水果")
        h.seedActive("b.txt", "橘子也是一种水果")

        val scoped = JSONObject(h.tools.search(JSONObject().put("query", "水果").put("document_id", a.id)))
        assertTrue(scoped.getInt("matched_total") >= 1)
        val hits = scoped.getJSONArray("hits")
        for (i in 0 until hits.length()) {
            assertEquals(a.id, hits.getJSONObject(i).getString("document_id"))
        }

        val all = JSONObject(h.tools.search(JSONObject().put("query", "水果")))
        assertTrue("不限定资料时两份都该命中", all.getInt("matched_total") >= 2)
    }

    @Test
    fun searchWithAnUnknownDocumentIdFails() {
        val h = harness()
        h.seedActive("a.txt", "苹果")

        val result = JSONObject(h.tools.search(JSONObject().put("query", "苹果").put("document_id", "k_nope")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("KNOWLEDGE_NOT_FOUND", result.getString("code"))
    }

    @Test
    fun anEmptyQueryIsInvalid() {
        val result = JSONObject(harness().tools.search(JSONObject().put("query", "  ")))
        assertFalse(result.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
    }

    @Test
    fun aPunctuationOnlyQueryReportsUnsearchableInsteadOfSearching() {
        val h = harness()
        h.seedActive("a.txt", "苹果香蕉")

        val result = JSONObject(h.tools.search(JSONObject().put("query", "！！！")))

        assertTrue(result.getBoolean("ok"))
        assertTrue(result.getBoolean("query_unsearchable"))
        assertEquals(0, result.getInt("matched_total"))
    }

    @Test
    fun aTermNeverSeenInTheLibraryIsReportedAsAbsent() {
        val h = harness()
        h.seedActive("a.txt", "苹果香蕉")

        val result = JSONObject(h.tools.search(JSONObject().put("query", "西瓜")))

        assertTrue(result.getBoolean("ok"))
        assertEquals(0, result.getInt("matched_total"))
        assertTrue("缺词要如实列出", result.has("query_absent_terms"))
        assertTrue("不许把库里没有讲成世上没有", result.getString("notice").contains("未收录"))
    }

    @Test
    fun listReportsPendingCountAndFiltersByStatus() {
        val h = harness()
        h.seedActive("user.txt", "用户资料")
        val file = textFile("agent.txt", "Agent 资料")
        h.tools.ingest(JSONObject().put("path", file.absolutePath))

        val all = JSONObject(h.tools.list(JSONObject()))
        assertEquals(2, all.getInt("total"))
        assertEquals(1, all.getInt("knowledge_pending"))

        val pending = JSONObject(h.tools.list(JSONObject().put("status", "pending")))
        assertEquals(1, pending.getInt("total"))
        assertEquals("pending", pending.getJSONArray("documents").getJSONObject(0).getString("status"))

        val active = JSONObject(h.tools.list(JSONObject().put("status", "active")))
        assertEquals(1, active.getInt("total"))
    }

    @Test
    fun listWithAnUnregisteredStatusIsInvalid() {
        val result = JSONObject(harness().tools.list(JSONObject().put("status", "bogus")))
        assertFalse(result.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
    }

    @Test
    fun ingestRequiresExactlyOneOfPathOrUrl() {
        val h = harness()
        val neither = JSONObject(h.tools.ingest(JSONObject()))
        assertEquals("INVALID_ARGUMENT", neither.getString("code"))

        val both = JSONObject(h.tools.ingest(JSONObject().put("path", "/x.txt").put("url", "https://x")))
        assertEquals("INVALID_ARGUMENT", both.getString("code"))
    }

    @Test
    fun ingestRejectsRelativeAndMissingPaths() {
        val h = harness()
        val relative = JSONObject(h.tools.ingest(JSONObject().put("path", "relative.txt")))
        assertEquals("INVALID_ARGUMENT", relative.getString("code"))

        val missing = JSONObject(h.tools.ingest(JSONObject().put("path", File(temporaryFolder.root, "nope.txt").absolutePath)))
        assertEquals("INVALID_ARGUMENT", missing.getString("code"))
    }

    @Test
    fun ingestLocalFileLandsAsPendingAgentDocument() {
        val h = harness()
        val file = textFile("local.txt", "本地文件正文")

        val result = JSONObject(h.tools.ingest(JSONObject().put("path", file.absolutePath)))

        assertTrue(result.getBoolean("ok"))
        val document = result.getJSONObject("document")
        assertEquals("pending", document.getString("status"))
        assertEquals("agent", document.getString("origin"))
        assertTrue(result.getString("notice").contains("待确认"))
    }

    @Test
    fun ingestWebPageStoresASnapshotAsPending() {
        val h = harness {
            JSONObject().put("ok", true).put("text", "网页正文关键词").put("has_more", false)
                .put("title", "示例页").put("final_url", "https://example.com/a")
        }

        val result = JSONObject(h.tools.ingest(JSONObject().put("url", "https://example.com/a")))

        assertTrue(result.getBoolean("ok"))
        val document = result.getJSONObject("document")
        assertEquals("webpage", document.getString("format"))
        assertEquals("pending", document.getString("status"))
        assertEquals("https://example.com/a", document.getString("source"))
    }

    @Test
    fun ingestWebRejectsNonHttpSchemes() {
        val result = JSONObject(harness().tools.ingest(JSONObject().put("url", "ftp://example.com")))
        assertFalse(result.getBoolean("ok"))
        assertEquals("INVALID_ARGUMENT", result.getString("code"))
    }

    @Test
    fun ingestWebFetchFailurePropagatesItsCode() {
        val h = harness { JSONObject().put("ok", false).put("code", "FETCH_TIMEOUT").put("message", "超时") }

        val result = JSONObject(h.tools.ingest(JSONObject().put("url", "https://example.com")))

        assertFalse(result.getBoolean("ok"))
        assertEquals("FETCH_TIMEOUT", result.getString("code"))
    }

    @Test
    fun ingestingTheSameContentTwiceReturnsTheExistingDocument() {
        val h = harness()
        val file = textFile("dup.txt", "重复收录的内容")
        val first = JSONObject(h.tools.ingest(JSONObject().put("path", file.absolutePath)))
        val firstId = first.getJSONObject("document").getString("id")

        val second = JSONObject(h.tools.ingest(JSONObject().put("path", file.absolutePath)))

        assertFalse(second.getBoolean("ok"))
        assertEquals("KNOWLEDGE_DUPLICATE", second.getString("code"))
        assertEquals(firstId, second.getJSONObject("existing").getString("id"))
    }

    @Test
    fun deleteRemovesTheDocumentAndReportsMissingIdsHonestly() {
        val h = harness()
        val file = textFile("del.txt", "要删掉的资料")
        val docId = JSONObject(h.tools.ingest(JSONObject().put("path", file.absolutePath)))
            .getJSONObject("document").getString("id")

        val removed = JSONObject(h.tools.delete(JSONObject().put("id", docId)))
        assertTrue(removed.getBoolean("ok"))
        assertEquals(docId, removed.getJSONObject("removed").getString("id"))

        val again = JSONObject(h.tools.delete(JSONObject().put("id", docId)))
        assertFalse(again.getBoolean("ok"))
        assertEquals("KNOWLEDGE_NOT_FOUND", again.getString("code"))

        val empty = JSONObject(h.tools.delete(JSONObject()))
        assertEquals("INVALID_ARGUMENT", empty.getString("code"))
    }

    @Test
    fun outOfRangePagingIsInvalidInsteadOfSilentlyClamped() {
        val h = harness()
        assertEquals("INVALID_ARGUMENT", JSONObject(h.tools.search(JSONObject().put("query", "x").put("limit", 0))).getString("code"))
        assertEquals("INVALID_ARGUMENT", JSONObject(h.tools.search(JSONObject().put("query", "x").put("limit", 31))).getString("code"))
        assertEquals("INVALID_ARGUMENT", JSONObject(h.tools.search(JSONObject().put("query", "x").put("offset", -1))).getString("code"))
    }
}