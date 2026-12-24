package io.github.mangi.eta.agent.audiogen

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

internal data class GeneratedAudioRecord(
    val id: String,
    val filePath: String,
    val mimeType: String,
    val bytes: Long,
)

internal object GeneratedAudioStore {
    private const val DIR_NAME = "generated_audio"
    private const val SHARE_CACHE_DIR = "shared_audio"
    private const val MAX_TOTAL_BYTES = 512L * 1024L * 1024L

    fun storageDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    fun saveGeneratedAudio(
        context: Context,
        tempFile: File,
        mimeType: String = "audio/mpeg",
    ): GeneratedAudioRecord {
        val dir = storageDir(context)
        val ext = when {
            mimeType.contains("wav", true) -> "wav"
            mimeType.contains("ogg", true) -> "ogg"
            else -> "mp3"
        }
        val id = "aud_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val target = File(dir, "$id.$ext")
        if (!tempFile.renameTo(target)) {
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
        }
        pruneOldFiles(dir, keepPath = target.absolutePath)
        return GeneratedAudioRecord(
            id = id,
            filePath = target.absolutePath,
            mimeType = if (mimeType.isBlank()) "audio/mpeg" else mimeType,
            bytes = target.length(),
        )
    }

    private fun pruneOldFiles(dir: File, keepPath: String) {
        val files = dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.lastModified() }
            ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_TOTAL_BYTES) return
        for (file in files) {
            if (total <= MAX_TOTAL_BYTES) break
            if (file.absolutePath == keepPath) continue
            val size = file.length()
            if (file.delete()) total -= size
        }
    }

    fun saveToSystemAudio(context: Context, filePath: String): Result<Uri> = runCatching {
        val source = File(filePath.removePrefix("file://"))
        if (!source.isFile) error("找不到生成的音频文件")
        val mimeType = mimeTypeForName(source.name)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "Eta_${timestamp}_${UUID.randomUUID().toString().take(4)}.${source.extension.ifBlank { "mp3" }}"
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Eta")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建系统音频条目")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            } ?: error("无法打开音频输出流")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun shareAudio(context: Context, filePath: String): Result<Unit> = runCatching {
        val source = File(filePath.removePrefix("file://"))
        if (!source.isFile) error("找不到生成的音频文件")
        val appContext = context.applicationContext
        val authority = "${appContext.packageName}.fileprovider"
        val cacheDir = File(appContext.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
        cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        val ext = source.extension.ifBlank { "mp3" }
        val shareFile = File(cacheDir, "audio_${System.currentTimeMillis()}.$ext")
        source.copyTo(shareFile, overwrite = true)
        val contentUri = FileProvider.getUriForFile(appContext, authority, shareFile)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeTypeForName(source.name)
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享生成音频").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }.onFailure { throwable ->
        AndroidAgentLogger.warn("GeneratedAudioStore share failed: type=${throwable.safeLogType()}")
    }

    private fun mimeTypeForName(name: String): String = when {
        name.endsWith(".wav", true) -> "audio/wav"
        name.endsWith(".ogg", true) -> "audio/ogg"
        else -> "audio/mpeg"
    }
}
