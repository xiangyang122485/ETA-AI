package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.agent.terminal.LinuxExecutionBackend
import io.github.mangi.eta.agent.terminal.TerminalEnvironment
import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import io.github.mangi.eta.agent.terminal.rootfsBackendOrNull
import io.github.mangi.eta.agent.terminal.terminalEnvironmentOrNull
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.TerminalProfileBinding
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class CustomRootfsImportResult {
    Imported,
    AlreadyInstalled,
    UnsupportedBackend,
    UnsupportedArchive,
    ProotUnavailable,
    ProfileUnavailable,
    InvalidRootfs,
    Failed,
}

internal object CustomRootfsImporter {
    private const val MAX_ARCHIVE_BYTES = 1024L * 1024 * 1024
    private val XZ_MAGIC = byteArrayOf(0xfd.toByte(), 0x37, 0x7a, 0x58, 0x5a, 0x00)

    suspend fun importArchive(
        filesDir: File,
        cacheDir: File,
        binding: TerminalProfileBinding,
        openArchive: () -> InputStream?,
        prootAvailable: () -> Boolean = ProotCommandBuilder::available,
        withActiveProfile: (TerminalProfileBinding, () -> CustomRootfsImportResult) -> CustomRootfsImportResult? = { expected, action ->
            EtaKernel.withActiveTerminalProfile(expected.ownerId, expected.profile.id) { activeBinding ->
                if (activeBinding.ownerId != expected.ownerId ||
                    activeBinding.executionEnvironment.id != expected.executionEnvironment.id ||
                    activeBinding.profile != expected.profile
                ) CustomRootfsImportResult.ProfileUnavailable else action()
            }
        },
    ): CustomRootfsImportResult = withContext(Dispatchers.IO) {
        if (binding.terminalEnvironmentOrNull() != TerminalEnvironment.CUSTOM_LINUX ||
            binding.rootfsBackendOrNull() != LinuxExecutionBackend.PROOT
        ) return@withContext CustomRootfsImportResult.UnsupportedBackend
        if (withActiveProfile(binding) { CustomRootfsImportResult.Imported } != CustomRootfsImportResult.Imported) {
            return@withContext CustomRootfsImportResult.ProfileUnavailable
        }
        if (!prootAvailable()) return@withContext CustomRootfsImportResult.ProotUnavailable

        val rootfs = TerminalPrivateStorage.pluginRootfs(
            filesDir,
            binding.ownerId,
            binding.profile.id,
            LinuxExecutionBackend.PROOT,
        )
        if (rootfs.exists()) return@withContext CustomRootfsImportResult.AlreadyInstalled
        val parent = rootfs.parentFile ?: return@withContext CustomRootfsImportResult.Failed
        if (!parent.mkdirs() && !parent.isDirectory) return@withContext CustomRootfsImportResult.Failed

        val suffix = UUID.randomUUID().toString()
        val archive = File(cacheDir, "custom-rootfs-$suffix.tar.gz")
        val staging = File(parent, ".rootfs.installing-$suffix")
        try {
            val input = openArchive() ?: return@withContext CustomRootfsImportResult.Failed
            input.use { source ->
                archive.outputStream().buffered().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = source.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > MAX_ARCHIVE_BYTES) return@withContext CustomRootfsImportResult.UnsupportedArchive
                        output.write(buffer, 0, count)
                    }
                }
            }
            val xzArchive = archive.inputStream().use { input ->
                XZ_MAGIC.indices.all { input.read() == (XZ_MAGIC[it].toInt() and 0xff) }
            }
            val gzipArchive = archive.inputStream().use { input ->
                input.read() == 0x1f && input.read() == 0x8b
            }
            if (!xzArchive && !gzipArchive) return@withContext CustomRootfsImportResult.UnsupportedArchive

            RootlessLinuxInstaller.extract(archive, staging, xz = xzArchive)
            listOf("dev", "proc", "sys", "tmp", "workspace", "root", "dev/shm", "storage/emulated/0")
                .forEach { path ->
                    val mountPoint = File(staging, path)
                    require(mountPoint.mkdirs() || mountPoint.isDirectory)
                }
            if (!isGuestExecutable(File(staging, "bin/sh")) ||
                !isGuestExecutable(File(staging, "usr/bin/env"))
            ) return@withContext CustomRootfsImportResult.InvalidRootfs
            val readyMarker = File(staging, LinuxEnvironmentPaths.READY_MARKER)
            Files.deleteIfExists(readyMarker.toPath())
            readyMarker.writeText("source=local_archive\nbackend=proot\n")
            withActiveProfile(binding) {
                if (rootfs.exists()) return@withActiveProfile CustomRootfsImportResult.AlreadyInstalled
                try {
                    Files.move(staging.toPath(), rootfs.toPath())
                    CustomRootfsImportResult.Imported
                } catch (_: FileAlreadyExistsException) {
                    CustomRootfsImportResult.AlreadyInstalled
                } catch (_: IOException) {
                    if (rootfs.exists()) CustomRootfsImportResult.AlreadyInstalled
                    else CustomRootfsImportResult.Failed
                }
            } ?: CustomRootfsImportResult.ProfileUnavailable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: RootlessInstallFailure) {
            CustomRootfsImportResult.Failed
        } catch (_: IOException) {
            CustomRootfsImportResult.UnsupportedArchive
        } catch (_: IllegalArgumentException) {
            CustomRootfsImportResult.UnsupportedArchive
        } catch (_: SecurityException) {
            CustomRootfsImportResult.Failed
        } catch (_: Exception) {
            CustomRootfsImportResult.InvalidRootfs
        } finally {
            archive.delete()
            staging.deleteRecursively()
        }
    }

    private fun isGuestExecutable(file: File): Boolean = file.isFile && file.canExecute()

}
