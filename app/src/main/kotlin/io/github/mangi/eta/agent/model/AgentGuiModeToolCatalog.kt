package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * `do_steps` 把"连续几步界面动作"收成一次调用，省掉逐步往返。
 *
 * 目标用 `find`（界面上看得到的文字）而不是节点序号：序号只对某一次观察有效，
 * 而这一步之后界面多半已经变了；文字是人在同样场景下也会用的定位方式。
 */
internal object AgentGuiModeToolCatalog {
    const val DO_STEPS = "do_steps"

    /** 一批最多几步：够走完一屏的常规流程，又不会让一次调用跑得没边。 */
    const val MAX_STEPS = 20

    fun appendTo(tools: JSONArray) {
        tools
            .put(
                AgentToolSchema.function(
                    name = DO_STEPS,
                    description = "Run several UI actions in one call (tap through, type and tap, scroll a list then tap an item). Each step locates its target with find, the text visible on screen, " +
                        "and is verified by expect/expect_gone; the batch stops immediately when a target is ambiguous, a step fails or the screen does not change as expected, " +
                        "reporting where in stopped and the screen at that moment in after. Prefer it over calling tools step by step and waiting for the next turn. " +
                        "find matches only the currently observed screen; once the screen changes mid-batch, later steps must keep using find.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("steps", stepsSchema(
                                    minItems = 1,
                                    maxItems = MAX_STEPS,
                                    description = "UI actions to run in order, 1 to $MAX_STEPS steps.",
                                ))
                                .put("stop_on_no_effect", stopOnNoEffectSchema()),
                        )
                        .put("required", JSONArray().put("steps")),
                ),
            )
    }

    /** 单步的完整参数形状：`do_steps`、固化的界面流程（宏）与保存工具共用同一份。 */
    fun stepSchema(): JSONObject = JSONObject()
        .put("type", "object")
        .put(
            "properties",
            JSONObject()
                .put(
                    "action",
                    JSONObject()
                        .put("type", "string")
                        .put(
                            "enum",
                            JSONArray().put("tap").put("long_press").put("scroll")
                                .put("swipe").put("type_text").put("press_key").put("wait"),
                        )
                        .put(
                            "description",
                            "tap/long_press targets a node or coordinate; scroll scrolls a node or the current screen; swipe drags coordinates; " +
                                "type_text writes text; press_key presses a system key; wait waits for animation or loading.",
                        ),
                )
                .put(
                    "find",
                    JSONObject().put("type", "string")
                        .put(
                            "description",
                            "Text or description fragment on the target node, unique. Once the screen changes, use find only, never an old index.",
                        ),
                )
                .put(
                    "index",
                    JSONObject().put("type", "integer")
                        .put(
                            "description",
                            "Node index from the latest observation, only for the batch's first step or when earlier steps did not change the screen; " +
                                "later indices are rejected once the screen changes.",
                        ),
                )
                .put("x", JSONObject().put("type", "integer"))
                .put("y", JSONObject().put("type", "integer"))
                .put("x1", JSONObject().put("type", "integer"))
                .put("y1", JSONObject().put("type", "integer"))
                .put("x2", JSONObject().put("type", "integer"))
                .put("y2", JSONObject().put("type", "integer"))
                .put("coordinate_space", AgentToolSchema.coordinateSpace())
                .put(
                    "direction",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray().put("up").put("down").put("left").put("right"))
                        .put(
                            "description",
                            "Content side to reveal, not finger direction: 'up' = finger swipes down (reveals content above); " +
                                "'down' = finger swipes up (reveals content below); 'left'/'right' follow the same rule.",
                        ),
                )
                .put(
                    "amount",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray().put("page").put("small")),
                )
                .put("duration_ms", JSONObject().put("type", "integer"))
                .put(
                    "text",
                    JSONObject().put("type", "string").put("maxLength", 4_000)
                        .put("description", "Text that type_text writes."),
                )
                .put(
                    "mode",
                    JSONObject()
                        .put("type", "string")
                        .put("enum", JSONArray().put("replace").put("append"))
                        .put("description", "type_text defaults to replace; append works only on the current input focus."),
                )
                .put("submit", JSONObject().put("type", "boolean"))
                .put(
                    "button",
                    JSONObject()
                        .put("type", "string")
                        .put(
                            "enum",
                            JSONArray().put("BACK").put("HOME").put("ENTER")
                                .put("RECENTS").put("NOTIFICATIONS").put("QUICK_SETTINGS"),
                        ),
                )
                .put(
                    "expect",
                    JSONObject().put("type", "string")
                        .put("description", "Text that should appear after this step; the batch waits for it before the next step."),
                )
                .put(
                    "expect_gone",
                    JSONObject().put("type", "string")
                        .put("description", "Text that should disappear after this step."),
                )
                .put(
                    "timeout_ms",
                    JSONObject().put("type", "integer")
                        .put("minimum", 500)
                        .put("maximum", 30_000)
                        .put("description", "Max wait for this step's expect/expect_gone, 500 to 30000, default 8000."),
                ),
        )
        .put("required", JSONArray().put("action"))

    /** 步骤数组：`do_steps` 用它执行，保存工具用它把同一段流程收成可重放的宏。 */
    fun stepsSchema(minItems: Int, maxItems: Int, description: String? = null): JSONObject =
        JSONObject()
            .put("type", "array")
            .put("minItems", minItems)
            .put("maxItems", maxItems)
            .apply {
                if (description != null) put("description", description)
            }
            .put("items", stepSchema())

    fun stopOnNoEffectSchema(): JSONObject =
        JSONObject()
            .put("type", "boolean")
            .put("default", true)
            .put(
                "description",
                "Whether to stop when the screen shows no visible change after a step, default true; " +
                    "set false only for cases expected to produce none, such as a tap that merely moves input focus.",
            )
}
