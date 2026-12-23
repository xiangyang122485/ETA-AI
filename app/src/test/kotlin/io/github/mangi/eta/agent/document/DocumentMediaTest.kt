package io.github.mangi.eta.agent.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 媒体台账这一层的离机验收。
 *
 * 这一层不读盘、不碰 Android 类型，条目名与字节头由调用方交进来，所以「哪些条目算一张图」
 * 「格式认不出怎么报」「引用对不上怎么报」「行数上限切在哪」每条判据都能在这里逐条钉住。
 * 断言看的都是模型拿到手的账目形状：行数、字节合计、认得出的格式名与像素尺寸、以及那几个各自独立的缺口计数。
 */
class DocumentMediaTest {
    /** 只有 `<容器>/media/` 下的条目算内容图；缩略图与目录项都不进台账。 */
    @Test
    fun onlyPartsUnderAMediaDirectoryAreLedgered() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                source("word/media/image1.png"),
                source("docProps/thumbnail.jpeg", jpeg(80, 60)),
                source("word/media/", ByteArray(0)),
                source("ppt/media/", ByteArray(0)),
                source("word/document.xml", "<?xml/>".toByteArray()),
            ),
        )
        assertEquals(
            listOf("word/media/image1.png"),
            inventory.rows.map { row -> row.part },
        )
        assertEquals(1, inventory.count)
        // 这个夹具里没有引用关系表，所以这一张是「没人引用」而不是「没有图」。
        assertEquals(1, inventory.unattributed)
    }

    /** 格式名一律从字节头来：条目名后缀是文档自己写的，与包里的字节对不对没人保证。 */
    @Test
    fun formatsComeFromTheBytesNotFromThePartName() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                DocumentMediaSource("word/media/image1.png", 900, gif(32, 16), listOf("正文")),
                DocumentMediaSource("word/media/cover.gif", 900, png(32, 16), listOf("正文")),
                DocumentMediaSource("word/media/odd.webp", 900, foreignBytes(), listOf("正文")),
            ),
        )
        assertEquals(
            listOf("GIF", "PNG", DocumentMediaPlan.FORMAT_UNRECOGNISED),
            inventory.rows.map { row -> row.format },
        )
        assertEquals(
            listOf(32 to 16, 32 to 16, null to null),
            inventory.rows.map { row -> row.widthPx to row.heightPx },
        )
    }

    /** `image10` 要排在 `image2` 之后：按条目名字符串排会把 10 塞到 2 前头，模型看到的页序因此倒着走。 */
    @Test
    fun rowsOrderMediaPartsNumericallyWithinEachContainer() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                source("word/media/image10.png"),
                source("word/media/image2.png"),
                source("word/media/image1.png"),
                source("word/media/logo.png"),
                source("ppt/media/image1.png"),
            ),
        )
        assertEquals(
            listOf(
                "ppt/media/image1.png",
                "word/media/image1.png",
                "word/media/image2.png",
                "word/media/image10.png",
                "word/media/logo.png",
            ),
            inventory.rows.map { row -> row.part },
        )
    }

    /** 上限切在送出的行上，不切在账目上：条数与字节合计数的仍是全部条目，否则这份包被读小了一张。 */
    @Test
    fun countAndTotalBytesCoverEveryPartWhileRowsStopAtTheCap() {
        val sources = (1..DocumentMediaPlan.MAX_MEDIA_ROWS + 1).map { index ->
            DocumentMediaSource("word/media/image$index.png", 1_000, png(8, 8), listOf("正文"))
        }
        val inventory = DocumentMediaPlan.inventory(sources)
        assertEquals(DocumentMediaPlan.MAX_MEDIA_ROWS, inventory.rows.size)
        assertEquals(DocumentMediaPlan.MAX_MEDIA_ROWS + 1, inventory.count)
        assertEquals(true, inventory.rowsCapped)
        assertEquals(1_000L * (DocumentMediaPlan.MAX_MEDIA_ROWS + 1), inventory.totalBytes)
        // 送出的最后一行仍是编号靠后的那张，不是排错序之后的第一张。
        assertEquals("word/media/image${DocumentMediaPlan.MAX_MEDIA_ROWS}.png", inventory.rows.last().part)
    }

    /** 「没人引用」与「我们对不上引用处」都归入同一个可报的数，但行数与条数不受它影响。 */
    @Test
    fun unattributedCountsTheRowsWithNoConsumerPlace() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                source("word/media/image1.png", usedBy = listOf("正文")),
                source("word/media/image2.png"),
                source("word/media/image3.png"),
            ),
        )
        assertEquals(2, inventory.unattributed)
        assertEquals(3, inventory.count)
        assertEquals(
            listOf(listOf("正文"), emptyList(), emptyList()),
            inventory.rows.map { row -> row.usedBy },
        )
    }

    /**
     * 「认不出是哪家格式」与「认出了但头不完整读不出尺寸」是两个数。
     *
     * 前者是 WebP、AVIF 或损坏条目，后者是 PNG 头被截断——压成一件会让模型以为两种都没救，
     * 而后者其实只缺尺寸，条目名与字节照样能用。
     */
    @Test
    fun unknownFormatAndUnreadableDimensionsAreSeparateCounts() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                DocumentMediaSource("word/media/image1.png", 120, png(8, 8).copyOf(20), emptyList()),
                DocumentMediaSource("word/media/image2.png", 120, foreignBytes(), emptyList()),
                DocumentMediaSource("word/media/image3.png", 120, png(8, 8), emptyList()),
            ),
        )
        assertEquals(listOf("PNG", DocumentMediaPlan.FORMAT_UNRECOGNISED, "PNG"), inventory.rows.map { row -> row.format })
        // 头被截断的那张认得出是 PNG 但量不出尺寸；WebP 那张连格式档都落不进四种里，两者不同数。
        assertEquals(listOf(null, null, 8), inventory.rows.map { row -> row.widthPx })
        assertEquals(1, inventory.dimensionsUnreadable)
        assertEquals(3, inventory.count)
    }

    /** 引用处的写法与正文段落的 `section` 同一个口径：同一份结果里，同一个地方不许有两种名字。 */
    @Test
    fun consumerLabelsNameTheReferencingPartInExistingCaliber() {
        listOf(
            "word/document.xml" to "正文",
            "word/header2.xml" to "页眉 2",
            "word/footer1.xml" to "页脚 1",
            "ppt/slides/slide3.xml" to "slide 3",
            "ppt/notesSlides/notesSlide2.xml" to "slide 2 的备注",
            "ppt/slideMasters/slideMaster1.xml" to "母版 1",
            "ppt/slideLayouts/slideLayout4.xml" to "版式 4",
        ).forEach { (part, expected) ->
            assertEquals(part, expected, DocumentMediaPlan.consumerLabel(part))
        }
        // 图表与母版样式表这些落点认不出来时回 null，不硬安到某一页上。
        listOf("ppt/charts/chart1.xml", "word/theme/theme1.xml", "ppt/presentation.xml").forEach { part ->
            assertNull(part, DocumentMediaPlan.consumerLabel(part))
        }
    }

    /**
     * 关系表里的目标按引用方所在目录排：同一份包里两处可以都有 `media/image1.png`，
     * 排错了就把两处并成一处——这是「表名靠关系表接而不是靠名字猜」的同一族。
     */
    @Test
    fun relTargetsResolveAgainstTheDirectoryOfTheReferencingPart() {
        assertEquals("ppt/media/image1.png", DocumentMediaPlan.resolveTarget("ppt/slides/slide3.xml", "../media/image1.png"))
        assertEquals("word/media/image2.png", DocumentMediaPlan.resolveTarget("word/document.xml", "./media/image2.png"))
        assertEquals("ppt/media/image9.png", DocumentMediaPlan.resolveTarget("ppt/slides/slide3.xml", ".././media/image9.png"))
        // 包外的写法一条也不接：那压根不是包里的条目。
        listOf("", "/ppt/media/image1.png", "http://example.com/a.png", "file:///C:/tmp/a.png").forEach { target ->
            assertNull(target, DocumentMediaPlan.resolveTarget("ppt/slides/slide3.xml", target))
        }
    }

    /**
     * 关系表条目要剥掉 `_rels` 目录与 `.rels` 后缀两层写法才拿到引用方。
     *
     * 只剥后缀会得到 `word/_rels/document.xml`，这个名字谁都认不出来，于是每一条引用都被静默判成
     * 「没人引用」：台账的行列数都对，落点全丢。
     */
    @Test
    fun relsPartsNameThePartThatReferencesThem() {
        listOf(
            "word/_rels/document.xml.rels" to "word/document.xml",
            "word/_rels/header1.xml.rels" to "word/header1.xml",
            "ppt/slides/_rels/slide2.xml.rels" to "ppt/slides/slide2.xml",
            "ppt/_rels/presentation.xml.rels" to "ppt/presentation.xml",
            // 包级关系表不指名某个正文部分：原样返回，落点认不出就是不登记，而不是登记到某页上。
            "_rels/.rels" to "_rels/.rels",
        ).forEach { (relsPart, expected) ->
            assertEquals(relsPart, expected, DocumentMediaPlan.relsConsumer(relsPart))
            assertEquals(relsPart, DocumentMediaPlan.consumerLabel(expected), DocumentMediaPlan.consumerLabel(DocumentMediaPlan.relsConsumer(relsPart)))
        }
        assertNull(DocumentMediaPlan.consumerLabel(DocumentMediaPlan.relsConsumer("_rels/.rels")))
        assertEquals("正文", DocumentMediaPlan.consumerLabel(DocumentMediaPlan.relsConsumer("word/_rels/document.xml.rels")))
        assertEquals("slide 2", DocumentMediaPlan.consumerLabel(DocumentMediaPlan.relsConsumer("ppt/slides/_rels/slide2.xml.rels")))
    }

    /** 字节头读不到（条目是空的或解压失败）也要留下一行：条数说的是包里有几个媒体条目，不是我们认出了几种格式。 */
    @Test
    fun unreadableHeadersKeepTheirRowAndFallIntoTheUnrecognisedFormat() {
        val inventory = DocumentMediaPlan.inventory(
            listOf(
                DocumentMediaSource("word/media/image1.png", 4_000, ByteArray(0), listOf("正文")),
                source("word/media/image2.png"),
            ),
        )
        assertEquals(2, inventory.count)
        assertEquals(listOf(DocumentMediaPlan.FORMAT_UNRECOGNISED, "PNG"), inventory.rows.map { row -> row.format })
        assertEquals(0, inventory.dimensionsUnreadable)
        // 字节合计取的是包内记录的解压后大小，与读到的头部字节数无关。
        assertEquals(4_000L + png(120, 60).size, inventory.totalBytes)
    }

    private fun source(part: String, header: ByteArray = png(120, 60), usedBy: List<String> = emptyList()) =
        DocumentMediaSource(part, header.size.toLong(), header, usedBy)

    private fun png(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(41)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()).copyInto(bytes, 0)
        byteArrayOf(0x0d, 0x0a, 0x1a, 0x0a).copyInto(bytes, 4)
        bytes.putBigEndian(8, 13)
        bytes[12] = 'I'.code.toByte()
        bytes[13] = 'H'.code.toByte()
        bytes[14] = 'D'.code.toByte()
        bytes[15] = 'R'.code.toByte()
        bytes.putBigEndian(16, width)
        bytes.putBigEndian(20, height)
        bytes[24] = 8
        bytes[25] = 6
        return bytes
    }

    private fun gif(width: Int, height: Int): ByteArray =
        byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()) +
            byteArrayOf(width.toByte(), (width ushr 8).toByte(), height.toByte(), (height ushr 8).toByte()) + ByteArray(10)

    private fun jpeg(width: Int, height: Int): ByteArray {
        val segment = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08,
            (height ushr 8).toByte(), height.toByte(),
            (width ushr 8).toByte(), width.toByte(), 0x03,
        ) + ByteArray(12)
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10) + ByteArray(14) + segment
    }

    private fun foreignBytes(): ByteArray = "RIFF".toByteArray() + byteArrayOf(20, 0, 0, 0) + "WEBPVP8 ".toByteArray()

    private fun ByteArray.putBigEndian(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }
}
