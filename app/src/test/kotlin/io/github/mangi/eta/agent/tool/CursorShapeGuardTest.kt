package io.github.mangi.eta.agent.tool

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 游标只许一种形状：还能翻就给出下一页起点，翻到底就让 `next_offset` 这个键不出现。
 *
 * 来历：#132–#141 把每条工具的游标接通之后，实现里仍并存两种末页写法——删键的 6 处、留着键给空值的 7 处。
 * 留着空值那种不是"信息少一点"：模型看见键还在就会拿它续读，把末页重播一遍，然后宣布已经读全了。
 * 这一族和吞参数同型——不报失败，只自信讲错。
 *
 * 两层：[putCursor] 的三态直接测；源码那层是绊线（命中键名后向下看三行查空值写法），
 * 写法差得太远时它可能漏，所以每个游标出口仍然要自带末页断言。
 */
class CursorShapeGuardTest {

    @Test
    fun lastPageOmitsTheCursorKey() {
        val done = JSONObject().putCursor(hasMore = false, next = 40)
        assertFalse("翻到底不许留下游标键", done.has("next_offset"))
        assertFalse("翻到底也不许留下越界标记", done.has("pagination_limited"))
    }

    @Test
    fun morePagesHandOutTheCursor() {
        val page = JSONObject().putCursor(hasMore = true, next = 20)
        assertEquals(20, page.getInt("next_offset"))
        assertFalse(page.has("pagination_limited"))
    }

    @Test
    fun cursorBeyondTheOffsetCeilingIsNotHandedOutButIsNamed() {
        val capped = JSONObject().putCursor(hasMore = true, next = DeviceListPaging.MAX_OFFSET + 1)
        assertFalse("越界的游标下一次会被 offset 上限拒收，不能发给模型", capped.has("next_offset"))
        assertTrue("后面确有内容却翻不动，要单独标出来", capped.getBoolean("pagination_limited"))
    }

    /** 发出去的游标下一次必须还能当 offset 收回来——这条把「上限」和「键的形状」钉在同一处。 */
    @Test
    fun everyHandedOutCursorIsReusableAsAnOffset() {
        (0..4).forEach { page ->
            val result = JSONObject().putCursor(hasMore = true, next = page * 2_500)
            if (result.has("next_offset")) {
                assertTrue(
                    "第 $page 页给出的游标 ${result.getInt("next_offset")} 会被下一次的 offset 界拒收",
                    result.getInt("next_offset") <= DeviceListPaging.MAX_OFFSET,
                )
            } else {
                assertTrue("不发游标的那一页必须说清为什么发不出", result.getBoolean("pagination_limited"))
            }
        }
    }

    @Test
    fun noSourceHandsOutANullValuedCursor() {
        val offenders = mainSources().flatMap { file ->
            val lines = stripComments(file.readText()).lines()
            lines.mapIndexedNotNull { index, line ->
                if (!line.contains(CURSOR_KEY)) return@mapIndexedNotNull null
                val window = lines.subList(index, minOf(index + LOOKAHEAD + 1, lines.size)).joinToString("\n")
                if (NULL_TOKEN in window) "${file.name}:${index + 1}" else null
            }
        }
        assertTrue(
            "这些出口还在给模型一个空值游标（模型会拿它续读并重播末页）：${offenders.joinToString(", ")}",
            offenders.isEmpty(),
        )
    }

    /** 绊线自己也要证明它读得到真代码：调用点少到这个数就说明扫描器没跑起来。 */
    @Test
    fun scannerReadsTheRealCursorSites() {
        val callSites = mainSources().sumOf { file -> stripComments(file.readText()).split(CURSOR_HELPER_CALL).size - 1 }
        assertTrue("只认出 $callSites 处游标出口，扫描器八成没跑起来", callSites >= MIN_CALL_SITES)
    }

    private fun mainSources(): List<File> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, MAIN_SOURCE_DIR).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, MAIN_SOURCE_DIR) } ?: return emptyList()
        return root.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
    }

    /** 注释里讨论这个键是常态（KDoc 要讲为什么不许留空值），绊线只认去掉注释之后的正文。 */
    private fun stripComments(source: String): String = buildString {
        var i = 0
        var state = STATE_CODE
        while (i < source.length) {
            val c = source[i]
            when {
                state == STATE_CODE && source.startsWith("//", i) -> {
                    val end = source.indexOf('\n', i)
                    i = if (end < 0) source.length else end
                }
                state == STATE_CODE && source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2)
                    i = if (end < 0) source.length else end + 2
                }
                state == STATE_CODE && source.startsWith(TRIPLE_QUOTE, i) -> {
                    append(TRIPLE_QUOTE)
                    i += 3
                    state = STATE_RAW
                }
                state == STATE_CODE && c == '"' -> {
                    append(c)
                    i += 1
                    state = STATE_STRING
                }
                state == STATE_STRING && c == '\\' -> {
                    append(source, i, minOf(i + 2, source.length))
                    i += 2
                }
                state == STATE_STRING && c == '"' -> {
                    append(c)
                    i += 1
                    state = STATE_CODE
                }
                state == STATE_STRING && c == '\n' -> {
                    append(c)
                    i += 1
                    state = STATE_CODE
                }
                state == STATE_RAW && source.startsWith(TRIPLE_QUOTE, i) -> {
                    append(TRIPLE_QUOTE)
                    i += 3
                    state = STATE_CODE
                }
                else -> {
                    append(c)
                    i += 1
                }
            }
        }
    }

    private companion object {
        const val MAIN_SOURCE_DIR = "app/src/main/kotlin"
        const val CURSOR_KEY = "\"next_offset\""
        const val CURSOR_HELPER_CALL = "putCursor("
        const val NULL_TOKEN = "JSONObject.NULL"
        const val LOOKAHEAD = 3
        const val MIN_CALL_SITES = 7

        const val STATE_CODE = 0
        const val STATE_STRING = 1
        const val STATE_RAW = 2
        const val TRIPLE_QUOTE = "\"\"\""
    }
}
