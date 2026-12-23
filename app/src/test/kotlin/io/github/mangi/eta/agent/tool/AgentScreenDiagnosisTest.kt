package io.github.mangi.eta.agent.tool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentScreenDiagnosisTest {
    private fun facts(vararg texts: String, password: Boolean = false) =
        AgentScreenDiagnosis.Facts(texts = texts.toList(), hasPasswordField = password)

    @Test
    fun `payment page needs the user`() {
        val verdict = AgentScreenDiagnosis.classify(facts("订单金额", "确认支付", "取消"))
        assertTrue(verdict.needsHuman)
        assertEquals(AgentScreenDiagnosis.REASON_PAYMENT, verdict.reason)
    }

    @Test
    fun `captcha needs the user`() {
        val verdict = AgentScreenDiagnosis.classify(facts("请完成安全验证", "拖动滑块"))
        assertTrue(verdict.needsHuman)
        assertEquals(AgentScreenDiagnosis.REASON_CAPTCHA, verdict.reason)
    }

    @Test
    fun `login needs both a password field and a login action`() {
        assertTrue(AgentScreenDiagnosis.classify(facts("账号", "密码", "登录", password = true)).needsHuman)
        assertFalse(AgentScreenDiagnosis.classify(facts("账号", "密码", "登录", password = false)).needsHuman)
    }

    @Test
    fun `settings page mentioning password is not a login page`() {
        val verdict = AgentScreenDiagnosis.classify(facts("修改密码", "关于手机", password = true))
        assertEquals(AgentScreenDiagnosis.STATE_NORMAL, verdict.state)
    }

    @Test
    fun `ordinary page stays normal`() {
        assertFalse(AgentScreenDiagnosis.classify(facts("设置", "显示和亮度", "声音")).needsHuman)
    }
}
