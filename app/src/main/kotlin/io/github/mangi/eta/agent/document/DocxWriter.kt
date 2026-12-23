package io.github.mangi.eta.agent.document

import io.github.mangi.eta.agent.document.OoxmlSupport.Counter
import io.github.mangi.eta.agent.document.OoxmlSupport.Part
import io.github.mangi.eta.agent.document.OoxmlSupport.Payload

/**
 * DOCX 容器：`word/document.xml` 加样式表与编号表，图片另成 `word/media` 一组部件。
 *
 * 只写正文、样式、列表编号与内联图片，不写页眉页脚与批注——那几样各要多一份关系表，
 * 缺一份就整个包判损坏；正文能读回来的部分由 [OfficeDocumentReader] 逐条验。
 */
internal object DocxWriter {
    private const val DOCUMENT_TARGET = "word/document.xml"
    private const val DOCUMENT_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
    private const val STYLES_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"
    private const val NUMBERING_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"

    fun write(spec: DocumentWriteSpec, images: List<EmbeddedImage> = emptyList()): Payload {
        val counter = Counter()
        val media = DocxMedia(images)
        val contentWidthTwips = DocumentWritePlan.millimetresToTwips(
            DocumentWritePlan.paperOf(spec.page).contentWidthMillimetres,
        )
        val body = buildString {
            if (spec.title.isNotBlank()) append(paragraph("Title", spec.title, counter))
            spec.subtitle?.let { append(paragraph("Subtitle", it, counter)) }
            DocumentWritePlan.docxNodes(spec).forEach { node -> append(block(node, counter, contentWidthTwips, media)) }
            append(sectionProperties(spec.page))
        }
        val payload = OoxmlSupport.zip(
            listOf(
                Part(
                    "[Content_Types].xml",
                    OoxmlSupport.packagePart(
                        listOf(
                            "/word/styles.xml" to STYLES_TYPE,
                            "/word/numbering.xml" to NUMBERING_TYPE,
                        ),
                        mainTarget = "/$DOCUMENT_TARGET",
                        mainType = DOCUMENT_TYPE,
                        mediaDefaults = media.defaults(),
                    ),
                ),
                Part("_rels/.rels", OoxmlSupport.rootRels(DOCUMENT_TARGET)),
                Part("docProps/core.xml", OoxmlSupport.coreXml(spec.title, spec.subtitle, spec.author)),
                Part("word/_rels/document.xml.rels", documentRels(media)),
                Part("word/styles.xml", stylesXml()),
                Part("word/numbering.xml", numberingXml()),
                Part(
                    DOCUMENT_TARGET,
                    OoxmlSupport.XML_HEAD +
                        "<w:document xmlns:w=\"${OoxmlSupport.W_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\" " +
                        "xmlns:wp=\"${OoxmlSupport.WP_NS}\" xmlns:a=\"${OoxmlSupport.A_NS}\" " +
                        "xmlns:pic=\"${OoxmlSupport.PIC_NS}\">" +
                        "<w:body>$body</w:body></w:document>",
                ),
            ) + media.parts(),
            counter,
        )
        return payload.copy(placed = media.placed)
    }

    /**
     * 这一份 docx 的媒体台账：一处引用→一条图、关系号、包内条目与写出去后的实际盒子。
     *
     * 关系号按**包内条目**排：同一路径的两种宽度共用一条媒体，也就共用一个 `rId`，
     * 但两处引用的排版盒子不同，所以查图要按整份请求查，不能按路径查。
     * `placed` 按写出的次序收集，回执与文件因此一条对一个。
     */
    private class DocxMedia(private val images: List<EmbeddedImage>) {
        private val byRequest = images.associateBy { it.request }

        /** 一个条目一条关系：同一路径被两种写法引用时这里只留第一条，避免出现两条同名 zip 条目。 */
        private val media: List<EmbeddedImage> = images.distinctBy { it.partName }
        private val numberByPart = media.withIndex().associate { (index, image) -> image.partName to index }
        val placed = mutableListOf<PlacedImage>()

        fun find(request: ImageRequest): EmbeddedImage? = byRequest[request]

        fun relationshipId(image: EmbeddedImage): String = "rId${FIRST_REL_ID + (numberByPart[image.partName] ?: 0)}"

        /** 关系表的 `Target` 相对于 `word/`，部件名相对包根，两者只差这一段前缀。 */
        fun relationships(): List<String> = media.mapIndexed { index, image ->
            OoxmlSupport.relationship(
                "rId${FIRST_REL_ID + index}",
                "${OoxmlSupport.REL_BASE}image",
                image.partName.removePrefix(PART_NAME_PREFIX),
            )
        }

        fun parts(): List<Part> = media.map { Part(it.partName, it.bytes) }

        fun defaults(): List<Pair<String, String>> =
            media.map { it.header.format }.distinct().map { it.partExtension to it.contentType }

        /**
         * 记一次「这一处放出去了」，并回它的序号。
         *
         * 序号从 1 起、每次调用都不同，正好当 `wp:docPr` 的 id 用：同一路径在两处引用只嵌一份字节，
         * 但两处要两个不同的 id——Word 见到重复 id 会判文档内容有问题。
         */
        fun record(image: EmbeddedImage): Int {
            placed += PlacedImage.of(image, image.partName, image.box)
            return placed.size
        }

        private companion object {
            /** `rId1`/`rId2` 已经是样式表与编号表，图片从第三条起。 */
            const val FIRST_REL_ID = 3

            /** 媒体部件写在包根的 `word/media/` 下，关系表的 Target 相对 `word/document.xml` 所在目录。 */
            const val PART_NAME_PREFIX = "word/"
        }
    }

    /**
     * 内联图：`<w:drawing><wp:inline>` 走正文栏宽，不浮在文字上。
     *
     * 用 inline 而不是 anchor：anchor 要另写定位表，位置由 Word 的排版引擎二次决定，
     * 而我们报出去的尺寸在这一版里必须就是文件里的那一个。
     */
    private fun drawing(image: EmbeddedImage, ordinal: Int, media: DocxMedia, counter: Counter): String {
        val box = image.box
        val relId = media.relationshipId(image)
        val docPrId = ordinal
        val alt = image.alt?.let { OoxmlSupport.escape(OoxmlSupport.clean(it, counter)) }
        val description = if (alt == null) "" else " descr=\"$alt\""
        val name = OoxmlSupport.escape("${image.header.format.label} ${image.partName.substringAfterLast('/')}")
        return "<w:p><w:pPr><w:pStyle w:val=\"BodyText\"/></w:pPr><w:r><w:drawing>" +
            "<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">" +
            "<wp:extent cx=\"${box.widthEmu}\" cy=\"${box.heightEmu}\"/>" +
            "<wp:effectExtent l=\"0\" t=\"0\" r=\"0\" b=\"0\"/>" +
            "<wp:docPr id=\"$docPrId\" name=\"$name\"$description/>" +
            "<wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect=\"1\"/></wp:cNvGraphicFramePr>" +
            "<a:graphic><a:graphicData uri=\"${OoxmlSupport.PIC_NS}\">" +
            "<pic:pic><pic:nvPicPr><pic:cNvPr id=\"$docPrId\" name=\"$name\"/>" +
            "<pic:cNvPicPr><a:picLocks noChangeAspect=\"1\" noChangeArrowheads=\"1\"/></pic:cNvPicPr></pic:nvPicPr>" +
            "<pic:blipFill><a:blip r:embed=\"$relId\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>" +
            "<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"${box.widthEmu}\" cy=\"${box.heightEmu}\"/></a:xfrm>" +
            "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr>" +
            "</pic:pic></a:graphicData></a:graphic>" +
            "</wp:inline></w:drawing></w:r></w:p>"
    }

    private fun block(
        node: DocumentNode,
        counter: Counter,
        contentWidthTwips: Int,
        media: DocxMedia,
    ): String = when (node) {
        is DocumentNode.Heading -> paragraph("Heading${node.level}", node.text, counter)
        is DocumentNode.Paragraph -> paragraph("BodyText", node.text, counter)
        is DocumentNode.Quote -> paragraph("Quote", node.text, counter)
        is DocumentNode.Code -> paragraph("CodeBlock", node.text, counter)
        is DocumentNode.Image -> {
            val image = media.find(node.request)
                ?: throw DocumentSpecException(
                    "WRITE_IMAGE_UNBOUND",
                    "正文引用了 ${node.request.path}，但这一份的媒体台账里没有它：本次一个字节都没写。",
                )
            drawing(image, media.record(image), media, counter)
        }
        is DocumentNode.Bullets -> node.items.joinToString("") { item ->
            paragraph(
                styleId = "ListParagraph",
                text = item,
                counter = counter,
                extraProperties = "<w:numPr><w:ilvl w:val=\"${node.level}\"/>" +
                    "<w:numId w:val=\"${if (node.ordered) ORDERED_NUM_ID else BULLET_NUM_ID}\"/></w:numPr>",
            )
        }

        is DocumentNode.Table -> table(node, counter, contentWidthTwips)
        DocumentNode.PageBreak -> "<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>"
    }

    private fun paragraph(
        styleId: String,
        text: String,
        counter: Counter,
        extraProperties: String = "",
    ): String = "<w:p><w:pPr><w:pStyle w:val=\"$styleId\"/>$extraProperties</w:pPr>${runs(text, counter)}</w:p>"

    /**
     * 段内换行写成 `<w:br/>`，而不是把一行拆成一段。
     *
     * 拆段会让代码块读回来时变成 N 条段落，条数与写进去的都不相等；只分 run 不写 `<w:br/>` 则更糟：
     * 换行整个丢掉，两行连成一行。[OfficeDocumentReader] 见到 `br` 才补回 `\n`。
     */
    private fun runs(text: String, counter: Counter): String {
        val cleaned = OoxmlSupport.clean(text, counter)
        if (cleaned.isEmpty()) return "<w:r><w:t xml:space=\"preserve\"></w:t></w:r>"
        return cleaned.split('\n').joinToString("<w:r><w:br/></w:r>") { line ->
            "<w:r><w:t xml:space=\"preserve\">${OoxmlSupport.escape(line)}</w:t></w:r>"
        }
    }

    /** 表格：列头单独一行，正文按最长行的列数补齐，格子数与 [DocumentWritePlan] 里补的空格一致。 */
    private fun table(node: DocumentNode.Table, counter: Counter, contentWidthTwips: Int): String {
        val columns = maxOf(node.columns.size, node.rows.maxOfOrNull { it.size } ?: 0)
        if (columns == 0) return ""
        val columnWidth = (contentWidthTwips / columns).coerceAtLeast(1)
        val rows = buildString {
            if (node.columns.isNotEmpty()) append(tableRow(node.columns, columns, "TableHeader", counter))
            node.rows.forEach { row -> append(tableRow(row, columns, "TableText", counter)) }
        }
        val grid = (1..columns).joinToString("") { "<w:gridCol w:w=\"$columnWidth\"/>" }
        return "<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"0\" w:type=\"auto\"/>" +
            "<w:tblLook w:val=\"04A0\" w:firstRow=\"1\" w:lastRow=\"0\" w:firstColumn=\"1\" w:lastColumn=\"0\" w:noHBand=\"0\" w:noVBand=\"1\"/>" +
            "</w:tblPr><w:tblGrid>$grid</w:tblGrid>$rows</w:tbl>" +
            paragraph("BodyText", "", counter)
    }

    private fun tableRow(
        values: List<String>,
        columns: Int,
        styleId: String,
        counter: Counter,
    ): String = "<w:tr>" + (0 until columns).joinToString("") { index ->
        "<w:tc><w:tcPr><w:tcW w:w=\"0\" w:type=\"auto\"/></w:tcPr>" +
            paragraph(styleId, values.getOrElse(index) { "" }, counter) + "</w:tc>"
    } + "</w:tr>"

    private fun sectionProperties(page: PageSpec): String {
        val paper = DocumentWritePlan.paperOf(page)
        val width = DocumentWritePlan.millimetresToTwips(paper.widthMillimetres)
        val height = DocumentWritePlan.millimetresToTwips(paper.heightMillimetres)
        val margin = DocumentWritePlan.millimetresToTwips(paper.marginMillimetres)
        return "<w:sectPr><w:pgSz w:w=\"$width\" w:h=\"$height\"" +
            (if (page.landscape) " w:orient=\"landscape\"" else "") + "/>" +
            "<w:pgMar w:top=\"$margin\" w:right=\"$margin\" w:bottom=\"$margin\" w:left=\"$margin\"" +
            " w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr>"
    }

    private fun documentRels(media: DocxMedia): String = OoxmlSupport.relationships(
        OoxmlSupport.relationship("rId1", "${OoxmlSupport.REL_BASE}styles", "styles.xml"),
        OoxmlSupport.relationship("rId2", "${OoxmlSupport.REL_BASE}numbering", "numbering.xml"),
        *media.relationships().toTypedArray(),
    )

    /**
     * 样式表里每个 `w:styleId` 与 [block] 用的名字一一对应。
     *
     * 标题样式名必须以 `Heading` 开头、或用 `Title`：[OfficeDocumentReader] 认这两种写法才把段落判成标题，
     * 换名会让写进去的层级在读回来时降级成正文。
     */
    private fun stylesXml(): String = OoxmlSupport.XML_HEAD +
        "<w:styles xmlns:w=\"${OoxmlSupport.W_NS}\">" +
        "<w:docDefaults><w:rPrDefault><w:rPr>" +
        "<w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:eastAsia=\"等线\" w:cs=\"Calibri\"/>" +
        "<w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/><w:lang w:val=\"en-US\" w:eastAsia=\"zh-CN\"/>" +
        "</w:rPr></w:rPrDefault><w:pPrDefault/></w:docDefaults>" +
        "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"Title\"><w:name w:val=\"Title\"/>" +
        "<w:pPr><w:spacing w:before=\"240\" w:after=\"120\"/></w:pPr>" +
        "<w:rPr><w:b/><w:sz w:val=\"48\"/><w:color w:val=\"1F3864\"/></w:rPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"Subtitle\"><w:name w:val=\"Subtitle\"/>" +
        "<w:pPr><w:spacing w:after=\"240\"/></w:pPr>" +
        "<w:rPr><w:sz w:val=\"28\"/><w:color w:val=\"44546A\"/></w:rPr></w:style>" +
        (1..DocumentWritePlan.MAX_OUTLINE_DEPTH).joinToString("") { level ->
            "<w:style w:type=\"paragraph\" w:styleId=\"Heading$level\"><w:name w:val=\"heading $level\"/>" +
                "<w:basedOn w:val=\"Normal\"/><w:next w:val=\"BodyText\"/>" +
                "<w:pPr><w:keepNext/><w:spacing w:before=\"${440 - level * 60}\" w:after=\"120\"/>" +
                "<w:outlineLvl w:val=\"${level - 1}\"/></w:pPr>" +
                "<w:rPr><w:b/><w:sz w:val=\"${52 - level * 6}\"/><w:color w:val=\"1F3864\"/></w:rPr></w:style>"
        } +
        "<w:style w:type=\"paragraph\" w:styleId=\"BodyText\"><w:name w:val=\"Body Text\"/>" +
        "<w:pPr><w:spacing w:after=\"120\"/><w:jc w:val=\"left\"/></w:pPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"Quote\"><w:name w:val=\"Quote\"/><w:basedOn w:val=\"BodyText\"/>" +
        "<w:pPr><w:ind w:left=\"480\"/><w:pBdr><w:left w:val=\"single\" w:sz=\"18\" w:space=\"8\" w:color=\"2E5496\"/></w:pBdr></w:pPr>" +
        "<w:rPr><w:i/><w:color w:val=\"44546A\"/></w:rPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"CodeBlock\"><w:name w:val=\"Code\"/>" +
        "<w:pPr><w:spacing w:after=\"120\"/><w:shd w:val=\"clear\" w:fill=\"F2F2F2\"/></w:pPr>" +
        "<w:rPr><w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\" w:eastAsia=\"等线\"/><w:sz w:val=\"20\"/></w:rPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"ListParagraph\"><w:name w:val=\"List Paragraph\"/>" +
        "<w:basedOn w:val=\"BodyText\"/><w:pPr><w:ind w:left=\"720\"/></w:pPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"TableHeader\"><w:name w:val=\"Table Header\"/>" +
        "<w:basedOn w:val=\"BodyText\"/><w:pPr><w:spacing w:after=\"0\"/></w:pPr>" +
        "<w:rPr><w:b/><w:color w:val=\"FFFFFF\"/></w:rPr></w:style>" +
        "<w:style w:type=\"paragraph\" w:styleId=\"TableText\"><w:name w:val=\"Table Text\"/>" +
        "<w:pPr><w:spacing w:after=\"0\"/></w:pPr></w:style>" +
        "<w:style w:type=\"table\" w:styleId=\"TableGrid\"><w:name w:val=\"Table Grid\"/><w:tblPr><w:tblBorders>" +
        "<w:top w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "<w:left w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "<w:bottom w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "<w:right w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "<w:insideH w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "<w:insideV w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"BFBFBF\"/>" +
        "</w:tblBorders></w:tblPr></w:style>" +
        "</w:styles>"

    /**
     * 编号表：abstractNum 0 是无序列表，1 是有序列表，各四级；`w:num` 把这两条编成 numId 1 与 2。
     *
     * 层级缩进必须与 [block] 写的 `w:ilvl` 同上限（[DocumentWritePlan.MAX_OUTLINE_DEPTH]），
     * 少一级时 Word 会把该级降级成 0 级——缩进没了，但从文件里看不出被降级。
     */
    private fun numberingXml(): String {
        val levels = (0 until DocumentWritePlan.MAX_OUTLINE_DEPTH).joinToString("") { level ->
            val indent = LIST_BASE_INDENT + level * LIST_LEVEL_INDENT
            "<w:lvl w:ilvl=\"$level\"><w:start w:val=\"1\"/>" +
                "<w:numFmt w:val=\"bullet\"/><w:lvlText w:val=\"${bulletText(level)}\"/>" +
                "<w:lvlJc w:val=\"left\"/><w:pPr><w:ind w:left=\"$indent\" w:hanging=\"$LIST_HANGING\"/></w:pPr>" +
                "<w:rPr><w:rFonts w:ascii=\"Arial\" w:hAnsi=\"Arial\" w:hint=\"default\"/></w:rPr></w:lvl>"
        }
        val decimal = (0 until DocumentWritePlan.MAX_OUTLINE_DEPTH).joinToString("") { level ->
            val indent = LIST_BASE_INDENT + level * LIST_LEVEL_INDENT
            "<w:lvl w:ilvl=\"$level\"><w:start w:val=\"1\"/><w:numFmt w:val=\"decimal\"/>" +
                "<w:lvlText w:val=\"%${level + 1}.\"/><w:lvlJc w:val=\"left\"/>" +
                "<w:pPr><w:ind w:left=\"$indent\" w:hanging=\"$LIST_HANGING\"/></w:pPr></w:lvl>"
        }
        return OoxmlSupport.XML_HEAD +
            "<w:numbering xmlns:w=\"${OoxmlSupport.W_NS}\">" +
            "<w:abstractNum w:abstractNumId=\"0\"><w:multiLevelType w:val=\"hybridMultilevel\"/>$levels</w:abstractNum>" +
            "<w:abstractNum w:abstractNumId=\"1\"><w:multiLevelType w:val=\"hybridMultilevel\"/>$decimal</w:abstractNum>" +
            "<w:num w:numId=\"$BULLET_NUM_ID\"><w:abstractNumId w:val=\"0\"/></w:num>" +
            "<w:num w:numId=\"$ORDERED_NUM_ID\"><w:abstractNumId w:val=\"1\"/></w:num>" +
            "</w:numbering>"
    }

    private fun bulletText(level: Int): String = BULLET_MARKS[minOf(level, BULLET_MARKS.lastIndex)]

    private const val BULLET_NUM_ID = 1
    private const val ORDERED_NUM_ID = 2

    /** 列表缩进按缇算：0 级 720，每下一级加 360，悬挂 360——与样式表里 ListParagraph 的左缩进同源。 */
    private const val LIST_BASE_INDENT = 720
    private const val LIST_LEVEL_INDENT = 360
    private const val LIST_HANGING = 360

    private val BULLET_MARKS = listOf("•", "◦", "▪", "‣")
}
