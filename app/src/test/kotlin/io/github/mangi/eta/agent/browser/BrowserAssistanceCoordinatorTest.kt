package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserAssistanceCoordinatorTest {

    @Test
    fun `only the active assistance can finish and only once at a time`() {
        val first = BrowserAssistance(id = "a1", runId = "r1", sessionKey = "s1", detail = "登录")
        val second = BrowserAssistance(id = "a2", runId = "r2", sessionKey = "s2", detail = "验证码")
        try {
            assertTrue(BrowserAssistanceCoordinator.begin(first))
            assertFalse("同一时间只能有一趟协助", BrowserAssistanceCoordinator.begin(second))
            assertTrue(BrowserAssistanceCoordinator.isActive)
            assertFalse("别的会话不能结束这一趟", BrowserAssistanceCoordinator.finish("a2", completed = true))
            assertTrue(BrowserAssistanceCoordinator.finish("a1", completed = true))
            assertFalse(BrowserAssistanceCoordinator.isActive)
            assertNull("结果只留给真正发起的那一方读取", BrowserAssistanceCoordinator.outcome("a2"))
            assertTrue(BrowserAssistanceCoordinator.outcome("a1") == true)
            assertTrue(BrowserAssistanceCoordinator.begin(second))
        } finally {
            BrowserAssistanceCoordinator.cancel("a1")
            BrowserAssistanceCoordinator.cancel("a2")
            BrowserAssistanceCoordinator.forget("a1")
            BrowserAssistanceCoordinator.forget("a2")
        }
    }

    @Test
    fun `cancel drops the active assistance without an outcome`() {
        val assistance = BrowserAssistance(id = "a3", runId = "r3", sessionKey = "s3", detail = "支付密码")
        try {
            assertTrue(BrowserAssistanceCoordinator.begin(assistance))
            BrowserAssistanceCoordinator.cancel("a3")
            assertFalse(BrowserAssistanceCoordinator.isActive)
            assertNull(BrowserAssistanceCoordinator.outcome("a3"))
        } finally {
            BrowserAssistanceCoordinator.cancel("a3")
            BrowserAssistanceCoordinator.forget("a3")
        }
    }
}
