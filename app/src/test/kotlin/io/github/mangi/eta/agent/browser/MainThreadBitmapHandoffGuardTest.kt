package io.github.mangi.eta.agent.browser

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 浏览器把"画一张整屏位图"这件事交给主线程，自己最多等 8 秒。到点它抛 `MAIN_THREAD_TIMEOUT` 走人，
 * 并把那个 future 取消掉——**可它贴回主线程队列的那段绘制还在跑**。等主线程腾开身、位图画完，
 * `future.complete(...)` 对着一个已作废的 future 返回 false，这张整屏位图就再没人接手，只能等 finalizer。
 * 这条链路两个入口都在非主线程上（截图工具与聊天卡片预览），所以它确实会走到超时那一路。
 *
 * 守卫按源码形状判：`callOnMain` 的 success 分支不许无条件 `future.complete`，且必须有一条
 * 回收未送达位图的路径。它**不**证明运行时真回收了（Robolectric 里没法把主线程堵住 8 秒），
 * 也不覆盖 `callOnMain` 之外的取帧路径。
 */
class MainThreadBitmapHandoffGuardTest {
    private val source = read(SOURCE)

    @Test
    fun theAbandonedMainThreadResultIsReleased() {
        val body = functionBody(source, "callOnMain")
        assertTrue(
            "callOnMain 送不出去的那一份位图没人回收（超时那一张整屏 ARGB_8888 就留给 finalizer）：$body",
            body.contains("recycle(") && body.contains("isRecycled"),
        )
        assertTrue(
            "callOnMain 又把值无条件交给一个可能已经作废的 future（complete 的返回值必须被问一次）：$body",
            listOf("if (future.complete", "if (!future.complete", "val delivered", "completed =").any { body.contains(it) },
        )
    }

    @Test
    fun theViewportCaptureStillGoesThroughThatHandoff() {
        // 上面那条只在 callOnMain 里判形状：这一支钉住"位图确实经过它"，否则守卫会因改名而假绿。
        // 上游 v3.4.4 把取帧拆成"captureViewport 编排 + captureViewportBitmap 主线程绘制 + encodeViewportBitmap 编码"，
        // 所以 callOnMain 与 createBitmap 落在 captureViewportBitmap 里，captureViewport 只负责串联两段。
        val capture = functionBody(source, "captureViewport")
        assertTrue(
            "captureViewport 不再调 captureViewportBitmap，这一族的形状变了：$capture",
            capture.contains("captureViewportBitmap("),
        )
        val bitmap = functionBody(source, "captureViewportBitmap", allowExpressionBody = true)
        assertTrue("captureViewportBitmap 不再经 callOnMain 取帧，守卫范围该重画：$bitmap", bitmap.contains("callOnMain"))
        assertTrue("captureViewportBitmap 里没有 createBitmap，扫描对象变了：$bitmap", bitmap.contains("createBitmap"))
        listOf("capturePreview", "screenshot").forEach { entry ->
            val body = functionBody(source, entry)
            assertTrue("$entry 不再调 captureViewport，这一族的入口变了：$body", body.contains("captureViewport"))
        }
    }

    /** 顶层与私有函数都算；带泛型参数声明的那一支（`fun <T> callOnMain(...)`）也要认得。 */
    private fun functionBody(text: String, name: String, allowExpressionBody: Boolean = false): String {
        val declaration = Regex("""\bfun\s+(?:<[^()]*>\s+)?$name\s*\(""").findAll(text).lastOrNull()
            ?: error("$SOURCE 里没有 $name()，这一族的形状变了")
        val openParen = text.indexOf('(', declaration.range.first)
        val closeParen = matchingBracket(text, openParen, '(', ')')
            ?: error("$SOURCE 的 $name() 参数表括号没配平")
        val brace = text.indexOf('{', closeParen + 1)
        val signature = text.substring(closeParen + 1, brace.coerceAtLeast(closeParen + 1)).trimStart()
        val expressionBody = signature.startsWith("=") ||
            Regex("^:\\s*[^=]+\\s*=").containsMatchIn(signature)
        if (brace < 0 || (!allowExpressionBody && expressionBody)) {
            error("$SOURCE 的 $name() 不是块体函数，扫描器在这里失效了")
        }
        val end = matchingBracket(text, brace, '{', '}')
            ?: error("$SOURCE 的 $name() 大括号没配平")
        // 表达式体（`= callOnMain { ... }`）的后续调用写在 lambda 之前，切片得从声明处起，否则会把 `callOnMain` 本身切掉。
        val start = if (allowExpressionBody) declaration.range.first else brace
        return text.substring(start, end + 1)
    }

    private fun matchingBracket(text: String, openIndex: Int, open: Char, close: Char): Int? {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun read(relativePath: String): String = File(File(sourceRoot(), PACKAGE), relativePath).readText()

    private fun sourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "$PACKAGE/$SOURCE").isFile) return nested
            val flat = File(base, "src/main/kotlin")
            if (File(flat, "$PACKAGE/$SOURCE").isFile) return flat
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }

    private companion object {
        const val PACKAGE = "io/github/mangi/eta"
        const val SOURCE = "agent/browser/AgentBrowserSession.kt"
    }
}
