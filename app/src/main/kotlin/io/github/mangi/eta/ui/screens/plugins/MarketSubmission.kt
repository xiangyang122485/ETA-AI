package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import io.github.mangi.eta.plugin.EtapPackageLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

internal const val MARKET_UPLOAD_REPOSITORY = "xiangyang122485/ETA-AI"

internal enum class MarketUploadKind(val key: String, val label: String, val dir: String) {
    PLUGIN("plugin", "插件", "plugins"),
    SKILL("skill", "Skill", "skills"),
}

internal data class MarketUploadRequest(val kind: MarketUploadKind?)

/** 聊天框里的上传口令，例如“帮我上传一下这个插件”或“帮我上传一下这个 Skill”。 */
internal object MarketUploadIntent {
    private val trigger = Regex("""^(?:请|麻烦)?\s*(?:帮我|替我|帮忙)?\s*(?:上传|发布|投稿|提交)""")
    private val pluginWord = Regex("""插件|etap|\.etap""", RegexOption.IGNORE_CASE)
    private val skillWord = Regex("""skill|技能""", RegexOption.IGNORE_CASE)

    fun parse(raw: String): MarketUploadRequest? {
        val text = raw.trim()
        if (text.length !in 2..80 || !trigger.containsMatchIn(text)) return null
        val plugin = pluginWord.containsMatchIn(text)
        val skill = skillWord.containsMatchIn(text)
        if (!plugin && !skill && !text.contains("这个") && !text.contains("一下")) return null
        return MarketUploadRequest(
            when {
                skill && !plugin -> MarketUploadKind.SKILL
                plugin && !skill -> MarketUploadKind.PLUGIN
                else -> null
            },
        )
    }
}

/** 插件市场图标和聊天口令共用同一个上传请求通道，由根布局统一弹出上传流程。 */
internal object MarketUploadBus {
    private val mutableRequests = MutableSharedFlow<MarketUploadRequest>(extraBufferCapacity = 8)
    val requests: SharedFlow<MarketUploadRequest> = mutableRequests

    fun request(kind: MarketUploadKind?) {
        mutableRequests.tryEmit(MarketUploadRequest(kind))
    }
}

internal data class MarketSubmissionFile(val path: String, val bytes: ByteArray)

internal data class PreparedMarketSubmission(
    val kind: MarketUploadKind,
    val key: String,
    val name: String,
    val version: String,
    val summary: String,
    val tags: List<String> = emptyList(),
    val files: List<MarketSubmissionFile>,
)

internal data class MarketUploadResult(
    val prUrl: String,
    val prNumber: Int,
    val branch: String,
)

internal object MarketUploadTokenStore {
    private const val PREFS = "eta_market_upload"
    private const val KEY_TOKEN = "github_token"

    fun read(context: Context): String = context.applicationContext
        .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        .getString(KEY_TOKEN, "")
        .orEmpty()

    fun write(context: Context, token: String) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_TOKEN, token.trim()).apply()
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().remove(KEY_TOKEN).apply()
    }
}

private val pluginVersionPattern = Regex("""^[0-9]+\.[0-9]+\.[0-9]+(?:[-+][0-9A-Za-z.-]+)?$""")
private val pluginIdPattern = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$""")
private val skillSlugPattern = Regex("""^[a-z0-9][a-z0-9-]{1,63}$""")
private val skillPathPattern = Regex("""^[A-Za-z0-9._@+\-/ ]{1,160}$""")
private val skillDirs = setOf("references", "scripts", "assets", "templates", "examples")
private val skillTopFiles = setOf("SKILL.md", "LICENSE.txt", "NOTICE.txt")

internal fun marketUploadMimeTypes(kind: MarketUploadKind): Array<String> = when (kind) {
    MarketUploadKind.PLUGIN -> arrayOf("application/octet-stream", "application/zip", "application/x-zip-compressed", "*/*")
    MarketUploadKind.SKILL -> arrayOf("application/zip", "application/x-zip-compressed", "text/markdown", "text/plain", "application/octet-stream")
}

internal fun marketUploadDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) {
                    val value = cursor.getString(index)?.trim().orEmpty()
                    if (value.isNotEmpty()) return value
                }
            }
        }
    }
    val raw = uri.lastPathSegment.orEmpty()
    return raw.substringAfterLast('/').substringAfterLast(':').ifBlank { "upload" }
}

private fun readUriBytes(context: Context, uri: Uri, maxBytes: Long): ByteArray {
    val input = context.contentResolver.openInputStream(uri)
        ?: throw IllegalArgumentException("无法读取所选文件")
    input.use { stream ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            total += count
            require(total <= maxBytes) { "文件过大，超过 ${maxBytes / 1024 / 1024} MiB 限制" }
            output.write(buffer, 0, count)
        }
        require(total > 0) { "所选文件为空" }
        return output.toByteArray()
    }
}

internal fun preparePluginSubmission(context: Context, uri: Uri): PreparedMarketSubmission {
    val bytes = readUriBytes(context, uri, EtapPackageLoader.MAX_ARCHIVE_BYTES)
    val temp = File.createTempFile("eta-market-upload-", ".etap", context.cacheDir)
    val loaded = try {
        temp.writeBytes(bytes)
        EtapPackageLoader.load(temp)
    } finally {
        temp.delete()
    }
    val manifest = loaded.manifest
    require(pluginIdPattern.matches(manifest.id)) { "插件 ID 不合法：${manifest.id}" }
    require(pluginVersionPattern.matches(manifest.version)) { "插件版本号不合法：${manifest.version}" }
    val name = manifest.name.ifBlank { manifest.id }
    return PreparedMarketSubmission(
        kind = MarketUploadKind.PLUGIN,
        key = manifest.id,
        name = name,
        version = manifest.version,
        summary = "",
        tags = emptyList(),
        files = listOf(MarketSubmissionFile("eta.etap", bytes)),
    )
}

internal fun prepareSkillSubmission(context: Context, uri: Uri): PreparedMarketSubmission {
    val display = marketUploadDisplayName(context, uri)
    val bytes = readUriBytes(context, uri, 32L * 1024 * 1024)
    val raw = LinkedHashMap<String, ByteArray>()
    val markdownName = display.lowercase(Locale.ROOT).let { it.endsWith(".md") || it.endsWith(".markdown") }
    val markdownHead = if (!markdownName && bytes.isNotEmpty()) {
        bytes.copyOfRange(0, minOf(bytes.size, 64)).toString(Charsets.UTF_8).trimStart().startsWith("---")
    } else {
        false
    }
    if (markdownName || markdownHead) {
        raw["SKILL.md"] = bytes
    } else {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val cleaned = entry.name.replace('\\', '/').trimStart('/')
                if (cleaned.isEmpty()) continue
                val parts = cleaned.split('/')
                require(parts.none { it == ".." || it == "." || it.isEmpty() }) { "Skill 压缩包包含非法路径：${entry.name}" }
                val content = readZipEntry(zip, 2 * 1024 * 1024)
                raw[cleaned] = content
            }
        }
    }
    val firstSegments = raw.keys.map { it.substringBefore('/') }.toSet()
    val stripRoot = if (firstSegments.size == 1 && raw.keys.none { it == "SKILL.md" } && raw.keys.all { it.contains('/') }) {
        firstSegments.first() + "/"
    } else {
        ""
    }
    val filtered = LinkedHashMap<String, ByteArray>()
    var total = 0
    for ((path, content) in raw) {
        val relative = if (stripRoot.isNotEmpty() && path.startsWith(stripRoot)) path.removePrefix(stripRoot) else path
        if (relative.isEmpty() || relative.startsWith(".") || "/." in relative || relative == "package.json" || relative == "package-lock.json") continue
        val parts = relative.split('/')
        if (parts.any { it == ".." || it == "." || it.isEmpty() } || parts[0] == "node_modules") continue
        if (relative !in skillTopFiles && parts[0] !in skillDirs) continue
        require(skillPathPattern.matches(relative)) { "Skill 文件路径不合法：$relative" }
        require(content.size <= 2 * 1024 * 1024) { "Skill 文件过大（>2 MiB）：$relative" }
        require(filtered.size < 64) { "Skill 超过 64 个文件上限" }
        total += content.size
        require(total <= 16 * 1024 * 1024) { "Skill 超过 16 MiB 上限" }
        filtered[relative] = content
    }
    val skillMd = filtered["SKILL.md"] ?: throw IllegalArgumentException("压缩包里没有找到 SKILL.md")
    val front = parseSkillFrontmatter(skillMd.toString(Charsets.UTF_8))
    val slug = normalizeSkillSlug(front["name"].orEmpty())
        ?: normalizeSkillSlug(display.removeSuffix(".zip").removeSuffix(".md"))
        ?: normalizeSkillSlug(display)
        ?: ("skill-" + sha256Hex(display.toByteArray()).take(8))
    val version = front["version"]?.takeIf { pluginVersionPattern.matches(it) } ?: "1.0.0"
    val name = front["name"]?.takeIf { it.isNotBlank() } ?: slug
    val description = front["description"].orEmpty().ifBlank { "由 Eta 用户上传的 Skill" }
    val files = filtered.entries.sortedBy { it.key }.map { MarketSubmissionFile(it.key, it.value) }
    return PreparedMarketSubmission(
        kind = MarketUploadKind.SKILL,
        key = slug,
        name = name,
        version = version,
        summary = description,
        tags = emptyList(),
        files = files,
    )
}

private fun readZipEntry(zip: ZipInputStream, maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(32 * 1024)
    while (true) {
        val count = zip.read(buffer)
        if (count < 0) break
        require(output.size() + count <= maxBytes) { "Skill 单个文件过大（>2 MiB）" }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

private fun parseSkillFrontmatter(text: String): Map<String, String> {
    if (!text.startsWith("---")) return emptyMap()
    val parts = text.split("---", limit = 3)
    if (parts.size < 3) return emptyMap()
    val result = LinkedHashMap<String, String>()
    for (line in parts[1].lineSequence()) {
        if (line.isBlank() || line.trimStart().startsWith("#") || !line.contains(':')) continue
        val key = line.substringBefore(':').trim()
        val value = line.substringAfter(':').trim().trim('"').trim('\'')
        if (key in setOf("name", "description", "version", "author") && value.isNotEmpty()) result[key] = value
    }
    return result
}

private fun normalizeSkillSlug(raw: String): String? {
    val cleaned = raw.trim().lowercase(Locale.ROOT)
        .replace(Regex("""[^a-z0-9]+"""), "-")
        .trim('-')
    if (cleaned.length < 2) return null
    return cleaned.take(48).trim('-').takeIf { skillSlugPattern.matches(it) }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

internal fun buildSubmissionFiles(
    prepared: PreparedMarketSubmission,
    summary: String,
    author: String,
    submittedAt: String,
): List<MarketSubmissionFile> {
    val meta = JSONObject()
        .put("schemaVersion", 1)
        .put("type", prepared.kind.key)
        .put("name", prepared.name)
        .put("version", prepared.version)
        .put("author", author.ifBlank { "community" })
        .put("submittedAt", submittedAt)
        .put("source", "eta-app")
    val text = summary.trim().ifBlank { prepared.summary }.ifBlank { prepared.name }
    if (prepared.kind == MarketUploadKind.PLUGIN) {
        meta.put("summary", text)
    } else {
        meta.put("summary", text)
        meta.put("description", text)
    }
    return prepared.files + MarketSubmissionFile("submission.json", meta.toString(2).toByteArray(Charsets.UTF_8))
}

internal class MarketUploadClient(
    httpClient: OkHttpClient,
    private val repository: String = MARKET_UPLOAD_REPOSITORY,
) {
    private val http = httpClient.newBuilder()
        .callTimeout(90, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun upload(
        token: String,
        prepared: PreparedMarketSubmission,
        summary: String,
        author: String,
        onProgress: (String) -> Unit = {},
    ): MarketUploadResult {
        val cleanToken = token.trim()
        require(cleanToken.isNotEmpty()) { "请先填写 GitHub 令牌" }
        onProgress("正在验证 GitHub 账号…")
        val user = api(cleanToken, "GET", "$API/user") as? JSONObject ?: error("GitHub 用户信息无效")
        val login = user.optString("login").trim()
        require(login.isNotEmpty()) { "无法读取 GitHub 用户名" }
        val repo = api(cleanToken, "GET", "$API/repos/$repository") as? JSONObject ?: error("无法读取目标仓库")
        val baseBranch = repo.optString("default_branch").ifBlank { "main" }
        val upstreamOwner = repo.optJSONObject("owner")?.optString("login").orEmpty().ifBlank { repository.substringBefore('/') }
        val repoName = repo.optString("name").ifBlank { repository.substringAfter('/') }
        val canPush = repo.optJSONObject("permissions")?.optBoolean("push") == true

        var headRepo = repository
        var headOwner = upstreamOwner
        if (!canPush) {
            val forkFull = "$login/$repoName"
            onProgress("正在准备你的 GitHub Fork…")
            val existingFork = request(cleanToken, "GET", "$API/repos/$forkFull").first
            if (existingFork == 404) {
                request(cleanToken, "POST", "$API/repos/$repository/forks", JSONObject())
            }
            var forkReady = existingFork == 200
            repeat(24) {
                if (forkReady) return@repeat
                runCatching {
                    val (code, _) = request(cleanToken, "GET", "$API/repos/$forkFull/git/ref/heads/${encodePath(baseBranch)}")
                    if (code == 200) forkReady = true
                }
                if (!forkReady) Thread.sleep(1500)
            }
            require(forkReady) { "GitHub Fork 准备超时，请稍后重试" }
            headRepo = forkFull
            headOwner = login
        }

        onProgress("正在创建提交分支…")
        val baseRef = api(cleanToken, "GET", "$API/repos/$headRepo/git/ref/heads/${encodePath(baseBranch)}") as? JSONObject
            ?: error("无法读取仓库分支")
        val baseSha = baseRef.optJSONObject("object")?.optString("sha").orEmpty()
        require(baseSha.isNotEmpty()) { "无法读取基础分支 SHA" }
        val branch = "${prepared.kind.key}-${prepared.key.take(36)}-${System.currentTimeMillis() / 1000}"
        api(cleanToken, "POST", "$API/repos/$headRepo/git/refs", JSONObject().apply {
            put("ref", "refs/heads/$branch")
            put("sha", baseSha)
        })

        val now = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.format(java.util.Date())
        val files = buildSubmissionFiles(prepared, summary, author, now)
        files.forEachIndexed { index, file ->
            onProgress("正在上传文件 ${index + 1}/${files.size}：${file.path}")
            putFile(
                token = cleanToken,
                repo = headRepo,
                branch = branch,
                repoPath = "submissions/${prepared.kind.dir}/${prepared.key}/${file.path}",
                content = file.bytes,
                message = "Add Eta market ${prepared.kind.key} submission: ${prepared.name}",
            )
        }

        onProgress("正在创建 Pull Request…")
        val head = if (headRepo == repository) branch else "$headOwner:$branch"
        val prBody = buildString {
            appendLine("由 Eta App 自动提交的市场投稿。")
            appendLine()
            appendLine("- 类型：${prepared.kind.label}")
            appendLine("- 标识：`${prepared.key}`")
            appendLine("- 版本：`${prepared.version}`")
            appendLine("- 名称：${prepared.name}")
            appendLine("- 提交者：@$login")
            appendLine()
            appendLine("合并到 `main` 后，GitHub Actions 会自动校验并同步到 `market` 分支。")
        }
        val pr = api(cleanToken, "POST", "$API/repos/$repository/pulls", JSONObject().apply {
            put("title", "投稿${prepared.kind.label}：${prepared.name} v${prepared.version}")
            put("head", head)
            put("base", baseBranch)
            put("body", prBody)
        }) as? JSONObject ?: error("GitHub 未返回 Pull Request 信息")
        val url = pr.optString("html_url")
        val number = pr.optInt("number")
        require(url.isNotEmpty() && number > 0) { "GitHub 未返回 Pull Request 链接" }
        return MarketUploadResult(prUrl = url, prNumber = number, branch = branch)
    }

    private fun putFile(
        token: String,
        repo: String,
        branch: String,
        repoPath: String,
        content: ByteArray,
        message: String,
    ) {
        val (existingCode, existingBody) = request(
            token,
            "GET",
            "$API/repos/$repo/contents/${encodePath(repoPath)}?ref=${encodePath(branch)}",
        )
        val existingSha = if (existingCode == 200) {
            runCatching { JSONObject(existingBody).optString("sha") }.getOrNull()
        } else {
            null
        }
        val payload = JSONObject().apply {
            put("message", message)
            put("content", Base64.encodeToString(content, Base64.NO_WRAP))
            put("branch", branch)
            if (!existingSha.isNullOrBlank()) put("sha", existingSha)
        }
        api(token, "PUT", "$API/repos/$repo/contents/${encodePath(repoPath)}", payload)
    }

    private fun api(token: String, method: String, url: String, body: JSONObject? = null): Any {
        val (code, text) = request(token, method, url, body)
        if (code !in 200..299) {
            val apiMessage = runCatching { JSONObject(text).optString("message") }.getOrDefault("")
            val reason = when (code) {
                401 -> "GitHub 令牌无效或已过期"
                403 -> "GitHub 令牌权限不足（需要 public_repo，或 Fine-grained 的 Contents 与 Pull requests 读写权限）"
                404 -> "GitHub 仓库或接口不存在（也可能是令牌无权访问）"
                422 -> "GitHub 拒绝了请求：${apiMessage.ifBlank { "参数无效或已存在冲突" }}"
                else -> "GitHub API 错误（$code）：${apiMessage.ifBlank { "未知错误" }}"
            }
            throw IllegalStateException(reason)
        }
        if (text.isBlank()) return JSONObject()
        return runCatching { JSONObject(text) }.getOrElse { text }
    }

    private fun request(token: String, method: String, url: String, body: JSONObject? = null): Pair<Int, String> {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "EtaMarketUploader/1.0")
        when (method) {
            "GET" -> builder.get()
            "POST", "PUT", "PATCH" -> builder.method(
                method,
                (body?.toString() ?: "{}").toByteArray(Charsets.UTF_8).toRequestBody("application/json".toMediaType()),
            )
            else -> builder.method(method, null)
        }
        http.newCall(builder.build()).execute().use { response ->
            return response.code to (response.body?.string().orEmpty())
        }
    }

    private fun encodePath(path: String): String = path.split('/').joinToString("/") {
        URLEncoder.encode(it, "UTF-8").replace("+", "%20")
    }

    private companion object {
        const val API = "https://api.github.com"
    }
}
