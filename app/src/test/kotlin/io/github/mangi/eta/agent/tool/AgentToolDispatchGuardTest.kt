package io.github.mangi.eta.agent.tool

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 注册表是模型目录的发布边界：写进 `AgentToolRequirements` 的名字就会摆给模型。
 * 但**摆给模型 ≠ 执行侧认识它**——分发是一串 `when(name)`，名字在执行侧一个字都没出现过时
 * 不报错、不编译失败，只在模型真去调的那一刻回 `UNKNOWN_TOOL`。这条守卫把那一步提前到编译期之后、装机之前。
 *
 * 为什么按"源码里有没有这条名字"判，而不是跑一遍执行器：`AgentLocalTools` 要 Context、无障碍、adb 通道，
 * 真跑一次会在他手机上落地副作用（launch_app、set_alarm 这类）。
 *
 * **这条守卫证明什么、不证明什么**（我拿变异试过才知道边界在哪）：它证明"执行侧确实知道这个名字"，
 * 抓的是"注册进目录但执行侧一个字都没写"这一类——新工具最容易半接线。它**不**证明"某条 when 分支真的路由到它"：
 * 像 `search_contacts` 这类是查表式路由（`NativePersonalQueries` 里 `"search_contacts" to …`），
 * 在扫描器眼里和任何一条普通字面量没有区别。把分支名写歪（`"network_info" ->` 改成别的）它仍然会绿——
 * 那种错归各条工具自己的单测与真机验收管，别拿这条守卫当它们已经过了。
 *
 * 判红以后先看扫描面：`handlerSources()` 的排除清单要是失效了，`agent/model/` 里的目录定义会把所有名字都
 * "认领"走，这条守卫就变成永远绿的空转。所以先有两条自检，再谈结果。
 */
class AgentToolDispatchGuardTest {
    @Test
    fun retiredReflectiveProbeHasNoProductionBridgeOrReleasePath() {
        val mainRoot = kotlinSourceRoot()
        val mainSources = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val mainText = mainSources.joinToString("\n") { it.readText() }
        assertFalse("production sources must not retain the Rhino bridge or reflective probe", "io.github.rhinobridge" in mainText)
        assertFalse("production sources must not load the removed bridge by class name", "io.github.rhinobridge.RhinoBridge" in mainText)

        var repoRoot: File? = mainRoot
        while (repoRoot != null && !File(repoRoot, "settings.gradle.kts").isFile) {
            repoRoot = repoRoot.parentFile
        }
        val root = checkNotNull(repoRoot) { "找不到仓库根目录" }
        val appBuild = File(root, "app/build.gradle.kts").readText()
        assertFalse("no production or debug app variant may pull in the retired bridge", ":rhino-bridge" in appBuild)
    }

    @Test
    fun everyRegisteredToolReachesAnExecutor() {
        val sources = handlerSources()
        val names = AgentToolRequirements.toolNames
        assertTrue("注册表是空的（${names.size} 条）——工作目录或类加载出问题了，这条守卫在空转", names.size > 80)
        assertTrue(
            "执行侧只扫到 ${sources.size} 个文件，源码路径八成变了；这时「没有孤儿」是假绿",
            sources.size > 300,
        )
        val blob = sources.joinToString("\n") { it.readText() }
        val orphans = names.filter { "\"$it\"" !in blob }.sorted()
        assertTrue(
            "这些工具已发布给模型，但执行侧一个字都没写过它（模型调用只会吃 UNKNOWN_TOOL）：$orphans",
            orphans.isEmpty(),
        )
    }

    @Test
    fun scanSurfaceExcludesThePublishingSide() {
        val paths = handlerSources().map { it.absolutePath.replace('\\', '/') }
        // 目录/能力合同/归属表/审批策略/追迹格式化本身就是按名字列表写的，把它们算进扫描面等于自证清白。
        assertTrue(
            "扫描面里混进了发布侧文件（这条守卫会因为目录定义而永远绿）：" +
                paths.filter { "/model/" in it || "/ui/" in it }.take(5),
            paths.none { "/model/" in it || "/ui/" in it },
        )
        assertTrue("扫描面里没有 AgentLocalTools.kt，源码根找错了", paths.any { it.endsWith("agent/tool/AgentLocalTools.kt") })
        assertTrue("扫描面里没有 RuntimeRunExecutor，角色记忆那两条工具会被误判成孤儿",
            paths.any { it.endsWith("agent/runtime/AgentRuntimeRunExecutor.kt") })
    }

    private fun handlerSources(): List<File> {
        val publishingSide = listOf(
            "AgentToolRequirements", "ToolAccessMap", "AgentToolCapabilities",
            "AgentApprovalPolicy", "AgentSensitiveToolPolicy", "AgentTraceFormatter", "AgentOverlayText",
            "/model/", "/ui/",
        )
        return kotlinSourceRoot().walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                val path = file.absolutePath.replace('\\', '/')
                publishingSide.none { token -> token in path }
            }
            .toList()
    }

    private fun kotlinSourceRoot(): File {
        var base: File? = File(System.getProperty("user.dir"))
        while (base != null) {
            val candidate = File(base, "src/main/kotlin")
            if (File(candidate, "io/github/mangi/eta/agent/tool/AgentLocalTools.kt").isFile) return candidate
            val nested = File(base, "app/src/main/kotlin")
            if (File(nested, "io/github/mangi/eta/agent/tool/AgentLocalTools.kt").isFile) return nested
            base = base.parentFile
        }
        error("找不到 app/src/main/kotlin（工作目录 ${System.getProperty("user.dir")}）")
    }
}
