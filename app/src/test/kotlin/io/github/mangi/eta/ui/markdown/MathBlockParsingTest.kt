package io.github.mangi.eta.ui.markdown

import io.ratex.DisplayItem
import io.ratex.DisplayList
import io.ratex.RaTeXColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 块级公式的解析契约：`$$…$$` 与模型常用的 `\[…\]` 都要落成 [MarkdownMath]，
 * LaTeX 原文去掉定界符后原样保留；`\(…\)` 是行内公式。普通代码块不得被误判为公式。
 */
class MathBlockParsingTest {
    private val fakeMathCache = MarkdownMathLayoutCache(
        engine = { _, _ ->
            DisplayList(
                width = 2.0,
                height = 0.8,
                depth = 0.2,
                items = listOf(
                    DisplayItem.Line(
                        x = 0.0,
                        y = 0.0,
                        width = 1.0,
                        thickness = 0.05,
                        color = RaTeXColor.Black,
                    )
                ),
            )
        }
    )

    private fun blocks(source: String) =
        StreamingGfmParserSession(fakeMathCache).parse(source, isComplete = true).document.blocks

    @Test
    fun doubleDollarBlockBecomesMathBlockWithRawTex() {
        val math = blocks("$$\nx^2 + y^2 = z^2\n$$").single() as MarkdownMath
        assertEquals("x^2 + y^2 = z^2", math.latex)
    }

    @Test
    fun texBracketDelimitersNormalizeToMathBlock() {
        val math = blocks("\\[x^2 + y^2 = z^2\\]").single() as MarkdownMath
        assertEquals("x^2 + y^2 = z^2", math.latex)
    }

    @Test
    fun texParenDelimitersStayInlineMath() {
        // \(...\) 是行内公式，不再单独成块。
        val paragraph = blocks("\\(E = mc^2\\)").single() as MarkdownParagraph
        assertEquals("E = mc^2", paragraph.inlineMath.single().latex)
    }

    @Test
    fun ordinaryCodeFenceIsNotMath() {
        val code = blocks("```kotlin\nval x = 1\n```").single() as MarkdownCode
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.text.text)
    }

    @Test
    fun mathBlockKeepsSourceOffsetForStreamingIdentity() {
        val source = "前言\n\n$$\na^2\n$$"
        val math = blocks(source).filterIsInstance<MarkdownMath>().single()
        assertEquals("公式块偏移须等于源码里 $$ 的位置，流式身份才稳定", source.indexOf("$$"), math.offset)
    }
}
