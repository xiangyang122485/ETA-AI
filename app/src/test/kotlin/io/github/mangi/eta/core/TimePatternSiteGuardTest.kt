package io.github.mangi.eta.core

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #148 的另一半根因：本家写法在四五个文件里各手抄了一遍 pattern。
 *
 * 出口统一成本家写法之后，抄的那几份就成了隐形契约——改地基时没人提醒这里也有一份，
 * 少一个 `ss`、把 `XXX` 抄成 `xx` 都不会报错，只会让「我们发出去的时间」和「我们读回来的时间」
 * 悄悄长得不一样，模型照抄回来就被判非法参数。
 * 解析已经收进 [DeviceLocalTime.parse]，这条守卫负责让**格式**也只有一处出处。
 */
class TimePatternSiteGuardTest {
    @Test
    fun theHouseShapeIsTypedInTheFoundationAlone() {
        val hits = handTypedInstantPatterns()

        // 先证明扫描本身是活的：命中全在名单上，名单里一条都不许是空挂的。
        assertTrue(
            "整棵树都没抓到手写的时刻格式，多半是判据或路径写错了：${TIME_PART.pattern} 配 ${OFFSET_PART.pattern}",
            hits.isNotEmpty(),
        )
        ALLOWED.forEach { (file, why) ->
            assertTrue("名单里这一条例外已经不成立（$why），把它删掉：$file", hits.any { it.first.endsWith(file) })
        }

        val offenders = hits.filterNot { (path, _) -> ALLOWED.keys.any { path.endsWith(it) } }
        assertTrue(
            "又有一处绕开地基自己手抄时刻格式了。发出去的时间列和读回来的时间参数必须出自同一份 pattern，" +
                "否则改地基时这一处不会跟着变，模型照抄结果里的时间就会被判非法参数：\n" +
                offenders.joinToString("\n") { (file, line) -> "$file → $line" },
            offenders.isEmpty(),
        )
    }

    /**
     * 名单里那一份必须真的在被使用：地基自己留着 pattern 却没人调用，等于这条守卫只是在守一座空房子。
     */
    @Test
    fun theFoundationIsTheOnlyPlaceThatNeedsTheShape() {
        val users = mainSourceFiles()
            .filterNot { it.name == "DeviceLocalTime.kt" }
            .map { file -> file to file.readText() }
            .mapNotNull { (file, text) -> file.takeIf { FOUNDATION_CALLS.any { call -> call in text } } }
        assertTrue(
            "只有 ${users.size} 个文件走地基拿本地时间，说明大部分站点还在自己拼：${users.map { it.name }}",
            users.size >= 8,
        )
    }

    /** 只算 `ofPattern(` 里那串字面量：注释里讨论这个 API 是常态，扫整行会把地基自己的说明当成违规。 */
    private fun handTypedInstantPatterns(): List<Pair<String, String>> =
        mainSourceFiles()
            .flatMap { file ->
                val relative = file.relativeTo(sourceRoot).invariantSeparatorsPath
                file.readLines().mapIndexedNotNull { index, line ->
                    val text = line.trim()
                    if (!text.contains("ofPattern(")) return@mapIndexedNotNull null
                    val pattern = LITERAL.findAll(text).firstOrNull()?.groupValues?.get(1) ?: return@mapIndexedNotNull null
                    if (!isInstantShape(pattern)) null else relative to "${index + 1}: ${text.take(120)}"
                }
            }

    /** 带时区偏移的完整时刻才算本家那一族；只要日期或只要时分的是另一回事。 */
    private fun isInstantShape(pattern: String): Boolean =
        TIME_PART.containsMatchIn(pattern) && OFFSET_PART.containsMatchIn(pattern)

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
        val LITERAL = Regex("\"([^\"]*)\"")

        /**
         * 判据是「时分秒 + 自带时区偏移」：这正是本家写法的特征，也是会跟地基漂移的那一类。
         * 只要日期（`yyyy-MM-dd`）、只要时分（`HH:mm`）或 UTC 紧凑签名（`HHmmss'Z'`）都不算——
         * 它们表达的不是同一个时刻口径，收进地基反而会把别的东西绑错。
         */
        val TIME_PART = Regex("H{1,2}:m{1,2}")

        val OFFSET_PART = Regex("[Xx]{2,}|ZZ|OO")

        val FOUNDATION_CALLS = listOf("DeviceLocalTime.of(", "DeviceLocalTime.attach", "DeviceLocalTime.parse(")

        /** 例外按文件名挂，并注明这一份 pattern 各写给谁看——新增一条要写清理由，否则该收进地基。 */
        val ALLOWED = mapOf(
            "core/DeviceLocalTime.kt" to "本家写法的唯一出处：发出去的那一列与读回来的参数共用同一份 pattern",
            "agent/model/format/AgentDeviceResultFormatter.kt" to
                "给用户看的折叠行只到分钟，比本家少一级精度；它不参与模型读写，只做人眼里的时间前缀",
        )
    }
}
