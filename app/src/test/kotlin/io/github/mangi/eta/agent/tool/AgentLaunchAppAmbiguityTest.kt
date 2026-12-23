package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.core.AgentLogger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 同名应用撞出多个匹配时，候选只列一屏。这一屏不是全部——回执必须把总数和"这次列了几个"都写出来，
 * 否则模型会把列出的 10 个当成匹配的全部，既不会再要 package_name，也不会知道有应用没被看见。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class AgentLaunchAppAmbiguityTest {
    @Test
    fun `a cut candidate list reports the total and how many it actually shows`() {
        val reply = JSONObject(tools.ambiguousAppResult((1..12).map { app("com.example.app$it", "计算器") }))
        assertEquals(false, reply.getBoolean("ok"))
        assertEquals("AMBIGUOUS_APP", reply.getString("code"))
        assertEquals(12, reply.getInt("match_count"))
        assertEquals(10, reply.getJSONArray("candidates").length())
        val message = reply.getString("message")
        assertTrue("总数与实际列出的条数都要出现在话里", "匹配到 12 个应用" in message && "前 10 个" in message)
        assertTrue("没列出的那一截要说明不等于不存在", "不在列表中不代表没有" in message)
    }

    @Test
    fun `a candidate list that fits says so without inventing a cut`() {
        val reply = JSONObject(tools.ambiguousAppResult(listOf(app("com.example.a", "相机"), app("com.example.b", "相机"))))
        val message = reply.getString("message")
        assertEquals(2, reply.getInt("match_count"))
        assertEquals(2, reply.getJSONArray("candidates").length())
        assertFalse("两条都在列表里就不许说只列了前 10 个", message.contains("前 10 个"))
        assertTrue("两条都列出时总数与列出的条数一致", "匹配到 2 个应用" in message && "前 2 个" in message)
    }

    private fun app(packageName: String, appName: String) =
        AgentLocalTools.AppInfo(packageName = packageName, appName = appName)

    private val tools: AgentLocalTools = AgentLocalTools(
        context = RuntimeEnvironment.getApplication() as Context,
        logger = NoOpLogger,
    )

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
