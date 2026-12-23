package io.github.mangi.eta.ui.screens.terminal

import io.github.mangi.eta.agent.terminal.LinuxDistribution
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PackageCatalogTest {

    @Test
    fun catalogNamesAreSafeAndUnique() {
        LinuxDistribution.entries.forEach { distribution ->
            val entries = PackageCatalog.entries(distribution)
            assertEquals("${distribution.wireName} 目录条数", 12, entries.size)
            assertEquals(
                "${distribution.wireName} 目录里有重名",
                entries.size,
                entries.map { it.name }.toSet().size,
            )
            assertTrue(
                "${distribution.wireName} 目录里有包名不符合命令行白名单",
                entries.all { it.name.matches(PackageCatalog.packageNamePattern) },
            )
        }
    }

    @Test
    fun debianInstallVerifiesEveryPackage() {
        val command = PackageCatalog.installCommand(LinuxDistribution.DEBIAN, listOf("git", "cmake"))
        assertTrue(command, "eta_pkgs=\"git cmake\"" in command)
        assertTrue(command, "eta-apt install \$eta_pkgs" in command)
        assertTrue(command, "dpkg-query -W" in command)
        assertTrue(command, "dpkg --verify \$eta_pkgs" in command)
        assertTrue(command, "exit ${PackageCatalog.VERIFY_FAILED_EXIT_CODE}" in command)
    }

    @Test
    fun alpineInstallVerifiesWithAudit() {
        val command = PackageCatalog.installCommand(LinuxDistribution.ALPINE, listOf("git"))
        assertTrue(command, "eta-apk download" in command)
        assertTrue(command, "apk verify" in command)
        assertTrue(command, "apk add --no-network /var/cache/apk/*.apk" in command)
        assertTrue(command, "exit ${PackageCatalog.VERIFY_FAILED_EXIT_CODE}" in command)
    }

    @Test
    fun probeAsksForEveryCatalogPackage() {
        LinuxDistribution.entries.forEach { distribution ->
            val names = PackageCatalog.entries(distribution).map { it.name }
            val command = PackageCatalog.probeCommand(distribution, names)
            names.forEach { assertTrue("$distribution 探测缺 $it", it in command) }
        }
    }

    @Test
    fun invalidNamesNeverReachTheCommand() {
        listOf("git; rm -rf /", "git\nrm -rf /", "-o", "git cmake").forEach { name ->
            try {
                PackageCatalog.installCommand(LinuxDistribution.DEBIAN, listOf(name))
                fail("非法包名进了命令行：$name")
            } catch (_: IllegalArgumentException) {
                // 预期：白名单之外直接拒绝。
            }
        }
        try {
            PackageCatalog.installCommand(
                LinuxDistribution.ALPINE,
                (1..PackageCatalog.MAX_PACKAGES + 1).map { "pkg$it" },
            )
            fail("超过上限的清单进了命令行")
        } catch (_: IllegalArgumentException) {
            // 预期：数量上限在拼命令前拦下。
        }
    }

    @Test
    fun parsesDebianProbeOutput() {
        val states = PackageCatalog.parseProbe(
            LinuxDistribution.DEBIAN,
            "git|1:2.47.3-0+deb13u1|1:2.47.3-0+deb13u1\ncmake||3.31.6-2\nbroken||\n",
        )
        assertEquals("1:2.47.3-0+deb13u1", states.getValue("git").installedVersion)
        assertEquals("1:2.47.3-0+deb13u1", states.getValue("git").candidateVersion)
        assertNull(states.getValue("cmake").installedVersion)
        assertEquals("3.31.6-2", states.getValue("cmake").candidateVersion)
        assertNull(states.getValue("broken").candidateVersion)
        assertFalse(states.containsKey(""))
    }

    @Test
    fun parsesAlpineProbeOutput() {
        val states = PackageCatalog.parseProbe(
            LinuxDistribution.ALPINE,
            "git|git-2.47.3-r0\ncmake|\n",
        )
        assertEquals("2.47.3-r0", states.getValue("git").installedVersion)
        assertNull(states.getValue("cmake").installedVersion)
        assertNull(states.getValue("git").candidateVersion)
    }
}
