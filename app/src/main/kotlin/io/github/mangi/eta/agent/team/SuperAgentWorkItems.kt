package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.UUID
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

enum class WorkItemSource(val wire: String) {
    GITHUB("github"),
    FEISHU("feishu"),
    MANUAL("manual");

    companion object {
        fun fromWire(value: String): WorkItemSource =
            entries.firstOrNull { it.wire == value.trim().lowercase() } ?: MANUAL
    }
}

enum class WorkItemStatus(val wire: String) {
    QUEUED("queued"),
    PLANNED("planned"),
    COMPLETED("completed"),
    DISMISSED("dismissed");

    companion object {
        fun fromWire(value: String): WorkItemStatus =
            entries.firstOrNull { it.wire == value.trim().lowercase() } ?: QUEUED
    }
}

data class SuperAgentWorkItem(
    val id: String,
    val source: WorkItemSource,
    val externalId: String,
    val title: String,
    val body: String = "",
    val url: String = "",
    val status: WorkItemStatus = WorkItemStatus.QUEUED,
    val taskId: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * Super Agent 的原生多源工作项收件箱。
 *
 * 统一收纳 GitHub issue/PR、飞书任务/文档链接与手动条目，按 mission 隔离落在
 * filesDir/super-agent/work-items.json；只做轻量 JSON 读写，不驻留后台线程。
 */
internal object SuperAgentWorkItemRepository {
    private const val MAX_ITEMS_PER_MISSION = 120
    private const val MAX_MISSIONS = 30
    private const val MAX_TITLE_CHARS = 200
    private const val MAX_BODY_CHARS = 4_000
    private const val MAX_URL_CHARS = 500
    private const val FILE_VERSION = 1

    private val lock = Any()
    private var loadedFor: String? = null
    private val itemsByMission = LinkedHashMap<String, MutableList<SuperAgentWorkItem>>()

    fun list(context: Context, missionId: String): List<SuperAgentWorkItem> = synchronized(lock) {
        ensureLoaded(context)
        itemsByMission[missionId].orEmpty().sortedByDescending { it.updatedAt }
    }

    fun find(context: Context, missionId: String, itemId: String): SuperAgentWorkItem? = synchronized(lock) {
        ensureLoaded(context)
        itemsByMission[missionId]?.firstOrNull { it.id == itemId }
    }

    fun upsert(
        context: Context,
        missionId: String,
        source: WorkItemSource,
        externalId: String,
        title: String,
        body: String,
        url: String,
        now: Long,
    ): Pair<SuperAgentWorkItem, Boolean>? {
        val cleanTitle = title.trim().take(MAX_TITLE_CHARS).ifEmpty { fallbackTitle(source, externalId, url) }
        val cleanExternal = externalId.trim().take(200)
        val cleanUrl = url.trim().take(MAX_URL_CHARS)
        val cleanBody = body.trim().take(MAX_BODY_CHARS)
        val dedupeKey = cleanExternal.ifEmpty { cleanUrl }
        synchronized(lock) {
            ensureLoaded(context)
            val list = itemsByMission.getOrPut(missionId) { mutableListOf() }
            val existing = if (dedupeKey.isNotEmpty()) {
                list.firstOrNull { it.source == source && (it.externalId == dedupeKey || (cleanUrl.isNotEmpty() && it.url == cleanUrl)) }
            } else {
                null
            }
            if (existing != null) {
                val updated = existing.copy(
                    title = if (cleanTitle.isNotBlank()) cleanTitle else existing.title,
                    body = cleanBody.ifEmpty { existing.body },
                    url = cleanUrl.ifEmpty { existing.url },
                    updatedAt = now,
                )
                list[list.indexOf(existing)] = updated
                persistLocked(context)
                return updated to false
            }
            if (list.size >= MAX_ITEMS_PER_MISSION) {
                val removable = list.indexOfFirst { it.status != WorkItemStatus.QUEUED }
                if (removable >= 0) list.removeAt(removable) else return null
            }
            val item = SuperAgentWorkItem(
                id = "wi-${UUID.randomUUID().toString().take(8)}",
                source = source,
                externalId = cleanExternal,
                title = cleanTitle,
                body = cleanBody,
                url = cleanUrl,
                status = WorkItemStatus.QUEUED,
                createdAt = now,
                updatedAt = now,
            )
            list.add(0, item)
            persistLocked(context)
            return item to true
        }
    }

    fun update(
        context: Context,
        missionId: String,
        itemId: String,
        status: WorkItemStatus? = null,
        taskId: String? = null,
        title: String? = null,
        body: String? = null,
        now: Long,
    ): SuperAgentWorkItem? = synchronized(lock) {
        ensureLoaded(context)
        val list = itemsByMission[missionId] ?: return null
        val index = list.indexOfFirst { it.id == itemId }
        if (index < 0) return null
        val current = list[index]
        val updated = current.copy(
            status = status ?: current.status,
            taskId = taskId ?: current.taskId,
            title = title?.trim()?.take(MAX_TITLE_CHARS)?.ifEmpty { current.title } ?: current.title,
            body = body?.trim()?.take(MAX_BODY_CHARS) ?: current.body,
            updatedAt = now,
        )
        list[index] = updated
        persistLocked(context)
        updated
    }

    fun deleteMission(context: Context, missionId: String) {
        synchronized(lock) {
            ensureLoaded(context)
            if (itemsByMission.remove(missionId) != null) persistLocked(context)
        }
    }

    private fun fallbackTitle(source: WorkItemSource, externalId: String, url: String): String = when (source) {
        WorkItemSource.GITHUB -> "GitHub ${externalId.ifBlank { "issue" }}".trim()
        WorkItemSource.FEISHU -> "飞书工作项 ${externalId.ifBlank { url.takeLast(24) }}".trim()
        WorkItemSource.MANUAL -> externalId.ifBlank { "未命名工作项" }
    }

    private fun ensureLoaded(context: Context) {
        val appContext = context.applicationContext
        val key = appContext.filesDir.absolutePath
        if (loadedFor == key) return
        loadedFor = key
        itemsByMission.clear()
        val file = workItemsFile(appContext)
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val missions = root.optJSONArray("missions") ?: JSONArray()
            for (index in 0 until missions.length()) {
                val mission = missions.optJSONObject(index) ?: continue
                val missionId = mission.optString("mission_id").trim()
                if (missionId.isEmpty()) continue
                val array = mission.optJSONArray("items") ?: JSONArray()
                val list = mutableListOf<SuperAgentWorkItem>()
                for (itemIndex in 0 until array.length()) {
                    val item = array.optJSONObject(itemIndex) ?: continue
                    val id = item.optString("id").trim()
                    val title = item.optString("title").trim()
                    if (id.isEmpty() || title.isEmpty()) continue
                    list.add(
                        SuperAgentWorkItem(
                            id = id,
                            source = WorkItemSource.fromWire(item.optString("source")),
                            externalId = item.optString("external_id"),
                            title = title,
                            body = item.optString("body"),
                            url = item.optString("url"),
                            status = WorkItemStatus.fromWire(item.optString("status")),
                            taskId = item.optString("task_id").takeIf { it.isNotBlank() },
                            createdAt = item.optLong("created_at"),
                            updatedAt = item.optLong("updated_at"),
                        ),
                    )
                }
                itemsByMission[missionId] = list.take(MAX_ITEMS_PER_MISSION).toMutableList()
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Super Agent work items load failed: type=${throwable.safeLogType()}")
        }
    }

    private fun persistLocked(context: Context) {
        runCatching {
            val file = workItemsFile(context.applicationContext)
            file.parentFile?.mkdirs()
            while (itemsByMission.size > MAX_MISSIONS) {
                val oldest = itemsByMission.entries.minByOrNull { entry -> entry.value.maxOfOrNull { it.updatedAt } ?: 0L }?.key ?: break
                itemsByMission.remove(oldest)
            }
            val missions = JSONArray()
            for ((missionId, items) in itemsByMission) {
                val array = JSONArray()
                for (item in items.take(MAX_ITEMS_PER_MISSION)) {
                    array.put(
                        JSONObject()
                            .put("id", item.id)
                            .put("source", item.source.wire)
                            .put("external_id", item.externalId)
                            .put("title", item.title)
                            .put("body", item.body)
                            .put("url", item.url)
                            .put("status", item.status.wire)
                            .put("task_id", item.taskId.orEmpty())
                            .put("created_at", item.createdAt)
                            .put("updated_at", item.updatedAt),
                    )
                }
                missions.put(JSONObject().put("mission_id", missionId).put("items", array))
            }
            val root = JSONObject().put("version", FILE_VERSION).put("missions", missions)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Super Agent work items persist failed: type=${throwable.safeLogType()}")
        }
    }

    private fun workItemsFile(context: Context): File = File(context.filesDir, "super-agent/work-items.json")
}

internal data class GitHubIssueRef(val owner: String, val repo: String, val number: Int) {
    val externalId: String get() = "$owner/$repo#$number"
}

internal data class WorkItemDraft(
    val source: WorkItemSource,
    val externalId: String,
    val title: String,
    val body: String,
    val url: String,
    val warning: String = "",
)

/**
 * 轻量工作项来源解析：GitHub 公开 issue/PR 用 REST 匿名读取（可选 token 提高配额），
 * 飞书链接与普通文本不需要凭据，直接作为工作项入队，由模型/用户补充细节。
 */
internal object WorkItemImporter {
    private const val MAX_BODY_CHARS = 4_000
    private val GITHUB_URL = Regex("^https?://(?:www\\.)?github\\.com/([^/]+)/([^/]+)/(?:issues|pull)/(\\d+)(?:[/?#].*)?$")
    private val GITHUB_SHORT = Regex("^([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)#(\\d+)$")

    fun classify(url: String): WorkItemSource {
        val host = runCatching { URI(url.trim()).host.orEmpty().lowercase() }.getOrDefault("")
        return when {
            host == "github.com" || host.endsWith(".github.com") -> WorkItemSource.GITHUB
            host == "feishu.cn" || host.endsWith(".feishu.cn") || host.contains("larksuite.com") -> WorkItemSource.FEISHU
            else -> WorkItemSource.MANUAL
        }
    }

    fun parseGitHubRef(raw: String): GitHubIssueRef? {
        val value = raw.trim()
        GITHUB_URL.find(value)?.let { match ->
            val number = match.groupValues[3].toIntOrNull() ?: return null
            return GitHubIssueRef(match.groupValues[1], match.groupValues[2], number)
        }
        GITHUB_SHORT.find(value)?.let { match ->
            val number = match.groupValues[3].toIntOrNull() ?: return null
            return GitHubIssueRef(match.groupValues[1], match.groupValues[2], number)
        }
        return null
    }

    fun draftFromUrl(
        rawUrl: String,
        sourceHint: WorkItemSource? = null,
        titleHint: String = "",
        bodyHint: String = "",
        fetchGitHub: Boolean = true,
    ): WorkItemDraft {
        val url = rawUrl.trim()
        val source = sourceHint ?: classify(url)
        if (source == WorkItemSource.GITHUB && fetchGitHub) {
            val ref = parseGitHubRef(url)
            if (ref != null) {
                fetchGitHubIssue(ref, url)?.let { fetched ->
                    return WorkItemDraft(
                        source = WorkItemSource.GITHUB,
                        externalId = ref.externalId,
                        title = titleHint.trim().ifEmpty { fetched.title },
                        body = bodyHint.trim().ifEmpty { fetched.body },
                        url = url,
                    )
                }
                return WorkItemDraft(
                    source = WorkItemSource.GITHUB,
                    externalId = ref.externalId,
                    title = titleHint.trim().ifEmpty { "GitHub ${ref.externalId}" },
                    body = bodyHint.trim(),
                    url = url,
                    warning = "GitHub 详情拉取失败（网络受限或仓库非公开），已按链接入队。",
                )
            }
        }
        val fallbackTitle = when (source) {
            WorkItemSource.FEISHU -> "飞书工作项 ${url.takeLast(24).ifBlank { "未命名" }}"
            WorkItemSource.GITHUB -> "GitHub ${parseGitHubRef(url)?.externalId ?: url.takeLast(30)}"
            WorkItemSource.MANUAL -> titleHint.trim().ifEmpty { url.take(80).ifBlank { "未命名工作项" } }
        }
        return WorkItemDraft(
            source = source,
            externalId = when (source) {
                WorkItemSource.FEISHU -> url.substringAfterLast('/').substringBefore('?').ifBlank { url.take(120) }
                WorkItemSource.GITHUB -> parseGitHubRef(url)?.externalId ?: url.take(200)
                else -> url.take(200)
            },
            title = titleHint.trim().ifEmpty { fallbackTitle },
            body = bodyHint.trim(),
            url = url,
        )
    }

    private data class FetchedIssue(val title: String, val body: String)

    private fun fetchGitHubIssue(ref: GitHubIssueRef, fallbackUrl: String): FetchedIssue? {
        val token = runCatching {
            Prefs.localAgentPreferences()?.getString(Prefs.Keys.GITHUB_WORK_SOURCE_TOKEN, "").orEmpty().trim()
        }.getOrDefault("")
        val client = AgentHttpClient.client.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        val request = Request.Builder()
            .url("https://api.github.com/repos/${ref.owner}/${ref.repo}/issues/${ref.number}")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Eta-AI")
            .apply { if (token.isNotBlank()) header("Authorization", "Bearer $token") }
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                val json = JSONObject(response.body?.string().orEmpty())
                val title = json.optString("title").trim().ifEmpty { "GitHub ${ref.externalId}" }
                val body = buildString {
                    json.optString("body").trim().take(MAX_BODY_CHARS).let { if (it.isNotEmpty()) append(it) }
                    val state = json.optString("state")
                    if (state.isNotBlank()) append(if (isEmpty()) "" else "\n").append("state: $state")
                    val html = json.optString("html_url").ifBlank { fallbackUrl }
                    if (html.isNotBlank()) append(if (isEmpty()) "" else "\n").append(html)
                }
                FetchedIssue(title, body.take(MAX_BODY_CHARS))
            }
        } catch (_: IOException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
