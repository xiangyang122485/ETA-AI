package io.github.mangi.eta.agent.phone

import java.lang.reflect.Method
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 原生应用操作通道"按名字＋参数个数"找方法时的两种失败。
 *
 * 原来一句"当前系统的原生接口协议不兼容"同时盖住**没有这个入口**和**同名同元数有多个重载**，
 * 而这两件事的下一步完全不同：前者才该怀疑 AIDL 漂移，后者是这条通道自己没定义到唯一重载。
 * 这里只钉报错文本——匹配语义没动，也不许顺手放宽（§九十一：没在真机验过宽容匹配挑中的是不是
 * 同一重载之前，把一个可测的失败换成一个不可测的行为漂移更贵）。
 *
 * 红线验法（2026-10-29 已实做并还原）：把 0/else 两支合成回那一句通用话 → 三条措辞测试全红、
 * "单一候选"那条仍绿（`1 -> error(...)` 没动，说明它盯的确实是另一件事）；
 * 把 `candidates.singleOrNull()` 换成 `firstOrNull()` → 只有形状守卫红。
 */
class ProviderProtocolMismatchTest {

    private fun candidates(name: String, arity: Int): List<Method> =
        Overloads::class.java.methods.filter { it.name == name && it.parameterCount == arity }

    @Test
    fun anAbsentEntryIsReportedAsAbsent() {
        val hint = protocolMismatchHint("query", 6, emptyList())
        assertTrue(hint, "没有 query/6" in hint)
        assertFalse(hint, "重载" in hint)
    }

    @Test
    fun anAmbiguousEntryIsReportedAsAmbiguous() {
        val two = candidates("call", 2)
        assertEquals(2, two.size)
        val hint = protocolMismatchHint("call", 2, two)
        assertTrue(hint, "2 个重载" in hint)
        assertTrue(hint, "call/2" in hint)
        assertFalse(hint, "没有 call/2" in hint)
    }

    /** 这一条才是这次改动的全部内容：同一个名字、同一个元数，两种失败必须读出两句话。 */
    @Test
    fun theTwoFailuresDoNotCollapseIntoTheSameSentence() {
        val absent = protocolMismatchHint("call", 2, emptyList())
        val ambiguous = protocolMismatchHint("call", 2, candidates("call", 2))
        assertTrue("$absent\n$ambiguous", absent != ambiguous)
    }

    /** 唯一候选不该走到这句话——真走到了说明调用点写错了，让它炸而不是编一句解释。 */
    @Test
    fun aSingleCandidateNeverReachesTheFormatter() {
        val one = candidates("transact", 3)
        assertEquals(1, one.size)
        val thrown = runCatching { protocolMismatchHint("transact", 3, one) }.exceptionOrNull()
        assertTrue("${thrown!!}", thrown is IllegalStateException)
    }

    /**
     * 形状守卫（只证明字面还在，不证明运行时行为）：
     * 找方法的那一行必须仍然要求"唯一"，且失败的话必须由 [protocolMismatchHint] 生成。
     * 谁哪天把 `singleOrNull` 换成 `firstOrNull`，这条会红——那是需要真机证据的改动，不该顺手发生。
     */
    @Test
    fun theLookupStillDemandsAUniqueMatchAndRoutesItsMessageThroughTheFormatter() {
        val source = providerSource().joinToString("\n")
        assertTrue("找方法的那一行不再要求唯一匹配了", "candidates.singleOrNull()" in source)
        assertFalse("找方法的那一行退成了取第一个同名方法", "firstOrNull { it.name == name" in source)
        assertTrue("失败的话不再由 protocolMismatchHint 生成", "protocolMismatchHint(name, args.size, candidates)" in source)
    }

    @Suppress("unused")
    private interface Overloads {
        fun call(attribution: String, uri: String): Any?

        fun call(extras: Int, uri: String): Any?

        fun transact(code: Int, data: Int, reply: Int): Any?
    }

    private fun providerSource(): List<String> {
        var base: java.io.File? = java.io.File("").absoluteFile
        while (base != null) {
            val candidate = java.io.File(base, "app/src/main/kotlin/io/github/mangi/eta/agent/phone/PhoneProviderAccess.kt")
            if (candidate.isFile) return candidate.readLines()
            val nested = java.io.File(base, "src/main/kotlin/io/github/mangi/eta/agent/phone/PhoneProviderAccess.kt")
            if (nested.isFile) return nested.readLines()
            base = base.parentFile
        }
        error("找不到 PhoneProviderAccess.kt（工作目录 ${System.getProperty("user.dir")}）")
    }
}
