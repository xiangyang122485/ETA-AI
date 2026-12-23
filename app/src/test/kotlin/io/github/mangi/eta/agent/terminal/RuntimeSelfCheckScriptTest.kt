package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertTrue
import org.junit.Test

/** 暂存自检必须指向 `<staging>/bin`；少这一层时 shell 只会回 not found，真机上白查了一轮。 */
class RuntimeSelfCheckScriptTest {
    @Test
    fun stagingCheckUsesTheBinDirectory() {
        val script = runtimeSelfCheckScript(
            "/opt/eta/runtimes/python/.3.14.10.installing/bin",
            listOf("python3", "--version"),
            "3.14.10",
        )

        assertTrue(script, script.contains("/opt/eta/runtimes/python/.3.14.10.installing/bin/python3"))
        assertTrue(script, !script.contains(".installing/python3"))
        assertTrue(script, script.contains("grep -F -q"))
        assertTrue(script, script.contains("3.14.10"))
    }

    @Test
    fun rustSelfCheckQuotesMultiArgCommands() {
        val script = runtimeSelfCheckScript("/usr/local/bin", listOf("go", "version"), "go1.27.3")

        assertTrue(script, script.contains("'/usr/local/bin/go' 'version'"))
    }
}
