package io.github.mangi.eta.agent.phone

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 换 shell 身份那条链的落点。
 *
 * 三个落点（身份链 / 取服务句柄 / 重建那一跳——最后这个把"构造器形状对不上"和"逐个 newInstance 都没成"合成一句，
 * 因为两者在同一段循环里、分开写也指不出下一步）原来共用一句"无法以 shell 身份重建 Wi-Fi 管理器"，
 * 于是 §九十 那次只能靠逐行读代码才知道 33 档的真因在身份链那一跳。错误码不动，话里多带一个落点。
 *
 * 红线验法（2026-10-29 已实做并还原）：让"取服务句柄"那一跳抄"身份链"那一跳的标签 → 第二条红在
 * "只有 2 跳自己报了落点"上；把落点占位符退回原来那句通用话 → 第一、三条红。
 */
class WifiIdentityHopTest {

    @Test
    fun theCodeIsUnchangedAndTheHopIsNamed() {
        val thrown = runCatching { wifiIdentityFailure("身份链那一跳") }.exceptionOrNull()
        val failure = thrown as PhoneOperationFailure
        assertEquals("WIFI_IDENTITY_FAILED", failure.code)
        assertTrue(failure.message.orEmpty(), "停在 身份链那一跳" in failure.message!!)
    }

    /**
     * 每一跳自己报自己的名字：三跳以上、标签互不相同、没有一跳把整句原话又抄一遍。
     *
     * 这是形状守卫（只证明调用点各自递了不同的词），不证明运行时真走到那一跳——
     * 真走到哪一跳要在 33 设备上才量得到（§九十 那条 setPid 档位）。
     */
    @Test
    fun everyRebindHopNamesItself() {
        val hops =
            Regex("""wifiIdentityFailure\("([^"]+)"""")
                .findAll(productionSource().joinToString("\n"))
                .map { it.groupValues[1] }
                .toList()
        val distinct = hops.distinct()
        assertTrue("只有 ${distinct.size} 跳自己报了落点：$distinct", distinct.size >= 3)
        assertTrue(distinct.toString(), distinct.none { it.isBlank() })
        assertTrue(distinct.toString(), distinct.none { it.contains("无法以 shell 身份重建") })
    }

    /**
     * 那句没有落点的原话不许还留在调用点上当兜底。
     *
     * 判据只数 `error("WIFI_IDENTITY_FAILED"` 这种**发射点**（KDoc 里提到这个码是允许的），
     * 要求全部收敛到 [wifiIdentityFailure] 一处。
     */
    @Test
    fun theBareSentenceIsGoneFromTheCallSites() {
        val emissions =
            productionSource()
                .map { it.trim() }
                .filter { it.startsWith("PhoneOperation.error(\"WIFI_IDENTITY_FAILED\"") || it.contains("error(\"WIFI_IDENTITY_FAILED\", \"无法以 shell 身份重建 Wi-Fi 管理器\")") }
        assertEquals(emissions.toString(), 1, emissions.size)
        val only = emissions.single()
        // 唯一那处发射点必须带落点占位符，而不是把原话写死。
        assertTrue(only, "停在 \$hop" in only)
    }

    private fun productionSource(): List<String> {
        var base: File? = File("").absoluteFile
        val relative = "io/github/mangi/eta/agent/phone/WifiCredentialOperations.kt"
        while (base != null) {
            val candidate = File(base, "app/src/main/kotlin/$relative")
            if (candidate.isFile) return candidate.readLines()
            val nested = File(base, "src/main/kotlin/$relative")
            if (nested.isFile) return nested.readLines()
            base = base.parentFile
        }
        error("找不到 WifiCredentialOperations.kt（工作目录 ${System.getProperty("user.dir")}）")
    }
}
