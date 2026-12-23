package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一条长命令的输出要能在面板里看见结尾，这条链上有四处会被写回成「只留开头」的形状：
 * 会话的页尾窗口按状态行那 4 KiB 给、命令结束时不补页首之后的那段、界面块把超出上限的尾巴剪掉、
 * 以及键入回显绕过窗口直接改那块正文（下一次整块刷新就把它盖掉）。
 *
 * 这四处都不是崩溃：命令照常结束、退出码照常显示，只有正文的后半段没了——而失败信息一般写在末尾。
 */
class SessionOutputRetentionGuardTest {
    @Test
    fun theUserSessionTailWindowIsWiderThanTheStatusLine() {
        val code = codeOnly(source(TERMINAL_PACKAGE_PATH, USER_CONTROLLER_FILE))
        assertTrue(
            "$USER_CONTROLLER_FILE 的会话页尾窗口又按状态行的大小给：页首被上限削掉之后，" +
                "面板能补出的末尾就只剩状态行那几十字节",
            Regex("ByteArrayOutputCollector\\(SESSION_PANEL_TAIL_BYTES\\)").containsMatchIn(code),
        )
        assertTrue(
            "$USER_CONTROLLER_FILE 里 MARKER_TAIL_BYTES 只剩一个用途不该再引：状态行的识别用的是页尾窗口本身",
            !code.contains("ByteArrayOutputCollector(SessionStatusProtocol.MARKER_TAIL_BYTES)"),
        )
    }

    @Test
    fun theFinalFlushGivesThePartTheHeadWindowCouldNotHold() {
        val body = functionBody(codeOnly(source(TERMINAL_PACKAGE_PATH, USER_CONTROLLER_FILE)), "private fun flushFinalStdout(")
        assertTrue("$USER_CONTROLLER_FILE 找不到 flushFinalStdout，这条守卫等于没跑", body.isNotEmpty())
        assertTrue(
            "flushFinalStdout 不再先看这一轮到底有没有溢出：没溢出时页尾窗口会与页首重复一遍",
            body.contains("isTruncated()"),
        )
        assertTrue(
            "flushFinalStdout 只冲出页首：一条输出超过留档上限的命令在面板里只有开头，命令结束时也补不回来",
            Regex("tailTextSince\\(").containsMatchIn(body),
        )
    }

    @Test
    fun thePanelKeepsTheTailInsteadOfTheHeadOnly() {
        val body = functionBody(codeOnly(source(UI_PACKAGE_PATH, STORE_FILE)), "private fun pushWindow(")
        assertTrue("$STORE_FILE 找不到 pushWindow（头尾两段由它统一刷新），这条守卫等于没跑", body.isNotEmpty())
        assertTrue(
            "$STORE_FILE 又把超出上限的部分剪成只剩开头：长命令的末尾进不了面板",
            !codeOnly(source(UI_PACKAGE_PATH, STORE_FILE)).contains(".take(MAX_BLOCK_OUTPUT_CHARS)"),
        )
        assertTrue(
            "显示窗口没有按头尾两段预算建立（缺 TerminalOutputWindow）",
            Regex("TerminalOutputWindow\\(MAX_BLOCK_HEAD_CHARS,\\s*MAX_BLOCK_TAIL_CHARS\\)").containsMatchIn(
                codeOnly(source(UI_PACKAGE_PATH, STORE_FILE))
            ),
        )
        assertTrue(
            "省略了多少字符没跟界面说（缺 terminal_output_gap 这条串）",
            body.contains("terminal_output_gap"),
        )
    }

    @Test
    fun theEchoedInputTravelsThroughTheSameWindow() {
        val code = codeOnly(source(UI_PACKAGE_PATH, STORE_FILE))
        val body = functionBody(code, "fun sendInput(rawInput: String)")
        assertTrue("$STORE_FILE 找不到 sendInput，这条守卫等于没跑", body.isNotEmpty())
        assertTrue(
            "sendInput 又绕过显示窗口直接改那块正文：下一次整块刷新会把键入回显盖掉",
            Regex("pushWindow\\(sessionId,\\s*runningBlockId").containsMatchIn(body),
        )
        assertTrue(
            "sendInput 里还在往 block.output 后面直接接字符串：正文由窗口给出，绕过它就等于丢内容",
            !Regex("block\\.output\\s*\\+").containsMatchIn(body),
        )
    }

    private fun functionBody(code: String, signature: String): String {
        val start = code.indexOf(signature)
        if (start < 0) return ""
        val tail = code.substring(start + signature.length)
        val boundary = Regex("\n\\s*(private |internal )*fun ").find(tail)
        return tail.substring(0, boundary?.range?.first ?: tail.length)
    }

    private fun source(packagePath: String, fileName: String): String {
        val file = File(repoRoot(), "$packagePath/$fileName")
        assertTrue("找不到 $fileName，这条守卫等于没跑", file.isFile)
        return file.readText()
    }

    /** 注释里出现的名字不算实现真的做了这件事。 */
    private fun codeOnly(text: String): String =
        text.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) "" else line
        }

    private fun repoRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, TERMINAL_PACKAGE_PATH).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, TERMINAL_PACKAGE_PATH) }
        assertTrue("找不到 $TERMINAL_PACKAGE_PATH，这条守卫等于没跑", root != null && root.isDirectory)
        return dir!!
    }

    private companion object {
        const val TERMINAL_PACKAGE_PATH = "app/src/main/kotlin/io/github/mangi/eta/agent/terminal"
        const val UI_PACKAGE_PATH = "app/src/main/kotlin/io/github/mangi/eta/ui/state"
        const val USER_CONTROLLER_FILE = "UserTerminalController.kt"
        const val STORE_FILE = "UserTerminalStore.kt"
    }
}
