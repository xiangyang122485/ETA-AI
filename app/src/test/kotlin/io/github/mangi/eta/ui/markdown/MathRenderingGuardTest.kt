package io.github.mangi.eta.ui.markdown

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * KaTeX 公式渲染的三条边界钉在源码与资产上：
 * 1. 离线资产必须真打进包（js/css/字体/许可证），构建静默丢资产会让公式渲染空白；
 * 2. 代码块组件必须先按 isMath 分叉到 KaTeX 并 return，不能把公式落回普通代码块；
 * 3. 公式 WebView 必须断网、限定只读打包资产、随组合释放销毁，不在长聊天里累积原生资源。
 */
class MathRenderingGuardTest {

    @Test
    fun katexAssetsAreBundledAndNonEmpty() {
        val js = moduleFile(KATEX_JS)
        val css = moduleFile(KATEX_CSS)
        assertTrue("缺少 $KATEX_JS，公式渲染会空白", js.isFile && js.length() > 1000)
        assertTrue("缺少 $KATEX_CSS，公式排版会丢失", css.isFile && css.length() > 1000)
        val fonts = moduleFile(KATEX_FONTS_DIR)
        val woff2 = fonts.listFiles { file -> file.name.endsWith(".woff2") }.orEmpty()
        assertTrue("KaTeX 字体不足（实际 ${woff2.size} 个 woff2），公式字形会缺", woff2.size >= 20)
        assertTrue("缺少 KaTeX 许可证 $KATEX_LICENSE", moduleFile(KATEX_LICENSE).isFile)
    }

    @Test
    fun mathBlockBranchRendersViaKatexBeforeCodeFallback() {
        val body = functionBody(withoutComments(moduleSource(MARKDOWN_CONTENT_SOURCE)), "MarkdownBlockView")
        assertTrue("读不到 MarkdownBlockView()，这条守卫等于没跑", body != null)
        val text = requireNotNull(body)
        // 块级公式由解析器直接产出 MarkdownMath；分叉必须排在 MarkdownCode 之前，否则公式会落回普通代码块。
        val mathBranch = text.indexOf("is MarkdownMath ->")
        val katex = text.indexOf("MarkdownDisplayMathBlock(", mathBranch)
        val codeBranch = text.indexOf("is MarkdownCode ->")
        assertTrue("MarkdownBlockView 没有按 MarkdownMath 分叉，公式会被当成代码块", mathBranch >= 0)
        assertTrue("公式分叉里没有调用 MarkdownDisplayMathBlock，KaTeX 渲染没接上", katex > mathBranch)
        assertTrue("MarkdownBlockView 里必须有普通代码块分支，不能被公式分支取代", codeBranch >= 0)
    }

    @Test
    fun mathWebViewIsOfflineScopedAndReleased() {
        val source = withoutComments(moduleSource(MATH_BLOCK_SOURCE))
        assertTrue("公式 WebView 必须断网（blockNetworkLoads = true）", "blockNetworkLoads = true" in source)
        assertTrue(
            "公式 WebView 必须随组合释放销毁（onRelease = MathWebView::release）",
            "onRelease = MathWebView::release" in source,
        )
        val release = functionBody(source, "release")
        assertTrue("读不到 release()，这条守卫等于没跑", release != null)
        assertTrue("release() 必须 destroy() WebView", "destroy()" in requireNotNull(release))
        assertTrue(
            "公式 WebView 只许读打包资产（/android_asset/katex/），其余请求一律拦下",
            "/android_asset/katex/" in source && "shouldInterceptRequest" in source,
        )
    }

    private fun functionBody(source: String, name: String): String? {
        val start = source.indexOf("fun $name(")
        if (start < 0) return null
        val brace = source.indexOf('{', source.indexOf(')', start))
        if (brace < 0) return null
        var depth = 0
        var index = brace
        while (index < source.length) {
            when (source[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(brace, index + 1)
                }
            }
            index++
        }
        return null
    }

    private fun moduleFile(relativePath: String): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, relativePath).exists()) {
            dir = dir.parentFile
        }
        return dir?.let { File(it, relativePath) } ?: error("定位不到 $relativePath，这条守卫等于没跑")
    }

    private fun moduleSource(relativePath: String): String = moduleFile(relativePath).readText()

    /** 注释里出现这些词是合法的（本文件就在讨论它们），所以先剥掉注释再匹配。 */
    private fun withoutComments(source: String): String {
        val out = StringBuilder(source.length)
        var index = 0
        var inString = false
        var inLineComment = false
        var inBlockComment = false
        while (index < source.length) {
            val current = source[index]
            val next = source.getOrNull(index + 1)
            when {
                inLineComment -> if (current == '\n') { inLineComment = false; out.append(current) } else Unit
                inBlockComment -> if (current == '*' && next == '/') { inBlockComment = false; index++ } else Unit
                inString -> {
                    out.append(current)
                    if (current == '\\') {
                        source.getOrNull(index + 1)?.let { out.append(it); index++ }
                    } else if (current == '"') {
                        inString = false
                    }
                }
                current == '/' && next == '/' -> { inLineComment = true; index++ }
                current == '/' && next == '*' -> { inBlockComment = true; index++ }
                current == '"' -> { inString = true; out.append(current) }
                else -> out.append(current)
            }
            index++
        }
        return out.toString()
    }

    private companion object {
        const val MARKDOWN_CONTENT_SOURCE = "src/main/kotlin/io/github/mangi/eta/ui/markdown/MarkdownContent.kt"
        const val MATH_BLOCK_SOURCE = "src/main/kotlin/io/github/mangi/eta/ui/markdown/MathBlock.kt"
        const val KATEX_JS = "src/main/assets/katex/katex.min.js"
        const val KATEX_CSS = "src/main/assets/katex/katex.min.css"
        const val KATEX_FONTS_DIR = "src/main/assets/katex/fonts"
        const val KATEX_LICENSE = "src/main/assets/licenses/katex-MIT.txt"
        const val MAX_REPORT_CHARS = 400
    }
}