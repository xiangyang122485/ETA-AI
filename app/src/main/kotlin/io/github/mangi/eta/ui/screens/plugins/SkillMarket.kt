package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillRuntime
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

/** 一个可切换的 Skill 索引来源，内置源走 GitHub raw/jsDelivr，自定义源直接读取 HTTPS index.json。 */
internal data class SkillMarketSource(
    val id: String,
    val title: String,
    val summary: String,
    val repository: String,
    val branch: String,
    val indexFile: String,
    val url: String,
    val indexUrl: String? = null,
    val rawBaseOverride: String? = null,
    val cdnBaseOverride: String? = null,
) {
    val rawBase: String
        get() = rawBaseOverride ?: if (repository.isNotBlank()) {
            "https://raw.githubusercontent.com/$repository/$branch"
        } else {
            indexUrl.orEmpty().substringBeforeLast('/', "")
        }

    val cdnBase: String
        get() = cdnBaseOverride ?: if (repository.isNotBlank()) {
            "https://cdn.jsdelivr.net/gh/$repository@$branch"
        } else {
            rawBase
        }

    /** 索引候选地址：自定义源优先直连填写的 URL，内置源先 raw 后 jsDelivr。 */
    val indexUrls: List<String>
        get() = buildList {
            indexUrl?.takeIf { it.isNotBlank() }?.let(::add)
            if (indexFile.isNotBlank()) {
                if (rawBase.isNotBlank()) add("$rawBase/$indexFile")
                if (cdnBase.isNotBlank() && cdnBase != rawBase) add("$cdnBase/$indexFile")
            }
        }.distinct()
}

internal object SkillMarketSources {
    val ETA_OFFICIAL = SkillMarketSource(
        id = "eta_official",
        title = "Eta 官方 Skill 市场",
        summary = "官方精选与 npm / GitHub 自动收录 · 逐文件 SHA-256 校验",
        repository = "xiangyang122485/ETA-AI",
        branch = "market",
        indexFile = "skills/index.json",
        url = "https://github.com/xiangyang122485/ETA-AI/tree/market/skills",
    )

    val MAPLE = SkillMarketSource(
        id = "maple_skills",
        title = "Maple Skills",
        summary = "FengQiuFQ/Maple_Skills · 社区中文 Skill 索引 · 逐文件 SHA-256 校验",
        repository = "FengQiuFQ/Maple_Skills",
        branch = "main",
        indexFile = "index.json",
        url = "https://github.com/FengQiuFQ/Maple_Skills",
    )

    val ALL: List<SkillMarketSource> = listOf(ETA_OFFICIAL, MAPLE)

    fun byId(id: String?): SkillMarketSource =
        ALL.firstOrNull { it.id == id } ?: ETA_OFFICIAL

    /** 由用户填写的 HTTPS index.json 地址构造自定义索引源，兼容 GitHub raw 自动推导 jsDelivr 回退。 */
    fun custom(id: String, title: String, indexUrl: String): SkillMarketSource {
        val clean = indexUrl.trim()
        val base = clean.substringBeforeLast('/', "")
        val fileName = clean.substringAfterLast('/')
        val github = Regex("^https://raw\\.githubusercontent\\.com/([^/]+)/([^/]+)/([^/]+)/(.+)$")
            .matchEntire(clean)
        val repository = github?.let { "${it.groupValues[1]}/${it.groupValues[2]}" }.orEmpty()
        val branch = github?.groupValues?.get(3).orEmpty()
        val cdnBase = github?.let { match ->
            val directory = match.groupValues[4].substringBeforeLast('/', "")
            buildString {
                append("https://cdn.jsdelivr.net/gh/")
                append(match.groupValues[1]).append('/').append(match.groupValues[2])
                append('@').append(match.groupValues[3])
                if (directory.isNotBlank()) append('/').append(directory)
            }
        }
        return SkillMarketSource(
            id = id,
            title = title,
            summary = "自定义索引 · $clean",
            repository = repository,
            branch = branch,
            indexFile = fileName,
            url = clean,
            indexUrl = clean,
            rawBaseOverride = base,
            cdnBaseOverride = cdnBase,
        )
    }
}

/** Skill 市场条目，字段与 Eta 官方 / Maple Skills 的 index.json 对齐。 */
internal data class SkillMarketItem(
    val id: String,
    val author: String,
    val slug: String,
    val name: String,
    val skill: String,
    val scenario: String,
    val description: String,
    val tags: List<String>,
    val language: String,
    val path: String,
    val files: List<SkillMarketFile>,
    val updatedAt: String,
    val version: String = "",
)

internal data class SkillMarketFile(
    val path: String,
    val size: Long,
    val sha256: String,
)

internal data class SkillMarketCatalog(
    val repository: String,
    val items: List<SkillMarketItem>,
    val scenarios: List<String>,
)

/**
 * Skill 市场：直接读取公开 GitHub 仓库里的索引和原始文件。
 * 默认使用 Eta 官方精选市场，也可切换到 Maple Skills；索引优先 raw.githubusercontent，
 * 失败时回退 jsDelivr；下载内容逐文件校验 SHA-256，再用 Eta 自己的
 * SkillPackageInstaller 落盘，不执行任何远端脚本。
 */
internal object SkillMarketRepository {
    private const val CACHE_DIR = "eta-skill-market-cache"

    /** 索引请求独立用短超时客户端，避免 GitHub raw 卡住时拖满默认 60 秒才回退 jsDelivr。 */
    private val indexClient: OkHttpClient by lazy {
        AgentHttpClient.client.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(7, TimeUnit.SECONDS)
            .callTimeout(9, TimeUnit.SECONDS)
            .build()
    }

    private fun cacheFile(context: Context, source: SkillMarketSource): File {
        val safeId = source.id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "skill_source" }
        return File(File(context.applicationContext.filesDir, CACHE_DIR), "$safeId.json")
    }

    /** 只读本地缓存，用于进入 Skill 页时先秒开列表，再后台刷新网络索引。 */
    suspend fun loadCached(
        context: Context,
        source: SkillMarketSource,
    ): SkillMarketCatalog? = withContext(Dispatchers.IO) {
        runCatching {
            val file = cacheFile(context, source)
            if (file.isFile) parseCatalog(file.readText(), source) else null
        }.getOrNull()
    }

    suspend fun load(
        context: Context,
        source: SkillMarketSource,
        force: Boolean,
    ): Result<Pair<SkillMarketCatalog, String?>> =
        withContext(Dispatchers.IO) {
            val cached = runCatching {
                val file = cacheFile(context, source)
                if (file.isFile) parseCatalog(file.readText(), source) else null
            }.getOrNull()
            val network = runCatching {
                val urls = source.indexUrls.mapIndexed { index, url ->
                    if (force && index == 0) {
                        url + if ('?' in url) "&t=${System.currentTimeMillis()}" else "?t=${System.currentTimeMillis()}"
                    } else {
                        url
                    }
                }
                require(urls.isNotEmpty()) { "索引地址为空" }
                val indexBody = fetchFirstAvailable(urls)
                val catalog = parseCatalog(indexBody, source)
                val file = cacheFile(context, source)
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${source.id}.json.tmp")
                tmp.writeText(indexBody)
                if (!tmp.renameTo(file)) {
                    file.writeText(indexBody)
                    tmp.delete()
                }
                catalog
            }
            if (network.isSuccess) {
                Result.success(network.getOrThrow() to null)
            } else {
                val failure = network.exceptionOrNull()
                    ?: IllegalStateException("Skill 索引加载失败")
                if (cached != null) {
                    Result.success(cached to "远程索引拉取失败，正在使用离线缓存：${failure.message ?: "网络异常"}")
                } else {
                    Result.failure(failure)
                }
            }
        }

    internal fun parseCatalog(
        body: String,
        source: SkillMarketSource = SkillMarketSources.ETA_OFFICIAL,
    ): SkillMarketCatalog {
        val root = JSONObject(body)
        val array = root.optJSONArray("items") ?: error("Skill 索引缺少 items")
        val items = buildList {
            for (index in 0 until array.length()) {
                val obj = array.optJSONObject(index) ?: continue
                val id = obj.optString("id").trim()
                val slug = obj.optString("slug").trim()
                val name = obj.optString("name").trim()
                val path = obj.optString("path").trim()
                if (id.isEmpty() || slug.isEmpty() || name.isEmpty() || path.isEmpty()) continue
                val files = obj.optJSONArray("files")?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            val f = arr.optJSONObject(i) ?: continue
                            val filePath = f.optString("path").trim()
                            if (filePath.isEmpty()) continue
                            add(SkillMarketFile(filePath, f.optLong("size", 0L), f.optString("sha256")))
                        }
                    }
                }.orEmpty()
                if (files.none { it.path == "SKILL.md" }) continue
                add(
                    SkillMarketItem(
                        id = id,
                        author = obj.optString("author").ifBlank { "community" },
                        slug = slug,
                        name = name,
                        skill = obj.optString("skill").ifBlank { slug },
                        scenario = obj.optString("scenario").ifBlank { "other" },
                        description = obj.optString("description"),
                        tags = obj.optJSONArray("tags")?.let { arr ->
                            buildList { for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
                        }.orEmpty(),
                        language = obj.optString("language").ifBlank { "zh-CN" },
                        path = path.trim('/'),
                        files = files,
                        updatedAt = obj.optString("updated_at"),
                        version = obj.optString("version").trim(),
                    )
                )
            }
        }.distinctBy { it.id }
        require(items.isNotEmpty()) { "Skill 索引没有可用条目" }
        val scenarios = root.optJSONArray("scenarios")?.let { arr ->
            buildList { for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
        }.orEmpty()
        return SkillMarketCatalog(
            root.optString("repository").ifBlank { source.repository.ifBlank { source.title } },
            items,
            scenarios,
        )
    }

    /** 下载并安装单个 Skill；内容按索引里的 sha256 逐文件校验。 */
    suspend fun install(
        context: Context,
        source: SkillMarketSource,
        item: SkillMarketItem,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val archive = buildArchive(source, item)
            val installer = SkillRuntime.createPackageInstaller(context)
            val first = installer.installLocalZip({ ByteArrayInputStream(archive) })
            when (first) {
                is SkillInstallResult.Success -> first.installed.joinToString("、") { it.name }
                    .ifBlank { item.name }
                is SkillInstallResult.Conflict -> {
                    val conflict = first.conflicts.firstOrNull { it.replaceAllowed }
                        ?: error("已存在同名内置 Skill，无法覆盖：${first.conflicts.firstOrNull()?.name ?: item.name}")
                    val digest = first.archiveSha256 ?: sha256Hex(archive)
                    when (val replaced = installer.installLocalZip(
                        openStream = { ByteArrayInputStream(archive) },
                        replaceUserSkill = true,
                        expectedReplacementId = conflict.id,
                        expectedArchiveSha256 = digest,
                    )) {
                        is SkillInstallResult.Success -> replaced.installed.joinToString("、") { it.name }
                            .ifBlank { item.name }
                        is SkillInstallResult.Conflict -> error("Skill 已安装，替换未完成")
                        is SkillInstallResult.Failure -> error(replaced.error.message)
                    }
                }
                is SkillInstallResult.Failure -> error(first.error.message)
            }
        }
    }

    private fun buildArchive(source: SkillMarketSource, item: SkillMarketItem): ByteArray {
        val total = item.files.sumOf { it.size }
        require(total <= 24L * 1024L * 1024L) { "Skill 体积超过 24MB 限制" }
        val rootFolder = item.slug.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "skill" }
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (file in item.files) {
                val relative = file.path.trimStart('/')
                require(relative.isNotBlank() && !relative.split('/').any { it == ".." || it.isBlank() }) {
                    "Skill 文件路径不安全：${file.path}"
                }
                val bytes = downloadSkillFile(source, "${item.path}/$relative")
                if (file.sha256.isNotBlank()) {
                    val actual = sha256Hex(bytes)
                    require(actual.equals(file.sha256, ignoreCase = true)) {
                        "Skill 文件校验失败：${file.path}"
                    }
                }
                val entry = ZipEntry("$rootFolder/$relative").apply {
                    time = maxOf(0L, System.currentTimeMillis() - 1000)
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun downloadSkillFile(source: SkillMarketSource, relativePath: String): ByteArray {
        val encoded = relativePath.split('/').joinToString("/") { seg ->
            java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
        }
        val urls = listOf("${source.rawBase}/$encoded", "${source.cdnBase}/$encoded")
        var last: Throwable? = null
        for (url in urls) {
            val attempt = runCatching {
                val request = Request.Builder().url(url).header("User-Agent", "Eta-Skill-Market").build()
                AgentHttpClient.client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    response.body?.bytes() ?: error("响应为空")
                }
            }
            if (attempt.isSuccess) return attempt.getOrThrow()
            last = attempt.exceptionOrNull()
        }
        error("下载 ${relativePath.substringAfterLast('/')} 失败：${last?.message ?: "网络异常"}")
    }

    /** 多个镜像并行竞速，谁先返回有效索引就用谁，其它请求立即取消。 */
    private suspend fun fetchFirstAvailable(urls: List<String>): String = coroutineScope {
        val results = Channel<Result<String>>(Channel.UNLIMITED)
        val jobs = urls.map { url ->
            launch(Dispatchers.IO) {
                results.trySend(runCatching { fetchIndexBody(url) })
            }
        }
        var body: String? = null
        var lastFailure: Throwable? = null
        try {
            for (index in urls.indices) {
                val result = results.receive()
                val value = result.getOrNull()
                if (!value.isNullOrBlank()) {
                    body = value
                    break
                }
                lastFailure = result.exceptionOrNull() ?: IllegalStateException("HTTP 请求失败")
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
        body ?: error("网络不可用：${lastFailure?.message ?: "索引拉取失败"}")
    }

    private suspend fun fetchIndexBody(url: String): String = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder().url(url).header("User-Agent", "Eta-Skill-Market").build()
        val call = indexClient.newCall(request)
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { res ->
                        if (!res.isSuccessful) error("HTTP ${res.code}")
                        res.body?.string()?.takeIf { it.isNotBlank() } ?: error("响应为空")
                    }
                }
                if (continuation.isActive) {
                    result.fold(
                        onSuccess = { continuation.resume(it) },
                        onFailure = { continuation.resumeWithException(it) },
                    )
                }
            }
        })
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
