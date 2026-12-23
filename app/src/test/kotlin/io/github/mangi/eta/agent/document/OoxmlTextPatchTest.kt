package io.github.mangi.eta.agent.document

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 正文条目字面替换的守卫。
 *
 * 这条路改的是别人生成的文件，所以断言看的都是「除了那一段字符数据，还有别的东西被动过没有」：
 * 标签、属性、命名空间前缀、转义写法与没有命中的条目都要原样保留。
 * 文本元素按去掉前缀后的本地名认，与 [OfficeDocumentReader] 同一口径——注音算不算正文也按容器分档，
 * 读得到的那批字与改得到的那批字必须是同一批。
 */
class OoxmlTextPatchTest {
    @Test
    fun onlyTextElementContentIsRewrittenNotTagsAttributesOrNeighbouringText() {
        val part = """<w:p w:rsidR="00A">""" +
            """<w:r w:val="甲"><w:t>甲</w:t></w:r>""" +
            """<w:r><w:t>甲也在这一段</w:t></w:r></w:p>"""
        val counts = OoxmlTextPatch.count(part, listOf(edit("甲", "丙", all = true)), false)
        val patched = OoxmlTextPatch.apply(part, listOf(edit("甲", "丙", all = true)), listOf(2), false)
        assertEquals(listOf(2), counts)
        assertEquals(listOf(2), patched.hits)
        assertEquals(
            """<w:p w:rsidR="00A">""" +
            """<w:r w:val="甲"><w:t>丙</w:t></w:r>""" +
            """<w:r><w:t>丙也在这一段</w:t></w:r></w:p>""",
            patched.xml,
        )
    }

    /** 一条替换在一格里只改第一处：额度由调用方按整份文档的命中数给出，不是按条目次序改到算完。 */
    @Test
    fun aSingleAllowanceReachesOnlyTheFirstTextElement() {
        val part = "<w:p><w:r><w:t>目标</w:t></w:r><w:r><w:t>目标也在</w:t></w:r></w:p>"
        val counts = OoxmlTextPatch.count(part, listOf(edit("目标", "改写", all = false)), false)
        val patched = OoxmlTextPatch.apply(part, listOf(edit("目标", "改写", all = false)), listOf(1), false)
        assertEquals(listOf(2), counts)
        assertEquals(listOf(1), patched.hits)
        assertEquals("<w:p><w:r><w:t>改写</w:t></w:r><w:r><w:t>目标也在</w:t></w:r></w:p>", patched.xml)
    }

    /** 前缀是文档自己声明的别名，不同生成器写的不一样；本地名才是稳定的一半。 */
    @Test
    fun textElementIsRecognisedByLocalNameWhateverPrefixTheProducerDeclared() {
        listOf("w:t", "a:t", "m:t", "t").forEach { tag ->
            val part = "<root><$tag>原文</$tag></root>"
            assertEquals(tag, listOf(1), OoxmlTextPatch.count(part, listOf(edit("原文", "新文")), false))
            assertEquals(tag, "<root><$tag>新文</$tag></root>", OoxmlTextPatch.apply(part, listOf(edit("原文", "新文")), listOf(1), false).xml)
        }
    }

    /** 匹配按解开的字符做，写回时重新转义：模型看到的是正文，不是转义串。 */
    @Test
    fun entitiesAreDecodedForMatchingAndReEncodedOnTheWayOut() {
        val part = "<w:p><w:r><w:t>A&amp;B &lt;x&gt; 与 &#65;1</w:t></w:r></w:p>"
        assertEquals(listOf(1, 1), OoxmlTextPatch.count(part, listOf(edit("A&B <x>", "Q"), edit("A1", "Z")), false))
        val patched = OoxmlTextPatch.apply(part, listOf(edit("A&B <x>", "Q"), edit("A1", "Z")), listOf(1, 1), false)
        assertEquals("<w:p><w:r><w:t>Q 与 Z</w:t></w:r></w:p>", patched.xml)
    }

    /** 没命中的条目连写法都不动：已经转义的、甚至不成体的那个 `&` 都按原样留着。 */
    @Test
    fun partsWithoutAMatchKeepTheirExactOriginalSpelling() {
        val part = "<w:p><w:r><w:t>裸&号与&amp;转义</w:t></w:r><w:r><w:t>改这里</w:t></w:r></w:p>"
        val patched = OoxmlTextPatch.apply(part, listOf(edit("改这里", "改好了")), listOf(1), false)
        assertEquals(
            "<w:p><w:r><w:t>裸&号与&amp;转义</w:t></w:r><w:r><w:t>改好了</w:t></w:r></w:p>",
            patched.xml,
        )
    }

    /** 写进去的新文字首尾带空格时补 xml:space="preserve"，否则办公套件会把空格当排版丢掉。 */
    @Test
    fun whitespaceAtTheEdgesOfNewTextGetsAPreserveAttributeOnlyWhenTheTagLacksOne() {
        val plain = "<w:p><w:r><w:t>原文</w:t></w:r></w:p>"
        val first = OoxmlTextPatch.apply(plain, listOf(edit("原文", " 新 ")), listOf(1), false)
        assertEquals(1, first.spaceAttributesAdded)
        assertEquals("<w:p><w:r><w:t xml:space=\"preserve\"> 新 </w:t></w:r></w:p>", first.xml)
        // 已经带这个属性的标签不再重复加一份。
        val second = OoxmlTextPatch.apply(first.xml, listOf(edit("新", "改")), listOf(1), false)
        assertEquals(0, second.spaceAttributesAdded)
        assertEquals("<w:p><w:r><w:t xml:space=\"preserve\"> 改 </w:t></w:r></w:p>", second.xml)
        // 首尾没有空格就不需要这个属性。
        assertEquals(0, OoxmlTextPatch.apply(plain, listOf(edit("原文", "新文")), listOf(1), false).spaceAttributesAdded)
    }

    /** 自闭合与配不上闭合标签的那一段都不是可改的正文，跳过而不是改坏。 */
    @Test
    fun selfClosingTextElementsDoNotReachTheNextClosingTag() {
        // `<w:t/>` 没有正文。把它的闭合标签算成后面那个 `</w:t>` 的话，
        // 中间两个闭合标签与下一个开标签都会当成字符数据被改写——那是把标记结构改掉，不是改正文。
        val part = "<w:p><w:r><w:t/></w:r><w:r><w:t>正文</w:t></w:r></w:p>"
        assertEquals(listOf(0, 1), OoxmlTextPatch.count(part, listOf(edit("w:t", "坏"), edit("正文", "改好")), false))
        assertEquals(part, OoxmlTextPatch.apply(part, listOf(edit("w:t", "坏")), listOf(1), false).xml)
        val patched = OoxmlTextPatch.apply(part, listOf(edit("正文", "改好")), listOf(1), false)
        assertEquals("<w:p><w:r><w:t/></w:r><w:r><w:t>改好</w:t></w:r></w:p>", patched.xml)
        // 不带前缀的自闭合写法走同一条判断。
        val bare = "<root><t/><t>正文</t></root>"
        assertEquals(listOf(0), OoxmlTextPatch.count(bare, listOf(edit("t", "坏")), false))
        assertEquals(bare, OoxmlTextPatch.apply(bare, listOf(edit("t", "坏")), listOf(1), false).xml)
    }

    /** 配不上闭合标签的开标签整段原样交出，也不能留在祖先栈里。 */
    @Test
    fun anOpenTagWithoutItsOwnClosingTagIsLeftAlone() {
        val part = "<w:p><w:r><w:t>没有闭合标签"
        assertEquals(listOf(0), OoxmlTextPatch.count(part, listOf(edit("没有闭合标签", "改")), false))
        assertEquals(part, OoxmlTextPatch.apply(part, listOf(edit("没有闭合标签", "改")), listOf(1), false).xml)
    }

    /** 元素名之后跟的不是 `>`、`/` 或空白时，这个 `<` 不是标签起手，整段按原文处理。 */
    @Test
    fun aCloseBracketInsideAnAttributeValueDoesNotEndTheOpenTag() {
        // 属性值里的 `>` 合法（只有 `<` 和 `&` 必须转义），所以收标签尾要认引号。
        val part = """<w:p w:note="2>1"><w:r><w:t>目标</w:t></w:r></w:p>"""
        assertEquals(listOf(1), OoxmlTextPatch.count(part, listOf(edit("目标", "新")), false))
        assertEquals(
            """<w:p w:note="2>1"><w:r><w:t>新</w:t></w:r></w:p>""",
            OoxmlTextPatch.apply(part, listOf(edit("目标", "新")), listOf(1), false).xml,
        )
    }

    /** 正文里合法的裸 `>` 不影响后面条目的读取。 */
    @Test
    fun comparisonsInTextAreNotMistakenForTags() {
        val part = "<w:p><w:r><w:t>1&amp;2 > 0</w:t></w:r><w:r><w:t>目标</w:t></w:r></w:p>"
        assertEquals(listOf(1), OoxmlTextPatch.count(part, listOf(edit("目标", "新")), false))
        assertEquals(
            "<w:p><w:r><w:t>1&amp;2 > 0</w:t></w:r><w:r><w:t>新</w:t></w:r></w:p>",
            OoxmlTextPatch.apply(part, listOf(edit("目标", "新")), listOf(1), false).xml,
        )
    }

    /** 注音只在读取侧不算正文的那一类容器里跳过：共享字符串表里不算，Word 与 PPT 里算。 */
    @Test
    fun phoneticRunsFollowTheSameRuleAsTheReader() {
        val part = "<sst><si><rPh><r><t>ね</t></r></rPh><r><t>本</t></r></si></sst>"
        assertEquals("注音里的字不算正文", listOf(0, 1), OoxmlTextPatch.count(part, listOf(edit("ね", "X"), edit("本", "Y")), true))
        assertEquals("正文里的字照旧算", listOf(1, 1), OoxmlTextPatch.count(part, listOf(edit("ね", "X"), edit("本", "Y")), false))
        val patched = OoxmlTextPatch.apply(part, listOf(edit("ね", "X")), listOf(1), false)
        assertEquals(listOf(1), patched.hits)
        assertEquals(part.replace("<t>ね</t>", "<t>X</t>"), patched.xml)
    }

    /** 注音的跳过只在它还在祖先栈里时生效：闭合之后同一份条目里的正文照常改。 */
    @Test
    fun phoneticScopeEndsWithItsClosingTag() {
        val part = "<sst><si><rPh><r><t>ね</t></r></rPh><t>本</t></si><si><t>ね</t></si></sst>"
        assertEquals(listOf(1), OoxmlTextPatch.count(part, listOf(edit("ね", "X")), true))
        val patched = OoxmlTextPatch.apply(part, listOf(edit("ね", "X")), listOf(1), true)
        assertEquals(listOf(1), patched.hits)
        assertTrue(patched.xml, patched.xml.endsWith("<si><t>X</t></si></sst>"))
    }

    /** 命中数按不重叠的次序数：`aaa` 里找 `aa` 是一处，不是两处。 */
    @Test
    fun occurrencesAreCountedNonOverlapping() {
        assertEquals(listOf(1, 3), OoxmlTextPatch.count("<w:t>aaa</w:t>", listOf(edit("aa", "z"), edit("a", "z")), false))
        assertEquals(listOf(2), OoxmlTextPatch.count("<w:t>aXbXc</w:t>", listOf(edit("X", "YY", all = true)), false))
    }

    @Test
    fun isTextPartMembershipFollowsThePartsThatActuallyHoldBodyText() {
        listOf(
            "word/document.xml", "word/header1.xml", "word/footer2.xml", "word/footnotes.xml",
            "word/endnotes.xml", "word/comments.xml",
            "ppt/slides/slide1.xml", "ppt/notesSlides/notesSlide2.xml", "ppt/slideMasters/slideMaster1.xml",
            "ppt/slideLayouts/slideLayout3.xml",
            "xl/sharedStrings.xml", "xl/worksheets/sheet1.xml", "xl/comments1.xml",
        ).forEach { name ->
            val format = when {
                name.startsWith("word/") -> DocumentFormat.Word
                name.startsWith("ppt/") -> DocumentFormat.Presentation
                else -> DocumentFormat.Spreadsheet
            }
            assertTrue("$name 应当可改", OoxmlTextPatch.isTextPart(name, format))
        }
        listOf(
            "[Content_Types].xml", "_rels/.rels", "word/_rels/document.xml.rels", "word/styles.xml",
            "word/media/image1.png", "docProps/core.xml", "ppt/presentation.xml", "ppt/media/hdphoto1.wdp",
            "ppt/theme/theme1.xml", "xl/workbook.xml", "xl/styles.xml", "xl/worksheets/_rels/sheet1.xml.rels",
        ).forEach { name ->
            assertFalse("$name 不该被改", OoxmlTextPatch.isTextPart(name, DocumentFormat.Word) ||
                OoxmlTextPatch.isTextPart(name, DocumentFormat.Presentation) ||
                OoxmlTextPatch.isTextPart(name, DocumentFormat.Spreadsheet))
        }
        assertFalse(OoxmlTextPatch.isTextPart("word/document.xml", DocumentFormat.Pdf))
        assertFalse(OoxmlTextPatch.isTextPart("word/document.xml", DocumentFormat.LegacyOffice))
    }

    private fun edit(oldText: String, newText: String, all: Boolean = false) =
        OoxmlTextPatch.Edit(oldText, newText, all)
}
