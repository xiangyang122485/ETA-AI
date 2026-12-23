package io.github.mangi.eta.agent.document

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 图片规则层的离机验收：字节头认格式与宽高、上限、尺寸换算与错误归因。
 *
 * 这一层不读盘也不碰 Android 类型，所以每条判据都能在这里逐条钉住；
 * 位图尺寸只从头部读、不解码，因此"认对格式"与"量对尺寸"是两条各自能红的断言。
 */
class DocumentImageTest {
    @Test
    fun headersAreReadFromEachFormatsOwnLayout() {
        assertEquals(ImageHeader(ImageFormat.Png, 128, 96), DocumentImagePlan.headerOf(png(128, 96)))
        assertEquals(ImageHeader(ImageFormat.Jpeg, 640, 480), DocumentImagePlan.headerOf(jpeg(640, 480)))
        assertEquals(ImageHeader(ImageFormat.Gif, 200, 100), DocumentImagePlan.headerOf(gif(200, 100)))
        assertEquals(ImageHeader(ImageFormat.Bmp, 33, 77), DocumentImagePlan.headerOf(bmp(33, 77)))
    }

    /** BMP 的高度允许写成负数（top-down），取绝对值；头长 12 的老写法按 16 位字段读。 */
    @Test
    fun legacyAndTopDownBitmapHeadersStillGiveTheSameScale() {
        assertEquals(ImageHeader(ImageFormat.Bmp, 40, 24), DocumentImagePlan.headerOf(bmp(40, -24)))
        assertEquals(ImageHeader(ImageFormat.Bmp, 19, 11), DocumentImagePlan.headerOf(bmpCore(19, 11)))
    }

    /** 只认这四种；认出别家时要把名字念出来，模型才知道该转成什么。 */
    @Test
    fun foreignHeadersNameTheFormatTheyRecognise() {
        listOf(
            "webp-bytes" to "WebP",
            "tiff-little" to "TIFF",
            "tiff-big" to "TIFF",
            "heic-bytes" to "HEIF/HEIC",
            "svg-bytes" to "SVG",
        ).forEach { (kind, expectedLabel) ->
            val failure = expectFailure("WRITE_IMAGE_FORMAT_UNSUPPORTED") {
                DocumentImagePlan.headerOf(foreignBytes(kind))
            }
            assertTrue("$kind 没念出 $expectedLabel：${failure.message}", failure.message!!.contains(expectedLabel))
            ImageFormat.entries.forEach { allowed ->
                assertTrue(
                    "$kind 的错误里没列出允许的 $allowed.label：${failure.message}",
                    failure.message!!.contains(allowed.label),
                )
            }
        }
        // 谁都不像的字节不许被圆成"某家图片读不出尺寸"，那是两件不同的事。
        val unknown = expectFailure("WRITE_IMAGE_FORMAT_UNSUPPORTED") { DocumentImagePlan.headerOf(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)) }
        assertTrue(unknown.message.orEmpty().contains("头看着是").not())
    }

    /** 签名对了但头部残缺或字段非标准 ⇒ 另一条码：这一步还没排版，报"读不出宽高"才不误导。 */
    @Test
    fun truncatedHeadersAreAttributedSeparately() {
        val truncated = png(128, 96).copyOf(18)
        val failure = expectFailure("WRITE_IMAGE_HEADER_UNREADABLE") { DocumentImagePlan.headerOf(truncated) }
        assertTrue(failure.message!!.contains("PNG"))
        // 前缀是 PNG 但第一个块不是 IHDR：真实文件里是"被动过"的那一类，同样不能报成尺寸问题。
        expectFailure("WRITE_IMAGE_HEADER_UNREADABLE") { DocumentImagePlan.headerOf(png(128, 96).also { it[12] = 'X'.code.toByte() }) }
    }

    @Test
    fun impossibleDimensionsAreRefusedWithTheNumbersThatWereRead() {
        val zero = png(128, 96).apply { putBigEndian(16, 0) }
        val failure = expectFailure("WRITE_IMAGE_DIMENSION_IMPOSSIBLE") { DocumentImagePlan.headerOf(zero) }
        assertTrue(failure.message.orEmpty(), failure.message!!.contains("0×96"))
    }

    /** 没写宽度时按 96 DPI 折算；写了宽度就以它为准，两边都不改长宽比。 */
    @Test
    fun displayBoxKeepsTheAspectRatioAndFollowsOneSourceForUnits() {
        val header = ImageHeader(ImageFormat.Png, 960, 480)
        val natural = DocumentImagePlan.boxOf(header, requestedWidthMm = null, contentWidthMm = 300.0, contentHeightMm = 400.0)
        // 960 px ÷ 96 dpi × 25.4 = 254 mm，高度按比值 127 mm。
        assertEquals(254, natural.widthMm())
        assertEquals(127, natural.heightMm())
        assertEquals(254 * 36_000, natural.widthEmu)
        assertEquals(127 * 36_000, natural.heightEmu)

        val requested = DocumentImagePlan.boxOf(header, requestedWidthMm = 100, contentWidthMm = 300.0, contentHeightMm = 400.0)
        assertEquals(100, requested.widthMm())
        assertEquals(50, requested.heightMm())
    }

    /** 写的宽度超过可用正文宽度时夹住，夹完仍然等比——两边各夹一次会把图拉扁，而文件里看不出被拉过。 */
    @Test
    fun widthBeyondTheTextColumnIsCappedWithoutChangingRatio() {
        val header = ImageHeader(ImageFormat.Jpeg, 1_000, 500)
        val box = DocumentImagePlan.boxOf(header, requestedWidthMm = 260, contentWidthMm = 170.0, contentHeightMm = 240.0)
        assertEquals(170, box.widthMm())
        assertEquals(85, box.heightMm())
    }

    /** 矮胖图高过一页时由高度反推宽度：仍然等比，且不会比一页更高。 */
    @Test
    fun aTooTallImageIsScaledByHeightInsteadOfOverflowingThePage() {
        val header = ImageHeader(ImageFormat.Png, 100, 400)
        val box = DocumentImagePlan.boxOf(header, requestedWidthMm = 100, contentWidthMm = 170.0, contentHeightMm = 50.0)
        // 判据钉在 EMU 上：450_000 EMU 是 12.5 毫米，回执按整毫米报就是 13。
        // 盒子本身没被改，若在这里断言 12（截断）就等于把回执的取整口径混进了排版口径。
        assertEquals(1_800_000, box.heightEmu)
        assertEquals(450_000, box.widthEmu)
        assertEquals(50, box.heightMm())
        assertEquals(13, box.widthMm())
        assertEquals(0.25, box.widthEmu.toDouble() / box.heightEmu.toDouble(), 0.001)
    }

    /** PDF 用点、OOXML 用 EMU，但必须是同一次换算出来的同一个尺寸。 */
    @Test
    fun pointsAndEmuDescribeTheSamePhysicalSize() {
        val box = DocumentImagePlan.boxOf(ImageHeader(ImageFormat.Png, 360, 180), 100, 300.0, 400.0)
        assertEquals(100.0, box.widthEmu / 36_000.0, 0.001)
        assertEquals(box.widthEmu / 36_000.0 * 72.0 / 25.4, box.widthPt.toDouble(), 0.01)
        assertEquals(0.5, box.heightPt.toDouble() / box.widthPt.toDouble(), 0.01)
    }

    @Test
    fun requestsRejectPathsThatTheFileChannelCannotServe() {
        expectFailure("WRITE_IMAGE_PATH_MISSING") { DocumentImagePlan.requestOf(JSONObject().put("type", "image"), "blocks[0]") }
        expectFailure("WRITE_IMAGE_PATH_DENIED") { DocumentImagePlan.requestOf(JSONObject().put("path", "a/relative.png"), "blocks[0]") }
        expectFailure("WRITE_IMAGE_PATH_DENIED") {
            DocumentImagePlan.requestOf(JSONObject().put("path", "content://media/external/images/1"), "blocks[0]")
        }
        expectFailure("WRITE_IMAGE_WIDTH_INVALID") {
            DocumentImagePlan.requestOf(JSONObject().put("path", "/sdcard/a.png").put("width_mm", 0), "blocks[0]")
        }
        expectFailure("WRITE_FIELD_TOO_LONG") {
            DocumentImagePlan.requestOf(JSONObject().put("path", "/sdcard/a.png").put("alt", "字".repeat(DocumentImagePlan.MAX_ALT_CHARS + 1)), "blocks[0]")
        }
        // file:// 前缀与文件工具同一条口径：收下并去掉，不当成相对路径拒掉。
        assertEquals("/sdcard/a.png", DocumentImagePlan.requestOf(JSONObject().put("path", "file:///sdcard/a.png"), "blocks[0]").path)
        assertNull(DocumentImagePlan.requestOf(JSONObject().put("path", "/sdcard/a.png"), "blocks[0]").widthMm)
    }

    @Test
    fun bindingAppliesTheCountsAndByteBudgetsBeforeAnythingIsWritten() {
        val onePng = png(64, 32)
        val requests = (1..3).map { ImageRequest("/sdcard/it$it.png", alt = null, widthMm = null) }
        val bound = DocumentImagePlan.bind(
            requests = requests,
            bytesOf = { onePng },
            partPrefix = "word/media",
            contentWidthMm = 170.0,
            contentHeightMm = 240.0,
        )
        assertEquals(3, bound.size)
        assertEquals(
            listOf("word/media/image1.png", "word/media/image2.png", "word/media/image3.png"),
            bound.map { it.partName },
        )
        assertEquals(ImageFormat.Png, bound.first().header.format)

        // 张数上限按"不同的图"算：同一张引用两次只嵌一份，也不算两条。
        val repeated = DocumentImagePlan.bind(
            requests = List(4) { ImageRequest("/sdcard/same.png", null, null) },
            bytesOf = { onePng },
            partPrefix = "ppt/media",
            contentWidthMm = 300.0,
            contentHeightMm = 200.0,
        )
        assertEquals(1, repeated.size)
        assertEquals("ppt/media/image1.png", repeated.single().partName)

        val tooMany = (1..DocumentImagePlan.MAX_IMAGES_PER_CALL + 1).map { ImageRequest("/sdcard/it$it.png", null, null) }
        val countFailure = expectFailure("WRITE_IMAGE_LIMIT") {
            DocumentImagePlan.bind(tooMany, { onePng }, "word/media", 170.0, 240.0)
        }
        assertTrue(countFailure.message!!.contains("${tooMany.size}"))

        val oversized = expectFailure("WRITE_IMAGE_TOO_LARGE") {
            DocumentImagePlan.bind(
                requests = listOf(ImageRequest("/sdcard/big.png", null, null)),
                bytesOf = { ByteArray(DocumentImagePlan.MAX_IMAGE_BYTES + 1) },
                partPrefix = "word/media",
                contentWidthMm = 170.0,
                contentHeightMm = 240.0,
            )
        }
        assertTrue(oversized.message!!.contains("${DocumentImagePlan.MAX_IMAGE_BYTES + 1}"))

        val totalFailure = expectFailure("WRITE_IMAGE_TOTAL_TOO_LARGE") {
            DocumentImagePlan.bind(
                // 每张都恰好等于单张上限（那条不触发），且是真 PNG 头部：越线只能来自合计，而不是某一张读不出头。
                requests = (1..5).map { ImageRequest("/sdcard/it$it.png", null, null) },
                bytesOf = { png(64, 32) + ByteArray(DocumentImagePlan.MAX_IMAGE_BYTES - 41) },
                partPrefix = "word/media",
                contentWidthMm = 170.0,
                contentHeightMm = 240.0,
            )
        }
        assertTrue(totalFailure.message.orEmpty(), totalFailure.message!!.contains("第 5 张"))

        val unreadable = expectFailure("WRITE_IMAGE_UNREADABLE") {
            DocumentImagePlan.bind(
                requests = listOf(ImageRequest("/sdcard/gone.png", null, null)),
                bytesOf = { null },
                partPrefix = "word/media",
                contentWidthMm = 170.0,
                contentHeightMm = 240.0,
            )
        }
        assertTrue(unreadable.message!!.contains("一个字节都没写"))
    }

    /** 坏的那张在后，前面的也不许留下：整批要么全绑上，要么一条都不返回。 */
    @Test
    fun aLaterFailureLeavesNoPartialImageSet() {
        var reads = 0
        val bound = runCatching {
            DocumentImagePlan.bind(
                requests = (1..3).map { ImageRequest("/sdcard/it$it.png", null, null) },
                bytesOf = { request -> reads++; if (request.path.endsWith("3.png")) ByteArray(0) else png(64, 32) },
                partPrefix = "word/media",
                contentWidthMm = 170.0,
                contentHeightMm = 240.0,
            )
        }
        assertTrue(bound.isFailure)
        assertEquals(3, reads)
        val failure = expectFailure("WRITE_IMAGE_FORMAT_UNSUPPORTED") { bound.getOrThrow() }
        // 空文件要说得出「0 字节」：只报"不是允许的格式"会把它当成一张格式不对的图，而真正的问题是这条通道读到的是空的。
        assertTrue(failure.message.orEmpty(), failure.message!!.contains("共 0 字节"))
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

    private fun ByteArray.putBigEndian(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    private fun png(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(41)
        byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
            .copyInto(bytes, 0)
        byteArrayOf(0x0d, 0x0a, 0x1a, 0x0a).copyInto(bytes, 4)
        bytes.putBigEndian(8, 13)
        bytes[12] = 'I'.code.toByte()
        bytes[13] = 'H'.code.toByte()
        bytes[14] = 'D'.code.toByte()
        bytes[15] = 'R'.code.toByte()
        bytes.putBigEndian(16, width)
        bytes.putBigEndian(20, height)
        bytes[24] = 8 // bit depth
        bytes[25] = 6 // colour type
        return bytes
    }

    private fun jpeg(width: Int, height: Int): ByteArray {
        val segment = byteArrayOf(
            0xFF.toByte(), 0xC0.toByte(), // SOF0
            0x00, 0x11, // 段长 17（含自身）
            0x08, // 精度
            (height ushr 8).toByte(), height.toByte(),
            (width ushr 8).toByte(), width.toByte(),
            0x03, // 分量数
        ) + ByteArray(12)
        return byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10) +
            ByteArray(14) + segment
    }

    private fun gif(width: Int, height: Int): ByteArray =
        byteArrayOf('G'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), '8'.code.toByte(), '9'.code.toByte(), 'a'.code.toByte()) +
            byteArrayOf(width.toByte(), (width ushr 8).toByte(), height.toByte(), (height ushr 8).toByte()) + ByteArray(10)

    private fun bmp(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(54)
        bytes[0] = 'B'.code.toByte()
        bytes[1] = 'M'.code.toByte()
        bytes.putLittleEndian(14, 40)
        bytes.putLittleEndian(18, width)
        bytes.putLittleEndian(22, height)
        return bytes
    }

    private fun bmpCore(width: Int, height: Int): ByteArray {
        val bytes = ByteArray(40)
        bytes[0] = 'B'.code.toByte()
        bytes[1] = 'M'.code.toByte()
        bytes.putLittleEndian(14, 12)
        bytes[18] = width.toByte()
        bytes[19] = (width ushr 8).toByte()
        bytes[20] = height.toByte()
        bytes[21] = (height ushr 8).toByte()
        return bytes
    }

    private fun ByteArray.putLittleEndian(offset: Int, value: Int) {
        this[offset] = value.toByte()
        this[offset + 1] = (value ushr 8).toByte()
        this[offset + 2] = (value ushr 16).toByte()
        this[offset + 3] = (value ushr 24).toByte()
    }

    private fun foreignBytes(kind: String): ByteArray = when (kind) {
        "webp-bytes" -> "RIFF".toByteArray() + byteArrayOf(20, 0, 0, 0) + "WEBPVP8 ".toByteArray()
        "tiff-little" -> byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0) + ByteArray(12)
        "tiff-big" -> byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0, 42) + ByteArray(12)
        "heic-bytes" -> byteArrayOf(0x20, 0, 0, 0) + "ftypheic".toByteArray() + ByteArray(8)
        "svg-bytes" -> "<?xml version=\"1.0\"?><svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()
        else -> ByteArray(16)
    }
}
