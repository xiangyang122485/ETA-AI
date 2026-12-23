package io.github.mangi.eta.agent.tool

import org.json.JSONArray
import org.json.JSONObject

/** 目录里声明的一个整数参数界：缺席就放行，填了却越界必须报出来。 */
internal data class Bound(val key: String, val min: Int, val max: Int)

/**
 * 列表类工具共用的分页契约。
 *
 * 目录写了 `offset`、实现却把它当装饰，是"结果超载不丢内容"这一族里最难查的一种：调用照样 `ok=true`，
 * 只是每一页都返回同一批行，模型翻三次就断言"一共就这些"。`has_more`/`next_offset` 是让这条错误在
 * 工具行摘要里当场显形的两个字段——`AgentPhoneResultFormatter` 判的就是 `has_more`，只给 `truncated`
 * 的列表永远说不出「还有更多」。
 */
internal object DeviceListPaging {
    const val MAX_OFFSET = 10_000

    data class Window(val offset: Int, val limit: Int)

    /**
     * `limit` 只决定"最多给几条"，多要一点少要一点都改不了内容集合，夹紧即可；
     * `offset` 和筛选条件决定"给看哪几条"，悄悄换成另一个值等于替模型编造一次筛选结果。
     */
    fun window(args: JSONObject, defaultLimit: Int, maxLimit: Int): Window =
        Window(args.optInt("offset", 0), args.optInt("limit", defaultLimit).coerceIn(1, maxLimit))

    /**
     * 返回可以直接念给模型的一句说明；全部合法时返回 null。
     *
     * 字符串 `"2"` 和小数 `2.5` 也算不合法：`optInt` 会把前者当缺席、把后者截断，
     * 于是同一份参数在这条工具里是"合法"的，到别处又是另一个页号。
     */
    fun rejectOutOfRange(args: JSONObject, vararg bounds: Bound): String? =
        bounds.firstNotNullOfOrNull { bound ->
            if (!args.has(bound.key)) return@firstNotNullOfOrNull null
            val number = args.opt(bound.key) as? Number
                ?: return@firstNotNullOfOrNull "${bound.key} 必须是整数"
            val value = number.toDouble()
            when {
                !value.isFinite() || value != kotlin.math.floor(value) -> "${bound.key} 必须是整数"
                value < bound.min || value > bound.max -> "${bound.key} 要在 ${bound.min} 到 ${bound.max} 之间"
                else -> null
            }
        }

    /** 数据库侧只能靠「多取一条」判断后面还有没有；返回 true 时把多出来的那条扔掉。 */
    fun trimOverfetch(items: JSONArray, limit: Int): Boolean {
        val hasMore = items.length() > limit
        while (items.length() > limit) items.remove(items.length() - 1)
        return hasMore
    }

    /** [hasMore] 由调用方判断：登记表那边整份在内存里数得准，数据库那边用 [trimOverfetch]。 */
    fun page(tool: String, items: JSONArray, window: Window, hasMore: Boolean): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("tool", tool)
            .put("items", items)
            .put("count", items.length())
            .put("offset", window.offset)
            .put("has_more", hasMore)
            .put("truncated", hasMore)
            .apply { if (hasMore) put("next_offset", window.offset + items.length()) }
}

/**
 * 游标的唯一写法：后面还有就给出下一页起点，翻到底就**让这个键不出现**。
 *
 * 两个理由都在这条链上：
 * - 键在、值为空，模型看到的仍是「有一个游标可以传」，于是拿空值续读、把末页重播一遍，再宣布已经读全。
 *   这和吞参数同型——不报失败，只自信讲错。
 * - 给出的游标下一次必须能当 `offset` 收回来。越界的那一页不给键，改标 `pagination_limited`，
 *   让「后面还有但翻不动」跟「已经没有下一页」是两种形状。
 *
 * 已经在别处自己报 `pagination_limited` 的调用方可以直接接这条：同值重复写入不改变结果。
 */
internal fun JSONObject.putCursor(
    hasMore: Boolean,
    next: Int,
    maxOffset: Int = DeviceListPaging.MAX_OFFSET,
): JSONObject = apply {
    if (!hasMore) return@apply
    if (next <= maxOffset) put("next_offset", next) else put("pagination_limited", true)
}
