package io.github.mangi.eta.agent.document

import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 读文档的规则层离机逐条测：容器判定、档位收拢、页区间、页面尺寸与正文游标。
 *
 * 这一层不解正文，所以两类最容易出的错只能在这里钉住：一是把「请求的起点没有内容」讲成
 * 「这里就是空的」，二是切断正文之后给的续读位置丢字符或重发。
 */
class DocumentPlanTest {
    @Test
    fun containerComesFromTheHeaderAndTheEntryNamesNotTheExtension() {
        assertEquals(DocumentFormat.Pdf, DocumentPlan.formatOf("%PDF-1.7".toByteArray(), null))
        assertEquals(DocumentFormat.LegacyOffice, DocumentPlan.formatOf(OLE_HEADER, null))
        assertEquals(DocumentFormat.Unknown, DocumentPlan.formatOf("<?xml".toByteArray(), null))
        // 压缩包只有条目名才能分清是哪一种，条目名没给就不能猜。
        assertEquals(DocumentFormat.Unknown, DocumentPlan.formatOf(ZIP_HEADER, null))
        assertEquals(
            DocumentFormat.Word,
            DocumentPlan.formatOf(ZIP_HEADER, listOf("[Content_Types].xml", "word/document.xml")),
        )
        assertEquals(
            DocumentFormat.Presentation,
            DocumentPlan.formatOf(ZIP_HEADER, listOf("ppt/presentation.xml", "ppt/slides/slide1.xml")),
        )
        assertEquals(DocumentFormat.Spreadsheet, DocumentPlan.formatOf(ZIP_HEADER, listOf("xl/workbook.xml")))
        // 是压缩包但不是办公文档：包里报出来的条目没有正文条目。
        assertEquals(DocumentFormat.Unknown, DocumentPlan.formatOf(ZIP_HEADER, listOf("AndroidManifest.xml", "classes.dex")))
    }

    @Test
    fun archiveProbeOnlyFiresForContainersThatStoreEntries() {
        assertTrue(DocumentPlan.looksLikeArchive(ZIP_HEADER))
        // 空包的中心目录头也算压缩包：后面要靠条目名判定，读不出条目才报"结构读不出来"。
        assertTrue(DocumentPlan.looksLikeArchive(byteArrayOf(0x50, 0x4B, 0x05, 0x06)))
        assertFalse(DocumentPlan.looksLikeArchive("%PDF-1.7".toByteArray()))
        assertFalse(DocumentPlan.looksLikeArchive(OLE_HEADER))
        assertFalse(DocumentPlan.looksLikeArchive(ByteArray(0)))
    }

    @Test
    fun requestedTiersAreClampedIntoTheDeclaredRange() {
        assertEquals(DocumentPlan.DEFAULT_PAGES, DocumentPlan.pageCount(null))
        assertEquals(DocumentPlan.MIN_PAGES, DocumentPlan.pageCount(0))
        assertEquals(DocumentPlan.MAX_PAGES, DocumentPlan.pageCount(DocumentPlan.MAX_PAGES + 9))
        assertEquals(DocumentPlan.DEFAULT_BLOCKS, DocumentPlan.blockCount(null))
        assertEquals(DocumentPlan.MIN_BLOCKS, DocumentPlan.blockCount(-3))
        assertEquals(DocumentPlan.MAX_BLOCKS, DocumentPlan.blockCount(Int.MAX_VALUE))
        assertEquals(DocumentPlan.PAGE_LONG_EDGE, DocumentPlan.pageLongEdge(null))
        assertEquals(DocumentPlan.MIN_PAGE_LONG_EDGE, DocumentPlan.pageLongEdge(120))
        assertEquals(DocumentPlan.PAGE_LONG_EDGE, DocumentPlan.pageLongEdge(99_999))
    }

    @Test
    fun pageWindowRefusesAStartPastTheEndInsteadOfWrappingToPageOne() {
        // 这一条是这条工具最容易说错的地方：悄悄从第 1 页开始，模型会以为请求的那一段真读到了。
        assertNull(DocumentPlan.pageWindow(totalPages = 5, startPage = 6, requestedPages = 3))
        assertNull(DocumentPlan.pageWindow(totalPages = 5, startPage = 99, requestedPages = 1))
        assertNull(DocumentPlan.pageWindow(totalPages = 0, startPage = 1, requestedPages = 1))
        assertNull(DocumentPlan.pageWindow(totalPages = 5, startPage = 1, requestedPages = 0))
        assertEquals(DocumentPageWindow(1, 3), DocumentPlan.pageWindow(5, startPage = null, requestedPages = 3))
        assertEquals(DocumentPageWindow(4, 5), DocumentPlan.pageWindow(5, startPage = 4, requestedPages = 3))
        // 页数还不知道时不裁上界：等真正取到页数再算。
        assertEquals(DocumentPageWindow(1, 3), DocumentPlan.pageWindow(null, startPage = null, requestedPages = 3))
        assertEquals(DocumentPageWindow(2, 2), DocumentPlan.pageWindow(5, startPage = 2, requestedPages = 1))
    }

    @Test
    fun renderSizeScalesThePageToTheRequestedLongEdgeAndKeepsTheRatio() {
        // A4 是 595×842 点：长边档 1600 必须真放大才够得着，否则这一路上字就是糊的。
        val enlarged = DocumentPlan.renderSize(595, 842, DocumentPlan.PAGE_LONG_EDGE)
        assertEquals(1600, enlarged.height)
        assertEquals(1131, enlarged.width)
        assertTrue("放大档给了小于 1 的倍数：$enlarged", enlarged.scale > 1.0)
        // 大页面压到档位，位图不会按自然尺寸长出去。
        val shrunk = DocumentPlan.renderSize(2400, 3200, DocumentPlan.PAGE_LONG_EDGE)
        assertEquals(1200, shrunk.width)
        assertEquals(1600, shrunk.height)
        assertTrue("缩小档给了大于 1 的倍数：$shrunk", shrunk.scale < 1.0)
        // 长请求低于可读下限的抬到下限。
        val floored = DocumentPlan.renderSize(595, 842, 100)
        assertEquals(DocumentPlan.MIN_PAGE_LONG_EDGE, floored.height)
        assertEquals(0 to 0, DocumentPlan.renderSize(0, 700, DocumentPlan.PAGE_LONG_EDGE).let { it.width to it.height })
        assertEquals(0 to 0, DocumentPlan.renderSize(700, -1, DocumentPlan.PAGE_LONG_EDGE).let { it.width to it.height })
        // 位图边长与页面点宽的比，和倍数对得上：对不上就是把页面裁了一块或留了一块白。
        val ratio = enlarged.width.toDouble() / 595.0
        assertTrue("宽与高的缩放不一致：$ratio 对 ${enlarged.scale}", kotlin.math.abs(ratio - enlarged.scale) < 0.01)
    }

    @Test
    fun wholeTextFitsInOneSliceAndClaimsNothingMore() {
        val blocks = listOf("第一段", "第二段", "第三段")
        val slice = DocumentPlan.takeText(blocks, startBlock = 0, maxBlocks = 3)
        assertEquals(blocks, slice.blocks.map { sent -> sent.text })
        assertEquals(0, slice.startBlock)
        assertEquals(9, slice.charsSent)
        assertNull(slice.nextStartBlock)
        assertFalse(slice.stoppedByBudget)
        slice.blocks.forEach { sent -> assertFalse("整段送出却标了截断：${sent.text}", sent.truncated) }
    }

    @Test
    fun blockCapStopsAtTheCountAndLeavesTheCursorAtTheNextBlock() {
        val blocks = (1..10).map { index -> "第 $index 段" }
        val slice = DocumentPlan.takeText(blocks, startBlock = 2, maxBlocks = 3)
        assertEquals(listOf("第 3 段", "第 4 段", "第 5 段"), slice.blocks.map { sent -> sent.text })
        assertEquals(listOf(2, 3, 4), slice.blocks.map { sent -> sent.blockIndex })
        assertEquals(5, slice.nextStartBlock)
        assertNull("整段都在本次送出，段内游标不该出现", slice.nextStartChar)
        assertFalse(slice.stoppedByBudget)
    }

    @Test
    fun oversizedBlockIsCutAtItsOwnCapAndIsTheLastOneSent() {
        val long = "字".repeat(DocumentPlan.MAX_BLOCK_CHARS + 7)
        val blocks = listOf("首段", long, "尾段")
        val slice = DocumentPlan.takeText(blocks, startBlock = 1, maxBlocks = 600, charBudget = 1_000_000)
        assertEquals("超长段只送一片", 1, slice.blocks.size)
        val sent = slice.blocks.single()
        assertEquals(long.substring(0, DocumentPlan.MAX_BLOCK_CHARS), sent.text)
        assertTrue(sent.truncated)
        assertEquals(long.length, sent.originalChars)
        assertEquals(1, sent.blockIndex)
        // 游标指着"这次没送出的第一个字符"：从这里接上，前一段的尾巴不会丢也不会重。
        assertEquals(1, slice.nextStartBlock)
        assertEquals(DocumentPlan.MAX_BLOCK_CHARS, slice.nextStartChar)
    }

    @Test
    fun charBudgetCutAlsoPointsInsideTheCutBlock() {
        val blocks = listOf("abcdefghij", "klmnopqrst")
        val slice = DocumentPlan.takeText(blocks, startBlock = 0, maxBlocks = 600, charBudget = 6)
        assertEquals(listOf("abcdef"), slice.blocks.map { sent -> sent.text })
        assertEquals(0, slice.nextStartBlock)
        assertEquals(6, slice.nextStartChar)
        assertFalse("停在段内已经有段内游标，不必再报预算到顶", slice.stoppedByBudget)
    }

    @Test
    fun budgetExhaustedAtABlockBoundaryStillLeavesACursor() {
        val blocks = listOf("abc", "def", "ghi")
        val slice = DocumentPlan.takeText(blocks, startBlock = 0, maxBlocks = 600, charBudget = 3)
        assertEquals(listOf("abc"), slice.blocks.map { sent -> sent.text })
        assertTrue(slice.stoppedByBudget)
        assertEquals(1, slice.nextStartBlock)
        assertNull(slice.nextStartChar)
    }

    @Test
    fun startCharResumesWhereTheLastSliceStopped() {
        val blocks = listOf("0123456789")
        val first = DocumentPlan.takeText(blocks, startBlock = 0, maxBlocks = 600, charBudget = 6)
        assertEquals("012345", first.blocks.single().text)
        assertEquals(6, first.nextStartChar)
        val second = DocumentPlan.takeText(
            blocks,
            startBlock = first.nextStartBlock!!,
            startChar = first.nextStartChar!!,
            maxBlocks = 600,
            charBudget = 6,
        )
        val resumed = second.blocks.single()
        assertEquals("6789", resumed.text)
        assertEquals(6, resumed.startChar)
        // 开头是接上一次送出的位置，不是这一段被切断：尾巴已经送完，不能再给游标。
        assertTrue("接读的段必须标截断，模型才知道这不是完整一段", resumed.truncated)
        assertNull("段尾已经送完，游标要停在这里", second.nextStartBlock)
        assertEquals("0123456789", first.blocks.single().text + resumed.text)
    }

    @Test
    fun resumingFromTheCursorsSendsEveryCharacterExactlyOnce() {
        val blocks = listOf(
            "短段",
            "x".repeat(DocumentPlan.MAX_BLOCK_CHARS * 2 + 5),
            "",
            "y".repeat(37),
            "尾段",
            "z".repeat(900),
        )
        val original = blocks.joinToString("")
        val rebuilt = StringBuilder()
        var startBlock = 0
        var startChar = 0
        var calls = 0
        while (true) {
            val slice = DocumentPlan.takeText(
                blocks,
                startBlock = startBlock,
                startChar = startChar,
                maxBlocks = 2,
                charBudget = 100,
            )
            calls += 1
            assertTrue("续读超过 400 趟还没走完，游标在原地打转", calls <= 400)
            if (slice.blocks.isEmpty()) {
                assertNull("一段内容都没送出却给了续读位置：照这个游标会永远读不到东西", slice.nextStartBlock)
            }
            slice.blocks.forEach { sent ->
                val source = blocks[sent.blockIndex]
                assertEquals(source.length, sent.originalChars)
                assertEquals(
                    "第 ${sent.blockIndex} 段送出的不是它该送的那一片",
                    source.substring(sent.startChar, sent.startChar + sent.text.length),
                    sent.text,
                )
                rebuilt.append(sent.text)
            }
            slice.nextStartChar?.let { char ->
                val cut = slice.blocks.last()
                assertEquals("段内游标必须落在本次最后一段上", slice.nextStartBlock, cut.blockIndex)
                assertEquals(char, cut.startChar + cut.text.length)
                assertTrue("被切断的段没有标截断", cut.truncated)
            }
            val next = slice.nextStartBlock ?: break
            assertTrue("游标越过了段落数却没有停下：next_start_block=$next", next < blocks.size)
            startBlock = next
            startChar = slice.nextStartChar ?: 0
        }
        assertEquals(original, rebuilt.toString())
        assertEquals(original.length, sliceChars(calls, rebuilt))
    }

    @Test
    fun startPastTheEndSendsNothingAndClaimsNothingMore() {
        val blocks = listOf("只有一段")
        val slice = DocumentPlan.takeText(blocks, startBlock = 9, maxBlocks = 3)
        assertEquals(emptyList<String>(), slice.blocks.map { sent -> sent.text })
        assertEquals(blocks.size, slice.startBlock)
        assertNull("起点已经在末尾之外，不能再报有续读", slice.nextStartBlock)
    }

    @Test
    fun emptyBlockIsSkippedWithoutEatingTheNextOne() {
        val blocks = listOf("", "有内容")
        val slice = DocumentPlan.takeText(blocks, startBlock = 0, maxBlocks = 1)
        assertEquals(listOf(1), slice.blocks.map { sent -> sent.blockIndex })
        assertEquals("有内容", slice.blocks.single().text)
        assertNull(slice.nextStartBlock)
    }

    @Test
    fun pageBudgetLetsTheFirstPageThroughEvenWhenItIsOverBudget() {
        // 第一页放行是唯一能给模型的保底：否则一页就超预算的文档会读出"零页成功"。
        assertTrue(DocumentPlan.pageFits(usedBytes = 0, pageBytes = 9_000_000, budgetBytes = 1_000))
        assertFalse(DocumentPlan.pageFits(usedBytes = 900, pageBytes = 900, budgetBytes = 1_000))
        assertTrue(DocumentPlan.pageFits(usedBytes = 900, pageBytes = 100, budgetBytes = 1_000))
    }

    @Test
    fun hasMorePagesNeedsAKnownTotalAndAPageAfterTheWindow() {
        assertFalse(DocumentPlan.hasMorePages(null, DocumentPageWindow(1, 1)))
        assertFalse(DocumentPlan.hasMorePages(3, DocumentPageWindow(1, 3)))
        assertTrue(DocumentPlan.hasMorePages(4, DocumentPageWindow(1, 3)))
        assertFalse("总页数读到 0 是不可用，不是读到底", DocumentPlan.hasMorePages(0, DocumentPageWindow(1, 1)))
    }

    @Test
    fun controlEntriesOverTheByteCapThrowInsteadOfHandingBackHalfAFile() {
        val file = zipOf("xl/workbook.xml" to "x".repeat(4096))
        ZipFile(file).use { zip ->
            val capped = runCatching { DocumentPlan.readEntry(zip, "xl/workbook.xml", maxBytes = 1024) }.exceptionOrNull()
            assertTrue("超过上限要报错，不能给半份：$capped", capped is IOException)
            assertEquals(4096, DocumentPlan.readEntry(zip, "xl/workbook.xml", maxBytes = 8192).size)
            assertNull("条目不在包里不给一个空流冒充读到了", DocumentPlan.openEntry(zip, "xl/worksheets/sheet9.xml"))
            val missing = runCatching { DocumentPlan.readEntry(zip, "word/document.xml") }.exceptionOrNull()
            assertTrue("缺条目要报缺哪一条：$missing", missing is IOException)
        }
        file.delete()
    }

    @Test
    fun tooManyEntriesIsReportedAsACappedScan() {
        val file = File.createTempFile("eta-doc-plan-many-", ".zip").apply { deleteOnExit() }
        ZipOutputStream(file.outputStream()).use { output ->
            (1..DocumentPlan.MAX_ZIP_NAMES_SCANNED + 5).forEach { index ->
                output.putNextEntry(ZipEntry("ppt/slides/slide$index.xml"))
                output.closeEntry()
            }
        }
        ZipFile(file).use { zip ->
            val scan = DocumentPlan.entryNames(zip)
            assertTrue(scan.capped)
            // 收不满全部条目名是设计，但已经收进来的必须真收进来，不能报了 capped 就把列表丢了。
            assertTrue(scan.names.contains("ppt/slides/slide1.xml"))
            assertEquals(DocumentPlan.MAX_ZIP_NAMES_SCANNED, scan.names.size)
        }
        file.delete()
    }

    @Test
    fun entryNameScanUnderTheCapClaimsNoLimit() {
        val file = zipOf("word/document.xml" to "<a/>", "ppt/presentation.xml" to "<b/>")
        ZipFile(file).use { zip ->
            val scan = DocumentPlan.entryNames(zip)
            assertFalse(scan.capped)
            assertEquals(2, scan.names.size)
        }
        file.delete()
    }

    /**
     * PDF 正文按页送出的三条规矩：合计预算切断时给得回续读位置、取不到正文的两种页各记各的，
     * 以及起点只作用于窗口第一页。
     *
     * 这一条路上没有"单段上限"，页是文档自己的分节，只有本次合计上限；
     * 所以最容易错的正是「把预算到顶当成文档读完了」，以及「把取字失败的页报成空白页」。
     */
    @Test
    fun pageTextCutsAtTheCallBudgetAndHandsBackWhereToResume() {
        val slice = DocumentPlan.takePageText(
            reads = listOf(pageText(1, "A".repeat(100)), pageText(2, "B".repeat(100))),
            charBudget = 150,
        )
        assertEquals(listOf(100, 50), slice.pages.map { sent -> sent.text.length })
        assertEquals(150, slice.charsSent)
        assertTrue("第二页被截到一半必须报截断", slice.pages.last().truncated)
        assertEquals(100, slice.pages.last().originalChars)
        assertEquals("续读位置指回被截的那一页", 2, slice.nextStartPage)
        assertEquals("续读位置是被截页里没送出的第一个字符", 50, slice.nextStartChar)
        assertTrue(slice.stoppedByBudget)
    }

    @Test
    fun pageTextStopsAtTheHeadOfTheNextPageWhenTheBudgetIsUsedUpExactly() {
        val slice = DocumentPlan.takePageText(
            reads = listOf(pageText(1, "a".repeat(4)), pageText(2, "b".repeat(4))),
            charBudget = 4,
        )
        assertEquals(1, slice.pages.size)
        assertEquals(2, slice.nextStartPage)
        assertNull("停在页首就不给字符游标：从这一页的第 0 个字符起本来就是续读点", slice.nextStartChar)
        assertTrue(slice.stoppedByBudget)
    }

    @Test
    fun pagesMissingTextKeepTheirTwoReasonsApartAndCostNothing() {
        // 预算 2 恰好等于两页正文的合计：取不到正文的两种页都不该占这份预算，否则会被挤到续读之外。
        val slice = DocumentPlan.takePageText(
            reads = listOf(
                pageText(1, "甲"),
                DocumentPlan.PageTextRead.WithoutText(2),
                DocumentPlan.PageTextRead.Unreadable(3),
                pageText(4, "乙"),
            ),
            charBudget = 2,
        )
        assertEquals(listOf(1, 4), slice.pages.map { sent -> sent.pageNumber })
        assertEquals(listOf(2), slice.withoutTextPages)
        assertEquals(listOf(3), slice.unreadablePages)
        assertNull("窗口读完，没有续读", slice.nextStartPage)
    }

    @Test
    fun pageTextStartCharAppliesOnlyToTheFirstPageOfTheWindow() {
        val slice = DocumentPlan.takePageText(
            reads = listOf(pageText(1, "abcdef"), pageText(2, "xyz")),
            startChar = 3,
            charBudget = 20,
        )
        assertEquals("def", slice.pages.first().text)
        assertEquals(3, slice.pages.first().startChar)
        assertTrue(slice.pages.first().truncated)
        assertEquals("第二页从头给出，起点不能跟着往后传", "xyz", slice.pages.last().text)
        assertEquals(0, slice.pages.last().startChar)
    }

    @Test
    fun pageTextStartCharIsDroppedWhenTheFirstPageHasNothingToGive() {
        // 起点落在没有文本层的页上：这个数对本页没有意义，留着它会削掉下一页的开头。
        val slice = DocumentPlan.takePageText(
            reads = listOf(DocumentPlan.PageTextRead.WithoutText(1), pageText(2, "hello")),
            startChar = 4,
            charBudget = 20,
        )
        assertEquals(listOf(1), slice.withoutTextPages)
        assertEquals("hello", slice.pages.single().text)
        assertEquals(0, slice.pages.single().startChar)
    }

    @Test
    fun pageTextStartCharAtThePageEndSkipsToTheNextPage() {
        val slice = DocumentPlan.takePageText(
            reads = listOf(pageText(1, "abc"), pageText(2, "d")),
            startChar = 3,
            charBudget = 20,
        )
        assertEquals("起点已经在页尾，不能再交出一个空串冒充这一页", listOf(2), slice.pages.map { sent -> sent.pageNumber })
        assertEquals("d", slice.pages.single().text)
        assertNull(slice.nextStartPage)
    }

    @Test
    fun pageTextResumesWithoutLosingOrRepeatingCharacters() {
        val texts = mapOf(1 to "a".repeat(25), 2 to "b".repeat(25), 3 to "c".repeat(7))
        val rebuilt = StringBuilder()
        var page = 1
        var char = 0
        var calls = 0
        while (page <= texts.size) {
            val slice = DocumentPlan.takePageText(
                reads = listOf(pageText(page, texts.getValue(page))),
                startChar = char,
                charBudget = 10,
            )
            assertTrue("单次送出的正文超了上限：${slice.charsSent}", slice.charsSent <= 10)
            slice.pages.forEach { sent -> rebuilt.append(sent.text) }
            calls += 1
            if (slice.nextStartPage == null) {
                page += 1
                char = 0
            } else {
                page = slice.nextStartPage
                char = slice.nextStartChar ?: 0
            }
        }
        assertEquals(texts.values.joinToString(""), rebuilt.toString())
        assertTrue("一趟就把三页读完，续读这条没测到：$calls 趟", calls > 1)
    }

    private fun pageText(pageNumber: Int, text: String) = DocumentPlan.PageTextRead.Text(pageNumber, text)

    private fun sliceChars(calls: Int, rebuilt: StringBuilder): Int = rebuilt.length.also {
        assertTrue("只走了一趟就把整份正文读完，游标这条没测到：$calls 趟", calls > 1)
    }

    private fun zipOf(vararg entries: Pair<String, String>): File {
        val file = File.createTempFile("eta-doc-plan-", ".zip").apply { deleteOnExit() }
        ZipOutputStream(file.outputStream()).use { output ->
            entries.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content.toByteArray())
                output.closeEntry()
            }
        }
        return file
    }

    private companion object {
        val ZIP_HEADER = byteArrayOf(0x50, 0x4B, 0x03, 0x04)

        val OLE_HEADER = byteArrayOf(
            0xD0.toByte(), 0xCF.toByte(), 0x11.toByte(), 0xE0.toByte(),
            0xA1.toByte(), 0xB1.toByte(), 0x1A.toByte(), 0xE1.toByte(),
        )
    }
}
