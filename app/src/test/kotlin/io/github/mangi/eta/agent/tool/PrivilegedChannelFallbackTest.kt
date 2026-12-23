package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.PrivilegedCommandChannel
import io.github.mangi.eta.agent.phone.PhoneAppTools
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import io.github.mangi.eta.agent.tool.device.AgentStructuredDeviceTools

/**
 * 移动数据与夜间光线的读写只有特权通道那一条路（[SystemStateControls] 里既没有它们的读法也没有下发命令），
 * 而 `PhoneAppTools` 在**通道根本没起来**时按设计返回 null——那种情况下命令确定没被执行过，
 * 所以要把话说成"通道没连上、什么都没做"，留给模型一条能重试的路。
 *
 * 装机版 [AgentStructuredDeviceTools] 把这句 null 直接 `!!`：adb 一断，模型收到的是一次空指针，
 * 既看不出是通道没连上，也看不出"状态未知"和"这个开关是关的"是两回事。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivilegedChannelFallbackTest {

    @Test
    fun aDeadChannelIsNamedInsteadOfLeakingANullPointerToTheModel() {
        val context = RuntimeEnvironment.getApplication()
        BoundedRootCommandExecutor(NoOpLogger, rootAvailable = { true }, channel = DeadChannel).use { root ->
            // 先钉住上游那句 null：它要是哪天变成非 null，下面两条断言就会永远通过。
            assertNull(PhoneAppTools(context, root, { true }, { false }).execute("get_mobile_data", JSONObject()))
            val tools = AgentStructuredDeviceTools(
                context, NoOpLogger, root, rootAvailable = { true }, colorOs = { false },
            )
            listOf("mobile_data", "night_light").forEach { target ->
                val read = JSONObject(
                    tools.execute("get_device_state", JSONObject().put("target", target))!!.content,
                )
                assertFalse(read.toString(), read.getBoolean("ok"))
                assertEquals("ADB_IDENTITY_REQUIRED", read.getString("code"))
                assertTrue(read.getString("message"), read.getString("message").contains("不等于关闭"))

                val write = JSONObject(
                    tools.execute(
                        "set_device_state",
                        JSONObject().put("target", target).put("enabled", true),
                    )!!.content,
                )
                assertFalse(write.toString(), write.getBoolean("ok"))
                assertEquals("ADB_IDENTITY_REQUIRED", write.getString("code"))
                assertFalse(write.getBoolean("verified"))
                // 通道没起来＝命令没送达：这句必须写成"没执行"，不能写成"可能已执行"引着模型再按一次。
                assertTrue(write.getString("message"), write.getString("message").contains("没有执行任何操作"))
            }
        }
    }

    /** 通道开着但一次都没跑起来（adb 掉线／未授权）——`PhoneAppTools.ChannelNotStarted` 里的那几种。 */
    private object DeadChannel : PrivilegedCommandChannel {
        override val name = "fake-adb"

        override fun run(
            command: String,
            timeoutMillis: Long,
            maxOutputBytes: Int,
            input: ByteArray?,
        ): BoundedRootCommandExecutor.Result = BoundedRootCommandExecutor.Result.failed("ADB_UNREACHABLE")
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit

        override fun info(message: String) = Unit

        override fun warn(message: String) = Unit

        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
