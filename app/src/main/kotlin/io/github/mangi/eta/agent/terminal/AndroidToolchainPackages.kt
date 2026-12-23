package io.github.mangi.eta.agent.terminal

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import io.github.mangi.eta.agent.terminal.linux.VerifiedArtifact

/**
 * Termux 仓库里与 arm64 Android 工具链相关的钉死制品。
 *
 * 官方 build-tools 的主机程序只有 x86_64，设备上能直接跑的是 Termux 的 arm64 构建；
 * d8 与 apksigner 在 Termux 包里是官方 jar（与 build-tools r37 的 jar 逐字节相同），
 * aapt2 则依赖随包下发的 bionic 运行库。分析档与构建链共用这一份摘要，避免两处漂移。
 */
internal object TermuxPackages {
    private const val REPOSITORY = "https://packages.termux.dev/apt/termux-main"
    private val MIRRORS = listOf(
        "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main",
        "https://mirrors.ustc.edu.cn/termux/apt/termux-main",
    )

    /**
     * Termux 的 aapt2 是 bionic 动态可执行文件：官方 build-tools 从未发布 arm64 主机版，
     * 这份 2.20 在 guest 里能解析 android-37 资源表并完成回编译。
     */
    val AAPT2 = artifact(
        id = "aapt2",
        version = "16.0.0.4-4",
        fileName = "termux-aapt2.deb",
        poolPath = "pool/main/a/aapt2/aapt2_16.0.0.4-4_aarch64.deb",
        sha256 = "1b3e4d716670d78fed4a66e04a1ba92827a36fe3000e9bef98208392f3100050",
        sizeBytes = 964_248L,
    )
    val ABSEIL = artifact(
        id = "abseil-cpp",
        version = "20260817.0",
        fileName = "termux-abseil-cpp.deb",
        poolPath = "pool/main/a/abseil-cpp/abseil-cpp_20260817.0_aarch64.deb",
        sha256 = "b698963bb7096494ad928ce89cd869a53e6adf0b05f5f407b40fda9c85c6e2b0",
        sizeBytes = 1_214_712L,
    )
    val FMT = artifact(
        id = "fmt",
        version = "12.2.0",
        fileName = "termux-fmt.deb",
        poolPath = "pool/main/f/fmt/fmt_1%3A12.2.0_aarch64.deb",
        sha256 = "4a2cb43ab167b32daf0d7978f21c5391d17bce47dae6aa2a8b3a8f958e663ce7",
        sizeBytes = 183_656L,
    )
    val LIBCXX = artifact(
        id = "libc++",
        version = "30",
        fileName = "termux-libcxx.deb",
        poolPath = "pool/main/libc/libc++/libc++_30_aarch64.deb",
        sha256 = "53d0b84a7ba7459024257cb94d5b136fe13ef858567f65a8064b35950799f2ca",
        sizeBytes = 341_604L,
    )
    val LIBEXPAT = artifact(
        id = "libexpat",
        version = "2.10.0",
        fileName = "termux-libexpat.deb",
        poolPath = "pool/main/libe/libexpat/libexpat_2.10.0_aarch64.deb",
        sha256 = "0e4411f01f6fb664f3f04f9420289472f9afc30db01ea1c5d1e57fd9fa2354be",
        sizeBytes = 102_436L,
    )
    val LIBPNG = artifact(
        id = "libpng",
        version = "1.6.59",
        fileName = "termux-libpng.deb",
        poolPath = "pool/main/libp/libpng/libpng_1.6.59_aarch64.deb",
        sha256 = "32d61f0b1a60cf7283aa3a80e288737493df2c6b84c8c749606b77c94a10f2b2",
        sizeBytes = 195_892L,
    )
    val LIBPROTOBUF = artifact(
        id = "libprotobuf",
        version = "36.2-1",
        fileName = "termux-libprotobuf.deb",
        poolPath = "pool/main/libp/libprotobuf/libprotobuf_2%3A36.2-1_aarch64.deb",
        sha256 = "daa3b9169e094644ba95c35d40a5cc283473144decc7dae8396c49cc51440815",
        sizeBytes = 1_433_000L,
    )
    val LIBZOPFLI = artifact(
        id = "libzopfli",
        version = "1.0.3-5",
        fileName = "termux-libzopfli.deb",
        poolPath = "pool/main/libz/libzopfli/libzopfli_1.0.3-5_aarch64.deb",
        sha256 = "95cd7cb2209fbafb25825f5fcd4f86f021512175608e038b1c3d8d3fa0a4fe40",
        sizeBytes = 119_064L,
    )
    val ZLIB = artifact(
        id = "zlib",
        version = "1.4",
        fileName = "termux-zlib.deb",
        poolPath = "pool/main/z/zlib/zlib_1.4_aarch64.deb",
        sha256 = "e3027565ae50bcd8ba5113c988b589754ae192c9cc3e6afbe3e4ed7c06b2598e",
        sizeBytes = 63_780L,
    )

    /** aapt2 直接依赖的运行库；缺一个都会在加载期报找不到 .so。 */
    val AAPT2_LIBRARIES: List<VerifiedArtifact> = listOf(
        ABSEIL, FMT, LIBCXX, LIBEXPAT, LIBPNG, LIBPROTOBUF, LIBZOPFLI, ZLIB,
    )

    val AAPT2_WITH_LIBRARIES: List<VerifiedArtifact> = listOf(AAPT2) + AAPT2_LIBRARIES

    /** jar 与 build-tools r37 的 d8.jar/apksigner.jar 逐字节相同，运行方式也照搬 Termux 启动脚本。 */
    val D8 = artifact(
        id = "d8",
        version = "37.0.0",
        fileName = "termux-d8.deb",
        poolPath = "pool/main/d/d8/d8_37.0.0_all.deb",
        sha256 = "3d29a2ed2ae86ba0f06a39071b5c4b848370019f3aa24bad34ea293938ff5335",
        sizeBytes = 14_740_648L,
    )
    val APKSIGNER = artifact(
        id = "apksigner",
        version = "37.0.0",
        fileName = "termux-apksigner.deb",
        poolPath = "pool/main/a/apksigner/apksigner_37.0.0_all.deb",
        sha256 = "d281f9836a2663acf5917ca93748ffc84780be3f383734e3fc4d642ea33f6d63",
        sizeBytes = 1_069_688L,
    )

    private fun artifact(
        id: String,
        version: String,
        fileName: String,
        poolPath: String,
        sha256: String,
        sizeBytes: Long,
    ): VerifiedArtifact = VerifiedArtifact(
        id = id,
        version = version,
        fileName = fileName,
        url = "$REPOSITORY/$poolPath",
        sha256 = sha256,
        sizeBytes = sizeBytes,
        preferredUrls = MIRRORS.map { mirror -> "$mirror/$poolPath" },
    )
}

/** Google 官方平台包；android.jar 供 aapt2 link 与 d8 解析 SDK 符号。 */
internal object AndroidSdkPackages {
    const val PLATFORM_API = 37
    const val PLATFORM_DIR = "android-37.0"

    val PLATFORM_37 = VerifiedArtifact(
        id = "android-platform",
        version = "37.0_r02",
        fileName = "platform-37.0_r02.zip",
        url = "https://dl.google.com/android/repository/platform-37.0_r02.zip",
        sha256 = "840b23e827f96e64aea4c89a1194aac3dc5f6bad37edb231c5c795d890330e8d",
        sizeBytes = 67_281_901L,
        preferredUrls = listOf(
            "https://mirrors.cloud.tencent.com/AndroidSDK/platform-37.0_r02.zip",
        ),
    )
}

/**
 * Termux 仓库只保留当前版本的 .deb，钉死的 pool 路径过一阵就会 404。
 * 安装前按仓库索引把文件名、大小与摘要刷成当前值；索引取不到时退回钉死制品。
 */
internal object TermuxPackageIndex {
    private const val REPOSITORY = "https://packages.termux.dev/apt/termux-main"
    private const val INDEX_PATH = "dists/stable/main/binary-aarch64/Packages"
    private const val USER_AGENT = "Eta/3.4.4 (Android)"
    private val BASES = listOf(
        "https://mirrors.ustc.edu.cn/termux/apt/termux-main",
        REPOSITORY,
        "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main",
    )
    private val PACKAGES = setOf(
        "aapt2", "abseil-cpp", "fmt", "libc++", "libexpat",
        "libpng", "libprotobuf", "libzopfli", "zlib", "d8", "apksigner",
    )
    private val LOCK = Mutex()

    @Volatile
    private var index: Map<String, Resolved>? = null

    fun needsRefresh(artifact: VerifiedArtifact): Boolean =
        artifact.url.startsWith(REPOSITORY) && artifact.id in PACKAGES

    suspend fun refreshed(artifact: VerifiedArtifact): VerifiedArtifact {
        if (!needsRefresh(artifact)) return artifact
        val entry = load()[artifact.id] ?: return artifact
        return artifact.copy(
            url = entry.url,
            sha256 = entry.sha256,
            sizeBytes = entry.size,
            // 钉死的备用镜像带着旧文件名，刷新后要按当前文件名重建。
            preferredUrls = emptyList(),
            fallbackUrls = BASES.map { "$it/${entry.path}" }.filter { it != entry.url },
        )
    }

    private suspend fun load(): Map<String, Resolved> = LOCK.withLock {
        index?.let { return@withLock it }
        val client = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        for (base in BASES) {
            val text = runCatching {
                client.newCall(
                    Request.Builder().url("$base/$INDEX_PATH").get()
                        .header("User-Agent", USER_AGENT).build(),
                ).execute().use { response ->
                    if (response.isSuccessful) response.body?.string() else null
                }
            }.getOrNull() ?: continue
            val entries = parse(text, base)
            if (entries.isNotEmpty()) {
                index = entries
                return@withLock entries
            }
        }
        emptyMap()
    }

    private fun parse(text: String, base: String): Map<String, Resolved> {
        val entries = mutableMapOf<String, Resolved>()
        for (stanza in text.split("\n\n")) {
            var name: String? = null
            var filename: String? = null
            var sha256: String? = null
            var size = 0L
            for (line in stanza.lineSequence()) {
                when {
                    line.startsWith("Package: ") -> name = line.removePrefix("Package: ").trim()
                    line.startsWith("Filename: ") -> filename = line.removePrefix("Filename: ").trim()
                    line.startsWith("SHA256: ") -> sha256 = line.removePrefix("SHA256: ").trim()
                    line.startsWith("Size: ") -> size = line.removePrefix("Size: ").trim().toLongOrNull() ?: 0L
                }
            }
            val pkg = name ?: continue
            val path = filename ?: continue
            val digest = sha256 ?: continue
            if (pkg !in PACKAGES || size <= 0L) continue
            entries[pkg] = Resolved(url = "$base/$path", path = path, sha256 = digest, size = size)
        }
        return entries
    }

    private data class Resolved(val url: String, val path: String, val sha256: String, val size: Long)
}
