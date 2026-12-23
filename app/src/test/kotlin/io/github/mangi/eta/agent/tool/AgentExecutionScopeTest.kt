package io.github.mangi.eta.agent.tool

import android.content.Context
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentExecutionScopeTest {
    private val context: Context = RuntimeEnvironment.getApplication()

    @Test
    fun screenToolsReportWhereTheActionLanded() {
        val annotated = AgentExecutionScope.annotate(
            context,
            "tap",
            """{"ok":true,"tool":"tap","executor":"accessibility"}""",
        )
        val json = JSONObject(annotated)
        val scope = json.getJSONObject("execution_scope")
        // 探针跑在 JVM 上，没有 eta-vd 屏，落点只能是默认屏；有屏时这里会是 124 这类真实屏号。
        assertEquals(
            AgentDisplayTarget.peek(context)?.displayId ?: 0,
            scope.optInt("display_id", -1),
        )
        assertTrue(scope.getString("identity") in setOf("root", "adb", "none"))
        // 建屏这件事要能被代理说出口：JVM 上没有任何建屏在途，所以只可能是 off。
        assertEquals("off", scope.getString("display_phase"))
        // 原有字段一个都不能丢：结果里的 executor、坐标口径模型都要读。
        assertTrue(json.getBoolean("ok"))
        assertEquals("accessibility", json.getString("executor"))
    }

    @Test
    fun resultsThatCannotLandOnAScreenStayUntouched() {
        val memory = AgentExecutionScope.annotate(context, "memory_get", """{"ok":true}""")
        assertFalse(memory.contains("execution_scope"))
        // 终端工具回的是原始文本，不是 JSON；强行包一层只会毁掉它的可读性。
        val plain = AgentExecutionScope.annotate(context, "tap", "not-json")
        assertEquals("not-json", plain)
    }
}
