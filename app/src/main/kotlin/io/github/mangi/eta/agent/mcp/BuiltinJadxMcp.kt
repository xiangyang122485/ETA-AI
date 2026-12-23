package io.github.mangi.eta.agent.mcp

import android.content.Context
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.linux.linuxApkAnalysisReady
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 内置 JADX 反编译 MCP 服务器。
 *
 * JAR 不随安装包内置，由 Linux 环境页按需下载并校验固定指纹；省下约 37 MB 安装体积。
 * 运行所需的 JVM 由 APK 分析档提供。传输用 stdio、宿主用 Linux。
 */
internal object BuiltinJadxMcp {
    const val SERVER_ID = "builtin-jadx-mcp"
    private const val SERVER_NAME = "JADX 反编译"
    private const val GUEST_JAR_PATH = "/opt/eta/mcp/jadx-headless-mcp-0.7.1-all.jar"
    private const val JAR_SHA256 = "6e5eacf500b64292bfb73c49797c1958f6ee44646e43e868039ae7feb573ff75"
    private const val JAR_BYTES = 42_619_858L
    const val DOWNLOAD_BYTES = JAR_BYTES
    private const val JAR_URL =
        "https://github.com/1013503897/jadx-headless-mcp/releases/download/v0.7.1/jadx-headless-mcp-0.7.1-all.jar"

    /** GitHub 直连在部分网络不可用，优先走镜像；镜像返回错误页/半包时由逐条校验淘汰。 */
    private val JAR_URLS = listOf(
        "https://ghfast.top/$JAR_URL",
        "https://gh-proxy.com/$JAR_URL",
        "https://gh-proxy.net/$JAR_URL",
        JAR_URL,
    )
    private const val COMMAND = "java -jar $GUEST_JAR_PATH --transport stdio"

    suspend fun isJarReady(context: Context): Boolean = withContext(Dispatchers.IO) {
        jarFile(context)?.let { it.isFile && it.length() == JAR_BYTES && sha256(it) == JAR_SHA256 } == true
    }

    /** Linux 页手动触发；下载完成后才播种内置服务器。 */
    suspend fun downloadJar(
        context: Context,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean {
        val jar = jarFile(context) ?: return false
        val downloaded = withContext(Dispatchers.IO) {
            ensureJar(jar, onProgress)
        }
        if (!downloaded) return false
        seedIfNeeded(context)
        return true
    }

    suspend fun seedIfNeeded(context: Context) {
        val appContext = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(appContext)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(appContext, distribution)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) return
        if (!linuxApkAnalysisReady(rootfs)) return
        val jar = File(rootfs, GUEST_JAR_PATH.removePrefix("/"))
        if (!jar.isFile || jar.length() != JAR_BYTES || !withContext(Dispatchers.IO) { sha256(jar) == JAR_SHA256 }) return
        if (McpServerRepository.serverById(SERVER_ID) != null) return
        val draft = McpServerSetting(
            id = SERVER_ID,
            name = SERVER_NAME,
            url = "",
            transport = McpTransportKind.STDIO,
            command = COMMAND,
            processHost = McpProcessHost.LINUX,
            protocolMode = McpProtocolMode.AUTO,
            authorizationType = McpAuthorizationType.NONE,
        )
        val discovered = runCatching {
            McpServerManager.discover(draft, bearerToken = null)
        }.getOrElse { failure ->
            AndroidAgentLogger.warn(
                "builtin jadx mcp action=discover outcome=failed type=${failure.safeLogType()}",
            )
            return
        }
        val added = McpServerRepository.add(discovered, bearerToken = "")
        McpServerRepository.setAllToolsEnabled(added.id, true)
        AndroidAgentLogger.info(
            "builtin jadx mcp action=seed outcome=succeeded tools=${added.tools.size}",
        )
    }

    private fun jarFile(context: Context): File? {
        val appContext = context.applicationContext
        val distribution = LinuxEnvironmentSettingsRepository.current(appContext)
        val rootfs = LinuxEnvironmentPaths.rootfsDir(appContext, distribution)
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs.absolutePath)) return null
        if (!linuxApkAnalysisReady(rootfs)) return null
        return File(rootfs, GUEST_JAR_PATH.removePrefix("/"))
    }

    private fun ensureJar(
        target: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Boolean {
        if (target.isFile && target.length() == JAR_BYTES && sha256(target) == JAR_SHA256) return true
        return runCatching {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            // 每个源单独下载并校验；镜像返回 200 的错误页或半包时继续尝试下一个。
            for (url in JAR_URLS) {
                temp.delete()
                if (!download(url, temp, onProgress)) {
                    temp.delete()
                    continue
                }
                if (temp.length() != JAR_BYTES || sha256(temp) != JAR_SHA256) {
                    temp.delete()
                    continue
                }
                if (target.exists()) target.delete()
                if (temp.renameTo(target)) return true
                temp.delete()
            }
            false
        }.getOrElse { failure ->
            AndroidAgentLogger.warn(
                "builtin jadx mcp action=download outcome=failed type=${failure.safeLogType()}",
            )
            false
        }
    }

    private fun download(
        url: String,
        target: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): Boolean = runCatching {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Eta")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) {
                false
            } else {
                val total = connection.contentLengthLong.takeIf { it > 0 } ?: -1L
                var downloaded = 0L
                onProgress(0, total)
                connection.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                    }
                }
                true
            }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}