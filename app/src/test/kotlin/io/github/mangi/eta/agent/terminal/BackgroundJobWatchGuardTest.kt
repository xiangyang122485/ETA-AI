package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 后台命令的看护循环有三处会「越转越贵」，每一处都是这一轮改完容易在下一轮被写回去的形状：
 * 节拍退回固定秒数、停止没成功还再全量扫一遍、以及把「这一轮没读到实况」当成「没有任务要看护」。
 *
 * 第三处最贵：探测读不到实况时任务可能还在跑，提前撤掉看护会让完成通知静默丢掉，
 * 而通知正是这个循环存在的理由。所以钉三格，每格只看 `refresh` 与看护循环的一件事。
 */
class BackgroundJobWatchGuardTest {
    @Test
    fun theWatchIntervalComesFromTheRoundThatJustRan() {
        val code = codeOnly(source(JOB_FILE))
        assertTrue("$JOB_FILE 找不到看护循环自己续期的那一段，这条守卫等于没跑", code.contains("private fun tick("))
        assertTrue(
            "$JOB_FILE 又用固定节拍起看护循环：探测读不到实况时也会每秒重发同一条探测",
            !code.contains("scheduleWithFixedDelay"),
        )
        assertTrue(
            "$JOB_FILE 续期时没有用这一轮定下来的节拍，间隔又变成写死的了",
            Regex("schedule\\(::tick,\\s*nextWatchMs").containsMatchIn(code),
        )
        assertTrue(
            "$JOB_FILE 的节拍不再由这一轮的观测结果决定（缺 watchDelayMs(tasks) 调用）",
            Regex("watchDelayMs\\(tasks\\)").containsMatchIn(code),
        )
    }

    @Test
    fun aStopThatDidNotTakeEffectDoesNotTriggerASecondScan() {
        val body = functionBody(source(JOB_FILE), "private fun refresh()")
        assertTrue("$JOB_FILE 找不到 private fun refresh()，这条守卫等于没跑", body.isNotEmpty())
        assertTrue(
            "refresh 又按「这一轮有过期任务」重扫一遍：停止没成功时记录一个字都没变，" +
                "这一遍只是把同一份状态读两次，而且每读一次都要发一条探测",
            !Regex("if\\s*\\(\\s*expired\\.isNotEmpty\\(\\)\\s*\\)").containsMatchIn(body),
        )
        assertTrue(
            "refresh 把停止动作的结果丢掉了：超时到底有没有生效，从此没人看得见",
            Regex("if\\s*\\(\\s*supervisor\\.stopCommand").containsMatchIn(body),
        )
    }

    @Test
    fun theWatchIsNotCancelledJustBecauseNothingWasObserved() {
        val body = functionBody(codeOnly(source(JOB_FILE)), "private fun refresh()")
        val cancel = Regex("tasks\\.none\\s*\\{([^}]*)\\}").find(body)
        assertTrue("$JOB_FILE 找不到撤掉看护的判据（tasks.none { … }），这条守卫等于没跑", cancel != null)
        val predicate = cancel!!.groupValues[1]
        assertTrue(
            "撤掉看护的条件写成了「$predicate」：探测读不到实况不等于任务都结束了，" +
                "这时候取消看护会让完成通知静默丢掉",
            !predicate.contains("liveness"),
        )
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
    }
}
