package io.github.mangi.eta.agent.voice.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.mangi.eta.agent.voice.audio.SpeechErrorCode
import io.github.mangi.eta.agent.voice.audio.SpeechFailure

internal data class LocalSpeechModelStatus(
    val installed: Boolean = false,
    val downloading: Boolean = false,
    val downloadedBytes: Long = 0,
    val totalBytes: Long = 0,
    val error: String? = null,
)

internal class LocalSpeechModelManager(private val context: Context) {
    private val root = File(context.filesDir, "speech_models")
    private val mutex = Mutex()
    private val mutableStatus = MutableStateFlow<Map<String, LocalSpeechModelStatus>>(emptyMap())

    init {
        LocalSpeechModelCatalog.loadUserModels(root)
    }

    fun specs(kind: SpeechModelKind): List<LocalSpeechModelSpec> =
        (if (kind == SpeechModelKind.ASR) LocalSpeechModelCatalog.asr else LocalSpeechModelCatalog.tts) +
            LocalSpeechModelCatalog.userSpecs(kind)

    fun status(id: String): Flow<LocalSpeechModelStatus> = mutableStatus.map { statuses ->
        statuses[id] ?: LocalSpeechModelStatus()
    }

    fun directory(id: String): File = File(root, id)

    fun installed(id: String): Boolean {
        val spec = LocalSpeechModelCatalog.spec(id) ?: return false
        return installed(spec)
    }

    private fun installed(spec: LocalSpeechModelSpec): Boolean = directory(spec.id).let {
        it.isDirectory && nativeModelFilesPresent(spec, it)
    }

    private fun updateStatus(id: String, status: LocalSpeechModelStatus) {
        mutableStatus.value = mutableStatus.value + (id to status)
    }

    suspend fun install(id: String) = mutex.withLock {
        val spec = LocalSpeechModelCatalog.spec(id) ?: return@withLock
        if (spec.imported) return@withLock
        updateStatus(id, LocalSpeechModelStatus(downloading = true, totalBytes = 1))
        try {
            withContext(Dispatchers.IO) {
                val target = directory(id)
                LocalSpeechModelInstaller.install(context, target, spec) { downloaded, total ->
                    updateStatus(id, LocalSpeechModelStatus(
                        downloading = true,
                        downloadedBytes = downloaded,
                        totalBytes = total,
                    ))
                }
                File(target, ".eta-installed").writeText("1")
            }
            updateStatus(id, LocalSpeechModelStatus(installed = true))
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            updateStatus(id, LocalSpeechModelStatus(error = error.message ?: "模型安装失败"))
        }
    }

    /** 解包并识别用户选中的归档；失败抛异常，成功返回待确认的导入。 */
    suspend fun prepareImport(uri: Uri): PendingSpeechModelImport {
        val displayName = withContext(Dispatchers.IO) { displayName(uri) }
        return LocalSpeechModelImporter.prepare(context, root, uri, displayName)
    }

    suspend fun commitImport(
        pending: PendingSpeechModelImport,
        family: SpeechModelFamily,
        name: String,
    ): LocalSpeechModelSpec = mutex.withLock {
        val entry = LocalSpeechModelImporter.commit(pending, family, name)
        try {
            UserSpeechModelRegistry.save(root, UserSpeechModelRegistry.load(root) + entry)
            LocalSpeechModelCatalog.reloadUserModels(root)
            LocalSpeechModelCatalog.spec(entry.id) ?: error("Imported model is not visible")
        } catch (error: Throwable) {
            File(root, entry.id).deleteRecursively()
            throw error
        }
    }

    fun discardImport(pending: PendingSpeechModelImport) {
        LocalSpeechModelImporter.discard(pending)
    }

    private fun displayName(uri: Uri): String {
        val resolved = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                    } else {
                        null
                    }
                }
        }.getOrNull()
        return resolved?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: "imported-model"
    }

    suspend fun delete(id: String) = mutex.withLock {
        withContext(Dispatchers.IO) {
            directory(id).deleteRecursively()
        }
        if (LocalSpeechModelCatalog.spec(id)?.imported == true) {
            UserSpeechModelRegistry.save(
                root,
                UserSpeechModelRegistry.load(root).filterNot { it.id == id },
            )
            LocalSpeechModelCatalog.reloadUserModels(root)
        }
        updateStatus(id, LocalSpeechModelStatus())
    }

    fun refresh(id: String) {
        val spec = LocalSpeechModelCatalog.spec(id) ?: return
        if (mutableStatus.value[id]?.downloading == true) return
        updateStatus(id, LocalSpeechModelStatus(installed = installed(spec)))
    }

    fun requireAsr(id: String): File = require(id, SpeechModelKind.ASR, "本地识别模型尚未安装，请先在语音设置 → 模型下载中下载")

    fun requireTts(id: String): File = require(id, SpeechModelKind.TTS, "本地朗读模型尚未安装，请先在语音设置 → 音色下载中下载")

    private fun require(id: String, kind: SpeechModelKind, message: String): File {
        val spec = LocalSpeechModelCatalog.spec(id, kind)
            ?: throw SpeechFailure(SpeechErrorCode.CONFIGURATION, message)
        if (!installed(spec)) throw SpeechFailure(SpeechErrorCode.CONFIGURATION, message)
        return directory(id)
    }
}

internal fun nativeModelFilesPresent(spec: LocalSpeechModelSpec, directory: File): Boolean =
    spec.files.all { File(directory, it).isFile } && spec.dirs.all { File(directory, it).isDirectory }
