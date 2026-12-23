package io.github.mangi.eta.agent.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切块是召回与引用的单位，这一层不碰 Android 也不读文件，上限与截断说明都能逐条钉死。
 *
 * 最容易出事的三处：小段合并到目标值（太大一次送出一整页无关正文）、超长段硬切时切点落在换行上
 * （拦腰截断比多占一点块空间更伤召回）、以及"没切完"必须如实报出而不是静默丢掉后面的正文。
 */
class KnowledgeChunkerTest {

    @Test
    fun mergesSmallSegmentsIntoOneChunkWithASpanningLocator() {
        val segments = (1..5).map { KnowledgeChunker.Segment("段$it", "$it" + "a".repeat(99)) }

        val result = KnowledgeChunker.chunk(segments)

        assertFalse(result.capped)
        assertEquals(1, result.chunks.size)
        assertEquals("段1–段5", result.chunks.single().locator)
        (1..5).forEach { assertTrue(result.chunks.single().text.contains("$it" + "a".repeat(99))) }
    }

    @Test
    fun splitsOnceTheMergedBufferWouldExceedTheTarget() {
        val segments = (1..20).map { KnowledgeChunker.Segment("段$it", "$it" + "a".repeat(99)) }

        val result = KnowledgeChunker.chunk(segments)

        assertFalse(result.capped)
        assertTrue("20 段共 2000 字，超过目标值必须切成多块", result.chunks.size >= 2)
        assertTrue(result.chunks.all { it.text.length <= KnowledgeChunker.MAX_CHUNK_CHARS })
        val joined = result.chunks.joinToString("\n") { it.text }
        (1..20).forEach { assertTrue("第 $it 段正文不许丢", joined.contains("$it" + "a".repeat(99))) }
    }

    @Test
    fun hardSplitsAnOversizedSegmentIntoNumberedParts() {
        val segments = listOf(KnowledgeChunker.Segment("第1页", "a".repeat(5_000)))

        val result = KnowledgeChunker.chunk(segments)

        assertFalse(result.capped)
        assertEquals(3, result.chunks.size)
        assertEquals(listOf(2_000, 2_000, 1_000), result.chunks.map { it.text.length })
        assertEquals(listOf("第1页·part1", "第1页·part2", "第1页·part3"), result.chunks.map { it.locator })
    }

    @Test
    fun prefersANewlineCutInTheBackPortionOfTheWindow() {
        val text = "a".repeat(1_500) + "\n" + "b".repeat(1_000)
        val segments = listOf(KnowledgeChunker.Segment("段1", text))

        val result = KnowledgeChunker.chunk(segments)

        assertEquals(2, result.chunks.size)
        assertTrue("切点该落在换行上，第一块以换行收尾", result.chunks[0].text.endsWith("\n"))
        assertEquals("b".repeat(1_000), result.chunks[1].text)
    }

    @Test
    fun stopsAtTheTotalCharCeilingAndSaysSo() {
        val segments = (1..3).map { KnowledgeChunker.Segment("段$it", "a".repeat(1_000_000)) }

        val result = KnowledgeChunker.chunk(segments)

        assertTrue("超过单份字数上限必须报截断", result.capped)
        assertTrue(result.capReason?.contains("字") == true)
        assertEquals(KnowledgeChunker.MAX_TOTAL_CHARS.toLong(), result.chunks.sumOf { it.text.length.toLong() })
        assertTrue(result.chunks.all { it.text.length <= KnowledgeChunker.MAX_CHUNK_CHARS })
    }

    @Test
    fun dropsBlankAndWhitespaceOnlySegments() {
        val segments = listOf(
            KnowledgeChunker.Segment("段1", "   "),
            KnowledgeChunker.Segment("段2", "正文"),
            KnowledgeChunker.Segment("段3", "\n\t"),
        )

        val result = KnowledgeChunker.chunk(segments)

        assertEquals(1, result.chunks.size)
        assertEquals("正文", result.chunks.single().text)
        assertEquals("段2", result.chunks.single().locator)
    }

    @Test
    fun paragraphsSplitOnBlankLinesWithOrdinalLocators() {
        val segments = KnowledgeChunker.paragraphs("第一段\n\n第二段\n\n\n第三段")

        assertEquals(3, segments.size)
        assertEquals(listOf("段1", "段2", "段3"), segments.map { it.locator })
        assertEquals(listOf("第一段", "第二段", "第三段"), segments.map { it.text })
    }

    @Test
    fun paragraphsWithoutBlankLinesStayASingleParagraph() {
        val text = listOf("第一行", "第二行", "第三行").joinToString("\n")

        val segments = KnowledgeChunker.paragraphs(text)

        assertEquals("空行才是分段信号，单换行文本归一段", 1, segments.size)
        assertEquals("段1", segments.single().locator)
        assertEquals(text, segments.single().text)
    }

    @Test
    fun paragraphsOfBlankTextYieldNothing() {
        assertTrue(KnowledgeChunker.paragraphs("   \n\n  \t ").isEmpty())
    }
}