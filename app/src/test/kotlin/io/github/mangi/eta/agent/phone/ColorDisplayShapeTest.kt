package io.github.mangi.eta.agent.phone

import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * 护眼模式那条反射链的失败形状。
 *
 * 要紧的不是能不能读成功，而是**坏的时候它讲成什么**。缺类/缺方法原来原样抛出去，
 * 被 `PhoneOperations` 的通用 catch 收成一句"应用接口执行或结果读取失败"——
 * 把人引去重启一条本来好着的通道，而真因是这台设备根本没有标准护眼接口（HANDOFF §九十(十)）。
 * 沙箱里 `ColorDisplayManager` 永远存在，走真链路造不出"缺类"这一态，所以直接喂这三类异常。
 */
class ColorDisplayShapeTest {

    private fun failure(block: () -> Unit): PhoneOperationFailure {
        try {
            colorDisplayShape<Unit>(block)
        } catch (expected: PhoneOperationFailure) {
            return expected
        }
        fail("没有按预期抛出 PhoneOperationFailure")
        error("unreachable")
    }

    @Test
    fun missingClassBecomesDeviceUnsupportedNotAGenericFailure() {
        val result = failure { throw ClassNotFoundException("android.hardware.display.ColorDisplayManager") }
        assertEquals("DEVICE_UNSUPPORTED", result.code)
        assertTrue(result.message.orEmpty(), result.message!!.contains("护眼模式"))
    }

    @Test
    fun missingMemberIsNamedInPlainText() {
        val result =
            failure {
                throw NoSuchMethodException(
                    "android.hardware.display.ColorDisplayManager#isNightDisplayActivated() #37"
                )
            }
        assertEquals("DEVICE_UNSUPPORTED", result.code)
        // 只说"不支持"会把"这个 ROM 少了某个方法"藏起来；缺的那个成员名必须留在话里。
        assertTrue(result.message.orEmpty(), result.message!!.contains("isNightDisplayActivated"))
    }

    @Test
    fun aRealRefusalKeepsItsOwnIdentitySoAccessDeniedStillApplies() {
        val refusal = SecurityException("Permission Denial: android.permission.WRITE_SECURE_SETTINGS")
        val thrown =
            runCatching { colorDisplayShape<Unit> { throw InvocationTargetException(refusal) } }.exceptionOrNull()
        // 这条不能变成 DEVICE_UNSUPPORTED：真因是被系统拒了，不是设备没这个接口。
        assertSame(refusal, thrown)
    }

    @Test
    fun anExplicitOperationFailurePassesThroughUntouched() {
        val original = PhoneOperationFailure("WIFI_CREDENTIALS_REFUSED", "系统拒绝了特权网络查询")
        val thrown = runCatching { colorDisplayShape<Unit> { throw original } }.exceptionOrNull()
        assertSame(original, thrown)
    }

    /**
     * 这条守卫不许顺手扩大：别的异常必须原样出去。
     * 把真 bug 洗成"设备不支持"比归因错位更贵——它会让下一次调查直接停止。
     */
    @Test
    fun anUnrelatedCrashIsNotRetaggedAsUnsupported() {
        val bug = IllegalStateException("unexpected null from a caller bug")
        val thrown = runCatching { colorDisplayShape<Unit> { throw bug } }.exceptionOrNull()
        assertSame(bug, thrown)
    }

    @Test
    fun theHappyPathIsReturnedUnchanged() {
        assertEquals("ok", colorDisplayShape { "ok" })
    }
}
