package io.github.mangi.eta.core

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #148 的根因不是某一站点写错，而是"六个站点各写一遍时间解析"：出口在 #145–#147 统一成本家写法之后，
 * 入口仍各自只认自己那一种，模型照抄结果里看到的时间回来就被判非法参数。
 *
 * 解析已经收进 [DeviceLocalTime.parse]，这条守卫负责让它不再长回七个：主源码里再出现手写的
 * `*.parse(时间文本)` 就报红，并指名该改走地基。
 * 名单里的例外只该是"读我们自己发出去的值"那种——历史会话行里的旧写法改不回来，绕开地基是必要的。
 */
class TimeParseSiteGuardTest {
    @Test
    fun timeTextsAreParsedByTheFoundationAlone() {
        val hits = handRolledParseCalls()

        // 先证明扫描本身是活的：命中全在名单上，名单里一条都不许是空挂的。
        assertTrue(
            "整棵树都没抓到手写时间解析，多半是判据或路径写错了：$NEEDLES",
            hits.isNotEmpty(),
        )
        ALLOWED.forEach { (file, why) ->
            assertTrue("名单里这一条例外已经不成立（$why），把它删掉：$file", hits.any { it.first.endsWith(file) })
        }

        val offenders = hits.filterNot { (path, _) -> ALLOWED.keys.any { path.endsWith(it) } }
        assertTrue(
            "又有一处绕开地基自己解析时间文本了。模型写回来的时间必须按同一口径认，" +
                "否则同一串在这个工具合法、在那个工具非法：\n" +
                offenders.joinToString("\n") { (file, line) -> "$file → $line" },
            offenders.isEmpty(),
        )
    }

    /** 地基真的在被使用，不然上面那条"只许名单里的手写解析"就毫无意义。 */
    @Test
    fun theFoundationIsWhatEveryTimeArgumentGoesThrough() {
        val users = mainSourceFiles().filter { it.name != "DeviceLocalTime.kt" && FOUNDATION_CALL in it.readText() }

        assertTrue(
            "只有 ${users.size} 个站点走地基解析时间，说明有入口没收到一起：${users.map { it.name }}",
            users.size >= 5,
        )
    }

    private fun handRolledParseCalls(): List<Pair<String, String>> =
        mainSourceFiles()
            .filterNot { it.name == "DeviceLocalTime.kt" }
            .flatMap { file ->
                val relative = file.relativeTo(sourceRoot).invariantSeparatorsPath
                file.readLines().mapIndexedNotNull { index, line ->
                    val text = line.trim()
                    // 注释与 KDoc 里讨论这些 API 是常态，不能算命中。
                    if (text.startsWith("//") || text.startsWith("*") || NEEDLES.none { it in text }) null
                    else relative to "${index + 1}: ${text.take(120)}"
                }
            }

    private fun mainSourceFiles(): List<File> =
        sourceRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()

    private val sourceRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "app/src/main/kotlin").isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, "app/src/main/kotlin") }
        assertTrue("找不到 app/src/main/kotlin，这条形状守卫等于没跑", root != null && root.isDirectory)
        root!!
    }

    private companion object {
        val NEEDLES = listOf(
            "OffsetDateTime.parse(",
            "Instant.parse(",
            "LocalDateTime.parse(",
            "LocalDate.parse(",
            "ZonedDateTime.parse(",
        )
        const val FOUNDATION_CALL = "DeviceLocalTime.parse("

        /** 例外按文件名挂，并注明读的是谁的输出：新增一条要写清理由，否则就该改走地基。 */
        val ALLOWED = mapOf(
            "agent/model/format/AgentDeviceResultFormatter.kt" to
                "读结果里自己发出去的 datetime（含历史会话行的旧 ISO 写法），不是模型写回来的参数",
            "agent/tool/device/DeviceStateMutations.kt" to
                "读系统退出记录里的 timestamp（本机时区的墙上时间、带毫秒、不带偏移）；地基要求偏移，硬套会把这一列判成读不到",
            "agent/scheduler/ScheduledTaskScheduleCalculator.kt" to
                "定时任务的 start_time 允许只给本地墙上时间（可省偏移，按任务时区落定）；地基 parse 要求偏移，硬套会把无偏移的合法输入判成非法",
        )
    }
}
