package io.github.mangi.eta.agent.voice.local

import android.content.Context
import android.os.StatFs
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifactDownloader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure

internal object LocalSpeechModelInstaller {
    private val installMutex = Mutex()

    suspend fun install(
        context: Context,
        target: File,
        spec: LocalSpeechModelSpec,
        onProgress: suspend (Long, Long) -> Unit,
    ) = installMutex.withLock {
        val artifact = spec.artifact ?: throw IOException("Imported models are not downloadable")
        val archiveArtifact = artifact.archive
        val parent = target.parentFile ?: throw IOException("Model directory has no parent")
        parent.mkdirs()
        val suffix = UUID.randomUUID()
        val staging = File(parent, ".${target.name}.staging.$suffix")
        val normalized = File(parent, ".${target.name}.normalized.$suffix")
        val archive = File(parent, ".${target.name}.download.$suffix")
        ensureStorage(parent, target, archiveArtifact.sizeBytes + (artifact.extraFile?.sizeBytes ?: 0L))
        try {
            val accepted = VerifiedArtifactDownloader().download(archiveArtifact, archive, onProgress)
            if (!accepted) throw IOException("Model download failed verification")
            staging.mkdirs()
            extractArchive(archive, archiveArtifact.fileName, staging, currentCoroutineContext())
            normalize(staging, normalized, currentCoroutineContext())
            artifact.extraFile?.let { extra ->
                val extraArchive = File(parent, ".${target.name}.extra.$suffix")
                try {
                    if (!VerifiedArtifactDownloader().download(extra, extraArchive, onProgress)) {
                        throw IOException("Model dependency download failed verification")
                    }
                    extraArchive.copyTo(File(staging, extra.fileName), overwrite = true)
                } finally {
                    extraArchive.delete()
                }
            }
            if (!nativeModelFilesPresent(spec, staging)) {
                throw SpeechFailure(SpeechErrorCode.STORAGE, "模型文件不完整，请重新下载")
            }
            currentCoroutineContext().ensureActive()
            if (target.exists()) target.deleteRecursively()
            if (!staging.renameTo(target)) throw IOException("Could not activate model")
        } finally {
            archive.delete()
            staging.deleteRecursively()
            normalized.deleteRecursively()
        }
    }

    private fun ensureStorage(parent: File, target: File, downloadBytes: Long) {
        val available = StatFs(parent.absolutePath).availableBytes
        val required = downloadBytes + EXTRACTION_HEADROOM_BYTES
        if (available < required) {
            throw SpeechFailure(SpeechErrorCode.STORAGE, "设备剩余空间不足，无法下载并安装语音模型")
        }
        val retained = directorySize(parent) - directorySize(target)
        if (retained + MAX_MODEL_BYTES > MAX_MODEL_STORAGE_BYTES) {
            throw SpeechFailure(SpeechErrorCode.STORAGE, "本地语音模型存储已达上限，请先卸载不再使用的模型")
        }
    }

    private fun directorySize(root: File): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun normalize(staging: File, normalized: File, context: CoroutineContext) {
        context.ensureActive()
        val entries = staging.listFiles().orEmpty()
        if (entries.size != 1 || !entries.single().isDirectory) return
        val top = entries.single()
        if (normalized.exists()) normalized.deleteRecursively()
        if (!top.renameTo(normalized)) throw IOException("Could not normalize model directory")
        staging.delete()
        staging.mkdirs()
        normalized.listFiles().orEmpty().forEach {
            context.ensureActive()
            if (!it.renameTo(File(staging, it.name))) throw IOException("Could not normalize model files")
        }
    }

    internal fun extractArchive(archive: File, fileName: String, target: File, context: CoroutineContext = EmptyCoroutineContext) {
        archive.inputStream().buffered().use { raw ->
            val input = if (fileName.endsWith(".tar.bz2")) BZip2CompressorInputStream(raw) else GzipCompressorInputStream(raw)
            extract(input, target, context)
        }
    }

    internal fun extract(input: InputStream, target: File, context: CoroutineContext = EmptyCoroutineContext) {
        val root = target.canonicalFile.toPath()
        var files = 0
        var bytes = 0L
        TarArchiveInputStream(input).use { archive ->
            while (true) {
                context.ensureActive()
                val entry = archive.nextEntry ?: break
                if (++files > 20_000) throw IOException("Too many model files")
                val path = resolveEntry(root, entry)
                if (entry.isDirectory) {
                    path.toFile().mkdirs()
                } else if (entry.isSymbolicLink || entry.isLink) {
                    throw IOException("Model links are not allowed")
                } else if (entry.isFile) {
                    bytes += entry.size.coerceAtLeast(0)
                    if (bytes > MAX_MODEL_BYTES) throw IOException("Model archive is too large")
                    path.parent?.toFile()?.mkdirs()
                    path.toFile().outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            context.ensureActive()
                            val read = archive.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            copied += read
                            if (copied > MAX_MODEL_BYTES - (bytes - entry.size.coerceAtLeast(0))) {
                                throw IOException("Model archive is too large")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun resolveEntry(root: java.nio.file.Path, entry: TarArchiveEntry): java.nio.file.Path {
        if (entry.name.startsWith('/') || entry.name.contains('\\')) throw IOException("Invalid model path")
        val path = root.resolve(entry.name).normalize()
        if (!path.startsWith(root)) throw IOException("Model path escapes its directory")
        return path
    }

    private const val MAX_MODEL_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_MODEL_STORAGE_BYTES = 8L * 1024 * 1024 * 1024
    private const val EXTRACTION_HEADROOM_BYTES = 512L * 1024 * 1024
}
