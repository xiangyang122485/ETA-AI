package io.github.mangi.eta.agent.terminal.linux

import io.github.mangi.eta.BuildConfig
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.AgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import io.github.mangi.eta.agent.terminal.TermuxPackageIndex

internal data class VerifiedArtifact(
    val id: String,
    val version: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    /** 在官方地址前尝试的镜像；镜像只改变传输路径，完整大小和摘要校验仍以制品清单为准。 */
    val preferredUrls: List<String> = emptyList(),
    val fallbackUrls: List<String> = emptyList(),
)

internal class VerifiedArtifactDownloader(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val logger: AgentLogger = AndroidAgentLogger,
) {
    suspend fun download(
        artifact: VerifiedArtifact,
        target: File,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Boolean {
        target.parentFile?.mkdirs()
        val source = TermuxPackageIndex.refreshed(artifact)
        if (verify(source, target)) return true
        val candidates = (source.preferredUrls + source.url + source.fallbackUrls).distinct()
        for ((attempt, url) in candidates.withIndex()) {
            target.delete()
            if (downloadOnce(source, target, url, attempt + 1, onProgress)) return true
        }
        target.delete()
        return false
    }

    private suspend fun downloadOnce(
        artifact: VerifiedArtifact,
        target: File,
        url: String,
        attempt: Int,
        onProgress: suspend (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): Boolean {
        // Tuna/USTC 的 Termux 镜像会拦掉 OkHttp 默认 UA（403），"名称/版本" 形式两边都放行。
        val request = Request.Builder().url(url).get().header("User-Agent", USER_AGENT).build()
        AndroidAgentLogger.debug {
            "Verified artifact attempt id=${artifact.id} attempt=$attempt url=$url " +
                "size=${artifact.sizeBytes} sha=${artifact.sha256}"
        }
        val valid = try {
            httpClient.newCall(request).execute().use responseUse@ { response ->
                if (!response.isSuccessful) {
                    logger.warn(
                        "Verified artifact action=download id=${artifact.id} attempt=$attempt " +
                            "outcome=failed httpCode=${response.code}",
                    )
                    return@responseUse false
                }
                val declaredLength = response.body.contentLength()
                if (declaredLength > artifact.sizeBytes) return@responseUse false
                val digest = MessageDigest.getInstance("SHA-256")
                var bytesRead = 0L
                var lastReported = 0L
                var tooLarge = false
                target.outputStream().buffered().use { output ->
                    response.body.byteStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            coroutineContext.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytesRead += count.toLong()
                            if (bytesRead > artifact.sizeBytes) {
                                tooLarge = true
                                break
                            }
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            if (bytesRead - lastReported >= PROGRESS_INTERVAL_BYTES) {
                                lastReported = bytesRead
                                onProgress(bytesRead, artifact.sizeBytes)
                            }
                        }
                    }
                }
                if (tooLarge) return@responseUse false
                val actualSha256 = digest.digest().toHexString()
                val accepted = bytesRead == artifact.sizeBytes && actualSha256 == artifact.sha256
                logger.info(
                    "Verified artifact action=download id=${artifact.id} attempt=$attempt " +
                        "outcome=${if (accepted) "succeeded" else "rejected"} bytes=$bytesRead",
                )
                AndroidAgentLogger.debug {
                    "Verified artifact result id=${artifact.id} attempt=$attempt accepted=$accepted " +
                        "bytes=$bytesRead expected=${artifact.sizeBytes} sha=$actualSha256 url=$url"
                }
                accepted
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (throwable: Throwable) {
            logger.warn(
                "Verified artifact action=download id=${artifact.id} attempt=$attempt outcome=failed " +
                    "errorType=${throwable.safeLogType()}",
            )
            false
        }
        return valid
    }

    fun verify(artifact: VerifiedArtifact, file: File): Boolean {
        if (!file.isFile || file.length() != artifact.sizeBytes) return false
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().toHexString() == artifact.sha256
        }.getOrDefault(false)
    }

    companion object {
        private const val PROGRESS_INTERVAL_BYTES = 256L * 1024L
        internal val USER_AGENT = "Eta/" + BuildConfig.VERSION_NAME

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.MINUTES)
                .build()
    }
}

private fun ByteArray.toHexString(): String =
    joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
