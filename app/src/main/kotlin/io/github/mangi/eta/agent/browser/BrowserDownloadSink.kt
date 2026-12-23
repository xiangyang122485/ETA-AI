package io.github.mangi.eta.agent.browser

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * 下载落点：先在公共 `Download/Eta` 里开一个 pending 文件，完成后再公开。
 *
 * Blob 桥与 HLS 合并共用这一份目录与命名规则，免得两条路写出不一样的位置。
 * MediaStore 不可用时退回应用自己的下载目录，文件至少留在本机。
 */
internal class BrowserDownloadSink private constructor(
    private val context: Context,
    val displayName: String,
    val mimeType: String,
    val output: OutputStream,
    val contentUri: Uri?,
    private val file: File?,
    val relativePath: String,
) {
    fun complete() {
        output.flush()
        output.close()
        contentUri?.let { uri ->
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            // 清不掉 pending 标记就等于文件永远不公开：宁可按失败处理，也别报“已下载”。
            if (context.contentResolver.update(uri, values, null, null) <= 0) {
                throw IOException("无法公开下载文件")
            }
        }
        file?.let { saved ->
            MediaScannerConnection.scanFile(context, arrayOf(saved.absolutePath), arrayOf(mimeType), null)
        }
    }

    fun discard() {
        runCatching { output.close() }
        contentUri?.let { uri -> runCatching { context.contentResolver.delete(uri, null, null) } }
        file?.let { saved -> runCatching { saved.delete() } }
    }

    companion object {
        fun open(context: Context, fileName: String?, mimeType: String?): BrowserDownloadSink {
            val mime = sanitizeMime(mimeType)
            val displayName = BrowserDownloadNames.withExtension(fileName?.takeIf { it.isNotBlank() }, mime)
            val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/Eta"
            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                val output = uri?.let { resolver.openOutputStream(it, "w") }
                if (uri != null && output != null) {
                    return BrowserDownloadSink(
                        context = context,
                        displayName = displayName,
                        mimeType = mime,
                        output = BufferedOutputStream(output),
                        contentUri = uri,
                        file = null,
                        relativePath = relativePath,
                    )
                }
                uri?.let { runCatching { resolver.delete(it, null, null) } }
            }
            val base = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
            val directory = File(base, "Eta").apply { mkdirs() }
            val uniqueName = BrowserDownloadNames.unique(directory, displayName)
            return BrowserDownloadSink(
                context = context,
                displayName = uniqueName,
                mimeType = mime,
                output = BufferedOutputStream(FileOutputStream(File(directory, uniqueName))),
                contentUri = null,
                file = File(directory, uniqueName),
                relativePath = "Android/data/${context.packageName}/files/Download/Eta",
            )
        }

        fun sanitizeMime(raw: String?): String {
            val value = raw.orEmpty().substringBefore(';').trim().lowercase()
                .replace(Regex("[^a-z0-9.+/+-]"), "")
            return value.ifBlank { "application/octet-stream" }.take(100)
        }
    }
}
