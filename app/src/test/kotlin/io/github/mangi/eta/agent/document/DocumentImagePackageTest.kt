package io.github.mangi.eta.agent.document

import java.io.ByteArrayInputStream
import java.util.zip.ZipInputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 图片真的进包了吗：条目、内容类型、关系表与 DrawingML 四处逐条核对。
 *
 * 这一族的失败形状是「本家读手读得出来、Office 打开时弹『需要修复』」，也可能反过来——
 * 包结构完好但字节被重编码或尺寸按请求而非按实际排版报出去。因此每条断言都读文件里的那一份，
 * 不看绑定阶段的中间结果。
 *
 * 这一层不需要 Android 类型（OOXML 是纯字节），所以用普通 JVM 跑；PDF 那一条要系统解码器，归装机验收。
 */
class DocumentImagePackageTest {
    @Test
    fun wordCarriesTheOriginalBytesAndOneRelationshipPerDistinctImage() {
        val bytes = png(960, 480)
        val spec = DocumentWritePlan.parse(
            JSONObject()
                .put("path", "/out/with-image.docx")
                .put(
                    "blocks",
                    JSONArray()
                        .put(JSONObject().put("type", "paragraph").put("text", "正文"))
                        .put(JSONObject().put("type", "image").put("path", "/sdcard/a.png").put("alt", "示意图 甲 & <b>"))
                        .put(JSONObject().put("type", "image").put("path", "/sdcard/a.png")),
                ),
        )
        val images = bind(spec, "/sdcard/a.png" to bytes)
        assertEquals("同一个文件的两处写法各出一条：排版盒子按写法算", 2, images.size)
        assertEquals("但包内只存一条媒体条目，字节只读一遍", listOf("word/media/image1.png"), images.map { it.partName }.distinct())
        val payload = DocxWriter.write(spec, images)
        val parts = zipBytes(payload.bytes)

        assertArrayEquals("包里的字节与送进来的字节不是同一份（被重编码了）", bytes, parts["word/media/image1.png"])
        val types = parts["[Content_Types].xml"].text()
        assertTrue("位图扩展名没登记默认内容类型：$types", types.contains("""Extension="png""""))
        assertTrue(types.contains("""ContentType="image/png""""))

        val rels = parts["word/_rels/document.xml.rels"].text()
        assertTrue("图片关系指向了包内不存在的写法：$rels", rels.contains("""Target="media/image1.png""""))
        assertEquals("两张请求引用同一个文件，关系表只该有一条", 1, rels.split("image1.png").size - 1)

        val body = parts["word/document.xml"].text()
        assertEquals("两处引用该有两段 drawing", 2, body.split("<w:drawing>").size - 1)
        assertEquals("同一路径只嵌一份字节，因此两处 blip 用同一个关系号", 2, body.split("""r:embed="rId3"""").size - 1)
        assertTrue("两次放置的 docPr id 重复会让 Word 判文档有问题：$body", Regex("""wp:docPr id="1" """).containsMatchIn(body))
        assertTrue(Regex("""wp:docPr id="2" """).containsMatchIn(body))
        // alt 走 XML 属性：转义漏一半会把 descr 截断，转义过头会读回 &amp; 字面量。
        assertTrue("替代文字没进 descr 或没按属性写法转义：$body", body.contains("""descr="示意图 甲 &amp; &lt;b&gt;""""))

        assertEquals("回执该按放置次数出两行", 2, payload.placed.size)
        assertEquals("word/media/image1.png", payload.placed.first().location)
        assertEquals("同一张图在两处占的盒子相同", payload.placed.first().boxKey(), payload.placed.last().boxKey())
    }

    /** 记账与正文对不上时必须响，不能悄悄写一份没图的文件。 */
    @Test
    fun wordRefusesWhenTheLedgerDoesNotHaveTheImageTheBodyAsksFor() {
        val spec = DocumentWritePlan.parse(
            JSONObject()
                .put("path", "/out/missing.docx")
                .put("blocks", JSONArray().put(JSONObject().put("type", "image").put("path", "/sdcard/a.png"))),
        )
        val failure = expectFailure("WRITE_IMAGE_UNBOUND") { DocxWriter.write(spec, emptyList()) }
        assertTrue(failure.message.orEmpty(), failure.message!!.contains("/sdcard/a.png"))
    }

    /**
     * 幻灯片正文区在有无要点时是两块：图与文字同页时按比例缩到剩余区域，回执报缩过的那一盒。
     *
     * 报绑定时的自然盒就是「说明里的尺寸与实际排版不是一回事」那一族：模型按回执判断版式，而版式已经不是那个数。
     */
    @Test
    fun presentationReportsTheBoxThePictureActuallyGot() {
        val bytes = png(1_200, 600)
        val arguments = JSONObject()
            .put("path", "/out/deck.pptx")
            .put(
                "slides",
                JSONArray()
                    .put(JSONObject().put("title", "只有图的页").put("image", JSONObject().put("path", "/sdcard/a.png")))
                    .put(
                        JSONObject()
                            .put("title", "图文同页")
                            .put("bullets", JSONArray(listOf("要点甲", "要点乙")))
                            .put("notes", "讲稿")
                            .put("image", JSONObject().put("path", "/sdcard/a.png").put("width_mm", 300)),
                    ),
            )
        val spec = DocumentWritePlan.parse(arguments)
        val images = bind(spec, "/sdcard/a.png" to bytes)
        val payload = PptxWriter.write(spec, images)
        val parts = zipBytes(payload.bytes)

        assertEquals(2, payload.placed.size)
        assertEquals("ppt/slides/slide2.xml", payload.placed[0].location)
        assertEquals("ppt/slides/slide3.xml", payload.placed[1].location)
        val onlyPicture = payload.placed[0]
        val sharedWithBullets = payload.placed[1]
        // 图文同页时图只分到下半区（2_100_000 EMU ≈ 58 毫米），整页正文区是 4_900_000 ≈ 136 毫米：
        // 两页的高度差就是这一条的分野，报自然盒或报整页盒都会让模型按错的尺寸排版。
        assertEquals("写了 300 毫米就被夹，夹前夹后都要在回执里看得见", 300, sharedWithBullets.requestedWidthMm!!)
        assertTrue(
            "图文同页的图没缩到图区：整页 ${onlyPicture.widthMm}×${onlyPicture.heightMm} 对 图区 ${sharedWithBullets.widthMm}×${sharedWithBullets.heightMm}",
            sharedWithBullets.heightMm < onlyPicture.heightMm,
        )
        assertTrue("图区高度约 58 毫米，回执却给了 ${sharedWithBullets.heightMm}", sharedWithBullets.heightMm <= 59)
        assertTrue("整页正文区排版时高度应比图区宽裕：${onlyPicture.heightMm}", onlyPicture.heightMm > 100)
        val slide3 = parts["ppt/slides/slide3.xml"].text()
        val ext = Regex("""<p:pic>.*?<a:ext cx="(\d+)" cy="(\d+)"/>""", RegexOption.DOT_MATCHES_ALL).find(slide3)
        assertNotNull("第三页没有 <p:pic> 的排版盒：$slide3", ext)
        assertEquals(
            "文件里的盒子与回执报的宽度不是同一个数",
            sharedWithBullets.widthMm.toLong(),
            (ext!!.groupValues[1].toLong() + 18_000) / 36_000,
        )
        assertEquals(
            "文件里的盒子与回执报的高度不是同一个数",
            sharedWithBullets.heightMm.toLong(),
            (ext.groupValues[2].toLong() + 18_000) / 36_000,
        )

        assertArrayEquals("幻灯片里的字节与送进来的字节不是同一份", bytes, parts["ppt/media/image1.png"])
        val types = parts["[Content_Types].xml"].text()
        assertTrue("位图内容类型没登记：$types", types.contains("""Extension="png"""))
        val rels = parts["ppt/slides/_rels/slide3.xml.rels"].text()
        assertTrue("图片关系要相对本页指向上一级的 media：$rels", rels.contains("""Target="../media/image1.png""""))
        // 本页有备注，因此图片排在第三个关系号上；正文里的 r:embed 必须与它一致。
        assertTrue(rels.contains("""Id="rId3""""))
        assertTrue("正文引用的关系号在本页关系表里找不到出处：$slide3", slide3.contains("""r:embed="rId3""""))
        assertTrue("第三页没有 <p:pic>", slide3.contains("<p:pic>"))
        val cover = parts["ppt/slides/slide1.xml"].text()
        assertTrue("封面页不该带图：$cover", !cover.contains("<p:pic>"))
    }

    /**
     * 同一个文件写了两种宽度：字节只读一遍、包内只存一条媒体，但两处各有各的盒子与回执。
     *
     * 按路径合一条会让第二处静默拿到第一处的宽度，回执于是报出一个调用方从没写过的数——
     * 这一条钉住那条分界：共用的是字节，不共用的是排版。
     */
    @Test
    fun oneFileWithTwoWidthsSharesBytesButNotItsBox() {
        val bytes = png(1_200, 600)
        val spec = DocumentWritePlan.parse(
            JSONObject()
                .put("path", "/out/two-widths.docx")
                .put(
                    "blocks",
                    JSONArray()
                        .put(JSONObject().put("type", "image").put("path", "/sdcard/a.png").put("width_mm", 120))
                        .put(JSONObject().put("type", "image").put("path", "/sdcard/a.png").put("width_mm", 60)),
                ),
        )
        var reads = 0
        val layout = DocumentWritePlan.imageLayout(spec)
        val images = DocumentImagePlan.bind(
            requests = DocumentWritePlan.imageRequests(spec),
            bytesOf = { reads++; bytes },
            partPrefix = layout.partPrefix,
            contentWidthMm = layout.contentWidthMm,
            contentHeightMm = layout.contentHeightMm,
        )
        assertEquals("同一个文件被两处引用，字节只该从通道取一次", 1, reads)
        assertEquals("两处写法不同就要各出一条", 2, images.size)
        assertEquals("但包内只存一条媒体条目", listOf("word/media/image1.png"), images.map { it.partName }.distinct())
        val payload = DocxWriter.write(spec, images)
        val parts = zipBytes(payload.bytes)

        val body = parts["word/document.xml"].text()
        assertEquals("两处引用该有两段 drawing", 2, body.split("<w:drawing>").size - 1)
        assertEquals("共用一条媒体因此两处共用一个关系号", 2, body.split("""r:embed="rId3"""").size - 1)
        val rels = parts["word/_rels/document.xml.rels"].text()
        assertEquals("同一路径只该有一条图片关系", 1, rels.split("media/image1.png").size - 1)
        val extents = Regex("""<wp:extent cx="(\d+)" cy="(\d+)"/>""")
            .findAll(body)
            .map { it.groupValues[1].toLong() to it.groupValues[2].toLong() }
            .toList()
        assertEquals("两段盒子必须是各自宽度算出来的那两对数", listOf(4_320_000L to 2_160_000L, 2_160_000L to 1_080_000L), extents)
        assertEquals(listOf(120, 60), payload.placed.map { it.requestedWidthMm })
        assertEquals(listOf(120, 60), payload.placed.map { it.widthMm })
        assertEquals(listOf(60, 30), payload.placed.map { it.heightMm })
    }

    @Test
    fun presentationRefusesWhenTheLedgerDoesNotHaveTheImageTheSlideAsksFor() {
        val spec = DocumentWritePlan.parse(
            JSONObject()
                .put("path", "/out/deck2.pptx")
                .put("slides", JSONArray().put(JSONObject().put("title", "一页").put("image", JSONObject().put("path", "/sdcard/a.png")))),
        )
        expectFailure("WRITE_IMAGE_UNBOUND") { PptxWriter.write(spec, emptyList()) }
    }

    /** xlsx 不嵌图：这一条在解析阶段就该响，而不是读完字节后什么都不写。 */
    @Test
    fun spreadsheetRefusesImagesBeforeTheirBytesAreRead() {
        val failure = expectFailure("WRITE_IMAGE_CONTAINER_UNSUPPORTED") {
            DocumentWritePlan.parse(
                JSONObject()
                    .put("path", "/out/book.xlsx")
                    .put("sheets", JSONArray().put(JSONObject().put("name", "表一")))
                    .put("blocks", JSONArray().put(JSONObject().put("type", "image").put("path", "/sdcard/a.png"))),
            )
        }
        assertTrue(failure.message.orEmpty(), failure.message!!.contains("/sdcard/a.png"))
    }

    /** 每种容器的正文区只在这一处定义：绑定与写手取同一个盒子，同一张图换容器才不会变大小。 */
    @Test
    fun eachContainerOwnsExactlyOneContentBoxForImages() {
        val docx = DocumentWritePlan.parse(JSONObject().put("path", "/out/a.docx").put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "字"))))
        val pptx = DocumentWritePlan.parse(JSONObject().put("path", "/out/a.pptx").put("slides", JSONArray().put(JSONObject().put("title", "页"))))
        val pdf = DocumentWritePlan.parse(JSONObject().put("path", "/out/a.pdf").put("blocks", JSONArray().put(JSONObject().put("type", "paragraph").put("text", "字"))))

        assertEquals("word/media", DocumentWritePlan.imageLayout(docx).partPrefix)
        assertEquals("ppt/media", DocumentWritePlan.imageLayout(pptx).partPrefix)
        assertEquals("", DocumentWritePlan.imageLayout(pdf).partPrefix)

        // docx 与 pdf 用同一张纸、同一套页边距：两处算出的正文宽度必须相等，否则同一张图换个容器就变了大小。
        val docxLayout = DocumentWritePlan.imageLayout(docx)
        val pdfLayout = DocumentWritePlan.imageLayout(pdf)
        assertEquals(docxLayout.contentWidthMm, pdfLayout.contentWidthMm, 0.001)
        assertEquals(docxLayout.contentHeightMm, pdfLayout.contentHeightMm, 0.001)
        assertTrue(
            "幻灯片画布比 A4 正文宽，正文区若反而更窄说明取错了盒子：${DocumentWritePlan.imageLayout(pptx).contentWidthMm} 对 ${docxLayout.contentWidthMm}",
            DocumentWritePlan.imageLayout(pptx).contentWidthMm > docxLayout.contentWidthMm,
        )

        val xlsx = DocumentWritePlan.parse(JSONObject().put("path", "/out/a.xlsx").put("sheets", JSONArray().put(JSONObject().put("name", "表一"))))
        expectFailure("WRITE_IMAGE_CONTAINER_UNSUPPORTED") { DocumentWritePlan.imageLayout(xlsx) }
    }

    /** 回执的每一列都要能在文件里核对，因此列名与列义只在这一定义一次。 */
    @Test
    fun placedImageJsonCarriesBothTheRequestedAndTheUsedSize() {
        val image = DocumentImagePlan.bind(
            requests = listOf(ImageRequest("/sdcard/a.png", alt = "甲", widthMm = 260)),
            bytesOf = { png(1_200, 600) },
            partPrefix = "word/media",
            contentWidthMm = 170.0,
            contentHeightMm = 240.0,
        ).single()
        val json = PlacedImage.of(image, image.partName, image.box).json()
        assertEquals(170, json.getInt("width_mm"))
        assertEquals(260, json.getInt("requested_width_mm"))
        assertEquals(1_200, json.getInt("width_px"))
        assertEquals(85, json.getInt("height_mm"))
        assertEquals("甲", json.getString("alt"))
        assertEquals("PNG", json.getString("format"))
        assertEquals(png(1_200, 600).size, json.getInt("bytes"))
    }

    /** 过大与读不到是两件事：工具层先用 stat 判字节数，这条消息必须与 bind 里那一条同源。 */
    @Test
    fun theSizeCheckSharesItsMessageWithTheBindingLoop() {
        val fromCheck = expectFailure("WRITE_IMAGE_TOO_LARGE") {
            DocumentImagePlan.checkSize("/sdcard/a.png", DocumentImagePlan.MAX_IMAGE_BYTES.toLong() + 1)
        }
        val fromBinding = expectFailure("WRITE_IMAGE_TOO_LARGE") {
            DocumentImagePlan.bind(
                requests = listOf(ImageRequest("/sdcard/a.png", null, null)),
                bytesOf = { ByteArray(DocumentImagePlan.MAX_IMAGE_BYTES + 1) },
                partPrefix = "word/media",
                contentWidthMm = 170.0,
                contentHeightMm = 240.0,
            )
        }
        assertEquals(fromBinding.message, fromCheck.message)
        // 恰好等于上限不是超限：这条夹住的是"多大算大"，别把边界判成越界。
        DocumentImagePlan.checkSize("/sdcard/a.png", DocumentImagePlan.MAX_IMAGE_BYTES.toLong())
    }

    private fun bind(spec: DocumentWriteSpec, vararg files: Pair<String, ByteArray>): List<EmbeddedImage> {
        val layout = DocumentWritePlan.imageLayout(spec)
        return DocumentImagePlan.bind(
            requests = DocumentWritePlan.imageRequests(spec),
            bytesOf = { request -> files.firstOrNull { it.first == request.path }?.second },
            partPrefix = layout.partPrefix,
            contentWidthMm = layout.contentWidthMm,
            contentHeightMm = layout.contentHeightMm,
        )
    }

    private fun zipBytes(bytes: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) out[entry.name] = zip.readBytes()
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return out
    }

    private fun ByteArray?.text(): String {
        assertNotNull("包里没有这一条目", this)
        return String(this!!, Charsets.UTF_8)
    }

    private fun PlacedImage.boxKey(): String = "${widthMm}x$heightMm"

    private fun assertArrayEquals(message: String, expected: ByteArray, actual: ByteArray?) {
        assertNotNull("$message（条目不存在）", actual)
        assertTrue("$message：期望 ${expected.size} 字节，实际 ${actual!!.size} 字节", expected.contentEquals(actual))
    }

    private fun expectFailure(expectedCode: String, block: () -> Unit): DocumentSpecException {
        try {
            block()
        } catch (failure: DocumentSpecException) {
            assertEquals("错误码不对：${failure.message}", expectedCode, failure.code)
            return failure
        }
        fail("这一条本应被拒绝（$expectedCode），但它成功了")
        error("unreachable")
    }

    /** 头部齐全的 PNG：写手只带过字节，因此这一份不需要是可视内容。 */
    private fun png(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(41)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()).copyInto(bytes, 0)
        byteArrayOf(0x0d, 0x0a, 0x1a, 0x0a).copyInto(bytes, 4)
        bytes.putBigEndian(8, 13)
        "IHDR".toByteArray(Charsets.ISO_8859_1).copyInto(bytes, 12)
        bytes.putBigEndian(16, width)
        bytes.putBigEndian(20, height)
        bytes[24] = 8
        bytes[25] = 6
        return bytes
    }

    private fun ByteArray.putBigEndian(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }
}
