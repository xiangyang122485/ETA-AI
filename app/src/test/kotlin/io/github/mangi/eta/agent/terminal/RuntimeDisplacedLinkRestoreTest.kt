package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 卸载最后一个版本后要能把旧档的同名命令原样搬回；目标已被别人占用时不许覆盖。 */
class RuntimeDisplacedLinkRestoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun restoresIntoEmptyTarget() {
        val backup = folder.newFile("python3").apply { writeText("old") }
        val target = File(folder.root, "usr/local/bin/python3")

        assertTrue(restoreDisplacedEntry(backup, target))
        assertEquals("old", target.readText())
        assertFalse(backup.exists())
    }

    @Test
    fun keepsBackupWhenTargetIsTaken() {
        val backup = folder.newFile("backup-python3").apply { writeText("old") }
        val target = folder.newFile("python3").apply { writeText("new") }

        assertFalse(restoreDisplacedEntry(backup, target))
        assertEquals("new", target.readText())
        assertEquals("old", backup.readText())
    }

    @Test
    fun createsParentDirectory() {
        val backup = folder.newFile("pip3").apply { writeText("old") }
        val target = File(folder.root, "a/b/c/pip3")

        assertTrue(restoreDisplacedEntry(backup, target))
        assertEquals("old", target.readText())
    }
}
