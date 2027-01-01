package io.github.mangi.eta.ui.screens.plugins

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.mangi.eta.agent.terminal.TerminalPrivateStorage
import io.github.mangi.eta.plugin.EtapPackageLoader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import org.json.JSONObject

internal const val MARKET_UPLOAD_REPOSITORY = "xiangyang122485/ETA-AI"

internal enum class MarketUploadKind(val key: String, val label: String, val dir: String) {
    PLUGIN("plugin", "插件", "plugins"),
    SKILL("skill", "Skill", "skills"),
}

internal data class MarketUploadRequest(val kind: MarketUploadKind?)

/**
 * 插件页上传图标使用的请求通道；上传文件只在本地校验和暂存，
 * 实际的 GitHub PR 由聊天模型通过已连接的 GitHub 连接器完成。
 */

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

/**
 * 把投稿文件写入终端私有工作区，保持提交到仓库时的相对目录结构：
 * `submissions/plugins/<pluginId>/eta.etap + submission.json` 或
 * `submissions/skills/<slug>/... + submission.json`。
 * 这里只落本地文件，不接触任何 GitHub 凭证或网络。
 */
internal fun stageMarketSubmission(
    context: Context,
    prepared: PreparedMarketSubmission,
    summary: String,
    author: String,
): File {
    val submittedAt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }.format(Date())
    val root = File(
        TerminalPrivateStorage.workspace(context.filesDir),
        "market-submissions/${prepared.kind.key}-${prepared.key.take(48)}-${System.currentTimeMillis()}",
    ).canonicalFile
    if (!root.isDirectory && !root.mkdirs()) {
        throw IllegalStateException("无法创建投稿暂存目录")
    }
    val rootPrefix = root.path + File.separator
    buildSubmissionFiles(prepared, summary, author, submittedAt).forEach { file ->
        val target = File(
            root,
            "submissions/${prepared.kind.dir}/${prepared.key}/${file.path}",
        ).canonicalFile
        require(target.path.startsWith(rootPrefix)) { "投稿文件路径不合法：${file.path}" }
        val parent = target.parentFile ?: throw IllegalStateException("无法创建投稿子目录")
        if (!parent.isDirectory && !parent.mkdirs()) {
            throw IllegalStateException("无法创建投稿子目录：${file.path}")
        }
        target.writeBytes(file.bytes)
    }
    return root
}

/** 交给模型的上传任务说明；模型复用 GitHub 连接器创建 PR，不使用 App 侧 GitHub 令牌。 */
internal fun marketSubmissionPrompt(
    prepared: PreparedMarketSubmission,
    summary: String,
    author: String,
    stagedDirectory: File,
): String {
    val effectiveSummary = summary.trim().ifBlank { prepared.summary }.ifBlank { prepared.name }
    val effectiveAuthor = author.trim().ifBlank { "community" }
    val targetFiles = buildSubmissionFiles(prepared, summary, author, "staged").map { file ->
        "submissions/${prepared.kind.dir}/${prepared.key}/${file.path}"
    }
    return buildString {
        appendLine("请用我已连接的 GitHub 连接器（MCP）把这份${prepared.kind.label}投稿以 Pull Request 提交到 Eta 市场仓库为 `$MARKET_UPLOAD_REPOSITORY`，目标分支 `main`。")
        appendLine()
        appendLine("投稿信息：")
        appendLine("- 类型：${prepared.kind.label}")
        appendLine("- 标识：${prepared.key}")
        appendLine("- 名称：${prepared.name}")
        appendLine("- 版本：${prepared.version}")
        appendLine("- 简介：$effectiveSummary")
        appendLine("- 署名：$effectiveAuthor")
        appendLine()
        appendLine("投稿文件已经准备好，暂存目录：${stagedDirectory.absolutePath}")
        appendLine("仓库内目标路径：")
        targetFiles.forEach { appendLine("- $it") }
        appendLine()
        appendLine("要求：")
        appendLine("1. 直接复用我已连接并启用的 GitHub 连接器；不要再让我填写或粘贴 GitHub Token，也不要把 Token 发到聊天里。")
        appendLine("2. 用 GitHub 连接器工具按需 fork、创建分支，按原样提交上述文件并创建指向 `main` 的 Pull Request；不要直接推送到 `market` 分支，不要改写文件内容和作者署名。")
        appendLine("3. PR 标题用“投稿${prepared.kind.label}：${prepared.name} v${prepared.version}”，正文保留我的 GitHub 账号署名，并说明合并后由 Actions 同步市场。")
        appendLine("4. 如果 GitHub 连接器没有连接，或缺少写文件/创建 PR 的工具，先调用 connector_recommend 给出 GitHub 连接卡片并说明缺少什么；不要改用其他上传服务。")
        appendLine("5. 完成后把 PR 链接告诉我。")
    }.trim()
}
