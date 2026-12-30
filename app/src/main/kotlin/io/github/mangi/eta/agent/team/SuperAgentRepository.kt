package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

enum class SuperAgentStatus(val wire: String) {
    PLANNING("planning"),
    RUNNING("running"),
    WAITING_USER("waiting_user"),
    PAUSED("paused"),
    COMPLETED("completed"),
    STOPPED("stopped"),
    FAILED("failed");

    val active: Boolean
        get() = this == PLANNING || this == RUNNING || this == WAITING_USER || this == PAUSED

    companion object {
        fun fromWire(value: String): SuperAgentStatus =
            entries.firstOrNull { it.wire == value.trim().lowercase() } ?: PLANNING
    }
}

data class SuperAgentMission(
    val id: String,
    val title: String,
    val objective: String,
    val status: SuperAgentStatus,
    val conversationId: String? = null,
    val scopeKey: String? = null,
    val planSummary: String = "",
    val report: String = "",
    val question: String = "",
    val pendingLaunch: Boolean = false,
    val workspacePath: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * 原生 Super Agent 任务记录。
 *
 * 只保存状态与绑定关系，不另建一套模型循环：真正执行仍复用 Eta 现有 Agent Runtime、
 * 子代理并发与 Team 任务板。这样进程被杀或手机重启后，回到同一会话即可从任务板与历史继续。
 */
internal object SuperAgentRepository {
    const val PROMPT_PREFIX = "以 Super Agent 模式执行以下任务："
    const val DEFAULT_OBJECTIVE = "当前会话由 Super Agent 持续统筹，等待用户给出具体目标并分派团队推进。"

    private const val MAX_MISSIONS = 30
    private const val MAX_TEXT_CHARS = 12_000

    private val lock = Any()
    private var loadedFor: String? = null
    private val missions = ArrayList<SuperAgentMission>()

    fun list(context: Context): List<SuperAgentMission> = synchronized(lock) {
        ensureLoaded(context)
        missions.sortedByDescending { it.updatedAt }
    }

    fun createQueued(context: Context, title: String, objective: String, now: Long): SuperAgentMission? {
        val cleanObjective = objective.trim().take(MAX_TEXT_CHARS)
        if (cleanObjective.isEmpty()) return null
        val cleanTitle = title.trim().take(80).ifEmpty { cleanObjective.lineSequence().first().take(28) }
        val missionId = "sa-${UUID.randomUUID().toString().take(8)}"
        val mission = SuperAgentMission(
            id = missionId,
            title = cleanTitle,
            objective = cleanObjective,
            status = SuperAgentStatus.PLANNING,
            pendingLaunch = true,
            workspacePath = workspaceDir(context, missionId).absolutePath,
            createdAt = now,
            updatedAt = now,
        )
        synchronized(lock) {
            ensureLoaded(context)
            missions.add(0, mission)
            trimLocked()
            persistLocked(context)
        }
        return mission
    }

    /** 首次运行把这个待启动任务绑定到实际会话上；之后同一会话的每一轮都能识别 Super Agent 模式。 */
    fun bindPendingLaunch(
        context: Context,
        conversationId: String?,
        scopeKey: String,
        now: Long,
    ): SuperAgentMission? = synchronized(lock) {
        ensureLoaded(context)
        val mission = missions.filter { it.pendingLaunch }.maxByOrNull { it.createdAt } ?: return null
        // 同一个会话只允许一个进行中的 Super Agent，旧的占位/重复任务统一关闭，避免出现两张相同卡片。
        if (conversationId != null) {
            for (index in missions.indices) {
                val other = missions[index]
                if (other.id != mission.id && other.conversationId == conversationId && other.status.active) {
                    missions[index] = other.copy(status = SuperAgentStatus.STOPPED, updatedAt = now)
                }
            }
        }
        val updated = mission.copy(
            conversationId = conversationId,
            scopeKey = scopeKey,
            pendingLaunch = false,
            status = SuperAgentStatus.RUNNING,
            updatedAt = now,
        )
        replace(updated)
        persistLocked(context)
        updated
    }

    /**
     * 确保当前会话有一条进行中的 Super Agent 任务。
     * 加号面板 / 插件控制项开启 Super Agent 模式后，首轮运行或邀请智能体时调用；已有任务直接复用。
     */
    fun ensureForConversation(
        context: Context,
        conversationId: String?,
        scopeKey: String,
        objective: String,
        now: Long,
    ): SuperAgentMission? {
        if (conversationId.isNullOrBlank()) return null
        synchronized(lock) {
            ensureLoaded(context)
            findActiveByConversation(context, conversationId)?.let { return it }
            // 同一会话只保留一条进行中任务；之前遗留的重复进行中记录直接关闭。
            for (index in missions.indices) {
                val other = missions[index]
                if (other.conversationId == conversationId && other.status.active) {
                    missions[index] = other.copy(status = SuperAgentStatus.STOPPED, updatedAt = now)
                }
            }
            val cleanObjective = objective.trim().take(MAX_TEXT_CHARS)
                .ifEmpty { DEFAULT_OBJECTIVE }
            val missionId = "sa-${UUID.randomUUID().toString().take(8)}"
            val mission = SuperAgentMission(
                id = missionId,
                title = cleanObjective.lineSequence().first().take(28),
                objective = cleanObjective,
                status = SuperAgentStatus.RUNNING,
                conversationId = conversationId,
                scopeKey = scopeKey,
                pendingLaunch = false,
                workspacePath = workspaceDir(context, missionId).absolutePath,
                createdAt = now,
                updatedAt = now,
            )
            missions.add(0, mission)
            trimLocked()
            persistLocked(context)
            return mission
        }
    }

    /** 关闭当前会话的 Super Agent 模式：进行中的任务标记为已关闭并保留记录。 */
    fun disableForConversation(context: Context, conversationId: String?, now: Long): SuperAgentMission? {
        if (conversationId.isNullOrBlank()) return null
        synchronized(lock) {
            ensureLoaded(context)
            val active = missions
                .filter { it.conversationId == conversationId }
                .sortedByDescending { it.updatedAt }
                .firstOrNull { it.status.active }
                ?: return null
            val updated = active.copy(status = SuperAgentStatus.STOPPED, updatedAt = now)
            replace(updated)
            persistLocked(context)
            return updated
        }
    }

    private fun trimLocked() {
        while (missions.size > MAX_MISSIONS) {
            val removable = missions.indexOfLast { !it.pendingLaunch && !it.status.active }
            if (removable < 0) break
            missions.removeAt(removable)
        }
    }

    fun findActiveByConversation(context: Context, conversationId: String?): SuperAgentMission? {
        if (conversationId.isNullOrBlank()) return null
        synchronized(lock) {
            ensureLoaded(context)
            return missions
                .filter { it.conversationId == conversationId }
                .sortedByDescending { it.updatedAt }
                .firstOrNull { it.status.active }
        }
    }

    fun findActive(context: Context): SuperAgentMission? = synchronized(lock) {
        ensureLoaded(context)
        missions.filter { it.status.active && !it.pendingLaunch }.maxByOrNull { it.updatedAt }
            ?: missions.filter { it.status.active }.maxByOrNull { it.updatedAt }
    }

    fun findById(context: Context, missionId: String): SuperAgentMission? = synchronized(lock) {
        ensureLoaded(context)
        missions.firstOrNull { it.id == missionId }
    }

    fun update(
        context: Context,
        missionId: String,
        now: Long,
        status: SuperAgentStatus? = null,
        planSummary: String? = null,
        report: String? = null,
        question: String? = null,
    ): SuperAgentMission? = synchronized(lock) {
        ensureLoaded(context)
        val current = missions.firstOrNull { it.id == missionId } ?: return null
        val updated = current.copy(
            status = status ?: current.status,
            planSummary = planSummary?.trim()?.take(MAX_TEXT_CHARS) ?: current.planSummary,
            report = report?.trim()?.take(MAX_TEXT_CHARS) ?: current.report,
            question = question?.trim()?.take(2_000) ?: current.question,
            updatedAt = now,
        )
        replace(updated)
        persistLocked(context)
        updated
    }

    fun updateForConversation(
        context: Context,
        conversationId: String?,
        now: Long,
        status: SuperAgentStatus? = null,
        planSummary: String? = null,
        report: String? = null,
        question: String? = null,
    ): SuperAgentMission? {
        val mission = findActiveByConversation(context, conversationId) ?: return null
        return update(context, mission.id, now, status, planSummary, report, question)
    }

    fun delete(context: Context, missionId: String) {
        synchronized(lock) {
            ensureLoaded(context)
            if (missions.removeAll { it.id == missionId }) {
                persistLocked(context)
                SuperAgentWorkItemRepository.deleteMission(context, missionId)
            }
        }
    }

    private fun sanitizeLocked() {
        // 同一会话 + 同一目标只保留最新一条（倒序保留第一条）；自动生成的空占位任务若无进行中状态则清掉。
        val seen = HashSet<String>()
        val iterator = missions.iterator()
        while (iterator.hasNext()) {
            val mission = iterator.next()
            val key = "${mission.conversationId.orEmpty()}|${mission.objective}"
            if (!seen.add(key)) {
                iterator.remove()
                continue
            }
            if (mission.objective == DEFAULT_OBJECTIVE && !mission.status.active) {
                iterator.remove()
            }
        }
        // 同一会话只允许一条 active 任务。
        val activeByConversation = HashMap<String, SuperAgentMission>()
        for (mission in missions) {
            val cid = mission.conversationId ?: continue
            if (!mission.status.active) continue
            val kept = activeByConversation[cid]
            if (kept == null) {
                activeByConversation[cid] = mission
            } else if (mission.updatedAt > kept.updatedAt) {
                val idx = missions.indexOfFirst { it.id == kept.id }
                if (idx >= 0) missions[idx] = kept.copy(status = SuperAgentStatus.STOPPED)
                activeByConversation[cid] = mission
            } else {
                val idx = missions.indexOfFirst { it.id == mission.id }
                if (idx >= 0) missions[idx] = mission.copy(status = SuperAgentStatus.STOPPED)
            }
        }
    }

    private fun replace(updated: SuperAgentMission) {
        val index = missions.indexOfFirst { it.id == updated.id }
        if (index >= 0) missions[index] = updated else missions.add(0, updated)
    }

    private fun ensureLoaded(context: Context) {
        val appContext = context.applicationContext
        val key = appContext.filesDir.absolutePath
        if (loadedFor == key) return
        missions.clear()
        loadedFor = key
        val file = missionFile(appContext)
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val array = root.optJSONArray("missions") ?: JSONArray()
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                val objective = item.optString("objective").trim()
                if (id.isEmpty() || objective.isEmpty()) continue
                missions.add(
                    SuperAgentMission(
                        id = id,
                        title = item.optString("title").ifBlank { objective.take(28) },
                        objective = objective,
                        status = SuperAgentStatus.fromWire(item.optString("status")),
                        conversationId = item.optString("conversation_id").takeIf { it.isNotBlank() },
                        scopeKey = item.optString("scope_key").takeIf { it.isNotBlank() },
                        planSummary = item.optString("plan_summary"),
                        report = item.optString("report"),
                        question = item.optString("question"),
                        pendingLaunch = item.optBoolean("pending_launch", false),
                        workspacePath = item.optString("workspace_path").ifBlank {
                            workspaceDir(appContext, id).absolutePath
                        },
                        createdAt = item.optLong("created_at"),
                        updatedAt = item.optLong("updated_at"),
                    ),
                )
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Super Agent missions load failed: type=${throwable.safeLogType()}")
        }
        sanitizeLocked()
    }

    private fun persistLocked(context: Context) {
        runCatching {
            val file = missionFile(context.applicationContext)
            file.parentFile?.mkdirs()
            val array = JSONArray()
            for (mission in missions.take(MAX_MISSIONS)) {
                array.put(
                    JSONObject()
                        .put("id", mission.id)
                        .put("title", mission.title)
                        .put("objective", mission.objective)
                        .put("status", mission.status.wire)
                        .put("conversation_id", mission.conversationId ?: "")
                        .put("scope_key", mission.scopeKey ?: "")
                        .put("plan_summary", mission.planSummary)
                        .put("report", mission.report)
                        .put("question", mission.question)
                        .put("pending_launch", mission.pendingLaunch)
                        .put("workspace_path", mission.workspacePath.ifBlank {
                            workspaceDir(context.applicationContext, mission.id).absolutePath
                        })
                        .put("created_at", mission.createdAt)
                        .put("updated_at", mission.updatedAt),
                )
            }
            val root = JSONObject().put("version", 1).put("missions", array)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Super Agent missions persist failed: type=${throwable.safeLogType()}")
        }
    }

    /** 每个 Super Agent 任务一个隔离工作目录，供 worker 落中间产物；不启动任何额外进程。 */
    fun workspaceDir(context: Context, missionId: String): File {
        val dir = File(context.applicationContext.filesDir, "super-agent/workspaces/${missionId.take(64)}")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun missionFile(context: Context): File = File(context.filesDir, "super-agent/missions.json")
}
