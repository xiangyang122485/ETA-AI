package io.github.mangi.eta.agent.frida

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.tukaani.xz.XZInputStream

/**
 * 注入资产。`manifest.json` 由 `tools/frida/build.sh` 与三份资产一起生成，
 * 读取时按它核对字节数与前缀哈希：装包被截断或版本错配时要报出资产名，不能让重打包流程带着坏字节继续往下走。
 *
 * gadget 约 24 MB，不再打进 APK：由 Linux 环境页按需下载官方 17.23.3 arm64 包，
 * 解压后按 manifest 的长度与摘要校验，缓存在应用私有目录。
 */
internal object FridaAssets {
    const val AGENT = "frida/agent.js"
    const val BOOTSTRAP = "frida/bootstrap.dex"
    const val GADGET = "frida/libgadget.so"
    private const val MANIFEST = "frida/manifest.json"
    private const val GADGET_VERSION = "17.23.3"
    private const val GADGET_RELEASE_FILE = "frida-gadget-$GADGET_VERSION-android-arm64.so.xz"
    private const val GADGET_URL =
        "https://github.com/frida/frida/releases/download/$GADGET_VERSION/$GADGET_RELEASE_FILE"
    /** GitHub 直连在部分网络不可用，优先走镜像；镜像返回错误页/半包时由逐条校验淘汰。 */
    private val GADGET_URLS = listOf(
        "https://ghfast.top/$GADGET_URL",
        "https://gh-proxy.com/$GADGET_URL",
        "https://gh-proxy.net/$GADGET_URL",
        GADGET_URL,
    )

    internal data class Entry(val size: Long, val sha256: String)

    class AssetException(val code: String, message: String) : Exception(message)

    @Volatile
    private var manifestCache: Map<String, Entry>? = null

    fun read(context: Context, name: String): ByteArray {
        if (name == GADGET) {
            val entry = gadgetEntry(context)
            val cache = gadgetCache(context)
            if (!cache.isFile || !matches(cache, entry)) {
                throw AssetException("FRIDA_ASSET_NOT_DOWNLOADED", "Frida 注入组件尚未下载，请到 Linux 环境页下载后再试")
            }
            return cache.readBytes()
        }
        val bytes = try {
            context.assets.open(name).use { it.readBytes() }
        } catch (missing: IOException) {
            throw AssetException("FRIDA_ASSET_MISSING", "缺少注入资产 $name，请重新安装完整应用包")
        }
        val entry = manifest(context)[name.removePrefix("frida/")]
            ?: throw AssetException("FRIDA_ASSET_UNLISTED", "注入资产 $name 没有登记在 manifest.json，请重新生成资产")
        if (entry.size != bytes.size.toLong()) {
            throw AssetException(
                "FRIDA_ASSET_CORRUPT",
                "注入资产 $name 长度不符：预期 ${entry.size} 字节，实际 ${bytes.size} 字节",
            )
        }
        val actual = sha256(bytes)
        if (!actual.equals(entry.sha256, ignoreCase = true)) {
            throw AssetException("FRIDA_ASSET_CORRUPT", "注入资产 $name 摘要不符：预期 ${entry.sha256}，实际 $actual")
        }
        return bytes
    }

    /**
     * 流式落盘并在读完后核对长度与摘要；gadget 有 25 MB，不为它整块进内存。
     * 校验失败时删掉半成品，避免后续流程把坏字节打进注入包。
     */
    fun copyTo(context: Context, name: String, target: File): Long {
        if (name == GADGET) return copyGadget(context, target)
        val entry = manifest(context)[name.removePrefix("frida/")]
            ?: throw AssetException("FRIDA_ASSET_UNLISTED", "注入资产 $name 没有登记在 manifest.json，请重新生成资产")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        target.parentFile?.mkdirs()
        try {
            context.assets.open(name).use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        total += read
                    }
                }
            }
        } catch (failure: IOException) {
            target.delete()
            throw AssetException(
                "FRIDA_ASSET_MISSING",
                "读取注入资产 $name 失败：${failure.message ?: failure.javaClass.simpleName}",
            )
        }
        val actual = hex(digest.digest())
        if (total != entry.size || !actual.equals(entry.sha256, ignoreCase = true)) {
            target.delete()
            throw AssetException(
                "FRIDA_ASSET_CORRUPT",
                "注入资产 $name 校验失败：预期 ${entry.size} 字节/${entry.sha256}，实际 $total 字节/$actual",
            )
        }
        return total
    }

    suspend fun isGadgetReady(context: Context): Boolean = withContext(Dispatchers.IO) {
        val entry = gadgetEntry(context)
        val cache = gadgetCache(context)
        cache.isFile && matches(cache, entry)
    }

    fun gadgetDownloadBytes(context: Context): Long = gadgetEntry(context).size

    /** Linux 页手动触发；下载 xz 后解压，并按 manifest 校验长度与 SHA-256。 */
    suspend fun downloadGadget(
        context: Context,
        onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> },
    ): Boolean = withContext(Dispatchers.IO) {
        val entry = gadgetEntry(context)
        val target = gadgetCache(context)
        if (target.isFile && matches(target, entry)) return@withContext true
        target.parentFile?.mkdirs()
        val archive = File(context.cacheDir, GADGET_RELEASE_FILE)
        val temp = File(target.parentFile, target.name + ".tmp")
        // 每个源单独下载、解压并校验；任一环节失败就换下一个源。
        for (url in GADGET_URLS) {
            archive.delete()
            temp.delete()
            if (!downloadFile(url, archive, onProgress)) {
                archive.delete()
                continue
            }
            val verified = runCatching { extractAndVerify(archive, temp, entry) }.getOrDefault(false)
            archive.delete()
            if (!verified) {
                temp.delete()
                continue
            }
            if (target.exists()) target.delete()
            if (temp.renameTo(target)) return@withContext true
            temp.delete()
        }
        return@withContext false
    }

    /** 解压 xz 到 [temp]，边写边算摘要；长度或 SHA 不符返回 false。 */
    private fun extractAndVerify(archive: File, temp: File, entry: Entry): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        XZInputStream(BufferedInputStream(archive.inputStream())).use { input ->
            FileOutputStream(temp).use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    total += read
                }
            }
        }
        val actual = hex(digest.digest())
        return total == entry.size && actual.equals(entry.sha256, ignoreCase = true)
    }

    private fun copyGadget(context: Context, target: File): Long {
        val entry = gadgetEntry(context)
        val cache = gadgetCache(context)
        if (!cache.isFile || !matches(cache, entry)) {
            throw AssetException("FRIDA_ASSET_NOT_DOWNLOADED", "Frida 注入组件尚未下载，请到 Linux 环境页下载后再试")
        }
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        target.parentFile?.mkdirs()
        cache.inputStream().use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                    total += read
                }
            }
        }
        val actual = hex(digest.digest())
        if (total != entry.size || !actual.equals(entry.sha256, ignoreCase = true)) {
            target.delete()
            throw AssetException(
                "FRIDA_ASSET_CORRUPT",
                "注入组件校验失败：预期 ${entry.size} 字节/${entry.sha256}，实际 $total 字节/$actual",
            )
        }
        return total
    }

    private fun gadgetCache(context: Context): File = File(context.filesDir, "frida/libgadget.so")

    private fun gadgetEntry(context: Context): Entry =
        manifest(context)["libgadget.so"]
            ?: throw AssetException("FRIDA_ASSET_UNLISTED", "manifest.json 里没有 libgadget.so")

    private fun matches(file: File, entry: Entry): Boolean =
        file.length() == entry.size && sha256File(file).equals(entry.sha256, ignoreCase = true)

    private fun downloadFile(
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
            if (connection.responseCode !in 200..299) {
                false
            } else {
                val total = connection.contentLengthLong.takeIf { it > 0 } ?: -1L
                var downloaded = 0L
                onProgress(0, total)
                connection.inputStream.use { input ->
                    FileOutputStream(target).use { output ->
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

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return hex(digest.digest())
    }

    fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(digest: ByteArray): String {
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) out.append(String.format("%02x", byte.toInt() and 0xff))
        return out.toString()
    }

    private fun manifest(context: Context): Map<String, Entry> {
        manifestCache?.let { return it }
        val text = try {
            context.assets.open(MANIFEST).use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (missing: IOException) {
            throw AssetException("FRIDA_ASSET_MISSING", "缺少注入资产 $MANIFEST，请重新安装完整应用包")
        }
        val root = try {
            JSONObject(text)
        } catch (invalid: Exception) {
            throw AssetException("FRIDA_ASSET_CORRUPT", "$MANIFEST 不是合法 JSON")
        }
        val parsed = linkedMapOf<String, Entry>()
        for (name in root.keys()) {
            val node = root.optJSONObject(name) ?: continue
            parsed[name] = Entry(node.optLong("size", -1), node.optString("sha256", ""))
        }
        manifestCache = parsed
        return parsed
    }
}
