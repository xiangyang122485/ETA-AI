package io.github.mangi.eta.ui.screens.doctor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DoctorDiagnosticsTest {
    private fun facts(
        pluginHostAvailable: Boolean = true,
        pluginCrashed: Int = 0,
        safeMode: Boolean = false,
        hasFatalCrash: Boolean = false,
        logBytes: Long = 1024L,
        storageFreeBytes: Long = 4L * 1024 * 1024 * 1024,
        memoryFreeBytes: Long = 1024L * 1024 * 1024,
        databaseBytes: Long = 64L * 1024,
    ) = DoctorFacts(
        pluginHostAvailable = pluginHostAvailable,
        pluginTotal = 3,
        pluginEnabled = 2,
        pluginExternal = 1,
        pluginCrashed = pluginCrashed,
        safeMode = safeMode,
        hasFatalCrash = hasFatalCrash,
        logBytes = logBytes,
        storageFreeBytes = storageFreeBytes,
        storageTotalBytes = 64L * 1024 * 1024 * 1024,
        memoryFreeBytes = memoryFreeBytes,
        memoryTotalBytes = 8L * 1024 * 1024 * 1024,
        databaseBytes = databaseBytes,
    )

    @Test
    fun healthyFactsProduceAllOkChecks() {
        val checks = evaluateDoctorChecks(facts())
        assertEquals(6, checks.size)
        assertTrue(checks.all { it.level == DoctorCheckLevel.OK })
    }

    @Test
    fun problemsAreEscalatedBySeverity() {
        val checks = evaluateDoctorChecks(
            facts(
                pluginCrashed = 1,
                safeMode = true,
                hasFatalCrash = true,
                logBytes = 0L,
                storageFreeBytes = 100L * 1024 * 1024,
                memoryFreeBytes = 100L * 1024 * 1024,
                databaseBytes = 0L,
            ),
        ).associateBy { it.kind }
        assertEquals(DoctorCheckLevel.ERROR, checks.getValue(DoctorCheckKind.PLUGIN).level)
        assertEquals(DoctorCheckLevel.WARN, checks.getValue(DoctorCheckKind.CRASH).level)
        assertEquals(DoctorCheckLevel.WARN, checks.getValue(DoctorCheckKind.LOG).level)
        assertEquals(DoctorCheckLevel.ERROR, checks.getValue(DoctorCheckKind.STORAGE).level)
        assertEquals(DoctorCheckLevel.WARN, checks.getValue(DoctorCheckKind.MEMORY).level)
        assertEquals(DoctorCheckLevel.WARN, checks.getValue(DoctorCheckKind.DATABASE).level)
    }

    @Test
    fun logFilterKeepsCauseLineWithWarningRecord() {
        val raw = listOf(
            "12-30 10:00:00.000 I info line",
            "12-30 10:00:01.000 W plugin slow",
            "        原因 java.io.TimeoutException: slow",
            "12-30 10:00:02.000 E host failed",
            "12-30 10:00:03.000 D debug detail",
        ).joinToString("\n")
        val all = filterDoctorLog(raw, DoctorLogFilter.ALL)
        assertTrue(all.contains("info line"))
        val warn = filterDoctorLog(raw, DoctorLogFilter.WARN)
        assertFalse(warn.contains("info line"))
        assertTrue(warn.contains("plugin slow"))
        assertTrue(warn.contains("原因 java.io.TimeoutException"))
        assertTrue(warn.contains("host failed"))
        assertFalse(warn.contains("debug detail"))
        val error = filterDoctorLog(raw, DoctorLogFilter.ERROR)
        assertFalse(error.contains("plugin slow"))
        assertTrue(error.contains("host failed"))
        val queried = filterDoctorLog(raw, DoctorLogFilter.ALL, query = "timeout")
        assertEquals("12-30 10:00:01.000 W plugin slow\n        原因 java.io.TimeoutException: slow", queried)
    }

    @Test
    fun logFilterReturnsLastRowsWithinLimit() {
        val raw = (0 until 120).joinToString("\n") { index ->
            "12-30 10:00:%02d.000 I line %d".format(index % 60, index)
        }
        val filtered = filterDoctorLog(raw, DoctorLogFilter.ALL, maxLines = 10)
        assertEquals(10, filtered.lines().size)
        assertTrue(filtered.lines().last().endsWith("line 119"))
    }

    @Test
    fun byteFormattingUsesReadableUnits() {
        assertEquals("512 B", formatDoctorBytes(512))
        assertEquals("1.5 KB", formatDoctorBytes(1536))
        assertEquals("2.0 MB", formatDoctorBytes(2L * 1024 * 1024))
        assertEquals("1.00 GB", formatDoctorBytes(1024L * 1024 * 1024))
    }
}