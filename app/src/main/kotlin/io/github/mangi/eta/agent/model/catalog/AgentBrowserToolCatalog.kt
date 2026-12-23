package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

internal object AgentBrowserToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "browser_use",
                description = "Use Eta's offscreen browser only. One action per call: navigate, then get_readable or find_elements. Use refs for click/type/scroll/get_text/wait_for_selector; page changes invalidate refs, so reacquire. click/type report actionability; strict=true blocks failures. Select dropdowns by option text/value. For blank pages/results, get_page_info reports script errors, failed resources, password fields and frames. Cross-origin frame text is unreadable; use coordinates or hand off. find_elements returns 16 items max; continue with next_element_offset. open_uri hands off externally.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "The single browser action to run.")
                                    .put(
                                        "enum",
                                        JSONArray()
                                            .put("navigate")
                                            .put("get_readable")
                                            .put("get_text")
                                            .put("find_elements")
                                            .put("click")
                                            .put("type")
                                            .put("scroll")
                                            .put("screenshot")
                                            .put("get_page_info")
                                            .put("go_back")
                                            .put("go_forward")
                                            .put("reload")
                                            .put("wait_for_selector")
                                    )
                            )
                            .put(
                                "url",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "navigate: URL to open.")
                            )
                            .put(
                                "ref",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "Element handle from find_elements (e.g. e3). With a ref you need no selector; when both are given the ref wins.")
                            )
                            .put(
                                "selector",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "CSS selector used by click, type, get_text, find_elements, scroll or wait_for_selector (prefer ref when available).")
                            )
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "type: text to enter; for a dropdown, the option text or value to select. Sent to the tool only, never shown in the run summary.")
                            )
                            .put(
                                "strict",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "click or type: enforce the actionability check; when true the step is rejected if the element is invisible, disabled or occluded; default false returns the verdict without blocking the step.")
                            )
                            .put(
                                "state",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("visible").put("attached").put("enabled"))
                                    .put("description", "wait_for_selector: match criterion, visible (default, element visible), attached (element exists in the DOM), enabled (element visible and not disabled).")
                            )
                            .put(
                                "submit",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "type: whether to submit the enclosing form after input; default false.")
                            )
                            .put(
                                "coordinate_x",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "click or type: viewport X coordinate, used together with coordinate_y.")
                            )
                            .put(
                                "coordinate_y",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "click or type: viewport Y coordinate, used together with coordinate_x.")
                            )
                            .put(
                                "amount",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "scroll: pixels to scroll.")
                            )
                            .put(
                                "direction",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("up").put("down"))
                                    .put("description", "scroll: direction to scroll.")
                            )
                            .put(
                                "offset",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "get_readable and get_text: text start offset, or find_elements: element start index (pass next_element_offset from the last result); default 0.")
                            )
                            .put(
                                "max_chars",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "get_readable or get_text: max text characters returned.")
                            )
                            .put(
                                "read_image",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "screenshot: whether to attach the screenshot for the model to view directly; default true.")
                            )
                            .put(
                                "timeout_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "navigate or wait_for_selector: timeout in milliseconds.")
                            )
                    )
                    .put("required", JSONArray().put("action"))
            )
        )
    }

}
