package io.github.mangi.eta.agent.terminal

import org.junit.Assert.assertEquals
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.packageInstallSegments
import io.github.mangi.eta.agent.terminal.linux.PackageProfileInstallStage
import io.github.mangi.eta.agent.terminal.linux.PACKAGE_INSTALL_TIMEOUT_SECONDS

/**
 * 装包窗口拆段的服务端计划：下载与离线解包各有自己的窗口和归因；
 * 助手脚本刷新失败时必须退回单段 install，否则老 rootfs 会整档装不上。
 */
class LinuxPackageInstallSegmentsTest {
    @Test
    fun refreshedHelperSplitsDownloadFromOfflineInstall() {
        val segments = packageInstallSegments(
            helperRefreshed = true,
            helperPath = "/usr/local/bin/eta-apt",
            packages = listOf("curl", "git"),
            profileTimeoutSeconds = 1800L,
        )

        assertEquals(listOf("download", "packages"), segments.map { it.step })
        assertEquals("/usr/local/bin/eta-apt download curl git", segments[0].command)
        assertEquals(1800L, segments[0].timeoutSeconds)
        assertEquals(PackageProfileInstallStage.DOWNLOADING, segments[0].stage)
        assertEquals("/usr/local/bin/eta-apt install-offline curl git", segments[1].command)
        assertEquals(PACKAGE_INSTALL_TIMEOUT_SECONDS, segments[1].timeoutSeconds)
        assertEquals(PackageProfileInstallStage.INSTALLING, segments[1].stage)
    }

    @Test
    fun offlineInstallWindowIsIndependentOfTheDownloadWindow() {
        val toolchain = packageInstallSegments(true, "/usr/local/bin/eta-apt", listOf("cmake"), 1800L)
        val node = packageInstallSegments(true, "/usr/local/bin/eta-apk", listOf("nodejs-current"), 600L)

        assertEquals(toolchain[1].timeoutSeconds, node[1].timeoutSeconds)
        assertEquals(1800L, toolchain[0].timeoutSeconds)
        assertEquals(600L, node[0].timeoutSeconds)
    }

    @Test
    fun staleHelperFallsBackToSingleInstallWithTheProfileWindow() {
        val segments = packageInstallSegments(
            helperRefreshed = false,
            helperPath = "/usr/local/bin/eta-apk",
            packages = listOf("bash"),
            profileTimeoutSeconds = 600L,
        )

        assertEquals(1, segments.size)
        val segment = segments.single()
        assertEquals("packages", segment.step)
        assertEquals("/usr/local/bin/eta-apk install bash", segment.command)
        assertEquals(600L, segment.timeoutSeconds)
        assertEquals(PackageProfileInstallStage.INSTALLING, segment.stage)
    }
}
