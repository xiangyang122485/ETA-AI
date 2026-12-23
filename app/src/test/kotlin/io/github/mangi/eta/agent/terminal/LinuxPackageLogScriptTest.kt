package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.DebianEnvironmentInstaller
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentInstaller

/**
 * 回到 guest 里真跑的是这两份脚本，读取器和界面只认它们的输出。
 *
 * 脚本里少一列、陷阱挂早或挂晚，单测里的解析器仍然全绿——那份日志只会悄悄缺一段历史。
 * 这里按「写下来的字面」核对，让三处（脚本、解析器、模型说明）保持同一份事实。
 */
class LinuxPackageLogScriptTest {
    @Test
    fun bothHelpersWriteToThePathTheReaderOpens() {
        scripts().forEach { (name, script) ->
            assertTrue("$name 没有写 ${LinuxPackageInstallLog.GUEST_PATH}", LinuxPackageInstallLog.GUEST_PATH in script)
            assertTrue(
                "$name 的日志路径与读取器不一致",
                "eta_log_file=${LinuxPackageInstallLog.GUEST_PATH}" in script,
            )
        }
    }

    @Test
    fun theRecordIsNineTabSeparatedColumns() {
        val printf = "printf '%s\\t%s\\t%s\\t%s\\t%s\\t%s\\t%s\\t%s\\t%s\\n'"
        scripts().forEach { (name, script) ->
            assertTrue("$name 的列数或分隔符变了，解析器会读不到", printf in script)
            assertTrue("$name 没有追加到日志文件", ">> \"\$eta_log_file\"" in script)
        }
    }

    @Test
    fun resolvedVersionsComeFromThePackageDatabaseNotFromTheRequest() {
        val debian = DebianEnvironmentInstaller.aptMirrorScript()
        assertTrue(
            "Debian 没有从 dpkg 读已装版本",
            "dpkg-query -W -f='\${Package}=\${Version}'" in debian,
        )
        assertTrue("Debian 没有累计 Installed-Size", "Installed-Size" in debian)

        val alpine = AlpineEnvironmentInstaller.apkMirrorScript()
        assertTrue("Alpine 没有从 apk 读已装版本", "apk info -e" in alpine)
        assertTrue("Alpine 没有从 apk 读版本串", "apk info -v" in alpine)
    }

    @Test
    fun theRecordNamesTheActionThePackagesAndTheMirrorThatServed() {
        val debian = DebianEnvironmentInstaller.aptMirrorScript()
        assertTrue("eta-apt 没记动作", "eta_log_action=\$eta_action" in debian)
        assertTrue("eta-apt 没记请求的包", "eta_log_packages=\"\$*\"" in debian)
        assertTrue("eta-apt 没记实际生效的镜像", "eta_log_source=\$eta_apt_mirror" in debian)

        val alpine = AlpineEnvironmentInstaller.apkMirrorScript()
        assertTrue("eta-apk 没记动作", "eta_log_action=\"\$eta_action\"" in alpine)
        assertTrue("eta-apk 没记请求的包", "eta_log_packages=\"\$*\"" in alpine)
        assertTrue("eta-apk 没记实际生效的镜像", "eta_log_source=\"\$eta_apk_mirror\"" in alpine)
    }

    @Test
    fun anIndexUpdateIsRecordedWithoutPretendingToInstallPackages() {
        scripts().forEach { (name, script) ->
            assertTrue(
                "$name 该在 update 时留空包名列表",
                "if [ \"\$eta_action\" != update ]; then eta_log_packages=\"\$*\"; fi" in script,
            )
        }
    }

    @Test
    fun loggingNeverChangesTheRealExitCode() {
        scripts().forEach { (name, script) ->
            assertTrue("$name 的陷阱没有把真实退出码传进去", """trap 'eta_log_write "$?"' EXIT""" in script)
            assertTrue("$name 的记录函数没有兜住失败", "return 0" in script)
            assertTrue(
                "$name 写日志失败会影响调用方",
                ">> \"\$eta_log_file\" 2>/dev/null || true" in script,
            )
            assertTrue(
                "$name 在参数校验前就挂了陷阱，会把用法报错也记成一次装包",
                script.indexOf("""trap 'eta_log_write "$?"' EXIT""") >
                    script.indexOf("""[ "$#" -gt 0 ] || exit 64"""),
            )
        }
    }

    private fun scripts(): List<Pair<String, String>> = listOf(
        "eta-apt" to DebianEnvironmentInstaller.aptMirrorScript(),
        "eta-apk" to AlpineEnvironmentInstaller.apkMirrorScript(),
    )
}
