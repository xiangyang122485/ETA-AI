package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.agent.adb.AdbSession
import io.github.mangi.eta.agent.model.catalog.AgentToolCatalog
import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `terminal` 的 `timeout_ms`：说明里的两个数字必须等于各层实现真正执行的预算。
 *
 * 属于「参数收下却不生效」那一族：工具层按说明夹到 180 秒，adb 执行器与 `AdbSession` 各自再压一次，
 * 模型填 180000 实得 120000，回执里既没有实际生效的秒数也没有削减说明。修法是把 adb 侧上限收成
 * 单一来源（[AdbSession.MAX_TIMEOUT_MS]），本守卫把说明与各层数值钉成等式。
 *
 * 数字只从目录运行时发出的那份说明里取，测试内不复制文案：改说明、改常量、某层重新自带数字，
 * 都会红在对应那条等式上。
 */
class TerminalTimeoutPromiseGuardTest {
    @Test
    fun theTimeoutCeilingTheCatalogPromisesIsTheCeilingEveryLayerApplies() {
        val description = terminalParameter("timeout_ms").optString("description")
        val promisedMax = checkNotNull(MAX_CLAIM.find(description)?.groupValues?.get(1)?.toNumber()) {
            "`timeout_ms` 的说明里没有「最多 <毫秒数>」：$description"
        }
        val promisedDefault = checkNotNull(DEFAULT_CLAIM.find(description)?.groupValues?.get(1)?.toNumber()) {
            "`timeout_ms` 的说明里没有「默认 <毫秒数>」：$description"
        }

        val controller = source(CONTROLLER_FILE)
        // 工具层：terminal action=exec 夹住所填超时的秒数上限。
        val controllerSeconds = checkNotNull(MAX_SECONDS.find(controller)?.groupValues?.get(1)?.toNumber()) {
            "$CONTROLLER_FILE 里读不到 MAX_TIMEOUT_SECONDS；常量改名要同步这条守卫"
        }
        assertEquals(
            "terminal 的说明承诺最多 $promisedMax 毫秒，工具层只放行 $controllerSeconds 秒",
            promisedMax,
            controllerSeconds * 1_000,
        )
        // 模型不填时真正生效的默认值，取自 args.optInt("timeout_ms", …)。
        val callDefault = checkNotNull(DEFAULT_ARG.find(controller)?.groupValues?.get(1)?.toNumber()) {
            "$CONTROLLER_FILE 里读不到 optInt(\"timeout_ms\", <默认值>)；取值写法变了要同步这条守卫"
        }
        assertEquals("`timeout_ms` 说明里的默认值与实现取值不一致", promisedDefault, callDefault)

        // adb 层：同一条链路上唯一的时间上限。
        assertEquals(
            "adb 链路的超时上限（AdbSession.MAX_TIMEOUT_MS=${AdbSession.MAX_TIMEOUT_MS}）低于说明承诺值，" +
                "模型按说明填写的更大值会被静默削减",
            promisedMax,
            AdbSession.MAX_TIMEOUT_MS,
        )
        // 执行器不得再声明第二个上限常量：上一版正是这一处把 180000 压成 120000。
        val ownCeiling = CEILING_DECLARATION.find(source(EXECUTOR_FILE))
        assertTrue(
            "$EXECUTOR_FILE 里声明了自己的超时上限常量（${ownCeiling?.value}）；" +
                "adb 侧上限只能有 AdbSession.MAX_TIMEOUT_MS 一个来源",
            ownCeiling == null,
        )
    }

    private fun terminalParameter(name: String): JSONObject {
        val tools = AgentToolCatalog.build(
            terminalTools = true,
            browserTools = true,
            deviceDirectTools = true,
            deviceSensitiveReadTools = true,
            deviceSensitiveActionTools = true,
            skillGitHubDiscovery = true,
            skillGitHubInstall = true,
            memoryTools = true,
            capabilities = AgentToolCapabilities(adbAvailable = true),
        )
        val function = (0 until tools.length())
            .mapNotNull { tools.optJSONObject(it)?.optJSONObject("function") }
            .firstOrNull { it.optString("name") == "terminal" }
        assertTrue("目录里没有 terminal 工具，这条守卫等于没跑", function != null)
        val parameter = checkNotNull(function)
            .optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.optJSONObject(name)
        assertTrue("terminal 的 schema 里没有参数 $name", parameter != null)
        return checkNotNull(parameter)
    }

    private fun source(fileName: String): String {
        val file = File(sourceRoot, fileName)
        assertTrue("找不到 $fileName，这条守卫等于没跑", file.isFile)
        return file.readText()
    }

    /** 从测试工作目录逐级向上定位 `app/src/main/kotlin/…/agent/terminal`。 */
    private val sourceRoot: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, TERMINAL_PACKAGE_PATH).isDirectory) {
            dir = dir.parentFile
        }
        val root = dir?.let { File(it, TERMINAL_PACKAGE_PATH) }
        assertTrue("找不到 $TERMINAL_PACKAGE_PATH，这条守卫等于没跑", root != null && root.isDirectory)
        root!!
    }

    /** 数字允许写成 `180_000` 这种带分隔符的形式。 */
    private fun String.toNumber(): Long? = replace("_", "").toLongOrNull()

    private companion object {
        const val TERMINAL_PACKAGE_PATH = "app/src/main/kotlin/io/github/mangi/eta/agent/terminal"
        const val CONTROLLER_FILE = "RootShellTerminalController.kt"
        const val EXECUTOR_FILE = "CommandExecutor.kt"

        val MAX_CLAIM = Regex("(?i)max(?:imum)?\\s*([\\d_]+)")

        val DEFAULT_CLAIM = Regex("(?i)default(?:s)?\\s*(?:to\\s*)?([\\d_]+)")

        val MAX_SECONDS = Regex("const val MAX_TIMEOUT_SECONDS = ([\\d_]+)")

        val DEFAULT_ARG = Regex("optInt\\(\\s*\"timeout_ms\"\\s*,\\s*([\\d_]+)\\s*\\)")

        /** 执行器里自己声明的超时上限常量（引用 `AdbSession.MAX_TIMEOUT_MS` 不算）。 */
        val CEILING_DECLARATION = Regex("\\b(?:const val|val)\\s+MAX_TIMEOUT_\\w+")
    }
}
