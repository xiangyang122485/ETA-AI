package io.github.mangi.eta.agent.model

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * DSH 风格系统提示词命名段注册表（Eta 原生 Kotlin 实现）。
 *
 * 这里不引入 Cordis / Node 运行时，只用 Kotlin 数据结构表达需要的语义：
 * - layer 0 宿主内置段，layer 1 插件命名段，layer 2 当前会话预设覆盖；
 * - 同名段后注册者遮蔽前者，宿主内置段默认保留自己的排序位；
 * - 每个注册项记录 ownerId / activationGeneration，插件停用、撤销或卸载后下一次装配自动露出下层；
 * - 多个 complete 段同时生效属于配置错误，直接抛错，不再静默取最后一个；
 * - 绑定到工具 id 的 guidance 段在工具不可见时由 orderedEntries(visibleTools) 过滤。
 *
 * 每次 buildSystemMessages 都新建一个绑定 presetId + generation 的注册表，注册表之间不共享
 * 可变槽位，因此切换预设、重装插件或撤回权限不会污染旧快照。
 */
internal class SystemPromptConflictException(message: String) : IllegalStateException(message)

internal data class SystemPromptEntry(
    val name: String,
    var order: Int,
    var text: String?,
    var message: JSONObject? = null,
    var mergeGroup: String? = null,
    var complete: Boolean = false,
    var layer: Int = 0,
    var ownerId: String? = null,
    var ownerGeneration: Long? = null,
    var toolId: String? = null,
)

internal object PromptToolIds {
    const val TERMINAL = "terminal"
    const val DEVICE_DIRECT = "device_direct"
    const val WEB_SEARCH = "web_search"
    const val BROWSER = "browser"
    const val SUBAGENT = "subagent"
}

internal class SystemPromptRegistry(
    val presetId: String,
    val presetGeneration: Long,
) {
    companion object {
        private val generationCounter = AtomicLong(0L)
        fun nextGeneration(): Long = generationCounter.incrementAndGet()
    }

    private val entries = LinkedHashMap<String, SystemPromptEntry>()

    fun registerHost(
        name: String,
        order: Int,
        text: String? = null,
        message: JSONObject? = null,
        mergeGroup: String? = null,
        complete: Boolean = false,
        toolId: String? = null,
    ) {
        entries[name] = SystemPromptEntry(
            name = name,
            order = order,
            text = text,
            message = message,
            mergeGroup = mergeGroup,
            complete = complete,
            layer = 0,
            toolId = toolId,
        )
    }

    fun registerPlugin(
        name: String,
        order: Int,
        text: String,
        complete: Boolean,
        ownerId: String,
        ownerGeneration: Long,
        preserveHostOrder: Boolean,
    ) {
        val existing = entries[name]
        if (existing != null) {
            existing.text = text
            existing.message = null
            existing.complete = complete
            existing.layer = 1
            existing.ownerId = ownerId
            existing.ownerGeneration = ownerGeneration
            if (!preserveHostOrder) existing.order = order
        } else {
            entries[name] = SystemPromptEntry(
                name = name,
                order = order,
                text = text,
                complete = complete,
                layer = 1,
                ownerId = ownerId,
                ownerGeneration = ownerGeneration,
            )
        }
    }

    fun applyPresetOverride(name: String, text: String) {
        val existing = entries[name]
        if (existing != null) {
            val blocked = text.isBlank()
            existing.text = if (blocked) null else text
            existing.message = null
            if (blocked) existing.complete = false
            existing.layer = 2
            existing.ownerId = null
            existing.ownerGeneration = null
        } else if (text.isNotBlank()) {
            entries[name] = SystemPromptEntry(
                name = name,
                order = 7000,
                text = text,
                layer = 2,
            )
        }
    }

    /** DSH 语义：complete 段独占完整系统提示词；多个 complete 冲突必须显式失败。 */
    fun resolveComplete(): SystemPromptEntry? {
        val completeEntries = entries.values.filter { it.complete && it.text?.isNotBlank() == true }
        if (completeEntries.size > 1) {
            throw SystemPromptConflictException(
                "conflicting complete system prompt sections: " +
                    completeEntries.sortedWith(compareBy<SystemPromptEntry> { it.order }.thenBy { it.name })
                        .joinToString { it.name },
            )
        }
        return completeEntries.singleOrNull()
    }

    /** 实际渲染顺序；toolId 非空的段只在对应工具本轮可见时输出。 */
    fun orderedEntries(visibleTools: Set<String> = emptySet()): List<SystemPromptEntry> =
        entries.values
            .filter { it.message != null || it.text?.isNotBlank() == true }
            .filter { it.toolId == null || it.toolId in visibleTools }
            .sortedWith(compareBy<SystemPromptEntry> { it.order }.thenBy { it.name })

    fun entry(name: String): SystemPromptEntry? = entries[name]

    fun names(): Set<String> = entries.keys

    fun snapshot(): List<SystemPromptEntry> =
        entries.values.map { it.copy() }.sortedWith(compareBy<SystemPromptEntry> { it.order }.thenBy { it.name })
}
