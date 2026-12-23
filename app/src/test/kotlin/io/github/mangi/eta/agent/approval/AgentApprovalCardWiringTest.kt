package io.github.mangi.eta.agent.approval

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 审批卡上「这是哪个工具」由弹窗点名，参数摘要由 [AgentApprovalPreview] 兜底。
 * 任何一处断链，用户看到的都只是一句类别说法，认不出模型到底要动什么。
 */
class AgentApprovalCardWiringTest {

    @Test
    fun theDialogNamesTheToolAboveItsArguments() {
        val dialog = source("kotlin/io/github/mangi/eta/ui/components/AgentApprovalRequestsDialog.kt")
        assertTrue("弹窗没有取工具显示名", dialog.contains("toolDisplayName(request.toolName)"))
        assertTrue("弹窗没有「工具：」这一行", dialog.contains("R.string.agent_approval_tool_label"))
        // COUI 界面已隔离在 legacy（待恢复），当前编译进包的只有 Miuix 一套审批界面。
        assertTrue(
            "审批界面要显示工具名",
            Regex("""AgentApprovalToolLabel\(request\)""").findAll(dialog).count() == 1,
        )
    }

    @Test
    fun everyLocaleHasTheToolLabel() {
        listOf(
            "values/strings.xml",
            "values-b+zh+Hans/strings.xml",
            "values-b+zh+Hant/strings.xml",
        ).forEach { locale ->
            assertTrue(
                "$locale 缺 agent_approval_tool_label",
                res(locale).contains("name=\"agent_approval_tool_label\""),
            )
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
