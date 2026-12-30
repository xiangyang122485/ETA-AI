package io.github.mangi.eta.agent.team

import android.content.Context
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class TeamMessage(
    val id: String,
    val from: String,
    val to: String,
    val content: String,
    val timestamp: Long,
)

data class InvitedAgent(
    val id: String,
    /** 团队成员名 / subagent 的 name，必须是合法 kebab-case 角色 id。 */
    val name: String,
    val roleId: String,
    val invitedAt: Long,
    /** 角色中文名，仅用于界面展示。 */
    val displayName: String = "",
)

data class TeamBoardSnapshot(
    val scopeKey: String,
    val conversationId: String?,
    val updatedAt: Long,
    val board: TeamTaskBoard,
    val messages: List<TeamMessage>,
    val invitedAgents: List<InvitedAgent> = emptyList(),
)

/**
 * Agent Team 任务板与团队消息的本地持久化。
 *
 * 每个会话（browserKey）一份任务板，统一落在 filesDir/agent-team/boards.json；写入走临时文件 + rename，
 * 只在有任务板变化时落盘，空闲没有常驻线程或轮询。
 */
internal object TeamBoardRepository {
    private const val FILE_VERSION = 1
    private const val MAX_BOARDS = 24
    private const val MAX_MESSAGES_PER_BOARD = 200
    private const val MAX_MESSAGE_CHARS = 2_000

    private data class BoardRecord(
        var conversationId: String? = null,
        var updatedAt: Long = 0L,
        var board: TeamTaskBoard = TeamTaskBoard(),
        var messages: List<TeamMessage> = emptyList(),
        var invitedAgents: List<InvitedAgent> = emptyList(),
    )

    private val lock = Any()
    private var loadedFor: String? = null
    private val boards = LinkedHashMap<String, BoardRecord>()

    fun snapshots(context: Context): List<TeamBoardSnapshot> = synchronized(lock) {
        ensureLoaded(context)
        boards.entries
            .sortedByDescending { it.value.updatedAt }
            .map { (scope, record) ->
                TeamBoardSnapshot(
                    scopeKey = scope,
                    conversationId = record.conversationId,
                    updatedAt = record.updatedAt,
                    board = record.board,
                    messages = record.messages,
                    invitedAgents = record.invitedAgents,
                )
            }
    }

    fun snapshot(context: Context, scopeKey: String): TeamBoardSnapshot? = synchronized(lock) {
        ensureLoaded(context)
        val record = boards[scopeKey] ?: return null
        TeamBoardSnapshot(
            scopeKey = scopeKey,
            conversationId = record.conversationId,
            updatedAt = record.updatedAt,
            board = record.board,
            messages = record.messages,
            invitedAgents = record.invitedAgents,
        )
    }

    fun bindConversation(context: Context, scopeKey: String, conversationId: String?, now: Long) {
        if (scopeKey.isBlank()) return
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards.getOrPut(scopeKey) { BoardRecord() }
            if (conversationId.isNullOrBlank() || record.conversationId == conversationId) return@synchronized
            record.conversationId = conversationId
            record.updatedAt = now
            persistLocked(context)
        }
    }

    /** 「邀请智能体」：把角色登记为当前会话团队的可派发成员，供 agent_team(members) 查看。 */
    fun inviteAgent(
        context: Context,
        scopeKey: String,
        conversationId: String?,
        roleId: String,
        displayName: String = roleId,
        now: Long,
    ): InvitedAgent? {
        if (scopeKey.isBlank() || roleId.isBlank()) return null
        val cleanRoleId = roleId.trim().lowercase()
        val cleanDisplay = displayName.trim().ifEmpty { cleanRoleId }.take(60)
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards.getOrPut(scopeKey) { BoardRecord() }
            if (!conversationId.isNullOrBlank()) record.conversationId = conversationId
            // 迁移旧数据：旧版把中文显示名当成成员名，subagent 会因名称非法无法派发；统一改回角色 id。
            val migrated = record.invitedAgents.map { agent ->
                if (agent.roleId == cleanRoleId && agent.name != cleanRoleId) {
                    agent.copy(name = cleanRoleId, displayName = agent.displayName.ifBlank { agent.name })
                } else {
                    agent
                }
            }
            if (migrated != record.invitedAgents) record.invitedAgents = migrated
            val existing = record.invitedAgents.firstOrNull { it.roleId == cleanRoleId || it.name == cleanRoleId }
            if (existing != null) {
                persistLocked(context)
                return existing
            }
            val invited = InvitedAgent(
                id = "invited-${UUID.randomUUID().toString().take(8)}",
                name = cleanRoleId,
                roleId = cleanRoleId,
                invitedAt = now,
                displayName = cleanDisplay,
            )
            record.invitedAgents = record.invitedAgents + invited
            record.updatedAt = now
            persistLocked(context)
            return invited
        }
    }

    fun apply(
        context: Context,
        scopeKey: String,
        actor: String,
        action: String,
        arguments: JSONObject,
        now: Long,
    ): TeamActionResult {
        if (scopeKey.isBlank()) return TeamActionResult(false, "TEAM_SCOPE_MISSING", "缺少团队任务板所在会话。")
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards.getOrPut(scopeKey) { BoardRecord() }
            val board = record.board
            val revision = arguments.optLong("expected_revision", -1L).takeIf { it >= 0L }
            val taskId = arguments.optString("task_id").trim()
            val (nextBoard, result) = when (action) {
                "create" -> board.create(
                    subject = arguments.optString("subject"),
                    description = arguments.optString("description"),
                    dependencies = arguments.optStringList("dependencies"),
                    writeScopes = arguments.optStringList("write_scopes"),
                    owner = arguments.optString("owner").takeIf { it.isNotBlank() },
                    actor = actor,
                    now = now,
                )
                "update" -> board.update(
                    taskId = taskId,
                    expectedRevision = revision,
                    subject = arguments.optStringOrNull("subject"),
                    description = arguments.optStringOrNull("description"),
                    dependencies = arguments.optStringListOrNull("dependencies"),
                    writeScopes = arguments.optStringListOrNull("write_scopes"),
                    owner = arguments.optStringOrNull("owner"),
                    actor = actor,
                    now = now,
                )
                "claim" -> board.claim(taskId, revision, actor, now)
                "release" -> board.release(taskId, revision, actor, now)
                "complete" -> board.complete(taskId, revision, actor, arguments.optString("result"), now)
                "reopen" -> board.reopen(taskId, revision, actor, now)
                "delete" -> board.delete(
                    taskId, revision, actor, now,
                    reason = arguments.optString("reason"),
                )
                else -> return TeamActionResult(false, "UNKNOWN_ACTION", "未知的 agent_team 动作：$action")
            }
            if (result.ok) {
                record.board = nextBoard
                record.updatedAt = now
                persistLocked(context)
            }
            return result
        }
    }

    fun sendMessage(
        context: Context,
        scopeKey: String,
        from: String,
        to: String,
        content: String,
        now: Long,
    ): TeamActionResult {
        val cleanTo = to.trim().take(64)
        val cleanContent = content.trim().take(MAX_MESSAGE_CHARS)
        if (cleanTo.isEmpty()) return TeamActionResult(false, "RECIPIENT_REQUIRED", "to 不能为空；填 lead 或某个 teammate 名称。")
        if (cleanContent.isEmpty()) return TeamActionResult(false, "MESSAGE_REQUIRED", "消息内容不能为空。")
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards.getOrPut(scopeKey) { BoardRecord() }
            val message = TeamMessage(
                id = "msg-${UUID.randomUUID().toString().take(8)}",
                from = from,
                to = cleanTo,
                content = cleanContent,
                timestamp = now,
            )
            record.messages = (record.messages + message).takeLast(MAX_MESSAGES_PER_BOARD)
            record.updatedAt = now
            persistLocked(context)
            return TeamActionResult(true, message = "已发送给 $cleanTo")
        }
    }

    fun inbox(context: Context, scopeKey: String, member: String, limit: Int = 20): List<TeamMessage> {
        synchronized(lock) {
            ensureLoaded(context)
            val messages = boards[scopeKey]?.messages.orEmpty()
            return messages
                .filter { it.to == member || it.to == "all" || it.to == "*" }
                .takeLast(limit.coerceIn(1, 50))
        }
    }

    /** teammate 被中断时释放其进行中任务，返回被释放的任务列表。 */
    fun releaseOwnedBy(context: Context, scopeKey: String, agent: String, now: Long): List<TeamTask> {
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards[scopeKey] ?: return emptyList()
            val (nextBoard, released) = record.board.releaseOwnedBy(agent, now)
            if (released.isNotEmpty()) {
                record.board = nextBoard
                record.updatedAt = now
                persistLocked(context)
            }
            return released
        }
    }

    fun clearCompleted(context: Context, scopeKey: String, now: Long) {
        synchronized(lock) {
            ensureLoaded(context)
            val record = boards[scopeKey] ?: return
            val remaining = record.board.tasks.filterNot { it.status == TeamTaskStatus.COMPLETED }
            if (remaining.size == record.board.tasks.size) return
            record.board = TeamTaskBoard(remaining, record.board.tombstones)
            record.updatedAt = now
            persistLocked(context)
        }
    }

    fun deleteBoard(context: Context, scopeKey: String) {
        synchronized(lock) {
            ensureLoaded(context)
            if (boards.remove(scopeKey) != null) persistLocked(context)
        }
    }

    private fun ensureLoaded(context: Context) {
        val appContext = context.applicationContext
        val key = appContext.filesDir.absolutePath
        if (loadedFor == key) return
        boards.clear()
        loadedFor = key
        val file = boardFile(appContext)
        if (!file.exists()) return
        runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val array = root.optJSONArray("boards") ?: JSONArray()
            for (index in 0 until array.length()) {
                val entry = array.optJSONObject(index) ?: continue
                val scope = entry.optString("scope_key")
                if (scope.isBlank()) continue
                val record = BoardRecord(
                    conversationId = entry.optString("conversation_id").takeIf { it.isNotBlank() },
                    updatedAt = entry.optLong("updated_at"),
                    board = TeamTaskBoard(
                        tasks = entry.optJSONArray("tasks").parseTasks(),
                        tombstones = entry.optJSONArray("tombstones").parseTombstones(),
                    ),
                    messages = entry.optJSONArray("messages").parseMessages(),
                    invitedAgents = entry.optJSONArray("invited_agents").parseInvitedAgents(),
                )
                boards[scope] = record
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Agent team boards load failed: type=${throwable.safeLogType()}")
        }
    }

    private fun persistLocked(context: Context) {
        runCatching {
            val file = boardFile(context.applicationContext)
            file.parentFile?.mkdirs()
            while (boards.size > MAX_BOARDS) {
                val oldest = boards.entries.minByOrNull { it.value.updatedAt }?.key ?: break
                boards.remove(oldest)
            }
            val array = JSONArray()
            for ((scope, record) in boards) {
                array.put(
                    JSONObject()
                        .put("scope_key", scope)
                        .put("conversation_id", record.conversationId ?: "")
                        .put("updated_at", record.updatedAt)
                        .put("tasks", record.board.tasks.tasksToJson())
                        .put("tombstones", record.board.tombstones.tombstonesToJson())
                        .put("messages", record.messages.messagesToJson())
                        .put("invited_agents", record.invitedAgents.invitedAgentsToJson()),
                )
            }
            val root = JSONObject().put("version", FILE_VERSION).put("boards", array)
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { throwable ->
            AndroidAgentLogger.warn("Agent team boards persist failed: type=${throwable.safeLogType()}")
        }
    }

    private fun boardFile(context: Context): File = File(context.filesDir, "agent-team/boards.json")

    private fun List<TeamTask>.tasksToJson(): JSONArray = JSONArray().also { array ->
        for (task in this) {
            array.put(
                JSONObject()
                    .put("id", task.id)
                    .put("subject", task.subject)
                    .put("description", task.description)
                    .put("status", task.status.wire)
                    .put("owner", task.owner ?: "")
                    .put("dependencies", JSONArray(task.dependencies))
                    .put("write_scopes", JSONArray(task.writeScopes))
                    .put("revision", task.revision)
                    .put("created_at", task.createdAt)
                    .put("updated_at", task.updatedAt)
                    .put("result", task.result)
                    .put("created_by", task.createdBy),
            )
        }
    }

    private fun List<TeamMessage>.messagesToJson(): JSONArray = JSONArray().also { array ->
        for (message in this) {
            array.put(
                JSONObject()
                    .put("id", message.id)
                    .put("from", message.from)
                    .put("to", message.to)
                    .put("content", message.content)
                    .put("timestamp", message.timestamp),
            )
        }
    }

    private fun List<TeamTaskTombstone>.tombstonesToJson(): JSONArray = JSONArray().also { array ->
        for (tombstone in this) {
            array.put(
                JSONObject()
                    .put("id", tombstone.id)
                    .put("subject", tombstone.subject)
                    .put("deleted_by", tombstone.deletedBy)
                    .put("deleted_at", tombstone.deletedAt)
                    .put("reason", tombstone.reason),
            )
        }
    }

    private fun JSONArray?.parseTombstones(): List<TeamTaskTombstone> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty()) continue
                add(
                    TeamTaskTombstone(
                        id = id,
                        subject = item.optString("subject"),
                        deletedBy = item.optString("deleted_by").ifBlank { "lead" },
                        deletedAt = item.optLong("deleted_at"),
                        reason = item.optString("reason"),
                    ),
                )
            }
        }.takeLast(TeamTaskBoard.MAX_TOMBSTONES)
    }

    private fun JSONArray?.parseTasks(): List<TeamTask> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val id = item.optString("id").trim()
                val subject = item.optString("subject").trim()
                if (id.isEmpty() || subject.isEmpty()) continue
                add(
                    TeamTask(
                        id = id,
                        subject = subject,
                        description = item.optString("description"),
                        status = TeamTaskStatus.fromWire(item.optString("status")) ?: TeamTaskStatus.PENDING,
                        owner = item.optString("owner").takeIf { it.isNotBlank() },
                        dependencies = item.optJSONArray("dependencies").toStringList(),
                        writeScopes = item.optJSONArray("write_scopes").toStringList(),
                        revision = item.optLong("revision", 1L).coerceAtLeast(1L),
                        createdAt = item.optLong("created_at"),
                        updatedAt = item.optLong("updated_at"),
                        result = item.optString("result"),
                        createdBy = item.optString("created_by").ifBlank { "lead" },
                    ),
                )
            }
        }
    }

    private fun List<InvitedAgent>.invitedAgentsToJson(): JSONArray = JSONArray().also { array ->
        for (agent in this) {
            array.put(
                JSONObject()
                    .put("id", agent.id)
                    .put("name", agent.name)
                    .put("role_id", agent.roleId)
                    .put("display_name", agent.displayName)
                    .put("invited_at", agent.invitedAt),
            )
        }
    }

    private fun JSONArray?.parseInvitedAgents(): List<InvitedAgent> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val roleId = item.optString("role_id").trim()
                if (roleId.isEmpty()) continue
                val cleanRoleId = roleId.trim().lowercase()
                val rawName = item.optString("name").trim()
                val validName = Regex("^[a-z][a-z0-9-]{0,47}$").matches(rawName)
                val rawDisplay = item.optString("display_name").trim()
                add(
                    InvitedAgent(
                        id = item.optString("id").ifBlank { "invited-$cleanRoleId" },
                        name = if (validName) rawName else cleanRoleId,
                        roleId = cleanRoleId,
                        invitedAt = item.optLong("invited_at"),
                        displayName = rawDisplay.ifBlank { if (!validName) rawName else cleanRoleId },
                    ),
                )
            }
        }
    }

    private fun JSONArray?.parseMessages(): List<TeamMessage> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val item = optJSONObject(index) ?: continue
                val content = item.optString("content")
                if (content.isBlank()) continue
                add(
                    TeamMessage(
                        id = item.optString("id"),
                        from = item.optString("from").ifBlank { "lead" },
                        to = item.optString("to").ifBlank { "lead" },
                        content = content,
                        timestamp = item.optLong("timestamp"),
                    ),
                )
            }
        }.takeLast(MAX_MESSAGES_PER_BOARD)
    }

    private fun JSONArray?.toStringList(): List<String> {
        if (this == null) return emptyList()
        return buildList {
            for (index in 0 until length()) {
                val value = optString(index).trim()
                if (value.isNotEmpty()) add(value)
            }
        }
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key) else null

    private fun JSONObject.optStringList(key: String): List<String> = keyList(key, orNull = false).orEmpty()

    private fun JSONObject.optStringListOrNull(key: String): List<String>? = keyList(key, orNull = true)

    private fun JSONObject.keyList(key: String, orNull: Boolean): List<String>? {
        if (!has(key) || isNull(key)) return if (orNull) null else emptyList()
        val array = optJSONArray(key)
        if (array != null) return array.toStringList()
        val raw = optString(key).trim()
        if (raw.isEmpty()) return emptyList()
        // 也接受逗号分隔，模型偶尔会省掉数组写法。
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    }
}