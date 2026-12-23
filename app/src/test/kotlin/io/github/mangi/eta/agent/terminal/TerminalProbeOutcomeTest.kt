package io.github.mangi.eta.agent.terminal

import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 运行环境探测的三种收尾各自不同：`begin` 没打完（正文只有半行探测头，删掉不损失任何命令输出）、
 * `begin` 打完而 `end` 没来（命令输出就住在 `begin` 之后，删掉等于把这条命令的结果一起抹掉）、
 * 两头齐全（把探测块切出去）。
 *
 * 11-03 查到的这一条属于第二种：`extract` 在 `end < 0` 时按第一种处理，正文整块清空、
 * `runtime` 为 null，而调用方照旧把 `ok` 写成 `exit_code == 0`。模型收到的是「成功、无输出、无运行环境」，
 * 于是会重跑那条命令——它本来是有输出的。
 *
 * 五格各自独立：行为两格钉住两条分支的差别，守卫格钉住「每一列 runtime 都要有配对的说明」，
 * 后两格钉住探测按环境换名单（脚本名单与回执过滤是同一份，换一边等于另一边继续丢）。
 */
class TerminalProbeOutcomeTest {
    @Test
    fun anUnfinishedProbeKeepsTheCommandOutputAndSaysRuntimeWasNotRead() {
        val marker = TerminalExecutionProbe.marker()
        val output = "total 12\ndrwxr-xr-x 2 root root 4096\n"
        val text = "$marker:begin\nuid=0\nexecutable=/system/bin/sh\nprovider=mksh\n$output"
        val probe = TerminalExecutionProbe.extract(text, marker, ExecutionIdentity.ROOT, TerminalEnvironment.ANDROID)

        assertEquals(
            "探测没收尾时把正文一起清了：命令的输出本来就在 :begin 之后，回执却仍是成功",
            text,
            probe.text,
        )
        assertTrue("探测没收尾却当成读完了，模型就不知道 runtime 这一列是空的", probe.incompleteProbe)
        assertTrue("探测没收尾不许假装读出运行环境", probe.runtime == null)
        assertEquals("探测没收尾就没有切掉的探测块", 0, probe.metadataBytes)
    }

    @Test
    fun aCompleteProbeIsStrippedAndRead() {
        val marker = TerminalExecutionProbe.marker()
        val text = "$marker:begin\nuid=2000\nexecutable=/system/bin/sh\nprovider=mksh\ncommand=toybox\n$marker:end\n"
        val probe = TerminalExecutionProbe.extract(text, marker, ExecutionIdentity.ADB, TerminalEnvironment.ANDROID)

        assertEquals("探测块读成了就该从正文里切出去", "", probe.text)
        assertTrue(probe.runtime != null)
        assertEquals(2000, probe.runtime!!.getInt("uid"))
        assertTrue(!probe.incompleteProbe)
        assertEquals(text.toByteArray(Charsets.UTF_8).size, probe.metadataBytes)
    }

    /** 半行探测头：正文里除了头没别的东西，此时清空不损失命令输出。 */
    @Test
    fun aPartialHeaderAloneIsStillDiscarded() {
        val marker = TerminalExecutionProbe.marker()
        val probe = TerminalExecutionProbe.extract(marker.take(10), marker, ExecutionIdentity.USER, TerminalEnvironment.ANDROID)

        assertEquals("", probe.text)
        assertTrue("半行探测头里没有任何命令输出，不该按未收尾处理", !probe.incompleteProbe)
    }

    /**
     * 每一处给模型看的 `runtime` 列都得同时带上「这一列为什么是空的」；
     * 三个出口（开会话、会话内执行、一次性执行）各自演化过，只补一个等于另外两个继续谎报。
     */
    @Test
    fun everyRuntimeColumnTravelsWithItsExplanation() {
        val code = codeOnly(controllerSource())
        val columns = Regex("put\\(\\s*\"runtime\"\\s*,").findAll(code).count()
        val notes = Regex("put\\(\\s*\"runtime_note\"").findAll(code).count()

        assertTrue("$CONTROLLER_PATH 里一条 runtime 列都没了，这条守卫等于没跑", columns > 0)
        assertEquals(
            "$CONTROLLER_PATH 有 $columns 列 runtime、只有 $notes 处 runtime_note 配对：" +
                "runtime 为空而不说原因，模型收到的就是「没有运行环境」",
            columns,
            notes,
        )
        assertTrue(
            "$CONTROLLER_PATH 没把未收尾的探测结果写成说明，缺 TerminalExecutionProbe.INCOMPLETE_NOTE",
            code.contains("TerminalExecutionProbe.INCOMPLETE_NOTE"),
        )
        assertTrue(
            "$CONTROLLER_PATH 没在会话里留下未收尾说明，缺 runtimeNote 这一个字段",
            Regex("var\\s+runtimeNote\\s*:\\s*String\\?").containsMatchIn(code),
        )
    }

    /**
     * 探测块问的是「这条 Shell 里有哪些命令」，所以两侧必须问各自要用的那一套：
     * 工具说明让模型把 Git/Python/Node/jq/rg/APK 分析都发往 linux，探测却在 Linux 里数 toybox/am/pm。
     * 名单逐条钉住——每条 `command -v` 都花在每一次终端调用上，多一条要有名字，不能凭印象加。
     */
    @Test
    fun theProbeAsksEachEnvironmentAboutItsOwnToolchain() {
        val marker = TerminalExecutionProbe.marker()
        val android = probedCommands(TerminalExecutionProbe.script(marker, TerminalEnvironment.ANDROID))
        val linux = probedCommands(TerminalExecutionProbe.script(marker, TerminalEnvironment.ALPINE))

        assertEquals(
            "Android 侧的系统通道探测被改动",
            listOf("sh", "toybox", "busybox", "cmd", "am", "pm", "dumpsys", "settings", "rg", "grep", "find", "python3"),
            android,
        )
        assertEquals(
            "Linux 侧探测名单被改动：这里每多一条，就是每次终端调用多一次 `command -v`",
            listOf(
                "sh", "busybox", "grep", "find", "rg", "git", "curl", "jq",
                "python3", "node", "npm", "jadx", "cc", "gcc", "g++", "make", "cmake",
                "ninja", "pkg-config", "pkgconf",
            ),
            linux,
        )
        assertTrue("Linux 探测里丢了开发工具链：$linux", linux.containsAll(listOf("git", "curl", "jq", "python3", "node", "npm", "jadx")))
        assertTrue("Linux 探测里丢了编译工具链档的入口：$linux", linux.containsAll(listOf("cc", "gcc", "g++", "make", "cmake", "ninja", "pkg-config", "pkgconf")))
        listOf("toybox", "cmd", "am", "pm", "dumpsys", "settings").forEach { androidOnly ->
            assertFalse("Linux 探测仍在数只有 Android 才有的 $androidOnly", androidOnly in linux)
        }
    }

    /** 探测脚本按环境换名单，回执解析也得按同一份名单过滤；否则 Linux 里查到的 git 会被当场丢掉。 */
    @Test
    fun theReceiptKeepsTheCommandsOfTheEnvironmentThatWasProbed() {
        val marker = TerminalExecutionProbe.marker()
        val text = "$marker:begin\nuid=0\nexecutable=/bin/sh\nprovider=sh\ncommand=sh\ncommand=git\ncommand=node\ncommand=jadx\n$marker:end\n"

        val linux = TerminalExecutionProbe.extract(text, marker, ExecutionIdentity.USER, TerminalEnvironment.ALPINE)
        val android = TerminalExecutionProbe.extract(text, marker, ExecutionIdentity.USER, TerminalEnvironment.ANDROID)

        assertEquals(
            "Linux 回执丢了开发命令：${linux.runtime}",
            listOf("sh", "git", "node", "jadx"),
            linux.runtime!!.getJSONArray("available_commands").names(),
        )
        assertEquals(
            "Android 回执把 Linux 才有的命令算进来了：${android.runtime}",
            listOf("sh"),
            android.runtime!!.getJSONArray("available_commands").names(),
        )
    }

    /** 取探测脚本里 for 循环真正遍历的那份名单，不用子串匹配（`am` 这种短名会到处命中）。 */
    private fun probedCommands(script: String): List<String> {
        val line = script.lines().firstOrNull { it.trimStart().startsWith("for eta_probe_command in ") }?.trim()
        assertTrue("探测脚本里没有逐条查找的循环，这条守卫等于没跑", line != null)
        return line!!
            .removePrefix("for eta_probe_command in ")
            .substringBefore("; do")
            .trim()
            .split(" ")
            .filter { it.isNotBlank() }
    }

    private fun JSONArray.names(): List<String> = (0 until length()).map { getString(it) }

    /** 注释里提到的名字不算实现真的做了这件事。 */
    private fun codeOnly(text: String): String =
        text.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")) "" else line
        }

    private fun controllerSource(): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, CONTROLLER_PATH).isFile) {
            dir = dir.parentFile
        }
        val file = dir?.let { File(it, CONTROLLER_PATH) }
        assertTrue("找不到 $CONTROLLER_PATH，这条守卫等于没跑", file != null && file.isFile)
        return file!!.readText()
    }

    private companion object {
        const val CONTROLLER_PATH = "app/src/main/kotlin/io/github/mangi/eta/agent/terminal/RootShellTerminalController.kt"
    }
}
