package io.github.mangi.eta.config

import android.content.SharedPreferences
import io.github.mangi.eta.data.model.ReasoningEffort
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class PrefsDefaultsTest {
    @Test
    fun defaultsMatchRecommendedInitialSettings() {
        assertEquals(
            mapOf(
                Prefs.Keys.POWER_KEY_TAKEOVER to false,
                Prefs.Keys.ASSISTANT_AUTO_CONFIG to false,
                Prefs.Keys.GESTURE_BAR_CIRCLE_TO_SEARCH to true,
                Prefs.Keys.DOUBLE_FINGER_CIRCLE_TO_SEARCH to false,
                Prefs.Keys.AGENT_TERMINAL_TOOLS to true,
                Prefs.Keys.AGENT_BROWSER_TOOLS to true,
                Prefs.Keys.AGENT_KNOWLEDGE_TOOLS to true,
                Prefs.Keys.AGENT_CLOUD_DRIVE_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS to true,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS to true,
                Prefs.Keys.AGENT_THINKING_ENABLED to true,
                Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED to true,
                // 输入法兜底：默认开着。它今天没有生产调用方（输入不叫键盘），但一旦按
                // AgentImeGuard 类注释里的条件重新接线，关掉这个默认值就等于兜底静默失效——
                // 设置页里没有这一项可勾，退回时要靠人手改 prefs。
                Prefs.Keys.AGENT_IME_ISOLATION to true,
                Prefs.Keys.AGENT_SUBAGENT_ENABLED to true,
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED to true,
                Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED to true,
                Prefs.Keys.AGENT_EVOLUTION_ENABLED to true,
                Prefs.Keys.AGENT_EVOLUTION_LESSONS_ENABLED to true,
                Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED to true,
                Prefs.Keys.AGENT_EVOLUTION_SELF_RULES_ENABLED to true,
                // 只影响消息流里是否显示写入/编辑文件的步骤，文件照常修改，所以默认开着。
                Prefs.Keys.AGENT_SHOW_FILE_CHANGES to true,
                // 开机自启动改为用户显式开启：系统开机广播会影响所有用户，默认不拉界面。
                Prefs.Keys.APP_BOOT_AUTOSTART to false,
            ),
            Prefs.Keys.BOOLEAN_DEFAULTS,
        )
        assertFalse(
            Prefs.Keys.BOOLEAN_DEFAULTS.containsKey(Prefs.Keys.POWER_KEY_ASSISTANT_TARGET),
        )
    }

    @Test
    fun localAgentKeysMatchRuntimeOwnedSettings() {
        assertEquals(
            setOf(
                Prefs.Keys.AGENT_TERMINAL_TOOLS,
                Prefs.Keys.AGENT_BROWSER_TOOLS,
                Prefs.Keys.AGENT_KNOWLEDGE_TOOLS,
                Prefs.Keys.AGENT_CLOUD_DRIVE_TOOLS,
                Prefs.Keys.AGENT_DEVICE_DIRECT_TOOLS,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_READ_TOOLS,
                Prefs.Keys.AGENT_DEVICE_SENSITIVE_ACTION_TOOLS,
                Prefs.Keys.AGENT_THINKING_ENABLED,
                Prefs.Keys.AGENT_AUTO_COMPACTION_ENABLED,
                // 兜底开关由 App 进程自己裁决（它走 adb + 无障碍，不依赖 Xposed 在线），所以归在本地这一组。
                Prefs.Keys.AGENT_IME_ISOLATION,
                Prefs.Keys.AGENT_SUBAGENT_ENABLED,
                Prefs.Keys.AGENT_VIRTUAL_DISPLAY_ENABLED,
                Prefs.Keys.AGENT_KEEP_SCREEN_ON_ENABLED,
                // 演化那四档都由 App 自己读写：教训提炼、技能起草、自附加规则都在 App 进程里跑。
                Prefs.Keys.AGENT_EVOLUTION_ENABLED,
                Prefs.Keys.AGENT_EVOLUTION_LESSONS_ENABLED,
                Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED,
                Prefs.Keys.AGENT_EVOLUTION_SELF_RULES_ENABLED,
                // 文件修改过程只由聊天界面自己决定显不显示，不走 Hook。
                Prefs.Keys.AGENT_SHOW_FILE_CHANGES,
            ),
            Prefs.Keys.LOCAL_AGENT_KEYS,
        )
    }

    @Test
    fun defaultReasoningEffortFallsBackFromMissingOffOrUnknownValues() {
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(null))
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(stringPreferences(null)))
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(stringPreferences("off")))
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(stringPreferences("none")))
        assertEquals(ReasoningEffort.DEFAULT, Prefs.defaultReasoningEffort(stringPreferences("unknown")))
        assertEquals(ReasoningEffort.LOW, Prefs.defaultReasoningEffort(stringPreferences("low")))
        assertEquals(ReasoningEffort.HIGH, Prefs.defaultReasoningEffort(stringPreferences("HIGH")))
        assertEquals(ReasoningEffort.MAX, Prefs.defaultReasoningEffort(stringPreferences("max")))
    }

    private fun stringPreferences(value: String?): SharedPreferences =
        Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "getString" -> {
                    val key = arguments?.get(0) as String
                    if (key == Prefs.Keys.AGENT_DEFAULT_REASONING_EFFORT) value else arguments[1]
                }
                "equals" -> proxy === arguments?.firstOrNull()
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "StringSharedPreferences"
                else -> error("Unexpected SharedPreferences method: ${method.name}")
            }
        } as SharedPreferences
}
