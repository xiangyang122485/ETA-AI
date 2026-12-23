package io.github.mangi.eta.agent.voice.local

import android.content.Context
import android.net.Uri
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream

/** 已经解包并识别完成、等待用户确认家族与名称的一次导入。 */
internal class PendingSpeechModelImport(
    val root: File,
    val staging: File,
    val displayName: String,
    val detection: SpeechModelImportDetection,
)

/**
 * 本地模型包导入：把 SAF 选中的归档解到 speech_models 下的临时目录，
 * 按文件形状识别后就地改名为正式目录，并写回 user_models.json。
 * 归档不落外部存储，解包限制文件数、总字节与路径逃逸，与下载安装同规格。
 */
internal object LocalSpeechModelImporter {
    suspend fun prepare(
        context: Context,
        root: File,
        uri: Uri,
        displayName: String,
    ): PendingSpeechModelImport = withContext(Dispatchers.IO) {
        val suffix = UUID.randomUUID().toString()
        val archive = File(context.cacheDir, "speech-import-$suffix")
        val staging = File(root, ".import.$suffix")
        root.mkdirs()
        staging.mkdirs()
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                archive.outputStream().buffered().use { output -> input.copyTo(output) }
            } ?: throw IOException("Could not read the selected file")
            extractArchive(archive, staging, currentCoroutineContext())
            normalize(staging)
            val detection = SpeechModelImportDetector.detect(entries(staging))
                ?: throw SpeechFailure(
                    SpeechErrorCode.CONFIGURATION,
                    "没认出模型类型，请确认是 sherpa-onnx 模型包",
                )
            PendingSpeechModelImport(root, staging, displayName, detection)
        } catch (error: Throwable) {
            staging.deleteRecursively()
            throw error
        } finally {
            archive.delete()
        }
    }

    suspend fun commit(
        pending: PendingSpeechModelImport,
        family: SpeechModelFamily,
        name: String,
    ): UserSpeechModelEntry = withContext(Dispatchers.IO) {
        val detection = pending.detection
        require(family in detection.families) { "Unexpected model family" }
        val id = "user-" + UUID.randomUUID().toString().replace("-", "").take(10)
        val target = File(pending.root, id)
        if (target.exists()) throw IOException("Could not activate imported model")
        if (!pending.staging.renameTo(target)) throw IOException("Could not activate imported model")
        runCatching { File(target, ".eta-installed").writeText("1") }
        UserSpeechModelEntry(
            id = id,
            name = name.trim().ifBlank { pending.displayName },
            kind = detection.kind,
            family = family,
            voices = detection.voices,
            files = detection.files,
            dirs = detection.dirs,
        )
    }

    fun discard(pending: PendingSpeechModelImport) {
        pending.staging.deleteRecursively()
    }

    private fun entries(staging: File): List<ImportEntry> {
        val root = staging.canonicalFile
        return root.walkTopDown()
            .filter { it != root }
            .take(MAX_ENTRIES + 1)
            .map { ImportEntry(it.relativeTo(root).invariantSeparatorsPath, it.isDirectory) }
            .toList()
            .also { if (it.size > MAX_ENTRIES) throw IOException("Too many model files") }
    }

    private fun normalize(staging: File) {
        val top = staging.listFiles().orEmpty().singleOrNull()?.takeIf { it.isDirectory } ?: return
        val moved = File(staging, ".eta-normalize")
        if (!top.renameTo(moved)) return
        moved.listFiles().orEmpty().forEach {
            if (!it.renameTo(File(staging, it.name))) throw IOException("Could not normalize model files")
        }
        moved.deleteRecursively()
    }

    private fun extractArchive(archive: File, target: File, context: CoroutineContext) {
        archive.inputStream().buffered().use { buffered ->
            buffered.mark(8)
            val head = ByteArray(4)
            val count = buffered.read(head).coerceAtLeast(0)
            buffered.reset()
            when {
                count >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte() ->
                    extractZip(buffered, target, context)
                count >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte() ->
                    LocalSpeechModelInstaller.extract(GzipCompressorInputStream(buffered), target, context)
                count >= 2 && head[0] == 'B'.code.toByte() && head[1] == 'Z'.code.toByte() ->
                    LocalSpeechModelInstaller.extract(BZip2CompressorInputStream(buffered), target, context)
                else -> LocalSpeechModelInstaller.extract(buffered, target, context)
            }
        }
    }

    private fun extractZip(input: InputStream, target: File, context: CoroutineContext) {
        val root = target.canonicalFile.toPath()
        var files = 0
        var bytes = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                context.ensureActive()
                val entry = zip.nextEntry ?: break
                if (++files > MAX_ENTRIES) throw IOException("Too many model files")
                val name = entry.name
                if (name.startsWith('/') || name.contains('\\')) throw IOException("Invalid model path")
                val path = root.resolve(name).normalize()
                if (!path.startsWith(root)) throw IOException("Model path escapes its directory")
                if (entry.isDirectory) {
                    path.toFile().mkdirs()
                } else {
                    if (bytes + entry.size.coerceAtLeast(0) > MAX_ARCHIVE_BYTES) {
                        throw IOException("Model archive is too large")
                    }
                    path.parent?.toFile()?.mkdirs()
                    path.toFile().outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            context.ensureActive()
                            val read = zip.read(buffer)
                            if (read < 0) break
                            copied += read
                            bytes += read
                            if (copied > MAX_ARCHIVE_BYTES || bytes > MAX_ARCHIVE_BYTES) {
                                throw IOException("Model archive is too large")
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
    }

    private const val MAX_ENTRIES = 20_000
    private const val MAX_ARCHIVE_BYTES = 4L * 1024 * 1024 * 1024
}
