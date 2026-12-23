package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject

/** 文本输入、等待与系统操作工具 schema。 */
internal object AgentTextSystemToolCatalog {
    fun appendTo(tools: JSONArray) {
        tools
            .put(
                AgentToolSchema.function(
                    name = "type_text",
                    description = "Write text into an input field; the result is read back and verified. Default mode=replace replaces the whole " +
                        "field with text, and empty text clears it; mode=append inserts at the cursor. With index, write into that editable node " +
                        "without tapping first; without index, the field at the last tapped position is tried first, then the focused field " +
                        "(also found when the soft keyboard took focus)." +
                        "Password fields refuse agent writes and return PASSWORD_FIELD_REFUSED: hand that step to the user, do not retry another way." +
                        "submit=true presses the IME enter key after writing, for search or send; submitted=false means the text was written but not " +
                        "submitted, so tap the send button instead of typing again." +
                        "Pass Chinese, emoji and long text directly; no clipboard needed.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("text", JSONObject().put("type", "string").put("maxLength", 4_000))
                                .put(
                                    "mode",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("replace").put("append"))
                                        .put("description", "replace replaces the whole field (default), append inserts at the cursor."),
                                )
                                .put(
                                    "index",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Optional editable node index; replace only, and it must come with the observation_id of the same observation."),
                                )
                                .put(
                                    "observation_id",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Required with index; must come from the same latest observation as index."),
                                )
                                .put(
                                    "submit",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("description", "Press the IME enter key after writing; default false."),
                                )
                        )
                        .put("required", JSONArray().put("text"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "set_clipboard",
                    description = "Write text to the system clipboard. Good for preparing long text, Chinese, emoji or special characters to paste.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "text",
                                    JSONObject().put("type", "string").put("maxLength", 20_000),
                                )
                        )
                        .put("required", JSONArray().put("text"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "get_clipboard",
                    description =
                        "Read the system clipboard's current entry text. A privileged execution identity is tried first (reads fail while the app is " +
                            "backgrounded; that path reads the body and also returns source_package, the app the content came from); when no " +
                            "privileged channel is available it falls back to the app identity or the accessibility channel. Only empty=true means the system confirms " +
                            "an empty clipboard; a CLIPBOARD_READ_* code means this read failed, not that the clipboard is empty." +
                            "The clipboard service exposes no history API (method surface checked item by item on 2026-10-29), so only the " +
                            "current content is readable." +
                            "A reply returns max_chars characters (default 8000, at most 64000) and chars is the full length; when truncated=true " +
                            "continue with offset=next_offset, and never present the first page as the whole clipboard." +
                            "A continued read re-slices the current clipboard, so differing chars means the user copied something new in between and " +
                            "the two pages must not be joined as one content.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "max_chars",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Maximum characters in this page, default 8000, at most 64000."),
                                )
                                .put(
                                    "offset",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Character to start from, default 0; continue with the previous page's next_offset."),
                                )
                        )
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "press_key",
                    description = "Press a system key or global action. BACK/HOME/RECENTS/NOTIFICATIONS/QUICK_SETTINGS prefer accessibility global actions; ENTER prefers the IME enter key.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "button",
                                    JSONObject()
                                        .put("type", "string")
                                        .put(
                                            "enum",
                                            JSONArray()
                                                .put("BACK")
                                                .put("HOME")
                                                .put("ENTER")
                                                .put("RECENTS")
                                                .put("PASTE")
                                                .put("NOTIFICATIONS")
                                                .put("QUICK_SETTINGS")
                                        )
                                )
                        )
                        .put("required", JSONArray().put("button"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "wait",
                    description = "Wait for a while so animations, network loads or page transitions finish. Do not use it in place of the verifiable waits in wait_for_text/wait_for_package.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "duration_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Wait duration, 100 to 30000, default 1000.")
                                )
                        )
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "wait_for_text",
                    description = "Wait until the given text or description appears on the current screen; use it after a tap to confirm the page arrived, a list loaded or a dialog opened.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("text", JSONObject().put("type", "string"))
                                .put(
                                    "timeout_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Maximum wait, 500 to 180000, default 10000.")
                                )
                                .put(
                                    "include_desc",
                                    JSONObject()
                                        .put("type", "boolean")
                                        .put("description", "Match content-desc too; default true.")
                                )
                                .put(
                                    "match",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("contains").put("exact").put("prefix").put("regex"))
                                        .put("description", "Match mode, default contains.")
                                )
                        )
                        .put("required", JSONArray().put("text"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "wait_for_package",
                    description = "Wait until the given Android package comes to the foreground; use it after launch_app/open_uri to confirm the target app opened.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("package_name", JSONObject().put("type", "string"))
                                .put(
                                    "timeout_ms",
                                    JSONObject()
                                        .put("type", "integer")
                                        .put("description", "Maximum wait, 500 to 180000, default 10000.")
                                )
                        )
                        .put("required", JSONArray().put("package_name"))
                )
            )
            .put(
                AgentToolSchema.function(
                    name = "open_system_panel",
                    description = "Open the notification shade or the quick settings panel.",
                    parameters = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "panel",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray().put("notifications").put("quick_settings"))
                                )
                        )
                        .put("required", JSONArray().put("panel"))
                )
            )
    }
}
