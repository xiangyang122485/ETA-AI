package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentContextAppToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentSkillToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools

/**
 * #140：结果里带着 `has_more`/`next_offset`，目录却没声明 `offset`，等于把游标递给模型又不给它填的地方。
 *
 * 这一族已经修过四批（#136–#139），每次都是"某一条工具"被漏掉；这里按执行路径把名单一起钉住：
 * - 走 [io.github.mangi.eta.agent.phone.NativePersonalQueries] 的 8 条搜索（实现早就认 offset/sort）；
 * - `top_memory_apps` / `top_storage_apps` 的实时排名；
 * - `search_apps` 与 `skills_list` 的内存匹配表。
 *
 * 目录里声明了 `offset` 却没人读，是 #135 那一族；这里守的是反向：实现了却没声明，模型同样够不着。
 */
class AgentListToolSchemaTest {
    private val tools =
        JSONArray().also {
            AgentDeviceToolCatalog.appendTo(it, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)
            AgentContextAppToolCatalog.appendTo(it)
            AgentSkillToolCatalog.appendTo(it)
        }

    @Test
    fun nativeProviderSearchesDeclareTheOffsetAndSortTheyHonor() {
        nativePagedSearches.forEach { name ->
            val keys = tools.parameterKeys(name)
            assertTrue("$name：实现认 offset 并会回 next_offset，目录必须声明", "offset" in keys)
            assertTrue("$name：实现认 sort（newest/oldest），目录必须声明", "sort" in keys)
            assertTrue("$name：结果里的 next_offset 要在描述里讲清怎么用", "next_offset" in tools.description(name))
        }
    }

    @Test
    fun timeWindowsAreDeclaredOnlyWhereTheSourceHasAClock() {
        setOf("search_audio", "search_contacts", "search_messages", "search_downloads").forEach { name ->
            val keys = tools.parameterKeys(name)
            assertTrue("$name 的来源有时间字段，时间窗是能用的", "start_time" in keys && "end_time" in keys)
        }
        // 归并后所有源共享同一个 personal_search schema；没有可靠时间字段的来源必须在说明里点明会被拒，
        // 否则模型只看到 start_time/end_time 就会传给 recording_summaries 撞 TIME_FILTER_UNSUPPORTED。
        val personal = requireNotNull(tools.function("search_recording_summaries")) { "目录里没有 search_recording_summaries 的归并工具" }
        val description = personal.optString("description")
        assertTrue("personal_search 必须说明 recording_summaries 不支持时间筛选：$description", "recording_summaries" in description)
        assertTrue("personal_search 必须写明不支持时的错误码", "TIME_FILTER_UNSUPPORTED" in description)
        val sources = personal.getJSONObject("parameters").getJSONObject("properties").getJSONObject("source")
            .getJSONArray("enum").let { array -> (0 until array.length()).map { array.getString(it) } }
        assertTrue("recording_summaries 必须仍是可选 source", "recording_summaries" in sources)
    }

    @Test
    fun rankingAppAndSkillListsDeclareTheirCursor() {
        listOf("top_memory_apps", "top_storage_apps", "search_apps", "skills_list").forEach { name ->
            val keys = tools.parameterKeys(name)
            assertTrue("$name 会截断列表，必须声明 limit 与 offset", "limit" in keys && "offset" in keys)
            assertTrue("$name 的结果里带 next_offset，描述必须讲怎么用", "next_offset" in tools.description(name))
        }
    }

    @Test
    fun chatImageAndOrderSearchesDeclareTheirCursor() {
        listOf("search_qq_chat_images", "search_wechat_chat_images").forEach { name ->
            val keys = tools.parameterKeys(name)
            assertTrue("$name 在全部缓存文件上翻页，必须声明 limit 与 offset", "limit" in keys && "offset" in keys)
            assertTrue("$name 的结果里带 next_offset，描述必须讲怎么用", "next_offset" in tools.description(name))
            assertTrue(
                "$name 带 query 时只筛当前页，不说清会被当成后面没有匹配",
                "query" in tools.description(name),
            )
        }
        val orders = tools.parameterKeys("search_personal_orders")
        assertTrue("search_personal_orders 的通知那一路现在有游标，目录必须声明 offset", "offset" in orders)
        assertTrue("search_personal_orders 的实现按 newest/oldest 校验 sort", "sort" in orders)
        assertTrue(
            "search_personal_orders 的两路各有游标，描述必须讲 next_offset",
            "next_offset" in tools.description("search_personal_orders"),
        )
        listOf("search_qq_chat_images", "search_wechat_chat_images", "search_personal_orders").forEach { name ->
            assertEquals("$name 的实现按 1..30 校验 limit", 30, tools.intBound(name, "limit", "maximum"))
            assertEquals("$name 的 offset 上界与共享分页契约一致", 10_000, tools.intBound(name, "offset", "maximum"))
        }
    }

    @Test
    fun declaredBoundsMatchTheImplementation() {
        assertEquals("search_apps 的实现按 1..20 校验 limit", 1, tools.intBound("search_apps", "limit", "minimum"))
        assertEquals("search_apps 的实现按 1..20 校验 limit", 20, tools.intBound("search_apps", "limit", "maximum"))
        assertEquals("skills_list 的实现按 1..200 校验 limit", 1, tools.intBound("skills_list", "limit", "minimum"))
        assertEquals("skills_list 的实现按 1..200 校验 limit", 200, tools.intBound("skills_list", "limit", "maximum"))
        listOf("top_memory_apps", "top_storage_apps").forEach { name ->
            assertEquals("$name 的实现按 1..30 校验 limit", 30, tools.intBound(name, "limit", "maximum"))
            assertEquals("$name 的 offset 上界与共享分页契约一致", 10_000, tools.intBound(name, "offset", "maximum"))
        }
    }

    private fun JSONArray.function(name: String): JSONObject? {
        val functions = (0 until length()).map { getJSONObject(it).getJSONObject("function") }
        functions.firstOrNull { it.getString("name") == name }?.let { return it }
        val parent = AgentConsolidatedTools.parentOf(name)?.name ?: return null
        return functions.firstOrNull { it.getString("name") == parent }
    }

    private fun JSONArray.parameterKeys(name: String): Set<String> =
        function(name)
            ?.optJSONObject("parameters")
            ?.optJSONObject("properties")
            ?.keys()
            ?.asSequence()
            ?.toSet()
            .orEmpty()

    private fun JSONArray.description(name: String): String = function(name)?.optString("description").orEmpty()

    private fun JSONArray.intBound(name: String, parameter: String, bound: String): Int =
        requireNotNull(function(name)) { "目录里没有 $name" }
            .getJSONObject("parameters")
            .getJSONObject("properties")
            .getJSONObject(parameter)
            .getInt(bound)

    private companion object {
        val nativePagedSearches =
            setOf(
                "search_audio",
                "search_call_history",
                "search_coloros_recordings",
                "search_contacts",
                "search_downloads",
                "search_messages",
                "search_recordings",
                "search_recording_summaries",
            )
    }
}
