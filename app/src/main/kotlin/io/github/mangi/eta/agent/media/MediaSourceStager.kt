package io.github.mangi.eta.agent.media

import android.content.Context
import android.net.Uri
import io.github.mangi.eta.agent.device.BoundedFileCopy
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.Base64

/** 媒体源的类型：绝对路径，或系统相册/已授权的 content URI。 */
internal enum class MediaSourceKind {
    File,
    ContentUri,
}

/**
 * 一份已经确认"当前进程读得到"的媒体。
 *
 * [file] 与 [uri] 恰好有一个非空：前者按路径读，后者只能经 ContentResolver 读。
 * [temporaryFile] 非空时归调用方删除——那是本类为避免整份文件重复搬运而建的缓存副本。
 * [route] 是给日志看的落地方式，不参与任何判断。
 */
internal data class StagedMedia(
    val file: File?,
    val uri: Uri?,
    val temporaryFile: File?,
    val route: String,
)

/** 落地为什么失败。错误码与文案由调用方决定：同一件事在图片工具和媒体工具上要各说各的话。 */
internal enum class StageFailure {
    TemporaryFileFailed,
    NoReadableRoute,
    SourceMissing,
    TooLarge,
    StageFailed,
    Unreadable,
}

internal sealed interface StageOutcome {
    data class Ready(val staged: StagedMedia) : StageOutcome
    data class Failed(val reason: StageFailure) : StageOutcome
}

/**
 * 把用户给定的媒体路径落到"读得到"的形式。
 *
 * 三条路由按代价从低到高排：应用身份原位读 → 应用身份复制进缓存 → 特权通道 `cp` 落地 →
 * 同一条通道 base64 带回。后两条的存在理由不同：
 * adb 的 shell 写进我们外部缓存目录的文件，应用侧读得到读不到取决于这台机器的挂载；
 * base64 只依赖通道能读源文件，不依赖落地权限。
 *
 * 图片工具与抽帧工具共用这一份判定，避免以后修了其中一条路由、另一条还在原地。
 */
internal class MediaSourceStager(
    private val context: Context,
    private val root: BoundedRootCommandExecutor,
    private val rootAvailable: () -> Boolean = { RootAccess.isGranted },
    private val logger: AgentLogger = AndroidAgentLogger,
) {
    /**
     * @param allowInPlace 源文件本身可读时是否直接交出去。视频按整份复制的代价太高，只有解码器能就地读的
     *                     场景才开；图片走复制，保持读字节那条路的原有行为。
     * @param maxCopyBytes 逐块 base64 带回的上限：这一条按 1 MiB 一趟往返，趟数是文件大小的函数，
     *                     所以它比下面两条的上限都低一档。
     * @param appCopyMaxBytes 应用身份复制进缓存的上限：一次本地流复制，成本只与大小线性相关。
     *                        文档必须落到文件才可解析，这一档决定了一份多大的相册文件读得进来。
     * @param channelMaxBytes `cp` 落地时的上限，视频比图片宽
     */
    fun stage(
        source: String,
        kind: MediaSourceKind,
        temporaryPrefix: String,
        temporarySuffix: String,
        allowInPlace: Boolean,
        maxCopyBytes: Long,
        channelMaxBytes: Long = maxCopyBytes,
        appCopyMaxBytes: Long = maxCopyBytes,
    ): StageOutcome {
        if (allowInPlace) {
            inPlace(source, kind)?.let { staged -> return StageOutcome.Ready(staged) }
        }
        val temporaryFile = runCatching {
            File.createTempFile(temporaryPrefix, temporarySuffix, cacheDirectory())
        }.getOrElse { return StageOutcome.Failed(StageFailure.TemporaryFileFailed) }
        try {
            if (!allowInPlace && copyAsApp(source, kind, temporaryFile, appCopyMaxBytes)) {
                return StageOutcome.Ready(
                    StagedMedia(
                        file = temporaryFile,
                        uri = null,
                        temporaryFile = temporaryFile,
                        route = ROUTE_APP,
                    ),
                )
            }
            if (!rootAvailable()) {
                temporaryFile.delete()
                return StageOutcome.Failed(StageFailure.NoReadableRoute)
            }
            val copyResult = root.execute(
                channelCopyCommand(source, kind, temporaryFile, channelMaxBytes),
                timeoutMillis = CHANNEL_TIMEOUT_MS,
                maxOutputBytes = 8 * 1024,
            )
            if (copyResult.ok && temporaryFile.canRead()) {
                return StageOutcome.Ready(
                    StagedMedia(
                        file = temporaryFile,
                        uri = null,
                        temporaryFile = temporaryFile,
                        route = ROUTE_CHANNEL_CP,
                    ),
                )
            }
            if (stageOverChannel(source, kind, temporaryFile, maxCopyBytes)) {
                return StageOutcome.Ready(
                    StagedMedia(
                        file = temporaryFile,
                        uri = null,
                        temporaryFile = temporaryFile,
                        route = ROUTE_CHANNEL_BASE64,
                    ),
                )
            }
            logger.info(
                "Agent media stage outcome=failed route=$ROUTE_CHANNEL_CP exit=${copyResult.exitCode} sourceKind=${kind.name}",
            )
            temporaryFile.delete()
            return StageOutcome.Failed(copyFailure(copyResult))
        } catch (_: BoundedFileCopy.TooLargeException) {
            temporaryFile.delete()
            return StageOutcome.Failed(StageFailure.TooLarge)
        }
    }

    private fun inPlace(source: String, kind: MediaSourceKind): StagedMedia? = when (kind) {
        MediaSourceKind.File -> File(source)
            .takeIf { it.isFile && it.canRead() }
            ?.let { file ->
                StagedMedia(file = file, uri = null, temporaryFile = null, route = ROUTE_IN_PLACE)
            }
        MediaSourceKind.ContentUri -> runCatching {
            val uri = Uri.parse(source)
            context.contentResolver.openInputStream(uri)?.close()
            StagedMedia(file = null, uri = uri, temporaryFile = null, route = ROUTE_IN_PLACE)
        }.getOrNull()
    }

    private fun copyAsApp(
        source: String,
        kind: MediaSourceKind,
        destination: File,
        maxBytes: Long,
    ): Boolean = try {
        val input = when (kind) {
            MediaSourceKind.File -> File(source).takeIf { it.isFile && it.canRead() }?.inputStream()
            MediaSourceKind.ContentUri -> context.contentResolver.openInputStream(Uri.parse(source))
        }
        if (input == null) {
            false
        } else {
            input.use { sourceStream ->
                destination.outputStream().use { target ->
                    BoundedFileCopy.copy(sourceStream, target, maxBytes)
                }
            }
            true
        }
    } catch (tooLarge: BoundedFileCopy.TooLargeException) {
        throw tooLarge
    } catch (interrupted: InterruptedIOException) {
        throw interrupted
    } catch (_: SecurityException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun channelCopyCommand(
        source: String,
        kind: MediaSourceKind,
        destination: File,
        maxBytes: Long,
    ): String = when (kind) {
        MediaSourceKind.File -> "[ -f ${shellQuote(source)} ] || exit 21; " +
            "[ \"$(stat -c %s ${shellQuote(source)})\" -le $maxBytes ] || exit 22; " +
            "cp ${shellQuote(source)} ${shellQuote(destination.absolutePath)} || exit 23"
        MediaSourceKind.ContentUri -> "content read --uri ${shellQuote(source)} 2>/dev/null | " +
            "head -c ${maxBytes + 1L} > ${shellQuote(destination.absolutePath)} && " +
            "[ \"$(stat -c %s ${shellQuote(destination.absolutePath)})\" -le $maxBytes ]"
    }

    private fun copyFailure(result: BoundedRootCommandExecutor.Result): StageFailure = when (result.exitCode) {
        21 -> StageFailure.SourceMissing
        22 -> StageFailure.TooLarge
        23 -> StageFailure.StageFailed
        else -> StageFailure.Unreadable
    }

    /**
     * 不落地、直接把字节经同一条特权通道带回来。
     *
     * 用于 `cp` 成功但应用侧读不到的挂载：那种目录下文件的属主是通道身份（本机实测 shell），
     * 能不能读由这台机器的挂载决定；base64 只依赖通道能读源文件，不依赖落地权限。
     */
    private fun stageOverChannel(
        source: String,
        kind: MediaSourceKind,
        destination: File,
        maxBytes: Long,
    ): Boolean {
        val bytes = when (kind) {
            MediaSourceKind.File -> readFileOverChannel(source, maxBytes)
            MediaSourceKind.ContentUri -> readContentUriOverChannel(source)
        }
        if (bytes == null || bytes.isEmpty() || bytes.size.toLong() > maxBytes) return false
        return runCatching {
            destination.outputStream().use { it.write(bytes) }
            destination.canRead()
        }.getOrDefault(false)
    }

    /** 一次往返的 stdout 封顶 2 MiB，所以每块只取 1 MiB 原文；12 MiB 的图最多 12 趟。 */
    private fun readFileOverChannel(source: String, maxBytes: Long): ByteArray? {
        val size = root.execute(
            "[ -f ${shellQuote(source)} ] || exit 21; stat -c %s ${shellQuote(source)}",
            timeoutMillis = CHANNEL_TIMEOUT_MS,
            maxOutputBytes = 32,
        ).stdout.trim().toLongOrNull()
        if (size == null || size <= 0L || size > maxBytes) return null
        val collected = ByteArrayOutputStream(size.toInt())
        val blocks = ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        for (block in 0 until blocks) {
            val chunk = root.execute(
                "dd if=${shellQuote(source)} bs=$CHUNK_BYTES skip=$block count=1 2>/dev/null | base64",
                timeoutMillis = CHANNEL_TIMEOUT_MS,
                maxOutputBytes = CHANNEL_OUTPUT_BUDGET,
            )
            if (!chunk.ok || chunk.truncated) return null
            val decoded = decodeBase64(chunk.stdout) ?: return null
            collected.write(decoded)
        }
        return collected.toByteArray().takeIf { it.size.toLong() == size }
    }

    private fun readContentUriOverChannel(source: String): ByteArray? {
        val result = root.execute(
            "content read --uri ${shellQuote(source)} 2>/dev/null | base64",
            timeoutMillis = CHANNEL_TIMEOUT_MS,
            maxOutputBytes = CHANNEL_OUTPUT_BUDGET,
        )
        if (!result.ok || result.truncated) return null
        return decodeBase64(result.stdout)
    }

    /** 通道返回的 base64 里带换行（toybox 每 76 字符折一行），MIME 解码器会直接忽略。 */
    private fun decodeBase64(text: String): ByteArray? =
        runCatching { Base64.getMimeDecoder().decode(text) }.getOrNull()

    private fun cacheDirectory(): File =
        context.externalCacheDir
            ?.takeIf { it.isDirectory || it.mkdirs() }
            ?: context.cacheDir

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        /** 单次搬运动作（拷贝/编码）的预算：大视频分段拷贝常在 15 秒之后才完成。 */
        const val CHANNEL_TIMEOUT_MS = 60_000L

        // 执行器对 stdout 的硬顶就是 2 MiB，超过即标记截断并拒绝，不猜半张图片。
        const val CHANNEL_OUTPUT_BUDGET = 2 * 1024 * 1024
        const val CHUNK_BYTES = 1024 * 1024L

        const val ROUTE_IN_PLACE = "in_place"
        const val ROUTE_APP = "app"
        const val ROUTE_CHANNEL_CP = "channel_cp"
        const val ROUTE_CHANNEL_BASE64 = "channel_base64"
    }
}
