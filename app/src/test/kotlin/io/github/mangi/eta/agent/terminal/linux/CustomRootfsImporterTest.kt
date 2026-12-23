package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import io.github.mangi.eta.plugin.ExecutionEnvironmentContribution
import io.github.mangi.eta.plugin.TerminalProfileBinding
import io.github.mangi.eta.plugin.TerminalProfileContribution
import io.github.mangi.eta.plugin.TerminalProfileKind
import io.github.mangi.eta.plugin.TerminalRootfsBackend
import io.github.mangi.eta.plugin.TerminalWorkingDirectoryPolicy
import java.io.File
import java.util.zip.GZIPOutputStream
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CustomRootfsImporterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun importsGzipRootfsIntoOwnerScopedProotDirectoryAndReplacesArchiveMarker() = runBlocking {
        val filesDir = temporary.newFolder("files")
        val archive = archive {
            file("bin/sh", "shell", 493)
            file("usr/bin/env", "env", 493)
            file(LinuxEnvironmentPaths.READY_MARKER, "backend=chroot")
        }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-import"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )
        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            ownerId = "plugin.import.test",
            rootfsKey = "custom-proot",
            backend = io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )

        assertEquals(CustomRootfsImportResult.Imported, result)
        assertTrue(LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath))
        assertEquals("source=local_archive\nbackend=proot\n", File(rootfs, LinuxEnvironmentPaths.READY_MARKER).readText())
        assertTrue(File(rootfs, "workspace").isDirectory)
    }

    @Test
    fun importsXzRootfsArchive() = runBlocking {
        val filesDir = temporary.newFolder("files-xz")
        val archive = archive(xz = true) {
            file("bin/sh", "shell", 493)
            file("usr/bin/env", "env", 493)
        }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-xz"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )

        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            "plugin.import.test",
            "custom-proot",
            io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )
        assertEquals(CustomRootfsImportResult.Imported, result)
        assertEquals("shell", File(rootfs, "bin/sh").readText())
    }

    @Test
    fun importingDoesNotExecuteRootfsPrograms() = runBlocking {
        val filesDir = temporary.newFolder("files-no-execution")
        val sentinel = File(temporary.root, "import-executed")
        val archive = archive {
            file("bin/sh", "touch '${sentinel.absolutePath}'", 493)
            file("usr/bin/env", "env", 493)
        }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-no-execution"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )

        assertEquals(CustomRootfsImportResult.Imported, result)
        assertFalse(sentinel.exists())
    }

    @Test
    fun profileDisabledDuringImportNeverActivatesStagingRootfs() = runBlocking {
        val filesDir = temporary.newFolder("files-profile-disabled")
        val archive = archive {
            file("bin/sh", "shell", 493)
            file("usr/bin/env", "env", 493)
        }
        var profileActive = true
        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-profile-disabled"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action ->
                if (!profileActive) null else action().also { profileActive = false }
            },
        )
        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            "plugin.import.test",
            "custom-proot",
            io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )

        assertEquals(CustomRootfsImportResult.ProfileUnavailable, result)
        assertFalse(rootfs.exists())
        assertTrue(requireNotNull(rootfs.parentFile).listFiles().orEmpty().none { it.name.startsWith(".rootfs.installing-") })
    }

    @Test
    fun rejectsReplacementProfileWithDifferentOwnerBeforeOpeningArchive() = runBlocking {
        val original = binding()
        val replacement = binding().copy(ownerId = "plugin.other.owner")
        val result = CustomRootfsImporter.importArchive(
            temporary.newFolder("files-replaced-profile"),
            temporary.newFolder("cache-replaced-profile"),
            original,
            openArchive = { error("archive should not be opened") },
            prootAvailable = { true },
            withActiveProfile = { expected, action ->
                if (expected.ownerId != replacement.ownerId) null else action()
            },
        )

        assertEquals(CustomRootfsImportResult.ProfileUnavailable, result)
    }

    @Test
    fun rejectsRootfsWithoutRequiredExecutablesAndLeavesNoMarker() = runBlocking {
        val filesDir = temporary.newFolder("files-invalid")
        val archive = archive { file("etc/issue", "incomplete rootfs") }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-invalid"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )
        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            ownerId = "plugin.import.test",
            rootfsKey = "custom-proot",
            backend = io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )

        assertEquals(CustomRootfsImportResult.InvalidRootfs, result)
        assertFalse(rootfs.exists())
        assertTrue(requireNotNull(rootfs.parentFile).listFiles().orEmpty().none { it.name.startsWith(".rootfs.installing-") })
    }

    @Test
    fun existingRootfsIsNotOverwritten() = runBlocking {
        val filesDir = temporary.newFolder("files-existing")
        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            ownerId = "plugin.import.test",
            rootfsKey = "custom-proot",
            backend = io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )
        assertTrue(rootfs.mkdirs())
        File(rootfs, "keep.txt").writeText("keep")
        val archive = archive {
            file("bin/sh", "replacement", 493)
            file("usr/bin/env", "env", 493)
        }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-existing"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )

        assertEquals(CustomRootfsImportResult.AlreadyInstalled, result)
        assertEquals("keep", File(rootfs, "keep.txt").readText())
    }

    @Test
    fun rejectsNonGzipArchiveWithoutActivatingRootfs() = runBlocking {
        val filesDir = temporary.newFolder("files-malformed")
        val malformed = temporary.newFile("not-an-archive.tar.gz").apply { writeText("not gzip") }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-malformed"),
            binding(),
            openArchive = { malformed.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )
        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            "plugin.import.test",
            "custom-proot",
            io.github.mangi.eta.agent.terminal.LinuxExecutionBackend.PROOT,
        )

        assertEquals(CustomRootfsImportResult.UnsupportedArchive, result)
        assertFalse(rootfs.exists())
        assertTrue(requireNotNull(rootfs.parentFile).listFiles().orEmpty().none { it.name.startsWith(".rootfs.installing-") })
    }

    @Test
    fun rejectsArchivePathTraversalWithoutWritingOutsideRootfs() = runBlocking {
        val filesDir = temporary.newFolder("files-traversal")
        val archive = archive { file("../outside", "bad") }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-traversal"),
            binding(),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )

        assertEquals(CustomRootfsImportResult.UnsupportedArchive, result)
        assertFalse(File(temporary.root, "outside").exists())
    }

    @Test
    fun rejectsWhenProotIsUnavailableBeforeReadingArchive() = runBlocking {
        val result = CustomRootfsImporter.importArchive(
            temporary.newFolder("files-no-proot"),
            temporary.newFolder("cache-no-proot"),
            binding(),
            openArchive = { error("archive should not be opened") },
            prootAvailable = { false },
            withActiveProfile = { _, action -> action() },
        )

        assertEquals(CustomRootfsImportResult.ProotUnavailable, result)
    }

    @Test
    fun rejectsChrootProfilesBeforeReadingArchive() = runBlocking {
        val filesDir = temporary.newFolder("files-chroot")
        val archive = archive {
            file("bin/sh", "shell", 493)
            file("usr/bin/env", "env", 493)
        }

        val result = CustomRootfsImporter.importArchive(
            filesDir,
            temporary.newFolder("cache-chroot"),
            binding(TerminalRootfsBackend.CHROOT),
            openArchive = { archive.inputStream() },
            prootAvailable = { true },
            withActiveProfile = { _, action -> action() },
        )

        assertEquals(CustomRootfsImportResult.UnsupportedBackend, result)
    }

    private fun binding(backend: TerminalRootfsBackend = TerminalRootfsBackend.PROOT): TerminalProfileBinding {
        val profile = TerminalProfileContribution(
            id = "custom-proot",
            label = "Custom PRoot",
            executionEnvironmentId = "environment.import",
            kind = TerminalProfileKind.LINUX_ROOTFS,
            rootfsKey = "custom-proot",
            rootfsBackend = backend,
            workingDirectoryPolicy = TerminalWorkingDirectoryPolicy.LINUX_WORKSPACE,
        )
        return TerminalProfileBinding(
            ownerId = "plugin.import.test",
            executionEnvironment = ExecutionEnvironmentContribution(
                id = profile.executionEnvironmentId,
                label = profile.label,
                shellPayload = { "" },
                terminalProfiles = listOf(profile),
            ),
            profile = profile,
        )
    }

    private fun archive(xz: Boolean = false, content: TarArchiveOutputStream.() -> Unit): File {
        val file = temporary.newFile(if (xz) "rootfs.tar.xz" else "rootfs.tar.gz")
        val compressed = if (xz) XZOutputStream(file.outputStream(), LZMA2Options()) else GZIPOutputStream(file.outputStream())
        TarArchiveOutputStream(compressed).use { it.content() }
        return file
    }

    private fun TarArchiveOutputStream.file(name: String, value: String, mode: Int = 420) {
        val bytes = value.toByteArray()
        putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong(); this.mode = mode })
        write(bytes)
        closeArchiveEntry()
    }
}
