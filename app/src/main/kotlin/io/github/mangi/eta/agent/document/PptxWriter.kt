package io.github.mangi.eta.agent.document

import io.github.mangi.eta.agent.document.OoxmlSupport.Counter
import io.github.mangi.eta.agent.document.OoxmlSupport.Part
import io.github.mangi.eta.agent.document.OoxmlSupport.Payload
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * PPTX 容器：一份母版、两张版式（封面与标题加正文）、每页一个部件，备注另成部件。
 *
 * 版式与母版不是可选项：PowerPoint 与 WPS 打不开只有幻灯片而没有母版的包。
 * 每张版式都要指回母版，母版又要指到主题，主题里字体表少一段就判损坏——
 * 因此这里固定写这三样，不接受调用方定制。
 */
internal object PptxWriter {
    private const val PRESENTATION_TARGET = "ppt/presentation.xml"
    private const val PRESENTATION_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"
    private const val SLIDE_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml"
    private const val SLIDE_LAYOUT_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"
    private const val SLIDE_MASTER_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"
    private const val NOTES_MASTER_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.notesMaster+xml"
    private const val NOTES_SLIDE_TYPE = "application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"
    private const val THEME_TYPE = "application/vnd.openxmlformats-officedocument.theme+xml"

    private const val REL_SLIDE = "${OoxmlSupport.REL_BASE}slide"
    private const val REL_SLIDE_MASTER = "${OoxmlSupport.REL_BASE}slideMaster"
    private const val REL_SLIDE_LAYOUT = "${OoxmlSupport.REL_BASE}slideLayout"
    private const val REL_NOTES_MASTER = "${OoxmlSupport.REL_BASE}notesMaster"
    private const val REL_NOTES_SLIDE = "${OoxmlSupport.REL_BASE}notesSlide"
    private const val REL_THEME = "${OoxmlSupport.REL_BASE}theme"
    private const val REL_IMAGE = "${OoxmlSupport.REL_BASE}image"

    /** 16:9 画布，单位 EMU。 */
    private const val SLIDE_WIDTH_EMU = 12_192_000
    private const val SLIDE_HEIGHT_EMU = 6_858_000
    private const val EMU_PER_POINT = 12_700.0

    private val COVER_TITLE = EmuBox(685_800, 1_340_000, 10_820_000, 2_380_000)
    private val COVER_SUBTITLE = EmuBox(1_371_600, 3_918_000, 9_448_800, 1_500_000)
    private val CONTENT_TITLE = EmuBox(457_200, 213_675, 11_277_600, 1_000_000)
    private val CONTENT_BODY = EmuBox(457_200, 1_324_000, 11_277_600, 4_900_000)

    /**
     * 同页正文与图片共存时把正文区分成两段：上半给文字，下半给图，中间留 100_000 EMU（约 2.8 毫米）。
     *
     * 分成两段而不是让图压在文字上：PowerPoint 不会替我们避让，两段之和必须正好等于正文区，
     * 否则要么留白要么超出画布。
     */
    private val BODY_TEXT_WITH_IMAGE = EmuBox(457_200, 1_324_000, 11_277_600, 2_700_000)
    private val PICTURE_WITH_BULLETS = EmuBox(457_200, 4_124_000, 11_277_600, 2_100_000)
    private val NOTES_BODY = EmuBox(457_200, 2_000_000, 7_000_000, 3_500_000)

    /** 正文区的宽与高（毫米）：绑定阶段按这一档给图片定大小，同页有正文时写手再把它收进下半区。 */
    val BODY_WIDTH_MM: Double = CONTENT_BODY.width / EmbeddedImage.EMU_PER_MILLIMETRE.toDouble()
    val BODY_HEIGHT_MM: Double = CONTENT_BODY.height / EmbeddedImage.EMU_PER_MILLIMETRE.toDouble()

    /** 正文字号可选档，单位百分之一磅；取第一个装得下的档，全都不够就用最后一档。 */
    private val BODY_SIZES = listOf(2400, 2000, 1800, 1600, 1400)
    private const val MIN_BODY_SIZE = 1200
    private const val TITLE_SIZE_COVER = 4000
    private const val TITLE_SIZE_CONTENT = 3200
    private const val SUBTITLE_SIZE = 2000
    private const val NOTES_SIZE = 1200
    private const val LINE_HEIGHT_FACTOR = 1.2

    fun write(spec: DocumentWriteSpec, images: List<EmbeddedImage> = emptyList()): Payload {
        val counter = Counter()
        val media = PptxMedia(images)
        val cover = SlideSpec(
            title = spec.title.ifBlank { "未命名演示文稿" },
            subtitle = spec.subtitle,
            bullets = emptyList(),
            notes = spec.author?.let { "作者：$it" },
            image = null,
        )
        val slides = listOf(cover) + spec.slides
        val slideIds = slides.indices.map { index -> "rId${index + 2}" }
        val notesMasterId = "rId${slides.size + 2}"
        val themeId = "rId${slides.size + 3}"
        val notesNumbers = slides.indices.filter { index -> slides[index].notes != null }
        val parts = mutableListOf(
            Part(
                "[Content_Types].xml",
                OoxmlSupport.packagePart(
                    listOf(
                        "/ppt/slideMasters/slideMaster1.xml" to SLIDE_MASTER_TYPE,
                        "/ppt/slideLayouts/slideLayout1.xml" to SLIDE_LAYOUT_TYPE,
                        "/ppt/slideLayouts/slideLayout2.xml" to SLIDE_LAYOUT_TYPE,
                        "/ppt/notesMasters/notesMaster1.xml" to NOTES_MASTER_TYPE,
                        "/ppt/theme/theme1.xml" to THEME_TYPE,
                    ) +
                        slides.indices.map { index -> "/ppt/slides/slide${index + 1}.xml" to SLIDE_TYPE } +
                        notesNumbers.map { index -> "/ppt/notesSlides/notesSlide${index + 1}.xml" to NOTES_SLIDE_TYPE },
                    mainTarget = "/$PRESENTATION_TARGET",
                    mainType = PRESENTATION_TYPE,
                    mediaDefaults = media.defaults(),
                ),
            ),
            Part("_rels/.rels", OoxmlSupport.rootRels(PRESENTATION_TARGET)),
            Part("docProps/core.xml", OoxmlSupport.coreXml(spec.title, spec.subtitle, spec.author)),
            Part(PRESENTATION_TARGET, presentationXml(slideIds, notesMasterId, themeId)),
            Part(
                "ppt/_rels/presentation.xml.rels",
                OoxmlSupport.relationships(
                    *(
                        listOf(OoxmlSupport.relationship("rId1", REL_SLIDE_MASTER, "slideMasters/slideMaster1.xml")) +
                            slideIds.mapIndexed { index, id ->
                                OoxmlSupport.relationship(id, REL_SLIDE, "slides/slide${index + 1}.xml")
                            } +
                            listOf(
                                OoxmlSupport.relationship(notesMasterId, REL_NOTES_MASTER, "notesMasters/notesMaster1.xml"),
                                OoxmlSupport.relationship(themeId, REL_THEME, "theme/theme1.xml"),
                            )
                        ).toTypedArray(),
                ),
            ),
            Part("ppt/theme/theme1.xml", themeXml()),
            Part("ppt/slideMasters/slideMaster1.xml", masterXml()),
            Part(
                "ppt/slideMasters/_rels/slideMaster1.xml.rels",
                OoxmlSupport.relationships(
                    OoxmlSupport.relationship("rId1", REL_SLIDE_LAYOUT, "../slideLayouts/slideLayout1.xml"),
                    OoxmlSupport.relationship("rId2", REL_SLIDE_LAYOUT, "../slideLayouts/slideLayout2.xml"),
                    OoxmlSupport.relationship("rId3", REL_THEME, "../theme/theme1.xml"),
                ),
            ),
            Part("ppt/slideLayouts/slideLayout1.xml", layoutXml(cover = true)),
            Part("ppt/slideLayouts/slideLayout2.xml", layoutXml(cover = false)),
            Part("ppt/notesMasters/notesMaster1.xml", notesMasterXml()),
            Part(
                "ppt/notesMasters/_rels/notesMaster1.xml.rels",
                OoxmlSupport.relationships(
                    OoxmlSupport.relationship("rId1", REL_THEME, "../theme/theme1.xml"),
                ),
            ),
        )
        // 版式关系表只指母版，两份版式共用同一段。
        val layoutRels = OoxmlSupport.relationships(
            OoxmlSupport.relationship("rId1", REL_SLIDE_MASTER, "../slideMasters/slideMaster1.xml"),
        )
        parts += Part("ppt/slideLayouts/_rels/slideLayout1.xml.rels", layoutRels)
        parts += Part("ppt/slideLayouts/_rels/slideLayout2.xml.rels", layoutRels)
        slides.forEachIndexed { index, slide ->
            val coverSlide = index == 0
            val layoutPart = if (coverSlide) "slideLayout1.xml" else "slideLayout2.xml"
            val slidePart = "ppt/slides/slide${index + 1}.xml"
            val request = slide.image
            val image = request?.let { media.find(it) }
            if (request != null && image == null) {
                throw DocumentSpecException(
                    "WRITE_IMAGE_UNBOUND",
                    "第 ${index + 1} 页引用了 ${request.path}，但这一份的媒体台账里没有它：本次一个字节都没写。",
                )
            }
            parts += Part(slidePart, slideXml(slide, coverSlide, image, media, slidePart, counter))
            parts += Part(
                "ppt/slides/_rels/slide${index + 1}.xml.rels",
                slideRels(layoutPart, slide, index, image),
            )
            val notes = slide.notes
            if (notes != null) {
                parts += Part("ppt/notesSlides/notesSlide${index + 1}.xml", notesSlideXml(notes, counter))
                parts += Part(
                    "ppt/notesSlides/_rels/notesSlide${index + 1}.xml.rels",
                    OoxmlSupport.relationships(
                        OoxmlSupport.relationship("rId1", REL_NOTES_MASTER, "../notesMasters/notesMaster1.xml"),
                        OoxmlSupport.relationship("rId2", REL_SLIDE, "../slides/slide${index + 1}.xml"),
                    ),
                )
            }
        }
        parts += media.parts()
        val payload = OoxmlSupport.zip(parts, counter)
        return payload.copy(placed = media.placed)
    }

    /**
     * 这一份 pptx 的媒体台账。
     *
     * 幻灯片里的 `<p:pic>` 只能引本幻灯片关系表里的号，因此每张幻灯片的关系表各写各的：
     * 同一条媒体被多页引用时，每页的关系号都是 `rId3`（版式 1、备注 2 之后第一条），
     * 指向同一个包内条目。
     * 查图按整份请求而不是按路径：一页写了 300 毫米、另一页没写宽度时，两页各有各的盒子。
     */
    private class PptxMedia(images: List<EmbeddedImage>) {
        private val byRequest = images.associateBy { it.request }

        /** 包内一个条目只许出现一次：同一路径的两种写法共用一份字节。 */
        private val media = images.distinctBy { it.partName }

        val placed = mutableListOf<PlacedImage>()

        fun find(request: ImageRequest): EmbeddedImage? = byRequest[request]

        fun parts(): List<Part> = media.map { Part(it.partName, it.bytes) }

        fun defaults(): List<Pair<String, String>> =
            media.map { it.header.format }.distinct().map { it.partExtension to it.contentType }

        /** 回执记的是"这一处放在哪"，不是"字节存在哪"：同一条媒体被两页引用要出两行。 */
        fun record(image: EmbeddedImage, slidePart: String, box: ImageBox): Int {
            placed += PlacedImage.of(image, slidePart, box)
            return placed.size
        }
    }

    /**
     * 每张幻灯片的关系表：版式第一条，备注第二条（有才写），图片排在它们后面第一条。
     *
     * 号不复用、不跳号：PowerPoint 按 `r:embed` 在本页关系表里找目标，指不到就判这份文件需要修复。
     */
    private fun slideRels(layoutPart: String, slide: SlideSpec, index: Int, image: EmbeddedImage?): String {
        val entries = mutableListOf(
            OoxmlSupport.relationship("rId1", REL_SLIDE_LAYOUT, "../slideLayouts/$layoutPart"),
        )
        var nextId = 2
        if (slide.notes != null) {
            entries += OoxmlSupport.relationship("rId$nextId", REL_NOTES_SLIDE, "../notesSlides/notesSlide${index + 1}.xml")
            nextId++
        }
        if (image != null) {
            entries += OoxmlSupport.relationship("rId$nextId", REL_IMAGE, "../${image.partName.removePrefix("ppt/")}")
        }
        return OoxmlSupport.relationships(*entries.toTypedArray())
    }

    /** 本页关系表里图片那一条的号，与 [slideRels] 的排法同源。 */
    private fun pictureRelId(slide: SlideSpec): String = "rId${if (slide.notes == null) 2 else 3}"

    /**
     * 正文溢出报出去，不静默压成看不见。
     *
     * 装不下的判断只用估算（按全角字宽与 1.2 倍行高），真机渲染还取决于字体是否有该字形；
     * 因此这一条只说明"可能溢出"，不宣称具体少了哪一行。
     *
     * 页码按写出去的包数：`spec.slides[0]` 落在 `slide2.xml`——封面占了第 1 页，报第 1 页会让调用方拆错页。
     */
    fun fitNotes(spec: DocumentWriteSpec): List<String> =
        spec.slides.mapIndexedNotNull { index, slide ->
            val box = bodyBox(slide)
            val capacity = bodyCapacity(MIN_BODY_SIZE, box)
            val lines = estimatedLines(slide.bullets, MIN_BODY_SIZE, box)
            if (lines <= capacity) null else {
                "第 ${index + 2} 页正文按最小字号（${MIN_BODY_SIZE / 100} 磅）估算约 $lines 行，" +
                    "超过正文框约 $capacity 行的容量；超出部分可能溢出画布，建议拆成两页。"
            }
        }

    private fun presentationXml(slideIds: List<String>, notesMasterId: String, themeId: String): String =
        OoxmlSupport.XML_HEAD +
            "<p:presentation xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\" saveSubsetFonts=\"1\">" +
            "<p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>" +
            "<p:notesMasterIdLst><p:notesMasterId r:id=\"$notesMasterId\"/></p:notesMasterIdLst>" +
            "<p:sldIdLst>" +
            slideIds.mapIndexed { index, id -> "<p:sldId id=\"${256 + index}\" r:id=\"$id\"/>" }.joinToString("") +
            "</p:sldIdLst>" +
            "<p:sldSz cx=\"$SLIDE_WIDTH_EMU\" cy=\"$SLIDE_HEIGHT_EMU\"/>" +
            "<p:notesSz cx=\"$SLIDE_HEIGHT_EMU\" cy=\"$SLIDE_WIDTH_EMU\"/>" +
            "</p:presentation>"

    /** 一页幻灯片：标题占位符加正文占位符，封面另有副标题，正文区可再分给一张图。 */
    private fun slideXml(
        slide: SlideSpec,
        cover: Boolean,
        image: EmbeddedImage?,
        media: PptxMedia,
        slidePart: String,
        counter: Counter,
    ): String {
        val shapes = buildString {
            append(
                shape(
                    id = 2,
                    name = "标题 1",
                    box = if (cover) COVER_TITLE else CONTENT_TITLE,
                    placeholder = if (cover) "type=\"ctrTitle\"" else "type=\"title\"",
                    paragraphs = paragraphs(listOf(slide.title), if (cover) TITLE_SIZE_COVER else TITLE_SIZE_CONTENT, bold = true, counter),
                ),
            )
            slide.subtitle?.let { subtitle ->
                append(
                    shape(
                        id = 3,
                        name = "副标题 2",
                        box = COVER_SUBTITLE,
                        placeholder = "type=\"subTitle\" idx=\"1\"",
                        paragraphs = paragraphs(listOf(subtitle), SUBTITLE_SIZE, bold = false, counter),
                    ),
                )
            }
            if (slide.bullets.isNotEmpty()) {
                val box = bodyBox(slide)
                append(
                    shape(
                        id = 4,
                        name = "内容占位符 " + (if (slide.subtitle == null) "2" else "3"),
                        box = box,
                        placeholder = "type=\"body\" idx=\"1\"",
                        paragraphs = paragraphs(slide.bullets, bodySize(slide.bullets, box), bold = false, counter),
                    ),
                )
            }
            image?.let { picture ->
                val region = pictureBox(slide)
                val box = fitInto(picture.box, region)
                append(
                    pictureShape(
                        image = picture,
                        box = box,
                        region = region,
                        relId = pictureRelId(slide),
                        shapeId = if (slide.bullets.isEmpty()) 4 else 5,
                        counter = counter,
                    ),
                )
                media.record(picture, slidePart, box)
            }
        }
        return OoxmlSupport.XML_HEAD +
            "<p:sld xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\">" +
            "<p:cSld><p:spTree>" + shapeTreeHead() + shapes + "</p:spTree></p:cSld>" +
            "<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
    }

    private fun notesSlideXml(notes: String, counter: Counter): String = OoxmlSupport.XML_HEAD +
        "<p:notes xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\">" +
        "<p:cSld><p:spTree>" + shapeTreeHead() +
        shape(
            id = 2,
            name = "备注 1",
            box = NOTES_BODY,
            // 读取侧只认 type="body" 的占位符当备注，页码与日期那一类不算。
            placeholder = "type=\"body\" idx=\"1\"",
            paragraphs = paragraphs(listOf(notes), NOTES_SIZE, bold = false, counter),
        ) +
        "</p:spTree></p:cSld></p:notes>"

    /**
     * 把绑定阶段算出的盒子收进本页的图区：只缩不放、等比。
     *
     * 绑定阶段按正文区全高量过一次，同页有正文时图区只有下半段；不收进来图会压到正文上，
     * 而回执报的又必须是收进来之后的那一档——它要说的是文件里实际占多大。
     */
    private fun fitInto(box: ImageBox, region: EmuBox): ImageBox {
        val scale = minOf(1.0, region.width.toDouble() / box.widthEmu, region.height.toDouble() / box.heightEmu)
        val widthEmu = (box.widthEmu * scale).roundToInt().coerceAtLeast(1)
        val heightEmu = (box.heightEmu * scale).roundToInt().coerceAtLeast(1)
        return ImageBox(
            widthEmu = widthEmu,
            heightEmu = heightEmu,
            widthPt = (widthEmu / EMU_PER_POINT).toFloat(),
            heightPt = (heightEmu / EMU_PER_POINT).toFloat(),
        )
    }

    /**
     * 一张图：`<p:pic>`，等比缩放后在图区里居中。
     *
     * `pic:spPr` 里的 `a:ext` 与 `p:sp` 的位置框是同一组数：PowerPoint 两处不一致时按后者摆放、按前者算比例，
     * 于是图会变形——两处都由这一个小盒子写，不给它们分叉的机会。
     */
    private fun pictureShape(
        image: EmbeddedImage,
        box: ImageBox,
        region: EmuBox,
        relId: String,
        shapeId: Int,
        counter: Counter,
    ): String {
        val name = "${image.header.format.label} ${image.partName.substringAfterLast('/')}"
        val description = image.alt
            ?.let { OoxmlSupport.escape(OoxmlSupport.clean(it, counter)) }
            ?.let { " descr=\"$it\"" }
            .orEmpty()
        val offsetX = region.x + (region.width - box.widthEmu) / 2
        val offsetY = region.y + (region.height - box.heightEmu) / 2
        return "<p:pic><p:nvPicPr><p:cNvPr id=\"$shapeId\" name=\"${OoxmlSupport.escape(name)}\"$description/>" +
            "<p:cNvPicPr><a:picLocks noChangeAspect=\"1\" noChangeArrowheads=\"1\"/></p:cNvPicPr><p:nvPr/></p:nvPicPr>" +
            "<p:blipFill><a:blip r:embed=\"$relId\"/><a:srcRect/><a:stretch><a:fillRect/></a:stretch></p:blipFill>" +
            "<p:spPr><a:xfrm><a:off x=\"$offsetX\" y=\"$offsetY\"/>" +
            "<a:ext cx=\"${box.widthEmu}\" cy=\"${box.heightEmu}\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr></p:pic>"
    }

    private fun shapeTreeHead(): String =
        "<p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>" +
            "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/>" +
            "<a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"

    private fun shape(id: Int, name: String, box: EmuBox, placeholder: String, paragraphs: String): String =
        "<p:sp><p:nvSpPr><p:cNvPr id=\"$id\" name=\"${OoxmlSupport.escape(name)}\"/>" +
            "<p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr><p:nvPr><p:ph $placeholder/></p:nvPr></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"${box.x}\" y=\"${box.y}\"/><a:ext cx=\"${box.width}\" cy=\"${box.height}\"/></a:xfrm></p:spPr>" +
            "<p:txBody><a:bodyPr wrap=\"square\" rtlCol=\"0\"/><a:lstStyle/>$paragraphs</p:txBody></p:sp>"

    /**
     * 每条正文一段，段内换行写成 `<a:br/>`。
     *
     * 只分 run 不写 `<a:br/>` 会把换行整个丢掉，两行连成一行——读取侧见到 `br` 才补回 `\n`。
     */
    private fun paragraphs(items: List<String>, size: Int, bold: Boolean, counter: Counter): String =
        items.joinToString("") { item ->
            val runs = OoxmlSupport.clean(item, counter).split('\n').joinToString("<a:br/>") { line ->
                "<a:r><a:rPr lang=\"zh-CN\" sz=\"$size\"${if (bold) " b=\"1\"" else ""} dirty=\"0\">" +
                    "<a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/></a:rPr><a:t>${OoxmlSupport.escape(line)}</a:t></a:r>"
            }
            "<a:p>$runs</a:p>"
        }.ifEmpty { "<a:p/>" }

    /**
     * 正文字号取"装得下的最大档"。
     *
     * 行数与容量都随字号一起变（字号小了每行放得更多、一屏也更高），因此逐档自洽地试，
     * 而不是先按一个固定宽度数行数再查表——后者会在中间几档上估出溢出。
     */
    private fun bodySize(bullets: List<String>, box: EmuBox): Int =
        BODY_SIZES.firstOrNull { size -> estimatedLines(bullets, size, box) <= bodyCapacity(size, box) } ?: MIN_BODY_SIZE

    /**
     * 估算行数：字宽按全角算（拉丁文实际更窄，因此这是偏保守的估计），显式换行单独算。
     *
     * 框由调用方给：同一页正文与图片共存时正文只拿上半区，按全区算容量会把明明溢出的页判成装得下。
     */
    private fun estimatedLines(bullets: List<String>, size: Int, box: EmuBox): Int {
        val charsPerLine = (box.width / EMU_PER_POINT / (size / 100.0)).toInt().coerceAtLeast(1)
        return bullets.sumOf { item ->
            val wrapped = ceil(item.length / charsPerLine.toDouble()).toInt().coerceAtLeast(1)
            val explicit = item.count { it == '\n' } + 1
            maxOf(wrapped, explicit)
        }
    }

    private fun bodyCapacity(size: Int, box: EmuBox): Int {
        val lineHeightPoints = size / 100.0 * LINE_HEIGHT_FACTOR
        return floor((box.height / EMU_PER_POINT) / lineHeightPoints).toInt().coerceAtLeast(1)
    }

    /** 正文实际拿到的框：同页有图时只有上半区。 */
    private fun bodyBox(slide: SlideSpec): EmuBox = if (slide.image == null) CONTENT_BODY else BODY_TEXT_WITH_IMAGE

    /** 图片实际拿到的框：同页有正文时只有下半区。 */
    private fun pictureBox(slide: SlideSpec): EmuBox = if (slide.bullets.isEmpty()) CONTENT_BODY else PICTURE_WITH_BULLETS

    /** 两张版式只差占位符类型与位置：封面用 ctrTitle+subTitle，其余用 title+body。 */
    private fun layoutXml(cover: Boolean): String {
        val titleBox = if (cover) COVER_TITLE else CONTENT_TITLE
        val secondBox = if (cover) COVER_SUBTITLE else CONTENT_BODY
        return OoxmlSupport.XML_HEAD +
            "<p:sldLayout xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\" " +
            "type=\"${if (cover) "title" else "obj"}\" preserve=\"1\">" +
            "<p:cSld name=\"${if (cover) "标题幻灯片" else "标题和内容"}\"><p:spTree>" + shapeTreeHead() +
            "<p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"标题 1\"/><p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>" +
            "<p:nvPr><p:ph type=\"${if (cover) "ctrTitle" else "title"}\"/></p:nvPr></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"${titleBox.x}\" y=\"${titleBox.y}\"/><a:ext cx=\"${titleBox.width}\" cy=\"${titleBox.height}\"/></a:xfrm></p:spPr>" +
            "<p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp>" +
            "<p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"${if (cover) "副标题 2" else "内容占位符 2"}\"/>" +
            "<p:cNvSpPr><a:spLocks noGrp=\"1\"/></p:cNvSpPr>" +
            "<p:nvPr><p:ph type=\"${if (cover) "subTitle" else "body"}\" idx=\"1\"/></p:nvPr></p:nvSpPr>" +
            "<p:spPr><a:xfrm><a:off x=\"${secondBox.x}\" y=\"${secondBox.y}\"/><a:ext cx=\"${secondBox.width}\" cy=\"${secondBox.height}\"/></a:xfrm></p:spPr>" +
            "<p:txBody><a:bodyPr/><a:lstStyle/><a:p/></p:txBody></p:sp>" +
            "</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"
    }

    /**
     * 母版：底色、颜色映射、版式表与三套文字样式。
     *
     * `sldLayoutIdLst` 的两条 r:id 必须与母版关系表里的两张版式对上；这里的 id 从 2147483649 起，
     * 与幻灯片 id（256 起）分属不同区间，混用会让 PowerPoint 判包损坏。
     */
    private fun masterXml(): String = OoxmlSupport.XML_HEAD +
        "<p:sldMaster xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\">" +
        "<p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"FFFFFF\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>" +
        "<p:spTree>" + shapeTreeHead() + "</p:spTree></p:cSld>" +
        "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" " +
        "accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
        "<p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/><p:sldLayoutId id=\"2147483650\" r:id=\"rId2\"/></p:sldLayoutIdLst>" +
        "<p:txStyles><p:titleStyle><lvl1pPr algn=\"l\" indent=\"0\"><a:spcBef><a:spcPct val=\"0\"/></a:spcBef>" +
        "<a:defRPr sz=\"4400\" b=\"1\"><a:solidFill><a:srgbClr val=\"1F3864\"/></a:solidFill>" +
        "<a:latin typeface=\"+mj-lt\"/><a:ea typeface=\"+mj-ea\"/></a:defRPr></lvl1pPr></p:titleStyle>" +
        "<p:bodyStyle><lvl1pPr indent=\"0\"><a:spcBef><a:spcPct val=\"0\"/></a:spcBef><a:buNone/>" +
        "<a:defRPr sz=\"2400\"><a:solidFill><a:srgbClr val=\"262626\"/></a:solidFill>" +
        "<a:latin typeface=\"+mn-lt\"/><a:ea typeface=\"+mn-ea\"/></a:defRPr></lvl1pPr></p:bodyStyle>" +
        "<p:otherStyle><lvl1pPr indent=\"0\"><a:defRPr sz=\"1800\"/></lvl1pPr></p:otherStyle></p:txStyles></p:sldMaster>"

    /** 备注母版：幻灯片缩略图区与备注文字区各一段样式，缺这张 PowerPoint 会拒绝备注页。 */
    private fun notesMasterXml(): String = OoxmlSupport.XML_HEAD +
        "<p:notesMaster xmlns:a=\"${OoxmlSupport.A_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" xmlns:p=\"${OoxmlSupport.P_NS}\">" +
        "<p:cSld><p:bg><p:bgRef idx=\"1001\"><a:schemeClr val=\"bg1\"/></p:bgRef></p:bg><p:spTree>" + shapeTreeHead() +
        "</p:spTree></p:cSld>" +
        "<p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" " +
        "accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>" +
        "<p:txStyles><p:titleStyle><lvl1pPr><a:defRPr sz=\"1200\"/></lvl1pPr></p:titleStyle>" +
        "<p:bodyStyle><lvl1pPr><a:defRPr sz=\"1200\"/></lvl1pPr></p:bodyStyle>" +
        "<p:otherStyle><lvl1pPr><a:defRPr sz=\"1200\"/></lvl1pPr></p:otherStyle></p:txStyles></p:notesMaster>"

    /**
     * 主题：颜色表 12 项、字体表两套（各三种脚本）、格式表五组，数量与次序都由架构写死。
     *
     * 少任一项 PowerPoint 与 WPS 都判包损坏，因此这一段整块固定，不接受调用方定制。
     */
    private fun themeXml(): String = OoxmlSupport.XML_HEAD +
        "<a:theme xmlns:a=\"${OoxmlSupport.A_NS}\" name=\"Eta\"><a:themeElements>" +
        "<a:clrScheme name=\"Eta\">" +
        "<a:dk1><a:sysClr val=\"windowText\" lastClr=\"000000\"/></a:dk1>" +
        "<a:lt1><a:sysClr val=\"window\" lastClr=\"FFFFFF\"/></a:lt1>" +
        "<a:dk2><a:srgbClr val=\"44546A\"/></a:dk2><a:lt2><a:srgbClr val=\"E7E6E6\"/></a:lt2>" +
        "<a:accent1><a:srgbClr val=\"2E5496\"/></a:accent1><a:accent2><a:srgbClr val=\"4472C4\"/></a:accent2>" +
        "<a:accent3><a:srgbClr val=\"7F9CC0\"/></a:accent3><a:accent4><a:srgbClr val=\"A9C4E8\"/></a:accent4>" +
        "<a:accent5><a:srgbClr val=\"00BFA5\"/></a:accent5><a:accent6><a:srgbClr val=\"ED7D31\"/></a:accent6>" +
        "<a:hlink><a:srgbClr val=\"0563C1\"/></a:hlink><a:folHlink><a:srgbClr val=\"954F72\"/></a:folHlink></a:clrScheme>" +
        "<a:fontScheme name=\"Eta\"><a:majorFont><a:latin typeface=\"Calibri Light\"/><a:ea typeface=\"等线 Light\"/><a:cs typeface=\"\"/></a:majorFont>" +
        "<a:minorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"等线\"/><a:cs typeface=\"\"/></a:minorFont></a:fontScheme>" +
        "<a:fmtScheme name=\"Office\">" +
        "<a:fillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>" +
        "<a:gradFill rotWithShape=\"1\"><a:gsLst><a:gs pos=\"0\"><a:schemeClr val=\"phClr\">" +
        "<a:lumMod val=\"110000\"/><a:satMod val=\"105000\"/><a:tint val=\"67000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"50000\"><a:schemeClr val=\"phClr\"><a:lumMod val=\"105000\"/><a:satMod val=\"103000\"/><a:tint val=\"73000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"100000\"><a:schemeClr val=\"phClr\"><a:lumMod val=\"105000\"/><a:satMod val=\"109000\"/><a:tint val=\"81000\"/></a:schemeClr></a:gs>" +
        "</a:gsLst><a:lin ang=\"5400000\" scaled=\"0\"/></a:gradFill>" +
        "<a:gradFill rotWithShape=\"1\"><a:gsLst><a:gs pos=\"0\"><a:schemeClr val=\"phClr\">" +
        "<a:satMod val=\"103000\"/><a:lumMod val=\"102000\"/><a:tint val=\"94000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"50000\"><a:schemeClr val=\"phClr\"><a:satMod val=\"110000\"/><a:lumMod val=\"100000\"/><a:shade val=\"100000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"100000\"><a:schemeClr val=\"phClr\"><a:lumMod val=\"99000\"/><a:satMod val=\"120000\"/><a:shade val=\"78000\"/></a:schemeClr></a:gs>" +
        "</a:gsLst><a:lin ang=\"5400000\" scaled=\"0\"/></a:gradFill></a:fillStyleLst>" +
        "<a:lnStyleLst><a:ln w=\"6350\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>" +
        "<a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln>" +
        "<a:ln w=\"12700\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>" +
        "<a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln>" +
        "<a:ln w=\"19050\" cap=\"flat\" cmpd=\"sng\" algn=\"ctr\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>" +
        "<a:prstDash val=\"solid\"/><a:miter lim=\"800000\"/></a:ln></a:lnStyleLst>" +
        "<a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle>" +
        "<a:effectStyle><a:effectLst><a:outerShdw blurRad=\"57150\" dist=\"19050\" dir=\"5400000\" algn=\"ctr\" rotWithShape=\"0\">" +
        "<a:srgbClr val=\"000000\"><a:alpha val=\"63000\"/></a:srgbClr></a:outerShdw></a:effectLst></a:effectStyle></a:effectStyleLst>" +
        "<a:bgFillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill>" +
        "<a:solidFill><a:schemeClr val=\"phClr\"><a:tint val=\"95000\"/><a:satMod val=\"170000\"/></a:schemeClr></a:solidFill>" +
        "<a:gradFill rotWithShape=\"1\"><a:gsLst><a:gs pos=\"0\"><a:schemeClr val=\"phClr\">" +
        "<a:tint val=\"93000\"/><a:satMod val=\"150000\"/><a:shade val=\"98000\"/><a:lumMod val=\"102000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"50000\"><a:schemeClr val=\"phClr\"><a:tint val=\"98000\"/><a:satMod val=\"130000\"/><a:shade val=\"90000\"/>" +
        "<a:lumMod val=\"103000\"/></a:schemeClr></a:gs>" +
        "<a:gs pos=\"100000\"><a:schemeClr val=\"phClr\"><a:shade val=\"63000\"/><a:satMod val=\"120000\"/></a:schemeClr></a:gs>" +
        "</a:gsLst><a:lin ang=\"5400000\" scaled=\"0\"/></a:gradFill></a:bgFillStyleLst>" +
        "</a:fmtScheme></a:themeElements><a:objectDefaults/><a:extraClrSchemeLst/></a:theme>"

    private data class EmuBox(val x: Int, val y: Int, val width: Int, val height: Int)
}
