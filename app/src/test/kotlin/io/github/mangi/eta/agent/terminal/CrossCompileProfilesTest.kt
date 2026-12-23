package io.github.mangi.eta.agent.terminal

import io.github.mangi.eta.testing.assumePosixShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.LinuxPackageProfiles
import io.github.mangi.eta.agent.terminal.linux.DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS
import io.github.mangi.eta.agent.terminal.linux.AlpineEnvironmentPaths

/**
 * 交叉编译档的两条硬约束：
 * 一是发行版限制——mingw 与 x86_64 交叉 gcc 只有 Debian 侧的 arm64 包，Alpine 上必须拒绝而不是装一个空档；
 * 二是就绪判据——产物在本机 arm64 跑不起来，所以「就绪」钉的是真编出来并用 file 核对产物格式，
 * 少掉格式核对这一步，脚本会一路走完、标记照写，设置页与 profiles= 就报一个没验证过的能力。
 */
class CrossCompileProfilesTest {
    private val windows = LinuxPackageProfiles.WINDOWS_CROSS
    private val linuxX86 = LinuxPackageProfiles.LINUX_X86_CROSS

    @Test
    fun crossProfilesAreDebianOnly() {
        listOf(windows, linuxX86).forEach { profile ->
            assertTrue("${profile.id} 应在 Debian 支持", profile.supports(LinuxDistribution.DEBIAN))
            assertFalse("${profile.id} 不应在 Alpine 支持", profile.supports(LinuxDistribution.ALPINE))
            assertEquals(setOf(LinuxDistribution.DEBIAN), profile.specs.keys)
            assertEquals(profile.specs.keys, profile.supportedDistributions)
        }
        // 反向对照：双发行版档的默认 supportedDistributions 仍含两侧，限制机制没有误伤旧档。
        assertTrue(LinuxPackageProfiles.TOOLCHAIN.supports(LinuxDistribution.ALPINE))
        assertTrue(LinuxPackageProfiles.TOOLCHAIN.supports(LinuxDistribution.DEBIAN))
    }

    @Test
    fun windowsSelfCheckCompilesAndVerifiesPeFormat() {
        val script = requireNotNull(windows.spec(LinuxDistribution.DEBIAN).setupScript)
        assertTrue("缺少 mingw C 编译器调用", script.contains("x86_64-w64-mingw32-gcc "))
        assertTrue("缺少 mingw C++ 编译器调用", script.contains("x86_64-w64-mingw32-g++ "))
        assertTrue("C 产物少了 file 与 PE32+ 核对", script.contains("file \"\$eta_wc/hello.exe\" | grep -F 'PE32+'"))
        assertTrue("C 产物未核对 x86-64", script.contains("file \"\$eta_wc/hello.exe\" | grep -F 'x86-64'"))
        assertTrue("C++ 产物少了 file 与 PE32+ 核对", script.contains("file \"\$eta_wc/hello-cpp.exe\" | grep -F 'PE32+'"))
    }

    @Test
    fun linuxX86SelfCheckCompilesAndVerifiesElfFormat() {
        val script = requireNotNull(linuxX86.spec(LinuxDistribution.DEBIAN).setupScript)
        assertTrue("缺少 x86_64 交叉 C 编译器调用", script.contains("x86_64-linux-gnu-gcc "))
        assertTrue("缺少 x86_64 交叉 C++ 编译器调用", script.contains("x86_64-linux-gnu-g++ "))
        assertTrue("C 产物少了 file 与 ELF 64-bit 核对", script.contains("file \"\$eta_lc/hello\" | grep -F 'ELF 64-bit'"))
        assertTrue("C 产物未核对 x86-64", script.contains("file \"\$eta_lc/hello\" | grep -F 'x86-64'"))
        assertTrue("C++ 产物少了 file 与 ELF 64-bit 核对", script.contains("file \"\$eta_lc/hello-cpp\" | grep -F 'ELF 64-bit'"))
    }

    @Test
    fun crossProfilesPinCompilerPackagesAndMarkers() {
        val windowsPackages = windows.spec(LinuxDistribution.DEBIAN).packages
        assertTrue(windowsPackages.containsAll(listOf("gcc-mingw-w64-x86-64", "g++-mingw-w64-x86-64")))
        val linuxPackages = linuxX86.spec(LinuxDistribution.DEBIAN).packages
        assertTrue(linuxPackages.containsAll(listOf("gcc-x86-64-linux-gnu", "g++-x86-64-linux-gnu")))
        listOf(windows, linuxX86).forEach { profile ->
            assertTrue(profile.markerName.startsWith(".eta-"))
            assertTrue(profile.revision >= 1)
            assertTrue(
                "${profile.id} 交叉编译闭包数百 MB，撑不住默认 600 秒窗口",
                profile.timeoutSeconds > DEFAULT_PACKAGE_PROFILE_TIMEOUT_SECONDS,
            )
        }
        assertEquals(AlpineEnvironmentPaths.WINDOWS_CROSS_MARKER, windows.markerName)
        assertEquals(AlpineEnvironmentPaths.LINUX_X86_CROSS_MARKER, linuxX86.markerName)
    }

    @Test
    fun toolTargetsMapToTheCrossProfiles() {
        assertEquals(LinuxPackageProfiles.WINDOWS_CROSS, LinuxEnvironmentTarget.WINDOWS_CROSS.profile)
        assertEquals("windows_cross", LinuxEnvironmentTarget.WINDOWS_CROSS.wireName)
        assertTrue(LinuxEnvironmentTarget.WINDOWS_CROSS.publiclyInstallable)
        assertEquals(LinuxPackageProfiles.LINUX_X86_CROSS, LinuxEnvironmentTarget.LINUX_X86_CROSS.profile)
        assertEquals("linux_x86_cross", LinuxEnvironmentTarget.LINUX_X86_CROSS.wireName)
        assertTrue(LinuxEnvironmentTarget.LINUX_X86_CROSS.publiclyInstallable)
        assertTrue(LinuxPackageProfiles.ALL.containsAll(listOf(windows, linuxX86)))
    }

    @Test
    fun crossSelfChecksAreValidPosixShell() {
        assumePosixShell()
        listOf(windows, linuxX86).forEach { profile ->
            val script = "set -e\n" + requireNotNull(profile.spec(LinuxDistribution.DEBIAN).setupScript)
            val process = ProcessBuilder("sh", "-n").start()
            process.outputStream.use { output -> output.write(script.toByteArray()) }
            assertEquals(
                "`sh -n` 拒绝了 ${profile.id} 自检：${process.errorStream.readBytes().decodeToString()}",
                0,
                process.waitFor(),
            )
        }
    }
}
