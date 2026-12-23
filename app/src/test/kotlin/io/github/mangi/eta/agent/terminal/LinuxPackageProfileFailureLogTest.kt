package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import io.github.mangi.eta.agent.terminal.linux.packageProfileFailureLine
import io.github.mangi.eta.agent.terminal.linux.INSTALLER_EXIT_TIMEOUT
import io.github.mangi.eta.agent.terminal.linux.INSTALLER_EXIT_NOT_STARTED

/**
 * 装包档失败必须留下能分辨因由的一行：窗口耗尽被杀（-2）、进程没起来（-1）、命令自己退出非零，
 * 三者的处置完全不同；只写 exitCode 或不写日志，读日志的人无从判断该换窗口还是该看输出。
 */
class LinuxPackageProfileFailureLogTest {
    @Test
    fun windowExhaustionIsNamedTimeoutAndCarriesTheWindowItRanOutOf() {
        val line = packageProfileFailureLine(
            distribution = "debian",
            profileId = "toolchain",
            step = "packages",
            exitCode = INSTALLER_EXIT_TIMEOUT,
            windowSeconds = 1800L,
            elapsedMs = 1_800_043L,
            outputChars = 65_536,
        )

        assertTrue(line, line.contains("outcome=failed cause=timeout"))
        assertTrue(line, line.contains("step=packages"))
        assertTrue(line, line.contains("windowSeconds=1800"))
        assertTrue(line, line.contains("elapsedMs=1800043"))
        assertTrue(line, line.contains("exitCode=-2"))
        assertTrue(line, line.contains("outputChars=65536"))
    }

    @Test
    fun processThatNeverStartedIsNotBlamedOnTheCommand() {
        val line = packageProfileFailureLine(
            distribution = "debian",
            profileId = "toolchain",
            step = "packages",
            exitCode = INSTALLER_EXIT_NOT_STARTED,
        )

        assertTrue(line, line.contains("cause=process_not_started"))
        assertTrue(line, !line.contains("cause=command_exit"))
        assertTrue(line, !line.contains("cause=timeout"))
    }

    @Test
    fun commandOwnNonZeroExitKeepsItsCode() {
        val line = packageProfileFailureLine(
            distribution = "alpine",
            profileId = "python",
            step = "activate",
            exitCode = 71,
            windowSeconds = 600L,
            elapsedMs = 12L,
            outputChars = 9,
        )

        assertTrue(line, line.contains("cause=command_exit exitCode=71"))
        assertTrue(line, line.contains("distribution=alpine profile=python step=activate"))
    }

    @Test
    fun precheckFailuresWithoutExitCodeUseTheirOwnReason() {
        val environment = packageProfileFailureLine(
            distribution = "debian",
            profileId = "node",
            step = "precheck",
            reason = "environment_not_ready",
        )
        val dependency = packageProfileFailureLine(
            distribution = "debian",
            profileId = "kimi",
            step = "precheck",
            reason = "dependency_missing:node",
        )

        assertTrue(environment, environment.contains("cause=environment_not_ready"))
        assertTrue(environment, !environment.contains("exitCode="))
        assertTrue(dependency, dependency.contains("cause=dependency_missing:node"))
    }

    @Test
    fun failureWithoutExitCodeOrReasonIsRejectedInsteadOfLoggingAnEmptyCause() {
        try {
            packageProfileFailureLine(distribution = "debian", profileId = "toolchain", step = "packages")
            fail("没有 exitCode 也没有 reason 时不许产出一行空因由")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message.orEmpty(), expected.message.orEmpty().contains("step=packages"))
        }
    }

    @Test
    fun zeroElapsedAndZeroWindowAreNotPrintedAsMeasuredFacts() {
        val line = packageProfileFailureLine(
            distribution = "debian",
            profileId = "node",
            step = "precheck",
            reason = "environment_not_ready",
        )

        assertTrue(line, !line.contains("elapsedMs="))
        assertTrue(line, !line.contains("windowSeconds="))
        assertTrue(line, line.contains("outputChars=0"))
    }

    /**  installer 里每一条失败早退都必须先写日志；这条守卫钉的是"不许再加一条沉默的失败"。 */
    @Test
    fun everyFailureEarlyReturnInInstallLockedLogsBeforeReturning() {
        val source = File(sourceRoot(), "agent/terminal/linux/LinuxPackageProfiles.kt").readText()
        val body = source.substringAfter("private suspend fun installLocked(")
            .substringBefore("private fun logFailure(")
        assertTrue("installLocked 正文没取到", body.length > 500)
        val lines = body.lines()
            .map { it.substringBefore("//").trim() }
            .filter { it.isNotEmpty() }
        val returns = lines.withIndex().filter {
            it.value.startsWith("return@withContext PackageProfileInstallResult.") &&
                !it.value.contains("AlreadyReady") &&
                !it.value.contains("Installed")
        }
        assertTrue("失败早退一条都没扫到＝守卫空转", returns.size >= 5)
        for ((index, line) in returns) {
            val preceding = lines.subList(maxOf(0, index - 8), index)
            assertTrue(
                "沉默的失败早退：$line（前 8 行里没有 logFailure）",
                preceding.any { it.startsWith("logFailure(") },
            )
        }
    }

    @Test
    fun runnerExitSentinelsHaveOneDefinitionSharedWithTheAttribution() {
        val runner = File(sourceRoot(), "agent/terminal/linux/AlpineEnvironmentInstaller.kt").readText()
        assertTrue(runner.contains("internal const val INSTALLER_EXIT_NOT_STARTED = -1"))
        assertTrue(runner.contains("internal const val INSTALLER_EXIT_TIMEOUT = -2"))
        assertEquals(2, Regex("InstallerCommandResult\\(exitCode = INSTALLER_EXIT_").findAll(runner).count())
        assertEquals(0, Regex("InstallerCommandResult\\(exitCode = -[12]").findAll(runner).count())
    }

    private fun sourceRoot(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, MAIN_ROOT).isDirectory) {
            dir = dir.parentFile
        }
        return requireNotNull(dir?.let { File(it, MAIN_ROOT) }) { "找不到 $MAIN_ROOT" }
    }

    private companion object {
        const val MAIN_ROOT = "app/src/main/kotlin/io/github/mangi/eta"
    }
}
