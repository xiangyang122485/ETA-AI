package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertTrue
import org.junit.Test

/** 解包走 guest 原生 tar；权限位要恢复（可执行位不能丢），owner 不必逐文件 chown。 */
class RuntimeGuestExtractScriptTest {
    @Test
    fun rustComponentsStripTwoAndKeepPermissions() {
        val script = guestTarExtractScript(
            "/tmp/eta-runtime-rustc-1.99.1-aarch64-unknown-linux-gnu.tar.xz",
            "/opt/eta/runtimes/rust/.1.99.1.installing",
            2,
        )

        assertTrue(script, script.contains("tar --no-same-owner -xf '/tmp/eta-runtime-rustc-1.99.1-aarch64-unknown-linux-gnu.tar.xz'"))
        assertTrue(script, script.contains("-C '/opt/eta/runtimes/rust/.1.99.1.installing'"))
        assertTrue(script, script.contains("--strip-components=2"))
        assertTrue(script, !script.contains("--no-same-permissions"))
        assertTrue(script, script.startsWith("set -e\n"))
    }
}
