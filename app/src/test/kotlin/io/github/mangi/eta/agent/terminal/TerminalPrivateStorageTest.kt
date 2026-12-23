package io.github.mangi.eta.agent.terminal

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.testing.assumePosixFileSystem
import android.content.ContextWrapper
import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy

class TerminalPrivateStorageTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun customProfileReadinessUsesItsOwnerScopedRootfs() {
        val profile = TerminalProfileContribution(
            id = "arch",
            label = "Arch",
            executionEnvironmentId = "environment.arch",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "arch",
            rootfsBackend = TerminalRootfsBackend.PROOT,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        val environment = ExecutionEnvironmentContribution(
            id = profile.executionEnvironmentId,
            label = "Arch environment",
            shellPayload = { "" },
            terminalProfiles = listOf(profile),
        )
        val binding = TerminalProfileBinding("test.custom.readiness", environment, profile)
        val filesDir = temporary.newFolder("profile-readiness")
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = filesDir
        }
        val rootfs = LinuxEnvironmentPaths.rootfsDir(context, binding)!!

        assertFalse(LinuxEnvironmentPaths.rootfsReady(context, binding))
        rootfs.mkdirs()
        File(rootfs, LinuxEnvironmentPaths.READY_MARKER).writeText("ready")
        assertTrue(LinuxEnvironmentPaths.rootfsReady(context, binding))
    }

    @Test
    fun ordinaryDirectoriesCanBeCreatedWhenLegacyParentIsNotWritable() {
        // setWritable(false) 在 Windows 上是空操作，canWrite 仍为 true，这条前提无法在这类宿主上成立。
        assumePosixFileSystem()
        val files = temporary.newFolder("files")
        val legacy = File(files, "terminal").apply { mkdirs() }
        val oldRootfs = File(legacy, "debian/rootfs").apply { mkdirs() }
        val marker = File(oldRootfs, LinuxEnvironmentPaths.READY_MARKER).apply { writeText("existing-root-environment") }
        assertTrue(legacy.setWritable(false, false))
        try {
            assertFalse(legacy.canWrite())
            val workspace = TerminalPrivateStorage.workspace(files)
            val environment = TerminalPrivateStorage.prootEnvironment(files, LinuxDistribution.DEBIAN)

            assertTrue(workspace.mkdirs())
            assertTrue(environment.mkdirs())
            File(workspace, "ordinary.txt").writeText("app-data")
            assertEquals("app-data", File(workspace, "ordinary.txt").readText())
            assertEquals("existing-root-environment", marker.readText())
            assertFalse(legacy.canWrite())
            assertFalse(File(legacy, "proot").exists())
            assertFalse(File(legacy, "workspace").exists())
        } finally {
            legacy.setWritable(true, true)
        }
    }

    @Test
    fun existingOrdinaryDataKeepsItsOriginalPath() {
        val files = temporary.newFolder("existing")
        val workspace = File(files, "terminal/workspace").apply { mkdirs() }
        val environment = File(files, "terminal/proot/debian").apply { mkdirs() }
        val saved = File(workspace, "saved.txt").apply { writeText("keep") }

        assertEquals(workspace, TerminalPrivateStorage.workspace(files))
        assertEquals(environment, TerminalPrivateStorage.prootEnvironment(files, LinuxDistribution.DEBIAN))
        assertEquals("keep", saved.readText())
        assertFalse(File(files, "terminal-user").exists())
    }

    @Test
    fun newDirectoryRemainsSelectedWhenBothLayoutsExist() {
        val files = temporary.newFolder("both")
        val workspace = TerminalPrivateStorage.workspace(files).apply { mkdirs() }
        val environment = TerminalPrivateStorage.prootEnvironment(files, LinuxDistribution.ALPINE).apply { mkdirs() }
        File(files, "terminal/workspace").mkdirs()
        File(files, "terminal/proot/alpine").mkdirs()

        assertEquals(workspace, TerminalPrivateStorage.workspace(files))
        assertEquals(environment, TerminalPrivateStorage.prootEnvironment(files, LinuxDistribution.ALPINE))
    }

    @Test
    fun bothOrdinaryLayoutsAreRecognizedWithoutChangingChrootIdentity() {
        listOf("terminal", "terminal-user").forEach { parent ->
            assertEquals(LinuxExecutionBackend.PROOT, LinuxEnvironmentPaths.backendOf("/data/user/0/app/files/$parent/proot/debian/rootfs"))
            assertEquals(
                "Windows-host paths should normalize separators before selecting the backend",
                LinuxExecutionBackend.PROOT,
                LinuxEnvironmentPaths.backendOf("C:\\data\\user\\0\\app\\files\\$parent\\proot\\debian\\rootfs"),
            )
        }
        assertEquals(LinuxExecutionBackend.CHROOT, LinuxEnvironmentPaths.backendOf("/data/user/0/app/files/terminal/debian/rootfs"))
        assertEquals(LinuxExecutionBackend.CHROOT, LinuxEnvironmentPaths.backendOf(null))
    }
}
