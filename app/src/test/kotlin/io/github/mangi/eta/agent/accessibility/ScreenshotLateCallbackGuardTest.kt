package io.github.mangi.eta.agent.accessibility

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 无障碍截图的形状都一样：提交请求，在 latch 上等回执，两秒（映射屏取帧一秒二）到点就走人。
 * 系统不会因为我们走了就撤销这一次请求——回执可能稍后才到，那张整屏 ARGB_8888 若没人接手就是漏。
 * 所以每个"等回执并且会把回执转成位图"的函数都要带同一套闸门：
 * 门还开着才接手，门关了送到手上的那张当场回收。
 *
 * 这条守卫按源码形状判：它只证明本文件里每个这类函数都写了闸门，
 * **不**证明运行时真回收（Robolectric 起不了无障碍截图回调），
 * 也**不**覆盖本文件之外的抓屏路径（虚拟屏、adb 抓屏、浏览器另算）。
 */
class ScreenshotLateCallbackGuardTest {
    @Test
    fun everyLatchedScreenshotFunctionHasALateCallbackGate() {
        val bodies = screenshotCallbackBodies()
        assertTrue(
            "扫描在这里失效了：$FILE 里没找到任何同时含 latch.await 和 convertToSoftwareBitmap 的函数",
            bodies.isNotEmpty(),
        )
        val offenders = bodies.filter { (_, body) -> !gatesTheLateBitmap(body) }
        assertTrue(
            "这些等回执的截图函数没有闸门，超时后才来的整屏位图没人回收：\n" +
                offenders.joinToString("\n") { (name, body) -> "  $name -> ${firstLines(body)}" } +
                "\n要求：门（AtomicBoolean(true)）在取走结果前关掉（.set(false)），" +
                "回执侧只在门还开着时接手（retained），没接手的那张当场 recycle()。",
            offenders.isEmpty(),
        )
    }

    @Test
    fun gateScanActuallyReadsTheThreeScreenshotPaths() {
        val names = screenshotCallbackBodies().map { (name, _) -> name }.toSet()
        // 少扫到一个，上一条就成了假绿：这里把"应该被扫到的是哪几支"钉住。
        assertTrue(
            "截图族少了一支：实际扫到 $names",
            names.containsAll(
                setOf(
                    "captureDisplayScreenshot",
                    "captureScreenshotExcludingOverlays",
                    "captureDisplayFrame",
                ),
            ),
        )
    }

    private fun gatesTheLateBitmap(body: String): Boolean =
        body.contains("AtomicBoolean(true)") &&
            body.contains(".set(false)") &&
            body.contains("retained") &&
            body.contains("!retained") &&
            body.contains(".recycle()")

    private fun screenshotCallbackBodies(): List<Pair<String, String>> =
        functionBodies(File(File(sourceRoot(), PACKAGE), FILE).readText())
            .filter { (_, body) ->
                body.contains("latch.await(") && body.contains("convertToSoftwareBitmap(")
            }

    /**
     * 取每个顶层函数的体；嵌套在其中的匿名回调（onSuccess/onFailure）跟着外层算一份。
     * 表达式体（`fun a(): X = JSONObject()`）本身没有大括号，不跳过就会把下一支函数的体认领走，
     * 上一条守卫就会红在错的名字上。
     */
    private fun functionBodies(text: String): List<Pair<String, String>> {
        val results = mutableListOf<Pair<String, String>>()
        var consumedUntil = -1
        Regex("""\bfun\s+([A-Za-z0-9_.]+)\s*\(""")
            .findAll(text)
            .forEach { match ->
                if (match.range.first < consumedUntil) return@forEach
                val openParen = text.indexOf('(', match.range.first)
                val closeParen = matchingParen(text, openParen) ?: return@forEach
                val brace = text.indexOf('{', closeParen + 1)
                if (brace < 0) return@forEach
                // 签名与体之间出现 = 说明是表达式体（`fun a(): X = runCatching { … }`）。
                if (text.substring(closeParen + 1, brace).contains("=")) return@forEach
                val end = matchingBrace(text, brace) ?: return@forEach
                consumedUntil = end + 1
                results += match.groupValues[1].substringAfterLast('.') to text.substring(brace, end + 1)
            }
        return results
    }

    private fun matchingParen(text: String, openIndex: Int): Int? {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun matchingBrace(text: String, openIndex: Int): Int? {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return null
    }

    private fun firstLines(body: String): String =
        body.lineSequence()
            .map(String::trim)
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .drop(1)
            .take(3)
            .joinToString(" ")

    private fun sourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "$PACKAGE/$FILE").isFile) return nested
            val flat = File(base, "src/main/kotlin")
            if (File(flat, "$PACKAGE/$FILE").isFile) return flat
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }

    private companion object {
        const val PACKAGE = "io/github/mangi/eta"
        const val FILE = "agent/accessibility/AgentAccessibilityService.kt"
    }
}
