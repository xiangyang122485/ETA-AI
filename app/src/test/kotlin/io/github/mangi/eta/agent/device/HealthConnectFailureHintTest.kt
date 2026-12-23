package io.github.mangi.eta.agent.device

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 健康连接那三条 `runCatching` 往外说的话。
 *
 * 初始化失败、读不到授权状态、查询失败——每一句原来都盖住一整类真因，而"库里没数据"
 * 早就被单独分到 `ok=true` + notice 那一支了（§八十五），所以这三句剩下的责任是
 * **把人指到对的那一类**：权限被系统撤回、服务商进程没在跑、这条查询本身不合法。
 * 唯一能分它们的线索是异常类型名，而异常文本可能带记录标识——那是用户数据，不许进这句话。
 *
 * 红线验法（2026-10-29 已实做并还原）：把 `failureHint` 改成带上 `message` → 第一条红在泄漏那三句断言上；
 * 从"健康连接读取失败"那句里摘掉 `${failureHint(it)}` → 只有形状守卫红，另外三条此时仍然绿——
 * 这正是形状守卫存在的理由：光测那个函数，调用点被改回去是抓不到的。
 */
class HealthConnectFailureHintTest {

    @Test
    fun theTypeIdentityIsCarriedAndThePayloadIsNot() {
        val failure = SecurityException("Permission Denial: record 7f3c9b2e-1a44 for uid 10231")
        val hint = HealthConnectAccess.failureHint(failure)
        assertEquals("（SecurityException）", hint)
        assertFalse(hint, "7f3c9b2e" in hint)
        assertFalse(hint, "10231" in hint)
        assertFalse(hint, "Permission Denial" in hint)
    }

    /** 三类真因读出来必须不一样，否则补这个名等于没补。 */
    @Test
    fun differentFailureKindsReadDifferently() {
        val hints =
            listOf(
                    SecurityException("denied"),
                    IllegalStateException("Health Connect provider is unavailable"),
                    IllegalArgumentException("unknown metric"),
                )
                .map { HealthConnectAccess.failureHint(it) }
        assertEquals(hints.distinct().size, hints.size)
        hints.forEach { assertTrue(it, it.startsWith("（") && it.endsWith("）")) }
    }

    /** 没有可用类型名时宁可不写字：句子不能退化成"失败（）"。 */
    @Test
    fun anUnnamedThrowableAddsNothingButKeepsTheSentenceClean() {
        assertEquals("", HealthConnectAccess.failureHint(object : RuntimeException("boom") {}))
    }

    /**
     * 形状守卫（只证明字面还在，不证明运行时走到哪一条）：
     * 这三句是这次改动的落点，谁哪天把 `${failureHint(it)}` 摘掉，上面三条测试照样全绿而用户又拿回一句盖住三类真因的话。
     */
    @Test
    fun theThreeFailureSentencesStillNameTheFailureKind() {
        listOf(
                "健康连接（Health Connect）初始化失败",
                "无法读取健康连接的授权状态",
                "健康连接读取失败",
            )
            .forEach { stem ->
                val lines = productionSource().filter { stem in it }
                assertTrue("失败分支里这句话不见了：$stem", lines.isNotEmpty())
                lines.forEach { line ->
                    assertTrue(
                        "这句话不再带失败类型名，三类真因会被重新盖成一句：\n$line",
                        "failureHint(it)" in line,
                    )
                }
            }
    }

    private fun productionSource(): List<String> {
        var base: File? = File("").absoluteFile
        val relative = "io/github/mangi/eta/agent/device/HealthConnectAccess.kt"
        while (base != null) {
            val candidate = File(base, "app/src/main/kotlin/$relative")
            if (candidate.isFile) return candidate.readLines()
            val nested = File(base, "src/main/kotlin/$relative")
            if (nested.isFile) return nested.readLines()
            base = base.parentFile
        }
        error("找不到 HealthConnectAccess.kt")
    }
}
