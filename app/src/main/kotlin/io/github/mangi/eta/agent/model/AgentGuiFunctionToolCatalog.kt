package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.function.GuiFunction
import io.github.mangi.eta.agent.function.GuiFunctionSteps
import io.github.mangi.eta.agent.function.GuiFunctionStore
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 固化流程的三条模型入口（OmniBot 的 "functions become tools" 按 Eta 的通道重写）：
 *
 * - `gui_function_save`：把一段轨迹（或模型自己写的 steps）存成 `<id>.json`；
 * - `gui_function_manage`：清单、详情、删除，以及把一次真实失败学成恢复规则；
 * - `gui_macro_<id>`：每个已保存流程各占一条动态工具，下一轮起随目录发给模型，直接调用即重放。
 *
 * 动态宏工具不经过能力表的静态登记（名字由用户数据生成），所以它由 [macroTools] 在
 * `AgentToolCatalog.build` 之后追加；能力与权限仍由重放时每一步自己的闸门负责。
 */
internal object AgentGuiFunctionToolCatalog {
    const val SAVE = "gui_function_save"
    const val MANAGE = "gui_function_manage"

    fun appendTo(tools: JSONArray) {
        tools.put(saveSchema()).put(manageSchema())
    }

    fun macroTools(store: GuiFunctionStore): JSONArray = JSONArray().also { array ->
        store.list().forEach { array.put(macroSchema(it)) }
    }

    fun macroSchema(function: GuiFunction): JSONObject = AgentToolSchema.function(
        name = function.toolName,
        description = macroDescription(function),
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject().put(
                    "skip_anchor",
                    JSONObject().put("type", "boolean").put("default", false)
                        .put(
                            "description",
                            "Skip the start-anchor text check. Use only when the current screen is confirmed to be the flow's start " +
                                "but the anchor text is covered by a dialog or keyboard.",
                        ),
                ),
            )
            .put("additionalProperties", false),
    )

    private fun macroDescription(function: GuiFunction): String = buildString {
        append("Replay the saved UI flow \"${function.name}\"")
        if (function.description.isNotBlank()) append(": ${function.description}")
        append(". ${function.steps.size} steps")
        if (function.startAnchor.isNotEmpty()) {
            append(", start screen should show: ${function.startAnchor.joinToString(", ")}")
        }
        if (function.targetApp.isNotBlank()) append("; if not in that app, bring ${function.targetApp} to the foreground first")
        append(". Past successes ${function.successes}/${function.runs}")
        if (function.recovery.isNotEmpty()) append(", ${function.recovery.size} recovery rules learned")
        append(
            ". It stops and returns the screen at that moment when a step cannot find its target or the screen does not change as expected: " +
                "after adjusting by stopped, record the fix with gui_function_manage record_recovery so the next replay applies it automatically.",
        )
    }

    private fun saveSchema(): JSONObject = AgentToolSchema.function(
        name = SAVE,
        description = "Freeze a UI flow that already worked into a tool ${GuiFunctionStore.MACRO_TOOL_PREFIX}<id> that appears in the tool catalog from the next turn on, " +
            "replayable by a direct call without re-thinking each step. from_trajectory=true takes this turn's recorded successful actions instead of rewriting steps. " +
            "Saving discards index, so replay only uses find; target_app and start_anchor bring the app back to the foreground and check the start point first.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "name",
                        JSONObject().put("type", "string").put("maxLength", 48)
                            .put("description", "Flow name, 2 to 48 chars; it also forms the macro tool id (non-English names degrade to a timestamp)."),
                    )
                    .put(
                        "description",
                        JSONObject().put("type", "string").put("maxLength", 200)
                            .put("description", "One sentence on what this flow does; it appears in the macro tool description."),
                    )
                    .put(
                        "target_app",
                        JSONObject().put("type", "string").put("maxLength", 120)
                            .put("description", "App the flow belongs to (package or app name). Omit to use the app of the first action in the trajectory."),
                    )
                    .put(
                        "start_anchor",
                        JSONObject()
                            .put("type", "array")
                            .put("maxItems", 8)
                            .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                            .put("description", "Text that must be on the start screen, used to confirm the start before replay; 1 to 3 entries suggested."),
                    )
                    .put(
                        "from_trajectory",
                        JSONObject().put("type", "boolean").put("default", false)
                            .put("description", "true = use this turn's recorded successful actions as steps."),
                    )
                    .put(
                        "steps",
                        AgentGuiModeToolCatalog.stepsSchema(
                            minItems = 0,
                            maxItems = GuiFunctionSteps.MAX_STEPS,
                            description = "Flow steps, same shape as do_steps; index is discarded. Omit when from_trajectory=true.",
                        ),
                    )
                    .put(
                        "overwrite",
                        JSONObject().put("type", "boolean").put("default", false)
                            .put("description", "Whether to overwrite an existing flow with the same name."),
                    ),
            )
            .put("required", JSONArray().put("name")),
    )

    private fun manageSchema(): JSONObject = AgentToolSchema.function(
        name = MANAGE,
        description = "Manage saved UI flows: list shows the catalog and success rate; get shows the full steps; delete removes one; " +
            "record_recovery turns the fix after a failure into a recovery rule, applied automatically when a replay hits the same stop code; " +
            "trajectory shows this turn's recorded successful actions (usable with gui_function_save from_trajectory); clear_trajectory clears it.",
        parameters = JSONObject()
            .put("type", "object")
            .put(
                "properties",
                JSONObject()
                    .put(
                        "action",
                        JSONObject().put("type", "string")
                            .put(
                                "enum",
                                JSONArray().put("list").put("get").put("delete").put("record_recovery")
                                    .put("trajectory").put("clear_trajectory"),
                            ),
                    )
                    .put(
                        "id",
                        JSONObject().put("type", "string").put("maxLength", 64)
                            .put("description", "Flow id (the id from list); the name also works."),
                    )
                    .put("name", JSONObject().put("type", "string").put("maxLength", 64))
                    .put(
                        "failure_code",
                        JSONObject().put("type", "string").put("maxLength", 64)
                            .put(
                                "description",
                                "record_recovery: stop code that triggers recovery, e.g. TARGET_NOT_FOUND, NO_EFFECT, EXPECT_TIMEOUT; " +
                                    "* matches any stop code. Default *.",
                            ),
                    )
                    .put(
                        "step_index",
                        JSONObject().put("type", "integer")
                            .put("description", "record_recovery: index of the failed step (0-based); -1 means any step. Default -1."),
                    )
                    .put(
                        "step_action",
                        JSONObject().put("type", "string").put("maxLength", 32)
                            .put("description", "record_recovery: restrict to the failed step's action, e.g. tap; omit for any."),
                    )
                    .put(
                        "step_find",
                        JSONObject().put("type", "string").put("maxLength", 120)
                            .put("description", "record_recovery: restrict to the failed step's target text; omit for any."),
                    )
                    .put(
                        "steps",
                        AgentGuiModeToolCatalog.stepsSchema(
                            minItems = 0,
                            maxItems = GuiFunctionSteps.MAX_RECOVERY_STEPS,
                            description = "record_recovery: fix steps, same shape as do_steps; run them at the failure point, " +
                                "then continue from the step after the failed one. To retry the failed step itself, include it too.",
                        ),
                    ),
            )
            .put("required", JSONArray().put("action")),
    )
}
