package io.github.mangi.eta.agent.terminal

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 装包记录是「装了什么」的唯一出口：guest 脚本写一行、status 与设置页读同一行。
 * 这里钉住字段顺序、坏行容忍与「新的在前」，免得脚本与读取器各改一边。
 */
class LinuxPackageInstallLogTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun line(
        timestamp: Long = 1_800_000_000L,
        exit: Int = 0,
        packages: String = "curl git",
        resolved: String = "curl=8.14.0-2,git=1:2.47.3-1",
        size: String = "20480",
    ): String = listOf(
        timestamp.toString(), "apt", "install", "official", exit.toString(), "37",
        packages, resolved, size,
    ).joinToString("\t")

    @Test
    fun parsesEveryFieldTheHelperWrites() {
        val record = requireNotNull(LinuxPackageInstallLog.parseLine(line()))

        assertEquals(1_800_000_000L, record.timestampSeconds)
        assertEquals("apt", record.tool)
        assertEquals("install", record.action)
        assertEquals("official", record.source)
        assertEquals(0, record.exitCode)
        assertEquals(37L, record.elapsedSeconds)
        assertEquals(listOf("curl", "git"), record.packages)
        assertEquals(listOf("curl=8.14.0-2", "git=1:2.47.3-1"), record.resolved)
        assertEquals(20480L, record.installedSizeKb)
    }

    @Test
    fun keepsMissingVersionAndSizeFieldsEmpty() {
        val record = requireNotNull(
            LinuxPackageInstallLog.parseLine(
                line(exit = 100, packages = "", resolved = "", size = ""),
            ),
        )

        assertTrue(record.packages.isEmpty())
        assertTrue(record.resolved.isEmpty())
        assertNull(record.installedSizeKb)
        assertEquals(100, record.exitCode)
    }

    @Test
    fun dropsHalfWrittenLines() {
        assertNull(LinuxPackageInstallLog.parseLine("1800000000\tapt\tinstall"))
        assertNull(LinuxPackageInstallLog.parseLine(line().replaceFirst("1800000000", "abc")))
        assertNull(LinuxPackageInstallLog.parseLine(line().replaceFirst("\t0\t37", "\tx\t37")))
    }

    @Test
    fun recentReturnsNewestFirstAndHonoursTheLimit() {
        val rootfs = temporaryFolder.newFolder("rootfs")
        val log = File(rootfs, "var/log/eta-packages.tsv")
        log.parentFile?.mkdirs()
        log.writeText(
            listOf(
                line(timestamp = 1_700_000_001),
                "这一行写到一半被杀掉",
                line(timestamp = 1_700_000_002),
                line(timestamp = 1_700_000_003),
            ).joinToString("\n"),
        )

        val records = LinuxPackageInstallLog.recent(rootfs, limit = 2)

        assertEquals(listOf(1_700_000_003L, 1_700_000_002L), records.map { it.timestampSeconds })
    }

    @Test
    fun missingLogFileIsAnEmptyHistory() {
        val rootfs = temporaryFolder.newFolder("empty-rootfs")

        assertTrue(LinuxPackageInstallLog.recent(rootfs).isEmpty())
        assertEquals(0, LinuxPackageInstallLog.recentJson(rootfs).length())
    }

    @Test
    fun jsonCarriesLocalTimeAndOutcome() {
        val rootfs = temporaryFolder.newFolder("json-rootfs")
        val log = File(rootfs, "var/log/eta-packages.tsv")
        log.parentFile?.mkdirs()
        log.writeText(line(timestamp = 1_800_000_000, exit = 100))

        val json: JSONObject = LinuxPackageInstallLog.recentJson(rootfs).getJSONObject(0)

        assertEquals(1_800_000_000L, json.getLong("time"))
        assertFalse(json.getBoolean("succeeded"))
        assertEquals(100, json.getInt("exit_code"))
        assertTrue(json.getString("time_local").matches(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} [+-]\\d{2}:\\d{2}")))
        assertNotNull(json.getJSONArray("packages"))
        assertTrue(json.getJSONArray("packages").length() == 2)
    }
}
