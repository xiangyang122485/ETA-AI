package io.github.mangi.eta.agent.document

import io.github.mangi.eta.agent.document.OoxmlSupport.Counter
import io.github.mangi.eta.agent.document.OoxmlSupport.Part
import io.github.mangi.eta.agent.document.OoxmlSupport.Payload

/**
 * XLSX 容器：一份工作簿、每张表一个部件、一份样式表。
 *
 * 文本一律写成 `t="inlineStr"`，不建共享字符串表：少一个部件与一份关系表，读回来的文本完全一样，
 * 只是同一串重复出现时占的字节多一些。
 */
internal object XlsxWriter {
    private const val WORKBOOK_TARGET = "xl/workbook.xml"
    private const val WORKBOOK_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"
    private const val WORKSHEET_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"
    private const val STYLES_TYPE = "application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"
    private const val REL_WORKSHEET = "${OoxmlSupport.REL_BASE}worksheet"
    private const val REL_STYLES = "${OoxmlSupport.REL_BASE}styles"

    /** 样式表里 cellXfs 的下标：0 是正文，1 是列头。 */
    private const val STYLE_BODY = 0
    private const val STYLE_HEADER = 1

    fun write(spec: DocumentWriteSpec): Payload {
        val counter = Counter()
        // 一张表都没有时仍要给一张：Excel 拒绝打开没有任何工作表的簿。
        val sheets = spec.sheets.ifEmpty { listOf(SheetSpec("Sheet1", emptyList(), emptyList(), freezeHeader = false)) }
        val workbookRels = OoxmlSupport.relationships(
            *(1..sheets.size).map { index ->
                OoxmlSupport.relationship("rId$index", REL_WORKSHEET, "worksheets/sheet$index.xml")
            }.toTypedArray() +
                OoxmlSupport.relationship("rId${sheets.size + 1}", REL_STYLES, "styles.xml"),
        )
        val parts = mutableListOf(
            Part(
                "[Content_Types].xml",
                OoxmlSupport.packagePart(
                    listOf("/xl/styles.xml" to STYLES_TYPE) +
                        sheets.indices.map { index -> "/xl/worksheets/sheet${index + 1}.xml" to WORKSHEET_TYPE },
                    mainTarget = "/$WORKBOOK_TARGET",
                    mainType = WORKBOOK_TYPE,
                ),
            ),
            Part("_rels/.rels", OoxmlSupport.rootRels(WORKBOOK_TARGET)),
            Part("docProps/core.xml", OoxmlSupport.coreXml(spec.title, spec.subtitle, spec.author)),
            Part(WORKBOOK_TARGET, workbookXml(sheets)),
            Part("xl/_rels/workbook.xml.rels", workbookRels),
            Part("xl/styles.xml", stylesXml()),
        )
        sheets.forEachIndexed { index, sheet ->
            parts += Part("xl/worksheets/sheet${index + 1}.xml", sheetXml(sheet, counter))
        }
        return OoxmlSupport.zip(parts, counter)
    }

    private fun workbookXml(sheets: List<SheetSpec>): String = OoxmlSupport.XML_HEAD +
        "<workbook xmlns=\"${OoxmlSupport.SHEET_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\"><sheets>" +
        sheets.mapIndexed { index, sheet ->
            "<sheet name=\"${OoxmlSupport.escape(sheet.name)}\" sheetId=\"${index + 1}\" r:id=\"rId${index + 1}\"/>"
        }.joinToString("") +
        "</sheets></workbook>"

    /**
     * 一张表：列头占第一行，正文紧随其后。
     *
     * 冻结首行只在真有列头且行数大于一时写：没有列头却冻结，Excel 会把第一条正文当成标题钉住。
     */
    private fun sheetXml(sheet: SheetSpec, counter: Counter): String {
        val rows = buildList {
            if (sheet.columns.isNotEmpty()) add(sheet.columns)
            addAll(sheet.rows)
        }
        val columns = maxOf(sheet.columns.size, rows.maxOfOrNull { it.size } ?: 0)
        val hasHeader = sheet.columns.isNotEmpty()
        val freeze = hasHeader && sheet.freezeHeader && rows.size > 1
        val view = if (freeze) {
            "<sheetView workbookViewId=\"0\"><pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>" +
                "<selection pane=\"bottomLeft\" sqref=\"A2\"/></sheetView>"
        } else {
            "<sheetView workbookViewId=\"0\"/>"
        }
        val cols = if (columns == 0) {
            ""
        } else {
            "<cols>" + (1..columns).joinToString("") { column ->
                "<col min=\"$column\" max=\"$column\" width=\"${columnWidth(rows, column - 1)}\" customWidth=\"1\"/>"
            } + "</cols>"
        }
        val data = rows.mapIndexed { rowIndex, values ->
            val number = rowIndex + 1
            val style = if (hasHeader && rowIndex == 0) STYLE_HEADER else STYLE_BODY
            val cells = (0 until columns).joinToString("") { column ->
                cell(OoxmlSupport.columnName(column + 1) + number, values.getOrElse(column) { "" }, style, counter)
            }
            "<row r=\"$number\" spans=\"1:${columns.coerceAtLeast(1)}\">$cells</row>"
        }.joinToString("")
        val dimension = if (rows.isEmpty() || columns == 0) {
            "A1:A1"
        } else {
            "A1:${OoxmlSupport.columnName(columns)}${rows.size}"
        }
        return OoxmlSupport.XML_HEAD +
            "<worksheet xmlns=\"${OoxmlSupport.SHEET_NS}\" xmlns:r=\"${OoxmlSupport.R_NS}\">" +
            "<dimension ref=\"$dimension\"/>" +
            "<sheetViews>$view</sheetViews>" +
            "<sheetFormatPr defaultRowHeight=\"14.4\"/>" +
            cols +
            "<sheetData>$data</sheetData>" +
            "</worksheet>"
    }

    /**
     * 一格：整串是十进制数才按数值写，其余写文本。
     *
     * 带前导零（工号、手机号）、带千分位或带单位的写法留在文本里——按数值写进去会换成另一个数，
     * 而差额在表格里看不出来。
     */
    private fun cell(reference: String, text: String, style: Int, counter: Counter): String {
        val value = OoxmlSupport.clean(text, counter)
        if (value.isEmpty()) return ""
        val numeric = value.toDoubleOrNull()
        return if (value.matches(NUMERIC_TEXT) && numeric != null && numeric.isFinite()) {
            "<c r=\"$reference\" s=\"$style\"><v>${trimNumber(numeric)}</v></c>"
        } else {
            "<c r=\"$reference\" s=\"$style\" t=\"inlineStr\"><is><t xml:space=\"preserve\">" +
                OoxmlSupport.escape(value) + "</t></is></c>"
        }
    }

    private fun trimNumber(value: Double): String =
        if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e15) {
            value.toLong().toString()
        } else {
            value.toString()
        }

    /** 列宽按最长格估：中日韩字符按两格宽算，下限 9、上限 60。 */
    private fun columnWidth(rows: List<List<String>>, column: Int): String {
        var widest = 0
        rows.forEach { row ->
            val text = row.getOrElse(column) { "" }
            val displayWidth = text.sumOf { if (it.code > 0x2E7F) 2 else 1 }
            if (displayWidth > widest) widest = displayWidth
        }
        return (widest + 2).coerceIn(9, 60).toString()
    }

    /**
     * 最低必要样式表：两种字、三种填充、两种边框，`cellXfs` 里排成正文与列头两档。
     *
     * `fills` 的前两格（无填充、gray125）是 Excel 的硬性要求，少一格整份簿判损坏；
     * 列头用第 3 格，因此这里的顺序不能改。
     */
    private fun stylesXml(): String = OoxmlSupport.XML_HEAD +
        "<styleSheet xmlns=\"${OoxmlSupport.SHEET_NS}\">" +
        "<fonts count=\"2\">" +
        "<font><sz val=\"11\"/><color theme=\"1\"/><name val=\"Calibri\"/><charset val=\"134\"/></font>" +
        "<font><b/><sz val=\"11\"/><color rgb=\"FFFFFFFF\"/><name val=\"Calibri\"/><charset val=\"134\"/></font>" +
        "</fonts>" +
        "<fills count=\"3\">" +
        "<fill><patternFill patternType=\"none\"/></fill>" +
        "<fill><patternFill patternType=\"gray125\"/></fill>" +
        "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FF2E5496\"/><bgColor indexed=\"64\"/></patternFill></fill>" +
        "</fills>" +
        "<borders count=\"2\">" +
        "<border><left/><right/><top/><bottom/><diagonal/></border>" +
        "<border><left style=\"thin\"><color rgb=\"FFBFBFBF\"/></left><right style=\"thin\"><color rgb=\"FFBFBFBF\"/></right>" +
        "<top style=\"thin\"><color rgb=\"FFBFBFBF\"/></top><bottom style=\"thin\"><color rgb=\"FFBFBFBF\"/></bottom>" +
        "<diagonal/></border>" +
        "</borders>" +
        "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
        "<cellXfs count=\"2\">" +
        "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\">" +
        "<alignment vertical=\"top\" wrapText=\"1\"/></xf>" +
        "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\">" +
        "<alignment horizontal=\"left\" vertical=\"center\"/></xf>" +
        "</cellXfs>" +
        "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>" +
        "</styleSheet>"

    private val NUMERIC_TEXT = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?""")
}
