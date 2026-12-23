package io.github.mangi.eta.ui.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「被拒绝的提交要不要把正文写回输入框」取决于提交方有没有先清空过输入框，这一条只写在调用点上。
 *
 * 输入框（AgentChatInputBar）在把正文交出去之前就已经 clearText()，所以它被拒绝时必须写回；
 * 空聊天页的建议芯片和消息流里的建议芯片是「替用户发」，不动输入框，而框里的草稿只活在本地
 * TextFieldState 里——这时写回 homeState.input 并抬 inputSyncVersion，输入框会接受这次外部写入，
 * 用户正在打的草稿被芯片正文覆盖。两个方向都是丢用户打好的字，所以把取值钉在源码上。
 */
class RejectedDraftRestoreWiringGuardTest {

    @Test
    fun onlyTheInputBarSubmitsMayRewriteTheTextBox() {
        val source = withoutComments(moduleSource(HOME_SCREEN_SOURCE))
        val calls = submissionCalls(source)
        assertEquals(
            "在 $HOME_SCREEN_SOURCE 里应当恰好找到 3 处提交动作构造（输入框发送、长按插话、建议芯片），" +
                "实际 ${calls.size} 处——要么有人新增了提交入口，要么构造写法变了，这条守卫等于没跑：\n" +
                calls.map { it.second }.joinToString("\n"),
            3,
            calls.size,
        )
        val wrong = calls.filter { (label, arguments) ->
            val expected = SUBMITTER_LABELS.getValue(label)
            val actual = arguments.indexOf("draftWasCleared = ").takeIf { i -> i >= 0 }
                ?.let { i -> arguments.substring(i + "draftWasCleared = ".length).take(5).trim() }
            actual != expected
        }
        assertTrue(
            "这些提交点没有按「自己是否清空过输入框」申报 draftWasCleared" +
                "（true＝发完就清空、被拒绝时要把正文写回；false＝替用户发、不许动输入框）：" +
                wrong.joinToString("; ") { (label, arguments) -> "$label -> $arguments" },
            wrong.isEmpty(),
        )
    }

    @Test
    fun theStateLayerChecksTheFlagBeforeTouchingTheInput() {
        val source = withoutComments(moduleSource(AGENT_APP_STATE_SOURCE))
        val body = functionBody(source, "keepRejectedDraft")
        assertTrue("读不到 keepRejectedDraft()，这条守卫等于没跑", body != null)
        val text = requireNotNull(body)
        val write = text.indexOf("updateCurrentConversation")
        val gate = text.indexOf("!draftWasCleared")
        assertTrue(
            "keepRejectedDraft() 在写回输入框之前没有按 draftWasCleared 分叉，" +
                "替用户发的那一路会覆盖用户正在框里打的草稿：\n" + text.take(MAX_REPORT_CHARS),
            gate in 0 until write,
        )
    }

    private fun submissionCalls(source: String): List<Pair<String, String>> =
        SUBMITTER_LABELS.keys.flatMap { label ->
            var from = 0
            buildList {
                while (true) {
                    val at = source.indexOf("$label = {", from)
                    if (at < 0) break
                    val action = ACTION_CONSTRUCTIONS.firstNotNullOfOrNull { name ->
                        val callAt = source.indexOf("$name(", at)
                        val bound = source.indexOf("},", at).takeIf { b -> b > 0 } ?: source.length
                        if (callAt in 0 until bound) argumentsAt(source, callAt + name.length) else null
                    }
                    if (action != null) add(label to action)
                    from = at + 1
                }
            }
        }

    private fun argumentsAt(source: String, open: Int): String? {
        if (open >= source.length || source[open] != '(') return null
        var depth = 0
        var index = open
        while (index < source.length) {
            when (source[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return source.substring(open + 1, index)
                }
            }
            index++
        }
        return null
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

    private fun moduleSource(relativePath: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, relativePath).isFile) {
            dir = dir.parentFile
        }
        return dir?.let { File(it, relativePath).readText() }
            ?: error("定位不到 $relativePath，这条守卫等于没跑")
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
        const val HOME_SCREEN_SOURCE =
            "src/main/kotlin/io/github/mangi/eta/ui/screens/home/AgentHomeScreen.kt"
        const val AGENT_APP_STATE_SOURCE =
            "src/main/kotlin/io/github/mangi/eta/ui/state/AgentAppState.kt"

        /** 键＝提交点所在的回调，值＝该回调交出正文前有没有清空过输入框。 */
        val SUBMITTER_LABELS = mapOf(
            "onSubmit" to "true",
            "onInterruptAndSubmit" to "true",
            "onSuggestionClick" to "false",
        )
        val ACTION_CONSTRUCTIONS = listOf(
            "AgentHomeAction.SubmitMessage",
            "AgentHomeAction.InterruptAndSubmitMessage",
        )
        const val MAX_REPORT_CHARS = 400
    }
}
