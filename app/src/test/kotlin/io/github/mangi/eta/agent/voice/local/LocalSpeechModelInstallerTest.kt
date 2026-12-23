package io.github.mangi.eta.agent.voice.local

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalSpeechModelInstallerTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun extractsNestedModelFiles() {
        val target = folder.newFolder("model")
        LocalSpeechModelInstaller.extract(archive(
            TarArchiveEntry("dict/all.bin").apply { size = 3 } to byteArrayOf(1, 2, 3),
        ).inputStream(), target)
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), target.resolve("dict/all.bin").readBytes())
    }

    @Test fun extractsBzip2ArchiveFromProductionPath() {
        val tar = archive(TarArchiveEntry("model.onnx").apply { size = 3 } to byteArrayOf(4, 5, 6))
        val compressed = ByteArrayOutputStream()
        org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream(compressed).use { it.write(tar) }
        val file = folder.newFile("model.tar.bz2").apply { writeBytes(compressed.toByteArray()) }
        val target = folder.newFolder("bz2")
        LocalSpeechModelInstaller.extractArchive(file, "model.tar.bz2", target)
        org.junit.Assert.assertArrayEquals(byteArrayOf(4, 5, 6), target.resolve("model.onnx").readBytes())
    }

    @Test fun extractsGzipArchiveFromProductionPath() {
        val tar = archive(TarArchiveEntry("tokens.txt").apply { size = 2 } to byteArrayOf(7, 8))
        val compressed = ByteArrayOutputStream()
        org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream(compressed).use { it.write(tar) }
        val file = folder.newFile("model.tar.gz").apply { writeBytes(compressed.toByteArray()) }
        val target = folder.newFolder("gz")
        LocalSpeechModelInstaller.extractArchive(file, "model.tar.gz", target)
        org.junit.Assert.assertArrayEquals(byteArrayOf(7, 8), target.resolve("tokens.txt").readBytes())
    }

    @Test fun extractionObservesCancellationBeforeWritingNextEntry() {
        val target = folder.newFolder()
        val cancelled = Job().apply { cancel() }
        assertThrows(CancellationException::class.java) {
            LocalSpeechModelInstaller.extract(archive(
                TarArchiveEntry("dict/all.bin").apply { size = 3 } to byteArrayOf(1, 2, 3),
            ).inputStream(), target, cancelled)
        }
        assertFalse(target.resolve("dict/all.bin").exists())
    }

    @Test fun rejectsTraversalAbsolutePathsAndLinks() {
        for (name in listOf("../escape", "/absolute", "nested/../../escape")) {
            assertThrows(IOException::class.java) {
                LocalSpeechModelInstaller.extract(archive(
                    TarArchiveEntry(name, true).apply { size = 1 } to byteArrayOf(1),
                ).inputStream(), folder.newFolder())
            }
        }
        assertThrows(IOException::class.java) {
            LocalSpeechModelInstaller.extract(archive(
                TarArchiveEntry("link", org.apache.commons.compress.archivers.tar.TarConstants.LF_SYMLINK.toByte()).apply {
                    linkName = "../outside"
                } to byteArrayOf(),
            ).inputStream(), folder.newFolder())
        }
        assertFalse(folder.root.resolve("escape").exists())
    }

    private fun archive(vararg files: Pair<TarArchiveEntry, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            for ((entry, content) in files) {
                tar.putArchiveEntry(entry)
                tar.write(content)
                tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }

    private fun ByteArray.inputStream() = ByteArrayInputStream(this)
}
