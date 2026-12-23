package io.github.mangi.eta.agent.document

import org.json.JSONObject
import kotlin.math.roundToLong

/**
 * 图片进文档的规则层：认格式、量字节、定尺寸。
 *
 * 与 [DocumentWritePlan] 同一套立场：这一层不碰 Android 类型也不读盘，字节的取法由调用方给一条
 * `(String) -> ByteArray?`，所以"这张图能不能进这份文档"的每条判据都能离机逐条测；
 * 目录里写出的格式白名单、张数与字节上限都从这里念出去，两处不是各存一份。
 */
internal enum class ImageFormat(
    val partExtension: String,
    val contentType: String,
    val label: String,
) {
    Png("png", "image/png", "PNG"),
    Jpeg("jpg", "image/jpeg", "JPEG"),
    Gif("gif", "image/gif", "GIF"),
    Bmp("bmp", "image/bmp", "BMP"),
    ;

    companion object {
        /** 白名单只在这一处定义；目录说明、错误消息与这里的判据念同一份。 */
        val ALLOWED_LABELS: String = entries.joinToString("、") { it.label }

        /**
         * 只做"是不是这四种之一"，不读尺寸：写侧要靠它拒绝，读侧要靠它给媒体条目报格式名。
         *
         * 认不出来时写侧还要把别家格式的名字念出来（见 `describeForeignHeader`），读侧只需要一个
         * "认不出"的分档，因此这里不抛异常：同一份判据两处用，格式表不会长出一新一旧两份。
         */
        fun detect(header: ByteArray): ImageFormat? = when {
            header.size >= 12 &&
                header[0].toInt() and 0xff == 0x89 && header[1] == 'P'.code.toByte() &&
                header[2] == 'N'.code.toByte() && header[3] == 'G'.code.toByte() -> Png

            header.size >= 3 &&
                header[0].toInt() and 0xff == 0xFF && header[1].toInt() and 0xff == 0xD8 &&
                header[2].toInt() and 0xff == 0xFF -> Jpeg

            header.size >= 6 && String(header, 0, 6, Charsets.ISO_8859_1) in setOf("GIF87a", "GIF89a") -> Gif

            header.size >= 2 && header[0] == 'B'.code.toByte() && header[1] == 'M'.code.toByte() -> Bmp

            else -> null
        }
    }
}

/** 一张图的字节头读数：格式与像素宽高，宽高至少为 1。 */
internal data class ImageHeader(val format: ImageFormat, val widthPx: Int, val heightPx: Int)

/**
 * 一次显示用的盒子，单位各自固定：OOXML 用 EMU，PDF 用点。
 *
 * 只从 [DocumentImagePlan.boxOf] 产出，因此"同一张图在 docx 与 pdf 里一样宽"这一条有一条共同的出处，
 * 换容器不会把图换大小。
 */
internal data class ImageBox(val widthEmu: Int, val heightEmu: Int, val widthPt: Float, val heightPt: Float) {
    /** 盒子换成整毫米：回执只报整毫米，报小数会给出排版达不到的精度。 */
    fun widthMm(): Int = (widthEmu / EmbeddedImage.EMU_PER_MILLIMETRE.toDouble()).roundToLong().toInt()

    fun heightMm(): Int = (heightEmu / EmbeddedImage.EMU_PER_MILLIMETRE.toDouble()).roundToLong().toInt()
}

/**
 * 已经量过字节并定好尺寸的**一处**引用：[request] 是写下这一处时用的那份参数。
 *
 * [EmbeddedImage] 按请求而不是按路径成条：同一张图在两处写了不同的宽度，排版盒子就不同，
 * 合成一条会让后一处静默拿到前一处的盒子，回执于是报出一个模型从没写过的尺寸。
 * 字节仍按路径只读一份，两条共用同一个 [partName]。
 *
 * [requestedWidthMm] 与 [box] 分开存：模型给的宽度会被可用正文宽度夹住，回执两个数都给，
 * 它才能看出"我写的 260 毫米实际用了 170 毫米"，而不是以为按自己写的排了版。
 */
internal data class EmbeddedImage(
    val request: ImageRequest,
    val header: ImageHeader,
    val bytes: ByteArray,
    val box: ImageBox,
    val partName: String,
) {
    val alt: String? get() = request.alt

    val requestedWidthMm: Int? get() = request.widthMm

    val widthMm: Int get() = box.widthMm()

    val heightMm: Int get() = box.heightMm()

    override fun equals(other: Any?): Boolean = other is EmbeddedImage &&
        other.request == request &&
        other.header == header &&
        other.bytes.contentEquals(bytes) &&
        other.box == box &&
        other.partName == partName

    override fun hashCode(): Int =
        request.hashCode() * 31 + header.hashCode() * 17 + bytes.size + box.hashCode()

    companion object {
        const val EMU_PER_MILLIMETRE = 36_000
    }
}

/** 参数里写下来的一张图的请求：还没碰过字节。 */
internal data class ImageRequest(
    val path: String,
    val alt: String?,
    val widthMm: Int?,
)

/**
 * 一张图在某个容器里**实际写成**的样子：回执按这份列，不按请求列。
 *
 * 每个容器有自己的落点（正文栏宽、幻灯片正文区、PDF 一页的可用高度），同一张图在三处占的盒子可以不同；
 * 把绑定时算出的那个盒子当回执，就是在报"我以为的排版"而不是"文件里的排版"。
 * [location] 按容器取最有意义的那种写法：OOXML 给包内条目名，PDF 给所在页。
 */
internal data class PlacedImage(
    val location: String,
    val format: ImageFormat,
    val bytes: Int,
    val widthPx: Int,
    val heightPx: Int,
    val requestedWidthMm: Int?,
    val widthMm: Int,
    val heightMm: Int,
    val alt: String?,
) {
    /** 回执里的一张图：字节数带单位列（`bytes`）、尺寸带毫米列，被夹过的宽度单独留着原写法。 */
    fun json(): JSONObject = JSONObject()
        .put("part", location)
        .put("format", format.label)
        .put("bytes", bytes)
        .put("width_px", widthPx)
        .put("height_px", heightPx)
        .put("width_mm", widthMm)
        .put("height_mm", heightMm)
        .apply { requestedWidthMm?.let { put("requested_width_mm", it) } }
        .apply { alt?.let { put("alt", it) } }

    companion object {
        /** 由已绑定的图与这一处实际用的盒子组一条。 */
        fun of(image: EmbeddedImage, location: String, box: ImageBox): PlacedImage = PlacedImage(
            location = location,
            format = image.header.format,
            bytes = image.bytes.size,
            widthPx = image.header.widthPx,
            heightPx = image.header.heightPx,
            requestedWidthMm = image.requestedWidthMm,
            widthMm = box.widthMm(),
            heightMm = box.heightMm(),
            alt = image.alt,
        )
    }
}

/**
 * 图片规格与上限。
 *
 * 位图尺寸不从像素算，只从字节头读：读手不需要解码就能知道长宽，因此一条 JVM 测试能同时钉住
 * "认对了格式"与"量对了尺寸"；`BitmapFactory` 只在 PDF 那一步解码，OOXML 三个容器把原始字节带过，
 * 不做重编码——重编码会把无损的 PNG 变成有损的 JPEG，而回执看不出来。
 */
internal object DocumentImagePlan {
    const val MAX_IMAGES_PER_CALL = 12
    const val MAX_IMAGE_BYTES = 8 * 1024 * 1024
    const val MAX_TOTAL_IMAGE_BYTES = 32 * 1024 * 1024
    const val MAX_ALT_CHARS = 200

    /** 没给宽度时按这个 DPI 把像素折算成毫米：与 OOXML 内部"96 DPI 的像素等于 9525 EMU"一致。 */
    private const val NATURAL_DPI = 96.0
    private const val MM_PER_INCH = 25.4
    private const val POINTS_PER_INCH = 72.0

    /** 正文可用宽度是夹取的上限；比它更宽的写法会被夹，回执把写的与用的两个数都给。 */
    const val MIN_WIDTH_MM = 1

    /**
     * 从字节头认格式与像素宽高。
     *
     * 认不出来时分两种：一眼认出是别家图片格式（报出名字，调用方知道该转成哪几种），
     * 与前缀谁都不是（报"不像图片"）——这两件事下一步动作不同，合成一条会把转格式的方向也丢掉。
     */
    fun headerOf(bytes: ByteArray): ImageHeader {
        val format = ImageFormat.detect(bytes)
            ?: throw DocumentSpecException(
                // 字节数写进回执：0 字节的空文件与「是别家格式」在错误码上是同一条，模型只看消息才分得开。
                "WRITE_IMAGE_FORMAT_UNSUPPORTED",
                "这张图共 ${bytes.size} 字节，它的字节头不是允许的格式（可用的是 ${ImageFormat.ALLOWED_LABELS}）；" +
                    describeForeignHeader(bytes) + "请先转成允许的格式再嵌。",
            )
        val dimensions = dimensionsOf(format, bytes)
            ?: throw DocumentSpecException(
                "WRITE_IMAGE_HEADER_UNREADABLE",
                "${format.label}（共 ${bytes.size} 字节）的头部读不出像素宽高：这份字节要么被截断，要么头部不是标准写法。",
            )
        val (width, height) = dimensions
        if (width < 1 || height < 1 || width > MAX_DIMENSION_PX || height > MAX_DIMENSION_PX) {
            throw DocumentSpecException(
                "WRITE_IMAGE_DIMENSION_IMPOSSIBLE",
                "${format.label} 头部标的像素尺寸是 ${width}×${height}，超出可排版范围（单边 1 到 $MAX_DIMENSION_PX 像素）。",
            )
        }
        return ImageHeader(format, width, height)
    }

    private fun describeForeignHeader(bytes: ByteArray): String {
        if (bytes.size < 12) return ""
        val head = String(bytes, 0, minOf(bytes.size, 16), Charsets.ISO_8859_1)
        val brand = if (bytes.size >= 12 && String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp") {
            String(bytes, 8, 4, Charsets.ISO_8859_1)
        } else {
            ""
        }
        val label = when {
            head.startsWith("RIFF") && String(bytes, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "WebP"
            head.startsWith("II*\u0000") || head.startsWith("MM\u0000*") -> "TIFF"
            brand in setOf("heic", "heix", "hevc", "heim", "mif1", "msf1", "avci") -> "HEIF/HEIC"
            head.startsWith("<?xml") || head.trimStart().startsWith("<svg") -> "SVG（矢量，不是位图）"
            head.startsWith("\u0001\u0000\u0000\u0000") -> "EMF（矢量图元文件）"
            else -> null
        }
        return if (label == null) "" else "头看着是 $label。"
    }

    /** 只从字节头读像素宽高，读不出就回 null（不抛）：写侧要据此拒绝，读侧要据此把"尺寸没读出来"单列报数。 */
    internal fun dimensionsOf(format: ImageFormat, bytes: ByteArray): Pair<Int, Int>? = when (format) {
        // PNG：IHDR 必须是第一个块，长度 13 字节，宽高各 4 字节大端。
        ImageFormat.Png -> {
            if (bytes.size < 24) return null
            if (bigEndian(bytes, 8) != 13L) return null
            if (String(bytes, 12, 4, Charsets.ISO_8859_1) != "IHDR") return null
            bigEndian(bytes, 16).toInt() to bigEndian(bytes, 20).toInt()
        }

        // JPEG：逐段走到第一个 SOFn；段长含自身两字节，单段标记没有长度。
        ImageFormat.Jpeg -> jpegDimensions(bytes)

        // GIF：逻辑屏描述符紧跟 6 字节签名，宽高各 2 字节小端——按 4 字节读会把高度并进宽度。
        ImageFormat.Gif -> if (bytes.size < 10) null else littleEndian16(bytes, 6) to littleEndian16(bytes, 8)

        // BMP：头长决定字段宽度，位图信息头与核心头是两种写法。
        ImageFormat.Bmp -> bmpDimensions(bytes)
    }

    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        var index = 2
        while (index + 3 < bytes.size) {
            if (bytes[index].toInt() and 0xff != 0xFF) return null
            var marker = bytes[index + 1].toInt() and 0xff
            index += 2
            // 连续 FF 是填充字节，跳过。
            while (marker == 0xFF && index < bytes.size) {
                marker = bytes[index++].toInt() and 0xff
            }
            // 单字节标记（EOI、RSTn、SOI）后面不跟段长，直接走下一个标记。
            if (marker == 0x01 || marker in 0xD0..0xD9) continue
            if (index + 2 > bytes.size) return null
            // JPEG 的段长与各字段都是 2 字节大端：按 4 字节读会把下一段的开头并进长度里。
            val length = bigEndian16(bytes, index)
            if (length < 2 || index + length > bytes.size) return null
            if (marker in 0xC0..0xCF && marker !in setOf(0xC4, 0xC8, 0xCC)) {
                // SOFn：段长之后是 1 字节精度、2 字节高、2 字节宽。
                if (length < 7) return null
                val height = bigEndian16(bytes, index + 3)
                val width = bigEndian16(bytes, index + 5)
                return width to height
            }
            index += length
        }
        return null
    }

    private fun bmpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 26) return null
        return when (val header = littleEndian(bytes, 14).toInt()) {
            // BITMAPCOREHEADER：宽高各 16 位小端——按 32 位读会把高度并进宽度。
            12 -> littleEndian16(bytes, 18) to kotlin.math.abs(littleEndian16(bytes, 20))

            // BITMAPINFOHEADER 与 V4/V5 头的前几个字段布局相同。
            in setOf(40, 56, 108, 124) ->
                kotlin.math.abs(signedLittleEndian(bytes, 18)) to kotlin.math.abs(signedLittleEndian(bytes, 22))

            else -> null
        }
    }

    private fun bigEndian(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xff) shl 24) or
            ((bytes[offset + 1].toLong() and 0xff) shl 16) or
            ((bytes[offset + 2].toLong() and 0xff) shl 8) or
            (bytes[offset + 3].toLong() and 0xff)

    private fun bigEndian16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

    private fun littleEndian(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)

    private fun littleEndian16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun signedLittleEndian(bytes: ByteArray, offset: Int): Int = littleEndian(bytes, offset).toInt()

    /**
     * 把图片请求收成真正进包的图：读字节、量头部、定尺寸、起条目名。
     *
     * [bytesOf] 由调用方给（它才认识是哪条通道），返回 null 表示这些字节取不回来；本函数一次都不读盘，
     * 所以张数、单张与合计字节上限、重名复用全部能在 JVM 逐条测。
     * 字节按**路径**去重：同一个文件被两处引用只读一遍、包内只存一条媒体，两条引用共用同一个条目名。
     * 出的条按**请求**去重：同一路径写了两个不同宽度就是两条，各带自己算出来的盒子——
     * 按路径合一条会让后一处静默拿到前一处的尺寸，回执于是报出一个调用方从没写过的数。
     */
    fun bind(
        requests: List<ImageRequest>,
        bytesOf: (ImageRequest) -> ByteArray?,
        partPrefix: String,
        contentWidthMm: Double,
        contentHeightMm: Double,
    ): List<EmbeddedImage> {
        val distinctRequests = requests.distinct()
        val paths = distinctRequests.map { it.path }.distinct()
        if (paths.size > MAX_IMAGES_PER_CALL) {
            throw DocumentSpecException(
                "WRITE_IMAGE_LIMIT",
                "这次一共引用了 ${paths.size} 张不同的图，单次上限 $MAX_IMAGES_PER_CALL 张；" +
                    "请分成多份文档，或先裁掉不需要的图。",
            )
        }
        val numberByPath = paths.withIndex().associate { (index, path) -> path to index + 1 }
        val readByPath = LinkedHashMap<String, Pair<ByteArray, ImageHeader>>()
        var total = 0
        paths.forEachIndexed { index, path ->
            // 一份字节只取一次；取字节用的参数取这一张最先出现的那处写法（读盘只看路径）。
            val bytes = bytesOf(distinctRequests.first { it.path == path })
                ?: throw DocumentSpecException(
                    "WRITE_IMAGE_UNREADABLE",
                    "$path 的字节没能从这条通道整份取回：文件不存在、那个路径不是普通文件、没有读取权限，" +
                        "或这条通道不支持整份取回。本次一个字节都没写。",
                )
            if (bytes.size > MAX_IMAGE_BYTES) throw tooLarge(path, bytes.size.toLong())
            total += bytes.size
            if (total > MAX_TOTAL_IMAGE_BYTES) {
                throw DocumentSpecException(
                    "WRITE_IMAGE_TOTAL_TOO_LARGE",
                    "引用的图合计超过 $MAX_TOTAL_IMAGE_BYTES 字节（到第 ${index + 1} 张 $path 时累计 $total 字节）；" +
                        "请减少张数或压缩。本次一个字节都没写。",
                )
            }
            readByPath[path] = bytes to headerOf(bytes)
        }
        return distinctRequests.map { request ->
            val (bytes, header) = readByPath.getValue(request.path)
            EmbeddedImage(
                request = request,
                header = header,
                bytes = bytes,
                box = boxOf(header, request.widthMm, contentWidthMm, contentHeightMm),
                partName = "$partPrefix/image${numberByPath.getValue(request.path)}.${header.format.partExtension}",
            )
        }
    }

    /**
     * 按通道报上来的字节数先判一次单张上限。
     *
     * 文件工具的整份读回在"文件比要读的字节数大"时只回 null——那时长文件与不存在的文件是同一条答案。
     * 所以超限要在读之前用 `stat` 的量判掉，回执里的字节数才不是编出来的。
     */
    fun checkSize(path: String, sizeBytes: Long) {
        if (sizeBytes > MAX_IMAGE_BYTES.toLong()) throw tooLarge(path, sizeBytes)
    }

    private fun tooLarge(path: String, sizeBytes: Long): DocumentSpecException = DocumentSpecException(
        "WRITE_IMAGE_TOO_LARGE",
        "$path 有 $sizeBytes 字节，单张上限 $MAX_IMAGE_BYTES 字节；请先压缩或裁小这张图。本次一个字节都没写。",
    )

    /** 参数里的一个图片块：只认 `path`（必填）、`alt` 与 `width_mm`，别的字段名一律拒绝。 */
    fun requestOf(source: JSONObject, where: String): ImageRequest {
        // 写错字段名（width/widthmm）若被静默忽略，模型按说明做了、盘上却没有它以为的尺寸，这一族缺陷在 #132–#141 记过。
        val unknown = source.keys().asSequence().filter { it !in REQUEST_FIELDS }.sorted()
        if (unknown.any()) {
            throw DocumentSpecException(
                "WRITE_IMAGE_FIELD_UNKNOWN",
                "$where 里有不认识的字段 ${unknown.joinToString("、")}；图片只接受 ${REQUEST_FIELDS.joinToString("、")}。",
            )
        }
        val path = source.optString("path").trim().removePrefix("file://")
        if (path.isEmpty()) throw DocumentSpecException("WRITE_IMAGE_PATH_MISSING", "$where.path 不能为空")
        if ("://" in path) {
            throw DocumentSpecException(
                "WRITE_IMAGE_PATH_DENIED",
                "$where.path 只接受文件系统绝对路径，不接受 content 或 doc URI。",
            )
        }
        if (!path.startsWith("/")) {
            throw DocumentSpecException("WRITE_IMAGE_PATH_DENIED", "$where.path 必须是绝对路径：$path")
        }
        val alt = source.optString("alt").trim().takeIf { it.isNotEmpty() }?.let { within(it, MAX_ALT_CHARS, "$where.alt") }
        // 宽度原样带下去：夹取发生在排版那一步（boxOf），回执同时给写的与用的，模型才看得见被夹过。
        val widthMm = when {
            !source.has("width_mm") -> null
            source.optInt("width_mm") <= 0 -> throw DocumentSpecException(
                "WRITE_IMAGE_WIDTH_INVALID",
                "$where.width_mm=${source.optInt("width_mm")} 不是正数；不想要指定宽度就整个不要给这一条。",
            )

            else -> source.optInt("width_mm")
        }
        return ImageRequest(path = path, alt = alt, widthMm = widthMm)
    }

    /**
     * 定显示尺寸：等比缩放，宽不超过 [contentWidthMm]，高不超过 [contentHeightMm]。
     *
     * 高度由宽度按比例算出来后再取整，而不是两边各夹一次——两边各夹会把长宽比改掉，
     * 图会被拉扁，而文件里看不出被拉过。
     */
    fun boxOf(header: ImageHeader, requestedWidthMm: Int?, contentWidthMm: Double, contentHeightMm: Double): ImageBox {
        val naturalWidthMm = header.widthPx / NATURAL_DPI * MM_PER_INCH
        val wanted = (requestedWidthMm?.toDouble() ?: naturalWidthMm).coerceAtLeast(MIN_WIDTH_MM.toDouble())
        val cappedWidthMm = minOf(wanted, contentWidthMm.coerceAtLeast(MIN_WIDTH_MM.toDouble()))
        val widthEmu = (cappedWidthMm * EmbeddedImage.EMU_PER_MILLIMETRE).roundToLong()
            .coerceIn(1L, Int.MAX_VALUE.toLong())
            .toInt()
        // 高度从像素比算，不从毫米比算：毫米那两个数已经取过整。
        val heightEmu = (widthEmu.toDouble() * header.heightPx / header.widthPx).roundToLong()
            .coerceIn(1L, Int.MAX_VALUE.toLong())
            .toInt()
        val maxHeightEmu = (contentHeightMm.coerceAtLeast(MIN_WIDTH_MM.toDouble()) * EmbeddedImage.EMU_PER_MILLIMETRE)
            .roundToLong()
            .coerceAtLeast(1L)
        val finalWidthEmu: Int
        val finalHeightEmu: Int
        if (heightEmu > maxHeightEmu) {
            finalHeightEmu = maxHeightEmu.toInt()
            finalWidthEmu = (finalHeightEmu.toDouble() * header.widthPx / header.heightPx).roundToLong()
                .coerceIn(1L, Int.MAX_VALUE.toLong())
                .toInt()
        } else {
            finalWidthEmu = widthEmu
            finalHeightEmu = heightEmu
        }
        val millimetresPerEmu = 1.0 / EmbeddedImage.EMU_PER_MILLIMETRE
        return ImageBox(
            widthEmu = finalWidthEmu,
            heightEmu = finalHeightEmu,
            widthPt = (finalWidthEmu * millimetresPerEmu * POINTS_PER_INCH / MM_PER_INCH).toFloat(),
            heightPt = (finalHeightEmu * millimetresPerEmu * POINTS_PER_INCH / MM_PER_INCH).toFloat(),
        )
    }

    private fun within(value: String, maxChars: Int, where: String): String {
        if (value.length > maxChars) {
            throw DocumentSpecException("WRITE_FIELD_TOO_LONG", "$where 长 ${value.length} 字符，超过上限 $maxChars 字符")
        }
        return value
    }

    private const val MAX_DIMENSION_PX = 65_535

    /** 允许出现的字段名；`type` 是正文块的分派键，图片块带着它进来，不当成多余字段。 */
    private val REQUEST_FIELDS = setOf("type", "path", "alt", "width_mm")
}
