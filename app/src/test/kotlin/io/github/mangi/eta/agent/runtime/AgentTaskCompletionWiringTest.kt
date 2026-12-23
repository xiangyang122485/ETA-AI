package io.github.mangi.eta.agent.runtime

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/** 完成通知要真正挂在运行收尾处，且三语都叫得出名字。 */
class AgentTaskCompletionWiringTest {

    @Test
    fun theRuntimePostsTheNotificationWhenItPersistsTheTerminalResult() {
        val service = source("kotlin/io/github/mangi/eta/agent/runtime/AgentRuntimeService.kt")
        assertTrue(
            "运行收尾没有判断该不该通知",
            service.contains("AgentTaskCompletionNotification.shouldNotify(request, MainActivity.isInForeground)"),
        )
        assertTrue(
            "拿不到用户看不看得见 App 就分不清要不要弹",
            service.contains("AgentTaskCompletionNotification.show(this, request, result)"),
        )
    }

    @Test
    fun theAppCreatesTheChannelOnStartup() {
        val app = source("kotlin/io/github/mangi/eta/EtaApp.kt")
        assertTrue(app.contains("AgentTaskCompletionNotification.ensureChannel(this)"))
    }

    @Test
    fun everyLocaleNamesTaskCompletion() {
        listOf(
            "values/strings.xml",
            "values-b+zh+Hans/strings.xml",
            "values-b+zh+Hant/strings.xml",
        ).forEach { locale ->
            val strings = res(locale)
            listOf(
                "agent_task_done_channel",
                "agent_task_done_channel_description",
                "agent_task_done_title",
                "agent_task_failed_title",
                "agent_task_done_body",
                "agent_task_failed_body",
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
