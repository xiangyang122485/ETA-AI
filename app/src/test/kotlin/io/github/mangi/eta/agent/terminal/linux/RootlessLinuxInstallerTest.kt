package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.testing.assumeSymbolicLinksSupported
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.XZOutputStream

class RootlessLinuxInstallerTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun gzipExtractionPreservesExecutableHardlinksAndGuestAbsoluteLinks() = runBlocking {
        assumeSymbolicLinksSupported()
        val archive = archive(false) {
            file("bin/tool", "hello", 493)
            link("bin/alias", "/bin/tool", TarConstants.LF_SYMLINK)
            link("bin/chain", "bin/hard", TarConstants.LF_LINK)
            link("bin/hard", "bin/tool", TarConstants.LF_LINK)
        }
        val root = temporary.newFolder("rootfs")
        RootlessLinuxInstaller.extract(archive, root, xz = false)
        assertEquals("hello", File(root, "bin/alias").readText())
        assertEquals("hello", File(root, "bin/hard").readText())
        assertEquals("hello", File(root, "bin/chain").readText())
        assertTrue(File(root, "bin/tool").canExecute())
        assertFalse(Files.readSymbolicLink(File(root, "bin/alias").toPath()).isAbsolute)
        val moved = File(temporary.root, "moved")
        assertTrue(root.renameTo(moved))
        assertEquals("hello", File(moved, "bin/alias").readText())
    }

    @Test fun xzExtractionStripsTheDebianRootfsPrefix() = runBlocking {
        val archive = archive(true) { file("rootfs/etc/issue", "Debian") }
        val root = temporary.newFolder("rootfs")
        RootlessLinuxInstaller.extract(archive, root, xz = true, stripComponents = 1)
        assertEquals("Debian", File(root, "etc/issue").readText())
        assertFalse(File(root, "rootfs").exists())
    }

    @Test fun installBaseWritesReadyMarkerBeforeProotProbeAndPublishesOnlyAfterSuccess() = runBlocking {
        val archive = archive(false) {
            directory("etc")
            directory("etc/apk")
            file("bin/sh", "#!/bin/sh\n", 493)
        }
        val rootfs = File(temporary.root, "published/rootfs")
        val artifact = VerifiedArtifact(
            id = "alpine",
            version = "3.24",
            fileName = "alpine.tar.gz",
            url = "https://example.invalid/alpine.tar.gz",
            sha256 = "fixture-sha256",
            sizeBytes = archive.length(),
        )
        var probeCalls = 0

        assertTrue(
            RootlessLinuxInstaller.installBase(
                artifact = artifact,
                archive = archive,
                rootfs = rootfs,
                distribution = io.github.mangi.eta.agent.terminal.LinuxDistribution.ALPINE,
                probe = { stagingPath ->
                    probeCalls++
                    val marker = File(stagingPath, LinuxEnvironmentPaths.READY_MARKER)
                    assertTrue(marker.isFile)
                    assertTrue(marker.readText().contains("version=${artifact.version}"))
                    InstallerCommandResult(exitCode = 0, output = "")
                },
            ),
        )

        assertEquals(1, probeCalls)
        assertTrue(File(rootfs, LinuxEnvironmentPaths.READY_MARKER).isFile)
        assertFalse(File(rootfs.parentFile, "rootfs.installing").exists())
    }

    @Test fun failedProotProbeRemovesStagingAndDoesNotPublishReadyRootfs() = runBlocking {
        val archive = archive(false) {
            directory("etc")
            directory("etc/apk")
            file("bin/sh", "#!/bin/sh\\n", 493)
        }
        val rootfs = File(temporary.root, "failed/rootfs")
        val artifact = VerifiedArtifact(
            id = "alpine",
            version = "3.24",
            fileName = "alpine.tar.gz",
            url = "https://example.invalid/alpine.tar.gz",
            sha256 = "fixture-sha256",
            sizeBytes = archive.length(),
        )

        val failure = runCatching {
            RootlessLinuxInstaller.installBase(
                artifact = artifact,
                archive = archive,
                rootfs = rootfs,
                distribution = io.github.mangi.eta.agent.terminal.LinuxDistribution.ALPINE,
                probe = { stagingPath ->
                    assertTrue(File(stagingPath, LinuxEnvironmentPaths.READY_MARKER).isFile)
                    InstallerCommandResult(exitCode = 127, output = "probe failed")
                },
            )
        }.exceptionOrNull()

        assertTrue(failure is RootlessInstallFailure)
        assertEquals("PROOT_START_FAILED", (failure as RootlessInstallFailure).code)
        assertFalse(rootfs.exists())
        assertFalse(File(rootfs.parentFile, "rootfs.installing").exists())
    }

    @Test fun rejectsTraversalWithoutWritingOutsideDestination() {
        val archive = archive(false) { file("../outside", "bad") }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { RootlessLinuxInstaller.extract(archive, temporary.newFolder("rootfs"), false) }
        }
        assertFalse(File(temporary.root, "outside").exists())
    }

    @Test fun rejectsEscapingSymlinks() {
        val archive = archive(false) { link("escape", "../../outside", TarConstants.LF_SYMLINK) }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { RootlessLinuxInstaller.extract(archive, temporary.newFolder("rootfs"), false) }
        }
        assertFalse(File(temporary.root, "outside").exists())
    }

    @Test fun archiveLinksCannotRedirectLaterFileWrites() {
        val archive = archive(false) {
            link("directory", "../outside", TarConstants.LF_SYMLINK)
            file("directory/sensitive", "bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { RootlessLinuxInstaller.extract(archive, temporary.newFolder("rootfs"), false) }
        }
        assertFalse(File(temporary.root, "outside/sensitive").exists())
    }

    private fun archive(xz: Boolean, content: TarArchiveOutputStream.() -> Unit): File {
        val file = temporary.newFile(if (xz) "archive.tar.xz" else "archive.tar.gz")
        val output = if (xz) XZOutputStream(file.outputStream(), LZMA2Options()) else GZIPOutputStream(file.outputStream())
        TarArchiveOutputStream(output).use { it.content() }
        return file
    }

    private fun TarArchiveOutputStream.directory(name: String) {
        putArchiveEntry(TarArchiveEntry("$name/", TarConstants.LF_DIR))
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.file(name: String, value: String, mode: Int = 420) {
        val bytes = value.toByteArray()
        putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong(); this.mode = mode })
        write(bytes)
        closeArchiveEntry()
    }

    private fun TarArchiveOutputStream.link(name: String, target: String, type: Byte) {
        putArchiveEntry(TarArchiveEntry(name, type).apply { linkName = target })
        closeArchiveEntry()
    }
}
