package io.github.mangi.eta.agent.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.runtime.ipc.runtimeInterruptedMessage

/**
 * 用户按下停止、或客户端等待被打断之后，界面与诊断日志要能分清「真的让它停了」和「只是我不再等它了」。
 *
 * `AgentRuntimeClient.run` 的等待线程被中断时，取消消息只是**尝试**发一次：通道已失效就发不出去，
 * 那一轮仍在继续执行、继续按模型指令操作设备。过去两种情况共用同一句话，
 * 用户以为已经停手，实际设备还在被动——这条守卫钉住两种情况各自的说法。
 */
class AgentRuntimeCancelHonestyTest {
    @Test
    fun deliveredCancellationSaysOnlyHandedOver() {
        val message = runtimeInterruptedMessage(Result.success(Unit))
        assertEquals("Agent Runtime 等待被中断，停止请求已交给该次运行。", message)
        assertFalse(message, message.contains("仍在继续"))
    }

    /** 通道失效时把异常类型留在界面上，用户报障能分清是没联系上还是联系上没停；异常消息本身不外传。 */
    @Test
    fun failedCancellationNamesTheFailureTypeWithoutItsPayload() {
        val message = runtimeInterruptedMessage(Result.failure(IllegalStateException("private-fixture-payload")))
        assertTrue(message, message.contains("未能送达"))
        assertTrue(message, message.contains("IllegalStateException"))
        assertFalse(message, message.contains("private-fixture-payload"))
        assertTrue(message, message.contains("仍在继续"))
    }
}
