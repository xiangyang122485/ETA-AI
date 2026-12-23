package io.github.mangi.eta.agent.document

/**
 * 读侧的媒体台账：一份办公文档的包里到底有几张图、各是什么格式、多大、被哪里引用。
 *
 * 与 [DocumentImagePlan] 同一套立场——这一层不碰 Android 类型也不读盘，条目名、字节数与字节头由调用方
 * 从压缩包里取好再交进来，所以"哪些条目算媒体""认不出格式怎么报""对不上引用的怎么报"每条判据都能离机逐条测。
 * 写侧刚把图放进包里的下一轮，模型要能自己看见它；只看正文段数看不出"这份文件其实有 3 张图"。
 *
 * 一条底线：**读不到不等于没有**。段落解析读不出图里的文字，也定位不到某些条目的引用处，
 * 这些都要各自占一个可报的数，不许压成"没有图"。
 */

/** 一个包内条目的读数：条目名、解压后字节数、开头若干字节、以及本次能对上的引用处。 */
internal data class DocumentMediaSource(
    val part: String,
    val bytes: Long,
    val header: ByteArray,
    val usedBy: List<String>,
) {
    override fun equals(other: Any?): Boolean =
        other is DocumentMediaSource &&
            other.part == part &&
            other.bytes == bytes &&
            other.header.contentEquals(header) &&
            other.usedBy == usedBy

    override fun hashCode(): Int = part.hashCode() * 31 + bytes.hashCode() + header.size + usedBy.hashCode()
}

/** 台账里的一行：一个媒体条目对模型的样子。尺寸只在字节头读得出时才带。 */
internal data class DocumentMediaRow(
    val part: String,
    val format: String,
    val bytes: Long,
    val widthPx: Int?,
    val heightPx: Int?,
    val usedBy: List<String>,
)

/** 整份包的媒体账目：[count] 与 [totalBytes] 数的是全部媒体条目，[rows] 只是送出的前 [MAX_MEDIA_ROWS] 行。 */
internal data class DocumentMediaInventory(
    val rows: List<DocumentMediaRow>,
    val count: Int,
    val totalBytes: Long,
    val unattributed: Int,
    val dimensionsUnreadable: Int,
    val rowsCapped: Boolean,
)

internal object DocumentMediaPlan {
    /** 一次送出多少行：一张图一行，行里只有条目名、格式、字节与引用处，够模型决定要不要单独取图。 */
    const val MAX_MEDIA_ROWS = 60

    /**
     * 字节头读多少：PNG 要 24 字节、GIF 要 10、BMP 要 40，JPEG 要逐段走到第一个 SOFn——
     * 带 EXIF 的照片前几段可能是几千字节的缩略图，因此取 4 KiB：读得出就算尺寸，读不出就单列报数。
     */
    const val MEDIA_HEADER_BYTES = 4_096

    /** 认不出四种允许格式时的分档名：WebP、AVIF 与损坏条目都落在这里，不并成"没有图"。 */
    const val FORMAT_UNRECOGNISED = "unrecognised"

    /** OOXML 把位图都放在 `<容器>/media/` 下；`docProps/thumbnail.jpeg` 这类不在正文里，不算内容图。 */
    fun isMediaPart(part: String): Boolean = !part.endsWith('/') &&
        (
            part.startsWith("word/media/") ||
                part.startsWith("ppt/media/") ||
                part.startsWith("xl/media/")
            )

    /**
     * 这个条目在替哪一处正文说话：标签由**引用它的那个部分**给出，不是由媒体条目自己猜。
     *
     * 幻灯片的写法与正文段落的 `section` 用同一个口径（"slide 3"）：同一份结果里，同一个地方不该有两种名字。
     * 只认得条目名自己就说清了落点的那些部分（正文、页眉页脚、幻灯片、备注、母版、版式）；认不出来时回 null，
     * 这一条因此进 [DocumentMediaInventory.unattributed] 而不是被安到某个页上——「没对上」与「没人引用」
     * 是两件事，合成一件会把"这份包可能不是标准写法"这个信号弄丢。
     *
     * 工作表属于「条目名说不清落点」的一类：`xl/worksheets/sheet1.xml` 的落点是表名，而表名记在
     * `xl/workbook.xml` 里，这一层纯函数拿不到包里的另一个条目，所以由读侧按 id 接好后当标签传进来。
     */
    fun consumerLabel(consumerPart: String): String? = when {
        consumerPart == "word/document.xml" -> "正文"
        consumerPart.startsWith("word/header") -> "页眉 ${digitsOf(consumerPart)}"
        consumerPart.startsWith("word/footer") -> "页脚 ${digitsOf(consumerPart)}"
        consumerPart.startsWith("ppt/slides/slide") -> "slide ${digitsOf(consumerPart)}"
        consumerPart.startsWith("ppt/notesSlides/notesSlide") -> "slide ${digitsOf(consumerPart)} 的备注"
        consumerPart.startsWith("ppt/slideMasters/slideMaster") -> "母版 ${digitsOf(consumerPart)}"
        consumerPart.startsWith("ppt/slideLayouts/slideLayout") -> "版式 ${digitsOf(consumerPart)}"
        else -> null
    }

    private fun digitsOf(part: String): String = part.filter { it.isDigit() }

    /**
     * 关系表条目说的是哪个正文部分：`word/_rels/document.xml.rels` 对应 `word/document.xml`。
     *
     * 包把引用记在隔壁的 `_rels` 目录里，所以要剥掉 `_rels` 这一层目录与 `.rels` 后缀两层写法才能拿到引用方。
     * 只剥后缀不剥目录会得到 `word/_rels/document.xml`，这个名字在 [consumerLabel] 里谁都认不出来，
     * 于是每一处引用都被判成「没人引用」——台账还在，落点全丢。
     */
    fun relsConsumer(relsPart: String): String {
        val withoutSuffix = relsPart.removeSuffix(".rels")
        val directory = withoutSuffix.substringBeforeLast('/', "")
        val name = withoutSuffix.substringAfterLast('/')
        val parent = when {
            directory == "_rels" -> ""
            directory.endsWith("/_rels") -> directory.removeSuffix("/_rels")
            else -> directory
        }
        return when {
            // 包级关系表 `_rels/.rels` 不指名任何一个正文部分，原样返回让它落在「认不出落点」那一档。
            name.isEmpty() -> relsPart
            parent.isEmpty() -> name
            else -> "$parent/$name"
        }
    }

    /**
     * 把关系表里的 `Target` 换成包内条目名：目标按**引用方所在目录**排，`../media/image1.png`
     * 从 `ppt/slides/slide3.xml` 看是 `ppt/media/image1.png`，从 `word/_rels/document.xml.rels` 看是 `word/media/…`。
     *
     * 不做这一步就会把两处同名条目并成一条；这是"表名靠关系表的 id 接而不是靠名字猜"的同一族。
     */
    fun resolveTarget(consumerPart: String, target: String): String? {
        if (target.isBlank() || target.startsWith('/') || target.contains("://")) return null
        val segments = consumerPart.substringBeforeLast('/', "").split('/').toMutableList()
        target.split('/').forEach { segment ->
            when {
                segment.isEmpty() || segment == "." -> Unit
                segment == ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.size - 1)
                else -> segments += segment
            }
        }
        return segments.joinToString("/")
    }

    fun inventory(sources: List<DocumentMediaSource>): DocumentMediaInventory {
        val ordered = sources
            .filter { source -> isMediaPart(source.part) }
            .sortedWith(
                compareBy<DocumentMediaSource> { mediaContainer(it.part) }
                    .thenBy { mediaIndex(it.part) }
                    .thenBy { it.part },
            )
        var totalBytes = 0L
        var unattributed = 0
        var dimensionsUnreadable = 0
        val rows = ordered.map { source ->
            val format = ImageFormat.detect(source.header)
            val dimensions = format?.let { DocumentImagePlan.dimensionsOf(it, source.header) }
                ?: run {
                    if (format != null) dimensionsUnreadable += 1
                    null
                }
            if (source.usedBy.isEmpty()) unattributed += 1
            totalBytes += source.bytes
            DocumentMediaRow(
                part = source.part,
                format = format?.label ?: FORMAT_UNRECOGNISED,
                bytes = source.bytes,
                widthPx = dimensions?.first,
                heightPx = dimensions?.second,
                usedBy = source.usedBy,
            )
        }
        return DocumentMediaInventory(
            rows = rows.take(MAX_MEDIA_ROWS),
            count = rows.size,
            totalBytes = totalBytes,
            unattributed = unattributed,
            dimensionsUnreadable = dimensionsUnreadable,
            rowsCapped = rows.size > MAX_MEDIA_ROWS,
        )
    }

    private fun mediaContainer(part: String): String = part.substringBefore('/')

    /** `image10.png` 要排在 `image2.png` 之后：按条目名字符串排会把 10 塞到 2 前头。 */
    private fun mediaIndex(part: String): Long =
        part.substringAfterLast('/').trimStart { it.isLetter() }
            .takeWhile { it.isDigit() }
            .toLongOrNull() ?: Long.MAX_VALUE
}
