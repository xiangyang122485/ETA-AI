package io.github.mangi.eta.agent.nlp

import io.github.mangi.eta.agent.memory.MemoryTextTokenizer
import io.github.mangi.eta.agent.search.Bm25Index
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 系统分词增强的纯逻辑口径：整词切分只收窄查询侧，默认路径一寸不让。
 *
 * Binder 侧不在这里测（真机验收覆盖）：这里钉住的是"词表进来之后"的行为——
 * 跨词二字组被去掉、覆盖不齐的词表被拒、null 时与旧行为完全一致。
 */
class VivoNlpSegmentationTest {

    private data class Doc(val id: String, val text: String, val at: Long)

    @Test
    fun `整词切分不产跨词二字组`() {
        val plain = MemoryTextTokenizer.tokens("买路由器")
        assertTrue("默认二字组里有跨词的「买路」", "买路" in plain)

        val words = MemoryTextTokenizer.tokensForWords(listOf("买", "路由器"))
        assertFalse("整词表不该再产跨词的「买路」", "买路" in words)
        assertTrue("词内二字组「路由」「由器」仍在", "路由" in words && "由器" in words)
        assertTrue("单字仍在", "路" in words && "买" in words)
    }

    @Test
    fun `覆盖校验认字不认序之外的差异`() {
        assertTrue(VivoNlpSegmenter.coversQuery("买路由器", listOf("买", "路由器")))
        assertTrue(VivoNlpSegmenter.coversQuery("查 eta 日志", listOf("查", "eta", "日志")))
        // 丢字的词表（服务把「买」吃了）不能拿去收窄检索。
        assertFalse(VivoNlpSegmenter.coversQuery("买路由器", listOf("路由器")))
        // 加字的同样拒。
        assertFalse(VivoNlpSegmenter.coversQuery("买路由器", listOf("买", "路由器啊")))
        assertFalse(VivoNlpSegmenter.coversQuery("买路由器", emptyList()))
    }

    @Test
    fun `带词表时跨词噪音不再给分`() {
        val corpus = Bm25Index(
            items = listOf(
                Doc("a", "买路钱是旧小说的行话", 1L),
                Doc("b", "路由器坏了", 2L),
            ),
            fieldsOf = { listOf(it.text) },
            timeOf = { it.at },
            idOf = { it.id },
        )
        val query = "买路由器"
        val noisy = corpus.recall(query, 10_000L, 10, 0)
        val clean = corpus.recall(query, 10_000L, 10, 0, listOf("买", "路由器"))

        val noisyA = noisy.hits.first { it.item.id == "a" }.score
        val cleanA = clean.hits.first { it.item.id == "a" }.score
        assertTrue("去掉跨词「买路」后，蹭词的档案分数必须下降（$noisyA → $cleanA）", cleanA < noisyA)
    }

    @Test
    fun `词表路径不再把跨词二字组报成缺词`() {
        val corpus = Bm25Index(
            items = listOf(Doc("b", "路由器坏了", 1L)),
            fieldsOf = { listOf(it.text) },
            timeOf = { it.at },
            idOf = { it.id },
        )
        val query = "买路由器"
        val absent = corpus.recall(query, 10_000L, 10, 0).absentTerms
        assertTrue("默认路径把跨词的「买路」当整份语料缺词", "买路" in absent)
        val absentClean = corpus.recall(query, 10_000L, 10, 0, listOf("买", "路由器")).absentTerms
        assertFalse("整词路径不应再有「买路」这条缺席证据", "买路" in absentClean)
    }

    @Test
    fun `没有上下文就没有词表`() {
        // 单测进程里 EtaApp.serviceInstance 为 null：调用方拿到的必须是 null，检索退回原路径。
        assertNull(VivoNlpSegmenter.queryWords(null, "明天下午三点"))
    }
}
