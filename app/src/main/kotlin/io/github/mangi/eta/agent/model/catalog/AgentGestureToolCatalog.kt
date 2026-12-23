package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** 屏幕手势与节点交互工具 schema。 */
internal object AgentGestureToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools
            .put(
                AgentToolSchema.function(
                    name = "tap",
                    description = "Tap a coordinate. Prefer tap_element when a node exists; to locate from a screenshot use coordinate_space=normalized (0–999), and use screen for coordinates taken from ui_nodes.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("x", JSONObject().put("type", "integer"))
                                .put("y", JSONObject().put("type", "integer"))
                                .put("coordinate_space", AgentToolSchema.coordinateSpace())
                        )
                        .put("required", JSONArray().put("x").put("y").put("coordinate_space"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "tap_area",
                    description = "Tap the center of a rectangle. Prefer this for large buttons, large list items and visible text areas; same coordinate space as tap, and coordinate_space is required.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("x1", JSONObject().put("type", "integer"))
                                .put("y1", JSONObject().put("type", "integer"))
                                .put("x2", JSONObject().put("type", "integer"))
                                .put("y2", JSONObject().put("type", "integer"))
                                .put("coordinate_space", AgentToolSchema.coordinateSpace())
                        )
                        .put("required", JSONArray().put("x1").put("y1").put("x2").put("y2").put("coordinate_space"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "tap_element",
                    description = "Tap a UI node in the given observation snapshot. index and observation_id must come from the same latest observe_screen; if the observation has expired, observe again first. The runtime confirms the Eta accessibility service is connected before executing.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "index",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "UI node index returned by the same observe_screen.")
                                )
                                .put(
                                    "observation_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "observation_id from the same latest observe_screen as index.")
                                )
                        )
                        .put("required", JSONArray().put("index").put("observation_id"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "long_press",
                    description = "Long-press a coordinate. Prefer long_press_element when a node exists; same coordinate space as tap, and coordinate_space is required.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("x", JSONObject().put("type", "integer"))
                                .put("y", JSONObject().put("type", "integer"))
                                .put(
                                    "duration_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Long-press duration, 300 to 3000, default 800")
                                )
                                .put("coordinate_space", AgentToolSchema.coordinateSpace())
                        )
                        .put("required", JSONArray().put("x").put("y").put("coordinate_space"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "long_press_element",
                    description = "Long-press a UI node in the given observation snapshot. index and observation_id must come from the same latest observe_screen; if the observation has expired, observe again first. The runtime confirms the Eta accessibility service is connected before executing.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "index",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "UI node index returned by the same observe_screen.")
                                )
                                .put(
                                    "observation_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "observation_id from the same latest observe_screen as index.")
                                )
                                .put(
                                    "duration_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Long-press duration, 300 to 3000, default 800")
                                )
                        )
                        .put("required", JSONArray().put("index").put("observation_id"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "swipe",
                    description = "Drag from one coordinate to another (finger direction), for precise gestures such as sliders, carousels and maps. Use scroll to browse lists. Same coordinate space as tap, and coordinate_space is required.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("x1", JSONObject().put("type", "integer"))
                                .put("y1", JSONObject().put("type", "integer"))
                                .put("x2", JSONObject().put("type", "integer"))
                                .put("y2", JSONObject().put("type", "integer"))
                                .put(
                                    "duration_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Swipe duration, 100 to 2000, default 500")
                                )
                                .put("coordinate_space", AgentToolSchema.coordinateSpace())
                        )
                        .put("required", JSONArray().put("x1").put("y1").put("x2").put("y2").put("coordinate_space"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "scroll",
                    description = "Scroll the screen's main list. direction names the content to reveal: up reveals content above; down reveals content below. " +
                        "The finger moves oppositely (up=swipe down, down=swipe up; left/right likewise). " +
                        "If you mean 'swipe up' as a finger gesture, use direction=down. " +
                        "moved=false with at_boundary=true means the end is reached — change direction or stop; " +
                        "when the page has several lists use scroll_element to pick the target.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "direction",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("up").put("down").put("left").put("right"))
                                        .put(
                                            "description",
                                            "Content side to reveal: up reveals content above; down reveals content below. The finger swipes oppositely.",
                                        )
                                )
                                .put(
                                    "amount",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("page").put("small"))
                                        .put("description", "page scrolls about one screen (default); small reveals only a little new content, for nudging a target item into view."),
                                )
                        )
                        .put("required", JSONArray().put("direction"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "scroll_find",
                    description = "Scroll the current screen looking for a text, description or resource id fragment: page in direction until found, returning on a hit, at the list boundary, or when content stops changing." +
                        "The matches in the result carry index values that belong to that screen along with after.observation_id, so they can go straight into tap_element without observing again." +
                        "Use this to find a target in a list instead of scrolling and observing step by step.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "text",
                                    JSONObject().put("type", "string").put("maxLength", 200)
                                        .put("description", "Text or description fragment to find, case-insensitive."),
                                )
                                .put(
                                    "view_id",
                                    JSONObject().put("type", "string").put("maxLength", 200)
                                        .put("description", "Optional full resource id or fragment."),
                                )
                                .put(
                                    "direction",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("up").put("down").put("left").put("right"))
                                        .put("description", "Direction to search, naming the content side (not the finger): down = finger swipes up, searching content below (default); up = finger swipes down, searching content above."),
                                )
                                .put(
                                    "max_scrolls",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("minimum", 0)
                                        .put("maximum", 40)
                                        .put("description", "Max pages to scroll, default 10."),
                                )
                        )
                        .put("required", JSONArray().put("text"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "set_wheel",
                    description = "Turn a wheel picker (time, date, region, quantity — the kind that turns one cell at a time) to a target value in one call: " +
                        "first small accessibility scrolls, then drag by row height when it will not move, reading the value back after each batch to correct, and stopping on arrival. " +
                        "index points at the wheel container or the item it currently shows; when the value cannot be reached, return the currently displayed value and the stop reason truthfully, " +
                        "and do not retry the same page repeatedly.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "index",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "index of the wheel container or one of its items, from the same observe_screen.")
                                )
                                .put(
                                    "value",
                                    JSONObject().put("type", "string").put("maxLength", 60)
                                        .put("description", "Target value as written on the wheel, e.g. 9, 40, 2026, PM, Beijing.")
                                )
                                .put(
                                    "observation_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "observation_id from the same latest observe_screen as index.")
                                )
                        )
                        .put("required", JSONArray().put("index").put("value").put("observation_id"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "scroll_element",
                    description = "Scroll the UI node in the given observation snapshot. direction names the content side: up reveals content above; down reveals content below; the finger swipes oppositely. index and observation_id must come from the same latest observe_screen; if it expired, observe again first. The runtime checks that Eta accessibility is connected.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "index",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "index of the scrollable UI node returned by the same observe_screen.")
                                )
                                .put(
                                    "observation_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "observation_id from the same latest observe_screen as index.")
                                )
                                .put(
                                    "direction",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("up").put("down").put("left").put("right"))
                                        .put("description", "Content side to reveal, not finger direction: up = finger swipes down (see content above), down = finger swipes up (see content below).")
                                )
                                .put(
                                    "amount",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("page").put("small"))
                                        .put("description", "page scrolls about one screen (default); small reveals only a little new content, for nudging a target item into view."),
                                )
                        )
                        .put("required", JSONArray().put("index").put("observation_id").put("direction"))
                )
            )
    }
}
