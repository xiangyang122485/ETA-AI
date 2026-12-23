package io.github.mangi.eta.agent.askuser

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 提问能力由目录、执行分支、等待点、卡片、通知与文案共同成立；漏任何一处都只是「安静地不能用」。
 */
class AgentAskUserWiringTest {

    @Test
    fun theExecutorBlocksOnTheAskUserToolAndClearsItWithTheRun() {
        val executor = source("kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeRunExecutor.kt")
        assertTrue("执行器没有接住 ask_user", executor.contains("AgentAskUserCenter.ask("))
        assertTrue(
            "运行结束没有摘掉残留的提问卡",
            executor.contains("AgentAskUserCenter.clearRun(request.runId)"),
        )
    }

    @Test
    fun theQuestionCardAndNotificationAreMountedAtAppLevel() {
        val root = source("kotlin/io/github/mangi/eta/ui/app/AgentAppRoot.kt")
        assertTrue("根节点没有挂提问卡", root.contains("AgentAskUserDialog()"))

        val app = source("kotlin/io/github/mangi/eta/EtaApp.kt")
        assertTrue("启动时没有建立提问通知渠道", app.contains("AgentAskUserNotification.ensureChannel(this)"))
        assertTrue(
            "提问队列变化没有同步通知",
            app.contains("AgentAskUserCenter.pending.collect") &&
                app.contains("AgentAskUserNotification.publish(this@EtaApp, it.firstOrNull(), it.size)"),
        )
    }

    @Test
    fun theCardPagesThroughQuestionsAndSendsOneCombinedAnswer() {
        val dialog = source("kotlin/io/github/mangi/eta/ui/components/AgentAskUserDialog.kt")
        assertTrue("没有多题翻页的页码", dialog.contains("agent_ask_user_page"))
        assertTrue("没有「继续」", dialog.contains("agent_ask_user_next"))
        assertTrue("没有逐题收集答案", dialog.contains("AgentAskUserResponse(index"))
        assertTrue("关闭卡片必须走 dismiss", dialog.contains("AgentAskUserCenter.dismiss(request.id)"))
        assertTrue("自由输入不能丢", dialog.contains("agent_ask_user_other"))
        assertTrue(
            "没答完最后一题时按钮必须叫「跳过」",
            dialog.contains("R.string.agent_ask_user_skip"),
        )
        assertTrue(
            "最后一题答完必须变成「发送」",
            dialog.contains("R.string.agent_ask_user_submit"),
        )
    }

    @Test
    fun everyLocaleNamesTheQuestionAndItsNotification() {
        listOf(
            "values/strings.xml",
            "values-b+zh+Hans/strings.xml",
            "values-b+zh+Hant/strings.xml",
        ).forEach { locale ->
            val strings = res(locale)
            listOf(
                "agent_ask_user_title",
                "agent_ask_user_hint_single",
                "agent_ask_user_hint_multi",
                "agent_ask_user_other",
                "agent_ask_user_submit",
                "agent_ask_user_next",
                "agent_ask_user_skip",
                "agent_ask_user_close",
                "agent_ask_user_page",
                "agent_ask_user_channel",
                "agent_ask_user_channel_description",
                "agent_ask_user_notification_title",
                "agent_ask_user_notification_title_multi",
                "agent_ask_user_pending_more",
                "agent_ask_user_chip",
            ).forEach { name ->
                assertTrue("$locale 缺 $name", strings.contains("name=\"$name\""))
            }
        }
    }

    private fun source(relative: String): String = File(mainRoot(), relative).readText()

    private fun res(relative: String): String = File(mainRoot(), "res/$relative").readText()

    private fun mainRoot(): File {
        var base: File? = File(System.getProperty("user.dir") ?: ".")
        while (true) {
            val current = base ?: break
            val mainRoot = File(current, "app/src/main")
            if (File(mainRoot, "kotlin/io/github/mangi/eta").isDirectory) return mainRoot
            base = current.parentFile
        }
        error("找不到 app/src/main（工作目录 ${System.getProperty("user.dir")}）")
    }
}
