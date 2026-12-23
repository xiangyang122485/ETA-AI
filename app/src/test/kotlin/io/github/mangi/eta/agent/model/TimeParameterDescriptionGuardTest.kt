package io.github.mangi.eta.agent.model

import io.github.mangi.eta.core.DeviceLocalTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.catalog.AgentDeviceToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPersonalSearchToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentContextAppToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentSkillToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentMemoryToolCatalog

/**
 * #148 的另一半：入口收得下本家写法，还得**说得出**它收得下。
 *
 * 模型填时间照的是参数说明，不是解析器源码。说明里只印 ISO，它就会把结果里看到的
 * 「2026-10-05 08:00:00 +08:00」先换成 ISO 再填——多一次换算就多一次算错的机会，而换算错了它看不出来。
 * 反过来，说明里印了一种地基其实不认的写法更糟：模型照抄，撞回来的却是"参数无效"。
 *
 * 所以这条守卫钉三件事：说明里印出的每个时间样例都必须真的被 [DeviceLocalTime.parse] 认下；
 * 本家写法要用共享常量 [DeviceLocalTime.EXAMPLE] 点名（别各自手打一遍，打错一个空格模型就学错）；
 * 想省话写「写法同 X」，X 必须存在且自己也把写法讲全。
 */
class TimeParameterDescriptionGuardTest {
    private val tools =
        JSONArray().also {
            AgentDeviceToolCatalog.appendTo(it, directTools = true, sensitiveReadTools = true, sensitiveActionTools = true)
            AgentPersonalSearchToolCatalog.appendTo(it)
            AgentPhoneToolCatalog.appendTo(it, direct = true, reads = true, writes = true)
            AgentContextAppToolCatalog.appendTo(it)
            AgentSkillToolCatalog.appendTo(it)
            // 档案层的 since/until 收的就是结果里的 created_local，说明与本家写法必须同一份出处。
            AgentMemoryToolCatalog.appendTo(it, writable = true)
        }

    @Test
    fun everyTimeParameterShowsTheLocalShapeAndEveryExampleItShowsIsAccepted() {
        val declared = tools.timeParameters()
        assertTrue(
            "目录里一条时间参数都没扫到，说明判据或参数名写错了——这条守卫就成了空跑",
            declared.isNotEmpty(),
        )
        // 名单钉住"哪些工具确实收了时间窗"：整条参数被删时模型就没法按时间筛了，这里要立刻看见。
        // 设备/搜索工具已归并到领域工具，用归并后的工具名核对。
        listOf(
            "device_info" to "since",
            "personal_search" to "start_time",
            "personal_search" to "end_time",
            "summarize_bills" to "start_time",
            "calendar" to "start_time",
            "calendar" to "end_time",
            "memory_recall" to "since",
            "memory_recall" to "until",
        ).forEach { (tool, parameter) ->
            assertTrue(
                "$tool 应当声明 $parameter，模型没有它就只能把全部记录当成一段区间来读",
                declared.any { it.first.tool == tool && it.first.timeParameter == parameter },
            )
        }

        declared.forEach { (owner, spec) ->
            val text = spec.optString("description")
            val where = "${owner.tool} 的 ${owner.timeParameter}"
            assertTrue("$where 没有说明写法：$text", text.isNotBlank())
            val examples = timestampsIn(text)
            assertTrue("$where 没印出任何时间样例，模型只能凭猜填：$text", examples.isNotEmpty() || POINTER.containsMatchIn(text))
            // 说明里印的样例必须是地基认得的串。印一种收不下的写法，等于教模型去撞错误码。
            examples.forEach { example ->
                assertTrue(
                    "$where 印了「$example」，但地基不认这种写法——模型照抄就会被判非法参数",
                    DeviceLocalTime.parse(example) != null,
                )
            }
            if (POINTER.containsMatchIn(text)) {
                val target = POINTER.find(text)!!.groupValues[1]
                val sibling = declared.firstOrNull { it.first.tool == owner.tool && it.first.timeParameter == target }
                assertTrue("$where 写「写法同 $target」，但同一个工具里没有这个参数：$text", sibling != null)
                assertTrue(
                    "$where 指向 $target，而 $target 自己只写了「写法同…」，等于两头都没说清：$text",
                    !POINTER.containsMatchIn(sibling!!.second.optString("description")),
                )
            } else {
                assertTrue(
                    "$where 要用共享常量点名本家写法（${DeviceLocalTime.EXAMPLE}），别自己手打一遍——" +
                        "打错一个空格模型就学成另一种写法：$text",
                    DeviceLocalTime.EXAMPLE in text,
                )
                assertTrue("$where 还得说明另一种认得的 ISO 写法，模型在结果里也会看到它：$text", "ISO" in text)
            }
        }
    }

    private data class ToolParameter(val tool: String, val timeParameter: String)

    private fun JSONArray.timeParameters(): List<Pair<ToolParameter, JSONObject>> =
        (0 until length()).flatMap { index ->
            val function = getJSONObject(index).getJSONObject("function")
            function.optJSONObject("parameters")
                ?.optJSONObject("properties")
                ?.let { properties ->
                    TIME_PARAMS.filter(properties::has).map { key ->
                        ToolParameter(function.getString("name"), key) to properties.getJSONObject(key)
                    }
                }
                .orEmpty()
        }

    private fun timestampsIn(text: String): List<String> = SAMPLE.findAll(text).map { it.value.trim() }.toList()

    private companion object {
        val TIME_PARAMS = setOf("start_time", "end_time", "since", "until")

        /** 本家写法偏移前是一个空格，ISO 是 `T` 且偏移紧贴；两种都要抓得到，可选的亚秒与带秒的偏移也算上。 */
        val SAMPLE =
            Regex(
                "\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(?::\\d{2})?(?:\\.\\d+)? ?(?:Z|[+-]\\d{2}:?\\d{2}(?::\\d{2})?)?",
            )

        val POINTER = Regex("写法同 ([A-Za-z_]+)")
    }
}
