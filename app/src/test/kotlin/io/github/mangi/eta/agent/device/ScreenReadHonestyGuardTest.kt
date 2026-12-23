package io.github.mangi.eta.agent.device

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 两条取树/取前台窗口的通道（Root 与 adb shell）必须把「没读到」留在通往模型的路上。
 *
 * 这两份代码是同一段逻辑抄过一遍的：读失败原先各自写成空列表和空的 `package` 字段，
 * 修的时候一边改了另一边很容易不动，所以按文件钉三格，每格一条断言各管各的。
 */
class ScreenReadHonestyGuardTest {
    @Test
    fun bothChannelsRouteTheFocusReadThroughTheSharedOutcome() {
        CHANNEL_FILES.forEach { file ->
            val code = codeOnly(source(file))
            listOf("FocusWindowRead.channelUnavailable(", "FocusWindowRead.commandFailed(", "FocusWindowRead.noFocusedWindowLine(")
                .forEach { call ->
                    assertTrue(
                        "$file 的前台窗口读取没走 $call：读不到时必须与「前台包名为空」分开",
                        code.contains(call),
                    )
                }
            assertTrue(
                "$file 还在把空的包名写成一次读取结果：模型会把它读成「前台没有应用」",
                !EMPTY_FOCUS_READING.containsMatchIn(code),
            )
        }
    }

    @Test
    fun bothChannelsKeepTheTreeFailureOnTheWayToTheModel() {
        CHANNEL_FILES.forEach { file ->
            val code = codeOnly(source(file))
            assertTrue("$file 取树不再回报读取结果（缺 dumpUiTree）", code.contains("dumpUiTree("))
            assertTrue("$file 的 observe 结果里没有 tree_note，读失败只剩一个空列表", code.contains("put(\"tree_note\""))
            assertTrue(
                "$file 还在把「执行身份不可用」写成空节点列表：与屏上确实没有节点分不开",
                !BACKEND_MISSING_EMPTY.containsMatchIn(code),
            )
        }
    }

    @Test
    fun waitingToolsReportTheLastReadFailure() {
        CHANNEL_FILES.forEach { file ->
            val code = codeOnly(source(file))
            listOf("last_tree_read_error", "last_focus_read_error").forEach { key ->
                assertTrue(
                    "$file 的等待结果没有 $key：整轮都在读失败时，回执仍写「等待超时」",
                    code.contains(key),
                )
            }
        }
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
        while (dir != null && !File(dir, DEVICE_PACKAGE_PATH).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, DEVICE_PACKAGE_PATH) }
        assertTrue("找不到 $DEVICE_PACKAGE_PATH，这条守卫等于没跑", root != null && root.isDirectory)
        return root!!
    }

    private companion object {
        const val DEVICE_PACKAGE_PATH = "app/src/main/kotlin/io/github/mangi/eta/agent/device"
        const val ROOT_CONTROLLER = "RootShellDeviceController.kt"
        const val SHELL_CONTROLLER = "ShellDeviceController.kt"

        val CHANNEL_FILES = listOf(ROOT_CONTROLLER, SHELL_CONTROLLER)

        val EMPTY_FOCUS_READING = Regex("put\\(\\s*\"(package|component)\"\\s*,\\s*focused\\??\\.[\\w]*\\.orEmpty\\(\\)")

        val BACKEND_MISSING_EMPTY = Regex("if \\(!\\w+Available\\(\\)\\) return emptyList\\(\\)")
    }
}
