package io.github.mangi.eta.agent.tool

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AgentLocalTools` 每一轮新建（`AgentRuntimeRunExecutor` 里 `val executor = AgentLocalTools(...)`），
 * 通知历史库挂在它的下游：`search_notification_history` 走 `AgentPersonalContextTools`，
 * `search_personal_orders` 走 `AgentStructuredDeviceTools`，两处各自 lazy 打开
 * `eta_notification_history.db`。`SQLiteOpenHelper` 不是单例用、又没人关它，一轮结束就留下
 * 一条没有主人的连接——平台回收它时打的正是"A SQLiteConnection object for database … was leaked"。
 *
 * 这条守卫按源码形状判"关闭链有没有断"：它证明每一层 `close()` 都写到了下一层，
 * **不**证明运行时真释放（Robolectric 读不到 `SQLiteDatabase` 的关闭态），也不覆盖链外的其它资源。
 * 因此它只在"某一层漏写"时红，别把它当成整条工具链的泄漏验收。
 */
class NotificationDatabaseReleaseGuardTest {
    @Test
    fun everyLayerOfTheChainClosesTheNextOne() {
        assertCalls(closeBody("agent/tool/AgentLocalTools.kt"), "structuredDeviceTools.close()")
        val structured = closeBody("agent/tool/device/AgentStructuredDeviceTools.kt")
        assertCalls(structured, "personalContextTools.close()")
        assertClosesStore("agent/tool/device/AgentStructuredDeviceTools.kt", structured)
        assertClosesStore("agent/tool/personal/AgentPersonalContextTools.kt", closeBody("agent/tool/personal/AgentPersonalContextTools.kt"))
        assertCalls(closeBody("data/repository/NotificationHistoryRepository.kt"), "database.close()")
    }

    @Test
    fun closingDoesNotOpenAnUnusedDatabase() {
        listOf(
            "agent/tool/device/AgentStructuredDeviceTools.kt",
            "agent/tool/personal/AgentPersonalContextTools.kt",
        ).forEach { relativePath ->
            // close() 直接摸 lazy 属性会把它算出来：一轮没读过通知历史也要先开库再关库。
            assertTrue(
                "$relativePath 的 close() 没先问这份库有没有被创建过：${closeBody(relativePath)}",
                closeBody(relativePath).contains("isInitialized"),
            )
        }
    }

    private fun assertClosesStore(relativePath: String, body: String) {
        assertTrue(
            "$relativePath 的 close() 没有关通知历史库：$body",
            body.contains("notificationHistory") && body.contains(".close()"),
        )
    }

    private fun assertCalls(body: String, expected: String) {
        assertTrue("close() 里没有 $expected\n实际：$body", body.contains(expected))
    }

    private fun closeBody(relativePath: String): String {
        val text = File(File(sourceRoot(), PACKAGE), relativePath).readText()
        val declaration = Regex("""fun close\(\)""").find(text)
            ?: error("$relativePath 里没有 close()，关闭链在这一层断掉了")
        val brace = text.indexOf('{', declaration.range.first)
        require(brace > 0) { "$relativePath 的 close() 形状不认识（找不到函数体起始大括号）" }
        var depth = 0
        var end = -1
        for (index in brace until text.length) {
            when (text[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        end = index
                        break
                    }
                }
            }
        }
        require(end > brace) { "$relativePath 的 close() 大括号没配平，扫描器在这里失效了" }
        return text.substring(brace, end + 1)
    }

    private fun sourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "$PACKAGE/agent/tool/AgentLocalTools.kt").isFile) return nested
            val flat = File(base, "src/main/kotlin")
            if (File(flat, "$PACKAGE/agent/tool/AgentLocalTools.kt").isFile) return flat
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }

    private companion object {
        const val PACKAGE = "io/github/mangi/eta"
    }
}
