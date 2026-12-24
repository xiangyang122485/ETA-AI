package io.github.mangi.eta.agent.videogen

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

internal data class GeneratedVideoRecord(
    val id: String,
    val filePath: String,
    val mimeType: String,
    val bytes: Long,
)

internal object GeneratedVideoStore {
    private const val DIR_NAME = "generated_videos"
    private const val SHARE_CACHE_DIR = "shared_videos"
    private const val MAX_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L

    fun storageDir(context: Context): File =
        File(context.applicationContext.filesDir, DIR_NAME).apply { mkdirs() }

    fun saveGeneratedVideo(
        context: Context,
        tempFile: File,
        mimeType: String = "video/mp4",
        durationSeconds: Int = 0,
    ): GeneratedVideoRecord {
        val dir = storageDir(context)
        val ext = if (mimeType.contains("webm", true)) "webm" else "mp4"
        val id = "vid_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val target = File(dir, "$id.$ext")
        if (!tempFile.renameTo(target)) {
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
        }
        pruneOldFiles(dir, keepPath = target.absolutePath)
        return GeneratedVideoRecord(
            id = id,
            filePath = target.absolutePath,
            mimeType = mimeType.ifBlank { "video/mp4" },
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

    fun saveToSystemGallery(context: Context, filePath: String): Result<Uri> = runCatching {
        val source = File(filePath.removePrefix("file://"))
        if (!source.isFile) error("找不到生成的视频文件")
        val mimeType = if (source.extension.equals("webm", true)) "video/webm" else "video/mp4"
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "Eta_${timestamp}_${UUID.randomUUID().toString().take(4)}.${source.extension.ifBlank { "mp4" }}"
        val resolver = context.applicationContext.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Eta")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("无法创建系统视频条目")
        try {
            resolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            } ?: error("无法打开视频输出流")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (error: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    fun shareVideo(context: Context, filePath: String): Result<Unit> = runCatching {
        val source = File(filePath.removePrefix("file://"))
        if (!source.isFile) error("找不到生成的视频文件")
        val appContext = context.applicationContext
        val authority = "${appContext.packageName}.fileprovider"
        val cacheDir = File(appContext.cacheDir, SHARE_CACHE_DIR).apply { mkdirs() }
        cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(4)?.forEach { it.delete() }
        val ext = source.extension.ifBlank { "mp4" }
        val shareFile = File(cacheDir, "video_${System.currentTimeMillis()}.$ext")
        source.copyTo(shareFile, overwrite = true)
        val contentUri = FileProvider.getUriForFile(appContext, authority, shareFile)
        val mimeType = if (ext.equals("webm", true)) "video/webm" else "video/mp4"
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享生成视频").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }.onFailure { throwable ->
        AndroidAgentLogger.warn("GeneratedVideoStore share failed: type=${throwable.safeLogType()}")
    }
}