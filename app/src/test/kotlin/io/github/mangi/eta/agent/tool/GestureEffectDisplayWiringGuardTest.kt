package io.github.mangi.eta.agent.tool

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 手势落点的可见反馈必须钉在「动作实际所在的那块屏」，不许被一块本机永远不存在的画布门挡掉。
 *
 * 上游 v3.4.0 把点击/长按/滑动的涟漪接到它自己的画布效果上，判据是「屏号像虚拟屏」；
 * 那块画布只在 Root 或 LSPosed 建过屏时才有内容，本机两条都不成立，`emitTapEffect` 与
 * `emitSwipeEffect` 会直接 return —— 结果是 fork 的 adb 虚拟屏里一次涟漪都不剩。
 * 现在的判据是「上游画布此刻确实活着」，否则回到按屏指示器。
 *
 * 同时钉死签名：`displayId` 不许带默认值。默认成 0 号屏等于给以后每个新调用点开一条
 * 把涟漪画到用户主屏的捷径，而这条捷径在编译期不会提示任何人。
 */
class GestureEffectDisplayWiringGuardTest {

    @Test
    fun gestureEffectsFallBackToTheDisplayScopedIndicator() {
        val source = withoutComments(moduleSource(SOURCE_FILE))
        for (name in EFFECT_FUNCTIONS) {
            val body = functionBody(source, name)
            assertTrue(
                "读不到 $name()，这条守卫等于没跑",
                body != null,
            )
            val text = body.orEmpty()
            val usesUpstreamCanvas = UPSTREAM_EFFECTS.any { it in text }
            if (usesUpstreamCanvas) {
                assertTrue(
                    "$name() 把效果交给上游画布，却没检查那块画布是否真的活着；" +
                        "无 Root／LSPosed 的设备上上游快照永远 Inactive，虚拟屏里不会再有任何涟漪：\n" +
                        text.take(MAX_REPORT_CHARS),
                    LIVENESS_PROBE in text,
                )
            }
            assertTrue(
                "$name() 不再调用按屏指示器，动作所在屏的可见反馈整块消失：\n" + text.take(MAX_REPORT_CHARS),
                text.contains("GestureIndicator.show"),
            )
        }
    }

    @Test
    fun displayIdHasNoSilentMainScreenDefault() {
        val source = withoutComments(moduleSource(SOURCE_FILE))
        val offenders = EFFECT_FUNCTIONS.filter { name ->
            val signature = functionSignature(source, name)
            signature != null && DEFAULT_DISPLAY_IN_SIGNATURE.any { it in signature }
        }
        assertTrue(
            "这些函数把 displayId 默认成了主屏，新调用点忘记传屏号时涟漪会画到用户的屏上：" + offenders,
            offenders.isEmpty(),
        )
    }

    /**
     * 屏号判据要同时认上游画布与 fork 按 adb 自建的那块代理屏。
     *
     * 只认前者时本机一律读回 0 号屏（上游快照没有 Root／LSPosed 就永远 Inactive），
     * 而屏号是两处反馈的唯一依据：虚拟屏里一次点击会震动物理屏，还会把状态胶囊在用户正看着
     * 的画面上让开又淡回——两者都是他在主屏上直接感受到的动作。
     */
    @Test
    fun activeDisplayProbeAcceptsTheAgentDisplayToo() {
        val source = withoutComments(moduleSource(SOURCE_FILE))
        val body = functionBody(source, ACTIVE_DISPLAY_FUNCTION)
        assertTrue("找不到 $ACTIVE_DISPLAY_FUNCTION()，动作所在屏的判据被人拿掉了", body != null)
        val text = body.orEmpty()
        assertTrue(
            "$ACTIVE_DISPLAY_FUNCTION() 只认上游画布的快照：本机那份快照永远 Inactive，屏号会退回 0 号屏，" +
                "后台屏上的点击因此震动主屏并拨动主屏状态胶囊：\n" + text.take(MAX_REPORT_CHARS),
            AGENT_DISPLAY_READ in text,
        )
    }

    /** 活性钉：判据本身不许被改名或写死成常量，否则上面两条会一起假绿。 */
    @Test
    fun canvasLivenessProbeReadsTheRealSnapshot() {
        val source = withoutComments(moduleSource(SOURCE_FILE))
        val body = functionBody(source, LIVENESS_FUNCTION)
        assertTrue("找不到 $LIVENESS_FUNCTION()，上游画布的判据被人拿掉了", body != null)
        val text = body.orEmpty()
        assertTrue(
            "$LIVENESS_FUNCTION() 没有读上游的真实快照，而是回了常量或别的状态：\n" + text.take(MAX_REPORT_CHARS),
            SNAPSHOT_READ in text && ACTIVE_READ in text,
        )
        assertTrue(
            "$LIVENESS_FUNCTION() 只判 active、没判尺寸，上游建屏中途尺寸为 0 时效果仍会被丢掉：\n" + text.take(MAX_REPORT_CHARS),
            text.contains("width > 0") && text.contains("height > 0"),
        )
    }

    private fun moduleSource(relativePath: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, relativePath).isFile) {
            dir = dir.parentFile
        }
        return dir?.let { File(it, relativePath).readText() }
            ?: error("定位不到 $relativePath，这条守卫等于没跑")
    }

    private fun functionSignature(source: String, name: String): String? {
        val start = source.indexOf("fun $name(")
        if (start < 0) return null
        val open = source.indexOf('(', start)
        var depth = 0
        var index = open
        while (index < source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return source.substring(start, index + 1)
                }
            }
            index++
        }
        return null
    }

    private fun functionBody(source: String, name: String): String? {
        val signature = functionSignature(source, name) ?: return null
        val brace = source.indexOf('{', source.indexOf(signature) + signature.length - 1)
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
        const val SOURCE_FILE =
            "src/main/kotlin/io/github/mangi/eta/agent/tool/AgentLocalTools.kt"
        val EFFECT_FUNCTIONS = listOf("showTap", "showLongPress", "showSwipe")
        val UPSTREAM_EFFECTS = listOf("emitTapEffect", "emitSwipeEffect")
        val DEFAULT_DISPLAY_IN_SIGNATURE = listOf("Display.DEFAULT_DISPLAY", "= 0")
        const val LIVENESS_FUNCTION = "upstreamCanvasLive"
        const val LIVENESS_PROBE = "upstreamCanvasLive()"
        const val ACTIVE_DISPLAY_FUNCTION = "currentActiveDisplayId"
        const val AGENT_DISPLAY_READ = "AgentDisplayTarget.peek"
        const val SNAPSHOT_READ = "VirtualDisplayController.snapshots.value"
        const val ACTIVE_READ = ".active"
        const val MAX_REPORT_CHARS = 400
    }
}
