package io.github.mangi.eta.agent.plan

import android.content.Context
import io.github.mangi.eta.data.db.ConversationPlanEntity
import io.github.mangi.eta.data.db.EtaDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

internal enum class PlanStatus(val id: String) {
    PENDING("pending"),
    DOING("doing"),
    DONE("done"),
    BLOCKED("blocked"),
    ;

    companion object {
        fun of(raw: String): PlanStatus? = entries.firstOrNull { it.id == raw.trim().lowercase() }
    }
}

internal data class PlanItem(
    val id: String,
    val title: String,
    val status: PlanStatus,
)

/** 一份计划账；[unfinished] 决定收尾自检是否要补一轮核对。 */
internal data class PlanSnapshot(
    val items: List<PlanItem>,
    val updatedAt: Long = 0,
) {
    val unfinished: Boolean
        get() = items.any { it.status != PlanStatus.DONE }

    fun counts(): Map<String, Int> = PlanStatus.entries.associate { status ->
        status.id to items.count { it.status == status }
    }

    fun render(): String {
        val counts = counts()
        val header = "计划账：${items.size} 项" +
            "（完成 ${counts.getValue(PlanStatus.DONE.id)}，" +
            "进行中 ${counts.getValue(PlanStatus.DOING.id)}，" +
            "未开始 ${counts.getValue(PlanStatus.PENDING.id)}，" +
            "受阻 ${counts.getValue(PlanStatus.BLOCKED.id)}）"
        return buildString {
            append(header)
            items.forEach { item ->
                append('\n')
                append(marker(item.status)).append(' ').append(item.title)
            }
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("updated_at", updatedAt)
        .put("counts", JSONObject(counts()))
        .put("items", JSONArray().also { array ->
            items.forEach { item ->
                array.put(
                    JSONObject()
                        .put("id", item.id)
                        .put("title", item.title)
                        .put("status", item.status.id)
                )
            }
        })

    companion object {
        private fun marker(status: PlanStatus): String = when (status) {
            PlanStatus.DONE -> "[x]"
            PlanStatus.DOING -> "[>]"
            PlanStatus.BLOCKED -> "[!]"
            PlanStatus.PENDING -> "[ ]"
        }

        fun parse(raw: String?, updatedAt: Long = 0): PlanSnapshot? {
            if (raw.isNullOrBlank()) return null
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
            val array = root.optJSONArray("items") ?: return null
            val items = buildList {
                for (index in 0 until array.length()) {
                    val entry = array.optJSONObject(index) ?: continue
                    val title = entry.optString("title").trim()
                    val status = PlanStatus.of(entry.optString("status")) ?: continue
                    if (title.isEmpty()) continue
                    add(PlanItem(entry.optString("id").ifBlank { "p${index + 1}" }, title, status))
                }
            }
            return PlanSnapshot(
                items = items.take(TaskPlanStore.MAX_ITEMS),
                updatedAt = root.optLong("updated_at", updatedAt),
            )
        }
    }
}

/**
 * 计划账的读写口。
 *
 * 有会话 id 时落库（进程死亡后还能读到）；定时任务等没有会话的 run 只留在本次进程内。
 */
internal class TaskPlanStore(
    private val context: Context?,
    private val conversationId: String?,
) {
    @Volatile
    private var memory: PlanSnapshot? = null

    fun load(): PlanSnapshot? {
        val id = conversationId?.takeIf { it.isNotBlank() }
        if (id == null || context == null) return memory
        return runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).conversationPlanDao().byConversation(id)?.let { stored ->
                PlanSnapshot.parse(stored.planJson, stored.updatedAt)
            }
        }
    }

    fun save(items: List<PlanItem>, now: Long = System.currentTimeMillis()): PlanSnapshot {
        val snapshot = PlanSnapshot(items, now)
        val id = conversationId?.takeIf { it.isNotBlank() }
        if (id == null || context == null) {
            memory = snapshot
            return snapshot
        }
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(context.applicationContext).conversationPlanDao().upsert(
                ConversationPlanEntity(
                    conversationId = id,
                    planJson = JSONObject().put("items", JSONArray().also { array ->
                        items.forEach { item ->
                            array.put(
                                JSONObject()
                                    .put("id", item.id)
                                    .put("title", item.title)
                                    .put("status", item.status.id)
                            )
                        }
                    }).put("updated_at", now).toString(),
                    updatedAt = now,
                )
            )
        }
        return snapshot
    }

    fun clear() {
        memory = null
        val id = conversationId?.takeIf { it.isNotBlank() } ?: return
        val app = context?.applicationContext ?: return
        runBlocking(Dispatchers.IO) {
            EtaDatabase.get(app).conversationPlanDao().delete(id)
        }
    }

    companion object {
        const val MAX_ITEMS = 12
        const val MAX_TITLE_CHARS = 80
    }
}

/** 聊天页订阅当前会话的计划账；没有会话 id 时返回空流。 */
internal fun observeTaskPlan(context: Context, conversationId: String?): Flow<PlanSnapshot?> {
    val id = conversationId?.takeIf { it.isNotBlank() } ?: return kotlinx.coroutines.flow.flowOf(null)
    return EtaDatabase.get(context.applicationContext).conversationPlanDao().observe(id)
        .map { stored -> stored?.let { PlanSnapshot.parse(it.planJson, it.updatedAt) } }
}

/** `task_plan` 的执行体：多步任务的步骤清单，跨中断保留。 */
internal class TaskPlanTool(private val store: TaskPlanStore) {
    fun execute(args: JSONObject): String = when (val action = args.optString("action").trim()) {
        "update" -> update(args)
        "read" -> read()
        "clear" -> clear()
        "" -> throw IllegalArgumentException("action 不能为空")
        else -> throw IllegalArgumentException("未知 action：$action")
    }

    private fun update(args: JSONObject): String {
        val raw = args.optJSONArray("items") ?: throw IllegalArgumentException("update 需要 items 数组")
        require(raw.length() > 0) { "items 不能为空；清空计划请用 action=clear" }
        require(raw.length() <= TaskPlanStore.MAX_ITEMS) {
            "计划最多 ${TaskPlanStore.MAX_ITEMS} 项，请合并或删减"
        }
        val items = buildList {
            for (index in 0 until raw.length()) {
                val entry = raw.optJSONObject(index) ?: throw IllegalArgumentException("items[$index] 必须是对象")
                val title = entry.optString("title").trim()
                require(title.isNotEmpty()) { "items[$index].title 不能为空" }
                require(title.length <= TaskPlanStore.MAX_TITLE_CHARS) {
                    "items[$index].title 最长 ${TaskPlanStore.MAX_TITLE_CHARS} 字"
                }
                val status = PlanStatus.of(entry.optString("status"))
                    ?: throw IllegalArgumentException("items[$index].status 只能是 pending、doing、done、blocked")
                add(PlanItem(id = "p${index + 1}", title = title, status = status))
            }
        }
        val snapshot = store.save(items)
        return JSONObject()
            .put("ok", true)
            .put("plan", snapshot.toJson())
            .put("render", snapshot.render())
            .toString()
    }

    private fun read(): String {
        val snapshot = store.load()
        return JSONObject()
            .put("ok", true)
            .put("plan", snapshot?.toJson() ?: JSONObject.NULL)
            .put("render", snapshot?.render() ?: "计划账为空")
            .toString()
    }

    private fun clear(): String {
        store.clear()
        return JSONObject().put("ok", true).put("cleared", true).toString()
    }
}
