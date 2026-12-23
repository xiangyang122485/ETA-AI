package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.voice.invocationEffectSupported
import io.github.mangi.eta.core.Android17OtpDelay
import io.github.mangi.eta.data.repository.NotificationHistoryRepository
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * §八十九 数出全仓有 6 处 `Build.VERSION.SDK_INT >= 37` 会在 36↔37 之间翻面。
 * 此前只有局域网那条（`LocalNetworkPermissionTest`）真在沙箱里跑过两侧，其余 5 处只是一行静态判定。
 *
 * 本轮把那 6 处收成两个口子（验证码提示 `Android17OtpDelay.applies`、语音唤醒光 `invocationEffectSupported`），
 * 这个类因此能对**判据本身**跑差分：36 上不许出现「系统延迟 3 小时」这句话——那时系统还没这个行为，
 * 带上就是叫模型去解释一个不存在的限制；37 上漏带，模型会把「系统还没放行」读成「没收到验证码」。
 *
 * 红线验法（本轮实做并还原，逐条红在自己的断言上）：
 * - 口子写成 `>= 36` → `android16MustNotClaimASystemBehaviourItDoesNotHave` 红在 sdk=[36] 那一次；
 * - 口子写成 `>= 38` → `theSandboxIsPinnedToAndroid17` 红；
 * - 调用点退回内联 `SDK_INT >= 37` → `theFlipSitesStillRouteThroughTheTwoPinnedGates` 红。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = android.app.Application::class)
class Android17DecisionDifferentialTest {

    @Test
    fun theSandboxIsPinnedToAndroid17() {
        assertEquals(37, android.os.Build.VERSION.SDK_INT)
        assertTrue("17 上漏带验证码提示＝模型会把「系统还没放行」读成「没收到验证码」", Android17OtpDelay.applies)
        assertTrue("17 上认不出唤醒光那条平台方法", invocationEffectSupported())
    }

    /** 同一份话在 34/36 上必须不出现：这条系统行为是 17 才有的，与 targetSdk 无关。 */
    @Test
    @Config(sdk = [34, 36])
    fun android16MustNotClaimASystemBehaviourItDoesNotHave() {
        val sdk = android.os.Build.VERSION.SDK_INT
        assertFalse("档位 $sdk 上验证码提示不该被带上", Android17OtpDelay.applies)
        assertFalse("档位 $sdk 上不该调用 36.1 才有的平台方法", invocationEffectSupported())
    }

    /** 提示语本身也钉一下：这是「读不到不等于没有」那一族里唯一由系统主动造成的情形，改丢了就没人解释空结果。 */
    @Test
    fun theNoticeStillExplainsTheEmptyResult() {
        val notice = NotificationHistoryRepository.ANDROID17_OTP_NOTICE
        assertTrue("提示里不再有延迟时长：$notice", "3 小时" in notice)
        assertTrue("提示里不再讲「没读到不等于没收到」：$notice", "不等于没有收到" in notice)
    }

    /**
     * 形状守卫：会翻面的调用点必须继续走那两个口子。
     * 谁在调用点重新内联 `SDK_INT >= 37`，上面的差分就管不到那一处了——所以按「整棵树里还剩几处内联」判。
     */
    @Test
    fun theFlipSitesStillRouteThroughTheTwoPinnedGates() {
        val texts = mainSources().associateWith { it.readText() }
        val gates = setOf("Android17OtpDelay.kt", "EtaVoiceInteractionService.kt")
        val inline =
            texts
                .filterKeys { it.name !in gates }
                .filterValues { "SDK_INT >= 37" in it }
                .map { (file, text) -> "${file.name}:${text.firstLineWith("SDK_INT >= 37")}" }
                .sorted()
        assertTrue(
            "这些地方重新内联了 37 的判据，本类的 36/37 差分盖不住它们：\n${inline.joinToString("\n")}",
            inline.isEmpty(),
        )

        val otpGate = "Android17OtpDelay.applies"
        val otpSites = texts.filterValues { otpGate in it }
        val otpTotal = otpSites.values.sumOf { Regex(Regex.escape(otpGate)).findAll(it).count() }
        assertEquals(
            "验证码判据的调用点数目变了（现在 ${otpSites.keyNames()}，共 $otpTotal 处），" +
                "要么是新地方漏走口子，要么是本类的差分说明过期了",
            5,
            otpTotal,
        )
        assertEquals(
            "验证码判据应当只在这 3 个文件里被调用：${otpSites.keyNames()}",
            3,
            otpSites.size,
        )

        val effectCallers = texts.filterValues { "setInvocationEffectEnabled(true)" in it }
        val unguarded = effectCallers.filterValues { "invocationEffectSupported()" !in it }.keyNames()
        assertTrue(
            "调用唤醒光的地方不再过这道口子：$unguarded。" +
                "那条方法在 36 及以下不存在，漏判会直接 NoSuchMethodError。",
            unguarded.isEmpty(),
        )
    }

    private fun Map<File, String>.keyNames(): String = keys.map { it.name }.sorted().joinToString(", ")

    /**
     * 提示不许挂在「结果为空」上。`read_sms_code` 原来只在 `items.length() == 0` 时才解释，
     * 而 17 上更常出现的是**拿到一条更早的验证码**：默认只看最近 10 分钟，那条被扣住的新短信根本不在结果里，
     * 模型会把过期码当现行码交给用户。这条比空结果更难被发现，所以判据单独钉住。
     */
    @Test
    fun theNoticeNeverDependsOnTheResultBeingEmpty() {
        val offenders =
            mainSources()
                .mapNotNull { file ->
                    val line = file.readLines().indexOfFirst { "Android17OtpDelay.applies" in it && "length() == 0" in it }
                    if (line < 0) null else "${file.name}:${line + 1}"
                }
                .sorted()
        assertTrue(
            "这些地方把 17 的提示绑在「结果为空」上，非空但缺最新一条时没人解释：\n${offenders.joinToString("\n")}",
            offenders.isEmpty(),
        )
    }

    /**
     * 5 个出口各自的提示语（一处走公共常量、两处内联）都还在，且**只看字符串字面量**：
     * 第一版我拿整份文件文本判，结果把常量里的"3 小时"改成"一段时间"时这条照样绿——
     * 注释里还留着那句话。红要在"模型实际读到的那句"上，所以这里先把引号之间的内容拼起来再判。
     */
    @Test
    fun everyNoticeSiteStillExplainsTheDelayInWords() {
        val files = mainSources().filter { "Android17OtpDelay.applies" in it.readText() }
        val silent =
            files
                .filter { quotedText(it.readText()).let { q -> "3 小时" !in q || "不等于" !in q } }
                .map { it.name }
                .sorted()
        assertTrue(
            "这些文件挂提示、但提示本身不再写延迟量级或「读不到≠没收到」（注释不算，只看字符串字面量）：$silent",
            silent.isEmpty(),
        )
        assertEquals(
            "挂提示的文件应当是那 3 个（通知库、设备结构化工具、原生个人信息查询）",
            3,
            files.size,
        )
    }

    /** 拼出一份 Kotlin 源文件里所有双引号字面量的内容（本轮涉及的三处都没有转义引号，够用）。 */
    private fun quotedText(source: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < source.length) {
            if (source[i] == '"') {
                val end = source.indexOf('"', i + 1)
                if (end < 0) break
                sb.append(source, i + 1, end).append(' ')
                i = end + 1
            } else {
                i++
            }
        }
        return sb.toString()
    }

    private fun String.firstLineWith(needle: String): Int {
        lines().forEachIndexed { i, line -> if (needle in line) return i + 1 }
        return -1
    }

    private fun mainSources(): List<File> {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "app/src/main/kotlin").isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, "app/src/main/kotlin") }
        assertTrue("找不到 app/src/main/kotlin，这条形状守卫等于没跑", root != null && root.isDirectory)
        return root!!.walkTopDown().filter { it.isFile && it.name.endsWith(".kt") }.toList()
    }
}
