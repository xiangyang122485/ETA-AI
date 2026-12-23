package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两条常驻会话链路（agent 侧 `terminal action=open/exec` 与用户侧终端面板）在「怎么判命令结束、
 * 输出留多少」上必须同构：状态行只随命令同行喂进 stdin、每条流都有上限、上限是同一个数、
 * 找状态行时都看页尾窗口。
 *
 * 这一族各修过一半：用户侧早已改成单行协议并把每条流夹到 1 MiB，agent 侧仍用两行协议、
 * 并把 stdin/stderr 排成无限增长——会话进程一直活着，一条 `yes` 就能在 180 秒预算里把宿主
 * 进程撑爆；而状态行被上限挤掉时，用户侧的 `exec` 没有超时，界面会一直转圈。
 * 两条链路各自演化过一次，说明「另一条会不会又分叉」不能靠人记住，只能钉。
 *
 * 四格各自独立：一条断言红就看不出另一条也被改坏了。
 */
class TerminalSessionProtocolGuardTest {
    @Test
    fun bothPersistentSessionsFeedTheStatusLineOnTheCommandLine() {
        SESSION_STREAM_FILES.forEach { file ->
            val code = codeOnly(source(file))
            SESSION_PROTOCOL_CALLS.forEach { call ->
                assertTrue(
                    "$file 没有走单逻辑行协议（缺 $call）：状态 printf 单独成行走进 stdin，" +
                        "会被交互式命令或未闭合续行吃掉，会话就此收不了尾",
                    code.contains(call),
                )
            }
        }
    }

    @Test
    fun bothPersistentSessionsDrainTheirStreamsAgainstOneSharedLimit() {
        SESSION_STREAM_FILES.forEach { file ->
            val code = codeOnly(source(file))
            assertTrue(
                "$file 的会话留档没引用共用上限 SESSION_STREAM_MAX_BYTES：两处各写一个数字，" +
                    "下一次改其中一个就没人改另一个",
                SHARED_CAP.containsMatchIn(code),
            )
        }
        // 排空线程不许留无界流：会话进程不死，上限就得写在调用点上。
        val unbounded = SESSION_STREAM_FILES.flatMap { file ->
            codeOnly(source(file)).lines()
                .filter { UNBOUNDED_READ.containsMatchIn(it) }
                .map { line -> file to line.trim() }
        }
        assertTrue(
            "常驻会话的排空调用没给字节上限——一条不停输出的命令会把宿主进程撑爆：\n" +
                unbounded.joinToString("\n") { (file, line) -> "$file: $line" },
            unbounded.isEmpty(),
        )
    }

    @Test
    fun statusLineLookupConsultsTheTailWindowWhereTheHeadMayBeCapped() {
        SESSION_STREAM_FILES.forEach { file ->
            val code = codeOnly(source(file))
            assertTrue(
                "$file 不再回头看页尾窗口找状态行：输出超出留档上限时状态行只剩那一份，命令收不了尾",
                TAIL_LOOKUP.containsMatchIn(code),
            )
        }
    }

    @Test
    fun theTwoLineStatusProtocolHelperIsNotBack() {
        val protocol = codeOnly(source(PROTOCOL_FILE))
        assertTrue(
            "$PROTOCOL_FILE 里又有「单独成行的 printf」那种状态命令：它一旦被谁再调用，" +
                "会话里的交互式命令就会把它当输入吃掉",
            !TWO_LINE_HELPER.containsMatchIn(protocol),
        )
    }

    private fun source(fileName: String): String {
        val file = File(sourceRoot(), fileName)
        assertTrue("找不到 $fileName，这条守卫等于没跑", file.isFile)
        return file.readText()
    }

    /** 注释里出现的名字不算实现真的做了这件事。 */
    private fun codeOnly(text: String): String =
        text.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) "" else line
        }

    private fun sourceRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, TERMINAL_PACKAGE_PATH).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, TERMINAL_PACKAGE_PATH) }
        assertTrue("找不到 $TERMINAL_PACKAGE_PATH，这条守卫等于没跑", root != null && root.isDirectory)
        return root!!
    }

    private companion object {
        const val TERMINAL_PACKAGE_PATH = "app/src/main/kotlin/io/github/mangi/eta/agent/terminal"
        const val ROOT_CONTROLLER = "RootShellTerminalController.kt"
        const val USER_CONTROLLER = "UserTerminalController.kt"
        const val PROTOCOL_FILE = "SessionStatusProtocol.kt"

        val SESSION_STREAM_FILES = listOf(ROOT_CONTROLLER, USER_CONTROLLER)

        val SESSION_PROTOCOL_CALLS = listOf("SessionStatusProtocol.commandLine(", "SessionStatusProtocol.newMarker(")

        val SHARED_CAP = Regex("readFrom\\([^)]*SESSION_STREAM_MAX_BYTES")

        /** 只看少写第二个实参的那些调用点；带上限的声明与调用都不算。 */
        val UNBOUNDED_READ = Regex("\\.readFrom\\(\\s*[A-Za-z_][\\w.]*\\s*\\)")

        val TAIL_LOOKUP = Regex("tailText\\(\\)")

        val TWO_LINE_HELPER = Regex("\\bstatusCommand\\b")
    }
}
