package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 守护任务的存活状态有两个模型可见出口（`terminal_daemon list` 与 `terminal_job` 的 start/list/read/stop/wait），
 * 它们从同一份巡检结果取数，也必须在同一份来源上取数：
 * `running` 旁边要有一列说清它是观测还是默认值，说不清就不许写成确认在跑。
 *
 * 这两个出口各修过一半过一次：巡检早就区分了「探测失败保守视为运行」和「确认退出」，
 * 两个出口都只把前者的默认值当实况发出去。所以钉四格：两出口同构、巡检不许退回两态、
 * 没有探测的调用点不许声称 confirmed_running、观察类出口不许只读记录文件。
 *
 * 每格只看一个文件的一件事，注入哪一处就红哪一条。
 */
class DaemonLivenessHonestyGuardTest {
    @Test
    fun bothModelFacingExitsPublishLivenessWithTheirRunningColumn() {
        listOf(JOB_FILE, DAEMON_FILE).forEach { file ->
            val code = codeOnly(source(file))
            assertTrue(
                "$file 一条 running 列都不发了，这条守卫等于没跑",
                RUNNING_COLUMN.containsMatchIn(code),
            )
            assertTrue(
                "$file 的 running 列旁边没有 liveness 一列：探测没跑成时它取的是保守默认值，" +
                    "模型读不出这是实况还是猜测",
                LIVENESS_COLUMN.containsMatchIn(code),
            )
            assertTrue(
                "$file 没有把未探测的原因发出去，缺 liveness_note",
                code.contains("put(\"liveness_note\""),
            )
        }
    }

    /** 巡检结果里的每条状态都必须带来源；两参数的 DetachedTaskStatus 构造等于把来源丢了。 */
    @Test
    fun theProbeKeepsItsSourceOnEveryStatus() {
        val code = codeOnly(source(SUPERVISOR_FILE))
        val bare = Regex("DetachedTaskStatus\\(([^(),]*),\\s*[^(),()]*\\)").findAll(code).map { it.value }.toList()
        assertTrue(
            "$SUPERVISOR_FILE 又出现不带存活来源的巡检结果（$bare）：默认值 running=true 和实测 running=true 从此看不出差别",
            bare.isEmpty(),
        )
        assertTrue(
            "$SUPERVISOR_FILE 不再把「这次没探测成」折成三态（缺 livenessOutcome( 调用）",
            code.contains("livenessOutcome("),
        )
    }

    /**
     * `confirmed_running` 只在两个地方站得住：刚启动时 pid 落进 pidfile 那一处，和巡检实测到进程在。
     * 任务宿主侧若再出现第二处，就是拿记录冒充观测。
     */
    @Test
    fun theJobHostDoesNotClaimConfirmedRunningWithoutAProbe() {
        val code = codeOnly(source(JOB_FILE))
        val claims = Regex("LivenessOutcome\\.CONFIRMED_RUNNING").findAll(code).count()
        assertTrue(
            "$JOB_FILE 有 $claims 处声称确认在跑，只允许刚启动确认 pid 的那一处：" +
                "记录没收尾不等于进程还在，模型会据此不去重启已经没了的任务",
            claims == 1,
        )
    }

    /**
     * 观察类出口（list/read/wait）回答的是「现在怎么样」，必须重新巡检；
     * 只读记录文件等于把上一轮的观测当成这一轮的事实。
     */
    @Test
    fun theObservationExitsReProbeInsteadOfTrustingTheRecord() {
        val code = source(JOB_FILE)
        listOf("fun list(", "fun read(", "fun waitFor(").forEach { signature ->
            val body = functionBody(code, signature)
            assertTrue("$JOB_FILE 找不到 $signature，这条守卫等于没跑", body.isNotEmpty())
            assertTrue(
                "$JOB_FILE 的 $signature 没有重新巡检进程存活：记录没收尾不等于命令还在跑，" +
                    "模型会据此不去重启已经没了的任务",
                "supervisor.list()" in body,
            )
        }
    }

    private fun functionBody(code: String, signature: String): String {
        val start = code.indexOf(signature)
        if (start < 0) return ""
        val tail = code.substring(start + signature.length)
        val boundary = Regex("\n\\s*(private |internal )*fun ").find(tail)
        return tail.substring(0, boundary?.range?.first ?: tail.length)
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
        const val JOB_FILE = "BackgroundTerminalJobs.kt"
        const val DAEMON_FILE = "RootShellTerminalController.kt"
        const val SUPERVISOR_FILE = "DetachedTaskSupervisor.kt"

        val RUNNING_COLUMN = Regex("put\\(\\s*\"running\"\\s*,")
        val LIVENESS_COLUMN = Regex("put\\(\\s*\"liveness\"\\s*,")
    }
}
