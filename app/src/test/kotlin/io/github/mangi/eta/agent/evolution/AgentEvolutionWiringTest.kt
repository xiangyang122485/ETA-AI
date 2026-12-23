package io.github.mangi.eta.agent.evolution

import android.app.Application
import android.os.Bundle
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.ui.MainActivity
import io.github.mangi.eta.ui.MainActivityLaunchRequests
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * 技能建议由多处接线共同成立：漏任何一处都不会编译失败，而是某条入口安静地不存在
 * （通知点不开、建议页没有入口、采纳后没有新会话、旧提示注入悄悄回来）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AgentEvolutionWiringTest {
    @Test
    fun theEvolutionIntentIsConsumedAndDoesNotSurviveRebuild() {
        val requests = MainActivityLaunchRequests().accept(
            android.content.Intent().setAction(MainActivity.ACTION_OPEN_EVOLUTION),
        )
        assertTrue("通知点开必须落到建议页", requests.evolution)

        val outState = Bundle()
        requests.saveTo(outState)
        assertTrue(
            "进程被回收后页面还要能恢复，否则点开通知只回到首页",
            MainActivityLaunchRequests.restore(outState, null).evolution,
        )

        val cleared = requests.copy(evolution = false)
        assertFalse(
            "消费过的跳转不能再跳一次",
            MainActivityLaunchRequests.restore(Bundle().also(cleared::saveTo), null).evolution,
        )
    }

    @Test
    fun theRouteIsReachableFromTheAppShellAndSettings() {
        val root = readSource("kotlin/io/github/mangi/eta/ui/app/AgentAppRoot.kt")
        assertTrue("AgentAppRoot 缺建议入口参数", root.contains("openEvolution: Boolean = false"))
        assertTrue("AgentAppRoot 没有处理这个入口", root.contains("LaunchedEffect(openEvolution)"))
        assertTrue("没有注册建议页的导航项", root.contains("entry<AppRoute.Evolution>("))
        assertTrue("进入页面时要读一次建议", root.contains("evolution.refresh()"))
        assertTrue(
            "页面已在前台时点通知不会重读，新建议要等下一次进入才出现",
            root.contains("appViewModel.evolution.refresh()"),
        )
        assertTrue("采纳没有打开新会话", root.contains("startEvolutionSkillAdoption(suggestion)"))
        assertTrue("忽略没有接线", root.contains("evolution.dismiss(action.suggestionId)"))

        assertTrue(
            "设置页没有建议入口",
            readSource("kotlin/io/github/mangi/eta/ui/screens/settings/SettingsScreen.kt").contains("onNavigate(AppRoute.Evolution)"),
        )
        assertTrue(
            "标题表没有这一项，页面标题会落到默认分支",
            readSource("kotlin/io/github/mangi/eta/ui/app/AgentAppShell.kt")
                .contains("is AppRoute.Evolution -> stringResource(R.string.route_evolution)"),
        )
        assertTrue(
            "ViewModel 没有挂上建议状态源",
            readSource("kotlin/io/github/mangi/eta/ui/app/AgentAppViewModel.kt")
                .contains("val evolution = AgentEvolutionStore("),
        )
    }

    @Test
    fun theNotificationReceiverAndHighImportanceChannelAreRegistered() {
        val manifest = readSource("AndroidManifest.xml")
        val receiverAt = manifest.indexOf("android:name=\".agent.evolution.EvolutionSuggestionActionReceiver\"")
        assertTrue("忽略按钮的接收器没注册，点下去没有落点", receiverAt >= 0)
        assertTrue(
            "忽略接收器不能对外导出",
            manifest.substring(receiverAt).take(200).contains("android:exported=\"false\""),
        )
        val app = readSource("kotlin/io/github/mangi/eta/EtaApp.kt")
        assertTrue(
            "通知渠道没有在启动时建立，建议发不出来",
            app.contains("AgentEvolutionNotification.ensureChannel(this)"),
        )
        assertTrue(
            "旧的提示层记录没有一次性收回，旧教训还会继续注入",
            app.contains("EvolutionRuntime.retireLegacyPromptEntries(this@EtaApp)"),
        )

        val notification = readSource(
            "kotlin/io/github/mangi/eta/agent/evolution/AgentEvolutionNotification.kt",
        )
        assertTrue("建议通知必须是悬浮级渠道", notification.contains("NotificationManager.IMPORTANCE_HIGH"))
    }

    /** 进化结果不再写进系统提示或用户消息；两轮分析都在请求自己的 system 段落里。 */
    @Test
    fun evolutionNeverWritesIntoTheConversationPromptLayer() {
        val builder = readSource("kotlin/io/github/mangi/eta/agent/model/AgentPromptBuilder.kt")
        assertFalse("教训段落又回到提示里了", builder.contains("EvolutionLessonInjector.renderBlock("))
        assertFalse("自附加规则又回到提示里了", builder.contains("EvolutionSelfRuleInjector.renderBlock("))
        assertFalse("机制说明又回到提示里了", builder.contains("EvolutionMechanismNote.render()"))

        val executor = readSource("kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeRunExecutor.kt")
        assertFalse("运行开始时又去读教训库了", executor.contains("createLessonStore(appContext).active()"))
        assertFalse("运行开始时又去读自附加规则了", executor.contains("createSelfRuleStore(appContext).activeRules()"))
        assertTrue(
            "没有把会话 id 交给分析，节流会失效",
            executor.contains("EvolutionRuntime.scheduleAnalysis(") && executor.contains("memoryConversationId.orEmpty()"),
        )
        assertTrue(
            "用户中途补充没有接进证据账",
            executor.contains("runController.observeSteering") &&
                executor.contains("evidenceCollector.userCorrection"),
        )
    }

    /** 一次分析必须经过「提案 → 独立复核」两遍；复核不通过就不产生建议。 */
    @Test
    fun aSuggestionRequiresBothAProposalAndAnIndependentReview() {
        val loop = readSource("kotlin/io/github/mangi/eta/agent/evolution/EvolutionLoop.kt")
        val proposeAt = loop.indexOf("propose(evidence")
        val reviewAt = loop.indexOf("review(evidence")
        assertTrue("分析里没有提案轮", proposeAt >= 0)
        assertTrue("分析里没有复核轮", reviewAt > proposeAt)
        assertTrue(
            "复核没通过仍然入库",
            loop.contains("if (!review.accepted)"),
        )
        assertTrue(
            "模型自修复、一次性环境等归因没有被拦下",
            loop.contains("review.attribution != ATTRIBUTION_REUSABLE"),
        )
        assertTrue(
            "低置信度没有被拦下",
            loop.contains("review.confidence < minConfidence"),
        )
        assertTrue(
            "先记分析时刻再请求模型，失败也要吃冷却",
            loop.indexOf("analysisState.recordAnalysis") < proposeAt,
        )
        assertTrue(
            "没有在入库前查重与敏感内容",
            readSource("kotlin/io/github/mangi/eta/agent/evolution/EvolutionSuggestionStore.kt")
                .contains("EvolutionTextSafety.isSensitive"),
        )

        val policy = readSource("kotlin/io/github/mangi/eta/agent/evolution/EvolutionSuggestionPolicy.kt")
        assertTrue("失败运行又会被分析", policy.contains("run_not_completed"))
        assertTrue("被用户纠正的运行又会被分析", policy.contains("user_corrected"))
        assertTrue("没有多步流程闸门", policy.contains("not_a_multi_step_flow"))
        assertTrue("没有每日上限", policy.contains("daily_suggestion_limit"))

        val reflector = readSource("kotlin/io/github/mangi/eta/agent/evolution/EvolutionReflector.kt")
        assertTrue("复核提示词没有要求拒绝临时补救", reflector.contains("agent_self_recovery"))
        assertTrue("复核提示词没有要求证据覆盖每一步", reflector.contains("证据覆盖"))
        assertTrue("提案里编造的证据指针没有被拒收", reflector.contains("evidence_ref not in this run"))
    }

    @Test
    fun everyEvolutionGateIsWiredToItsOwnSwitchAndTool() {
        val screen = readSource("kotlin/io/github/mangi/eta/ui/screens/evolution/AgentEvolutionScreen.kt")
        assertTrue("建议页没有总开关", screen.contains("R.string.evolution_enabled_title"))
        assertTrue("建议页没有生成建议开关", screen.contains("R.string.evolution_suggestion_enabled_title"))
        assertEquals(
            "生成建议开关必须跟着总开关变灰",
            1,
            "enabled = !state.isLoading && state.enabled".toRegex().findAll(screen).count(),
        )
        assertTrue("建议页没有采纳入口", screen.contains("AgentEvolutionAction.Adopt"))
        assertTrue("建议页没有忽略入口", screen.contains("AgentEvolutionAction.Dismiss"))

        val store = readSource("kotlin/io/github/mangi/eta/ui/app/AgentEvolutionStore.kt")
        assertTrue(
            "开关没有真的写盘，界面上点了也只是一格灰",
            store.contains("Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED"),
        )
        assertTrue(
            "建议列表没有从盘上读",
            store.contains("EvolutionRuntime.createSuggestionStore(appContext).all()"),
        )

        val runtime = readSource("kotlin/io/github/mangi/eta/agent/evolution/EvolutionRuntime.kt")
        assertTrue(
            "总开关关掉后仍会请求模型",
            runtime.contains("if (!Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_ENABLED)) return@runCatching"),
        )
        assertTrue(
            "生成建议开关关掉后仍会请求模型",
            runtime.contains(
                "if (!Prefs.isEnabled(Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED)) return@runCatching",
            ),
        )

        val catalog = readSource("kotlin/io/github/mangi/eta/agent/model/AgentEvolutionToolCatalog.kt")
        assertTrue("工具说明还写着注入教训", !catalog.contains("injected into later runs"))
        assertTrue(
            "删除工具还宣称会删技能目录",
            !catalog.contains("removes its skill directory"),
        )
        val tools = readSource("kotlin/io/github/mangi/eta/agent/tool/EvolutionTools.kt")
        assertTrue("忽略工具没有落点", tools.contains("suggestionStore.dismiss(id)"))
        assertTrue("查询工具还按旧记录集分页", !tools.contains("TARGET_LESSONS"))
    }

    @Test
    fun adoptionOpensANewConversationAndConfirmsBeforeWriting() {
        val state = readSource("kotlin/io/github/mangi/eta/ui/state/AgentAppState.kt")
        val start = state.indexOf("fun startEvolutionSkillAdoption(")
        assertTrue("采纳没有新会话入口", start >= 0)
        val body = state.substring(start, (start + 2200).coerceAtMost(state.length))
        assertTrue("没有新建会话", body.contains("createConversation()"))
        assertTrue("没有切换到新会话", body.contains("selectedConversationId = id"))
        assertTrue("没有真的发出第一轮请求", body.contains("sendCurrentMessage(prompt"))
        assertTrue("没有让模型先读建议", body.contains("evolution_status"))
        assertTrue("没有让模型先向用户确认", body.contains("ask_user"))
        assertTrue("没有要求写完后回读核对", body.contains("重新读取技能内容"))
        assertTrue("确认前写入没有被禁止", body.contains("不要在确认之前写入任何文件"))
    }

    /** 两个开关都要能真正写进本地配置并读回；只在界面上画一格等于没有开关。 */
    @Test
    fun theSwitchesAreWritableAndReadBack() {
        Prefs.initLocal(RuntimeEnvironment.getApplication())
        val preferences = checkNotNull(Prefs.localAgentPreferences())
        listOf(
            Prefs.Keys.AGENT_EVOLUTION_ENABLED,
            Prefs.Keys.AGENT_EVOLUTION_SKILL_DRAFT_ENABLED,
        ).forEach { key ->
            assertTrue("$key 必须是本地 Agent 开关", key in Prefs.Keys.LOCAL_AGENT_KEYS)
            assertTrue("$key 默认应为开", Prefs.isEnabled(key))
            assertTrue("$key 写入要真的落盘", preferences.edit().putBoolean(key, false).commit())
            assertFalse("$key 关掉后必须读回为关", Prefs.isEnabled(key))
            preferences.edit().putBoolean(key, true).commit()
        }
    }

    private fun readSource(relative: String): String {
        var base: File? = File(System.getProperty("user.dir") ?: ".")
        while (true) {
            val current = base ?: break
            val mainRoot = File(current, "app/src/main")
            if (File(mainRoot, "kotlin/io/github/mangi/eta").isDirectory) {
                return File(mainRoot, relative).readText()
            }
            base = current.parentFile
        }
        error("找不到 app/src/main（工作目录 ${System.getProperty("user.dir")}）")
    }
}
