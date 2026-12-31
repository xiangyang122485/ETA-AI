package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.skill.SkillInstallResult
import io.github.mangi.eta.agent.skill.SkillRuntime
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

/** 一个可切换的 Skill 索引来源。 */
internal data class SkillMarketSource(
    val id: String,
    val title: String,
    val summary: String,
    val repository: String,
    val branch: String,
    val indexFile: String,
    val url: String,
) {
    val rawBase: String get() = "https://raw.githubusercontent.com/$repository/$branch"
    val cdnBase: String get() = "https://cdn.jsdelivr.net/gh/$repository@$branch"
}

internal object SkillMarketSources {
    val ETA_OFFICIAL = SkillMarketSource(
        id = "eta_official",
        title = "Eta 官方 Skill 市场",
        summary = "官方精选 117 个 Skill · 覆盖编程、办公、设计、学习、写作、效率等分类",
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

    private fun cacheFile(context: Context, source: SkillMarketSource): File =
        File(File(context.applicationContext.filesDir, CACHE_DIR), "${source.id}.json")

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
                val rawUrl = "${source.rawBase}/${source.indexFile}" +
                    if (force) "?t=${System.currentTimeMillis()}" else ""
                val body = fetchText(rawUrl)
                    ?: fetchText("${source.cdnBase}/${source.indexFile}")
                    ?: error("网络不可用")
                val catalog = parseCatalog(body, source)
                val file = cacheFile(context, source)
                file.parentFile?.mkdirs()
                val tmp = File(file.parentFile, "${source.id}.json.tmp")
                tmp.writeText(body)
                if (!tmp.renameTo(file)) {
                    file.writeText(body)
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
                    )
                )
            }
        }.distinctBy { it.id }
        require(items.isNotEmpty()) { "Skill 索引没有可用条目" }
        val scenarios = root.optJSONArray("scenarios")?.let { arr ->
            buildList { for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let(::add) }
        }.orEmpty()
        return SkillMarketCatalog(
            root.optString("repository").ifBlank { source.repository },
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

    private fun fetchText(url: String): String? {
        val request = Request.Builder().url(url).header("User-Agent", "Eta-Skill-Market").build()
        return AgentHttpClient.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            response.body?.string()?.takeIf { it.isNotBlank() }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
