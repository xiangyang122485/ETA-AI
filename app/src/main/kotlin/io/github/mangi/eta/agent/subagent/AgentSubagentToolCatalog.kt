package io.github.mangi.eta.agent.subagent

import io.github.mangi.eta.agent.model.catalog.AgentToolSchema
import org.json.JSONArray
import org.json.JSONObject

/**
 * 声明给主 Agent 的 `subagent` 与 `subagent_profile` 工具 Schema。
 */
internal object AgentSubagentToolCatalog {
    const val TOOL_NAME = "subagent"
    const val PROFILE_TOOL_NAME = "subagent_profile"

    val names = setOf(TOOL_NAME, PROFILE_TOOL_NAME)

    fun appendSchemas(
        tools: JSONArray,
        profiles: List<SubagentProfile> = SubagentProfileCatalog.listAll(),
    ) {
        tools.put(schema(profiles))
        tools.put(profileToolSchema())
    }

    fun schema(
        profiles: List<SubagentProfile> = SubagentProfileCatalog.listAll(),
    ): JSONObject {
        val (libraryRoles, plainProfiles) = profiles.partition { it.group != null }
        val profileLines = plainProfiles.joinToString("\n") { profile ->
            val tag = if (profile.builtin) "" else " [custom]"
            "- ${profile.name}$tag: ${profile.whenToUse} (Tools: ${profile.toolHighlights.joinToString(", ")})"
        }
        val libraryLines = if (libraryRoles.isEmpty()) {
            ""
        } else {
            val groups = libraryRoles.groupBy { it.group.orEmpty() }
                .entries
                .sortedByDescending { it.value.size }
                .joinToString("、") { (group, roles) -> "$group ${roles.size}" }
            "\n\nRole library (${libraryRoles.size} expert roles bundled by department: $groups). " +
                "These are NOT listed individually. Call `subagent_profile` with action \"list\" and a `query` " +
                "(e.g. \"代码审查\", \"SEO\", \"财务\") or `group` to find one, then pass its `name` as `subagent_type`. " +
                "Do not save or re-create library roles."
        }
        val description = buildString {
            append("Launch a subagent in an isolated context to handle an autonomous subtask and return a concise summary. ")
            append("You can freely spawn as many specialized ephemeral subagents as needed for the conversation without saving them to disk, ")
            append("or use one of the preset types below. When multiple independent subtasks can run in parallel, issue multiple `subagent` tool calls in the same turn — the runtime executes them concurrently.\n\n")
            append("Writing the prompt:\n")
            append("- A fresh subagent starts with zero conversation history. State the goal clearly and include any known file paths, time ranges, package names, or constraints.\n")
            append("- Prefer resuming an existing subagent (pass its `resume` id) when continuing earlier work so it retains its prior context.\n")
            append("- For ad-hoc specialized roles (e.g. `bill-analyzer`, `log-auditor`, `schedule-checker`), pass the role name in `subagent_type` and optionally specify `role` or `tools` — it runs immediately as an ephemeral subagent.\n")
            append("- The subagent's output is only returned to you; summarize relevant findings for the user in your own reply.\n")
            append("- For on-screen work use the `gui` type: give `intent` (goal plus success condition) and `target_app` (package), optionally `max_steps` (default 40) and a stable `agent_id` for later resumption. ")
            append("Its result adds `steps`, `action_log` and `terminal` (final observation id, package, activity, focused node). Only one GUI subagent can hold the screen at a time — do not launch several `gui` subagents in parallel.\n\n")
            append("Preset agent types (or pass any custom kebab-case `subagent_type` for an ephemeral subagent):\n")
            append(profileLines)
            append(libraryLines)
        }
        val properties = JSONObject()
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 16_000)
                    .put("description", "Complete task instructions and necessary context for the subagent."),
            )
            .put(
                "description",
                JSONObject()
                    .put("type", "string")
                    .put("minLength", 1)
                    .put("maxLength", 120)
                    .put("description", "Short task label (3-5 words) displayed in the timeline UI."),
            )
            .put(
                "subagent_type",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 48)
                    .put(
                        "description",
                        "Preset type (\"explore\", \"coder\", \"plan\", or a saved custom profile) OR any ad-hoc kebab-case role name (e.g. \"bill-analyzer\", \"apk-inspector\") to spawn an ephemeral specialized subagent on the fly. Defaults to \"explore\" when omitted. Do not set when `resume` is provided.",
                    ),
            )
            .put(
                "role",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 2_000)
                    .put(
                        "description",
                        "Optional system role or persona instructions for an ad-hoc ephemeral subagent (only used for this subagent instance, not saved to disk).",
                    ),
            )
            .put(
                "tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 48)
                    .put(
                        "description",
                        "Optional tool allowlist for an ad-hoc subagent (e.g. [\"summarize_bills\", \"search_bills\"]). For built-in presets, this only narrows allowed tools. Omit to use the preset's tools or all non-GUI read/file/terminal/MCP tools (device-state write tools require explicit naming).",
                    ),
            )
            .put(
                "resume",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 64)
                    .put(
                        "description",
                        "Optional subagent_id from a previous `subagent` result in this conversation to continue its existing context.",
                    ),
            )
            .put(
                "agent_id",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 48)
                    .put(
                        "description",
                        "Optional stable handle (lowercase letters, digits, `-`, `_`). Reusing the same `agent_id` resumes that subagent instead of starting a new one; the result echoes it back.",
                    ),
            )
            .put(
                "intent",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 2_000)
                    .put(
                        "description",
                        "Optional for GUI work: the goal and what counts as success in plain language. Appended to the subagent's system prompt and echoed in the result.",
                    ),
            )
            .put(
                "target_app",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 200)
                    .put(
                        "description",
                        "Optional for GUI work: target package name (e.g. \"com.android.settings\"); the subagent is told to do its on-screen work inside it.",
                    ),
            )
            .put(
                "max_steps",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 120)
                    .put(
                        "description",
                        "Optional cap on tool calls for this run. `gui` subagents default to 40; once the cap is reached, tools stop executing and the subagent is told to wrap up and report.",
                    ),
            )
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", JSONArray(listOf("prompt", "description")))
            .put("additionalProperties", false)
        return AgentToolSchema.function(
            name = TOOL_NAME,
            description = description,
            parameters = parameters,
        )
    }

    fun profileToolSchema(): JSONObject {
        val properties = JSONObject()
            .put(
                "action",
                JSONObject()
                    .put("type", "string")
                    .put("enum", JSONArray(listOf("list", "get", "save", "delete")))
                    .put("description", "Action to perform: list all subagent profiles (filter with `query`/`group`), get one profile's details, save (create/update) a custom subagent profile in `agents/<name>.md`, or delete a custom profile."),
            )
            .put(
                "name",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 48)
                    .put("description", "Subagent profile name in kebab-case (e.g. \"bill-analyzer\", \"log-auditor\"). Required for get, save, and delete."),
            )
            .put(
                "query",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 80)
                    .put("description", "Optional for list: case-insensitive keyword matched against name, role name, department, description and when-to-use. Use it to find roles in the bundled role library."),
            )
            .put(
                "group",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 40)
                    .put("description", "Optional for list: restrict to one department of the role library (e.g. \"工程部\")."),
            )
            .put(
                "limit",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 1)
                    .put("maximum", 200)
                    .put("description", "Optional for list: max entries to return (default 50). Responses also include `total` and `returned`."),
            )
            .put(
                "offset",
                JSONObject()
                    .put("type", "integer")
                    .put("minimum", 0)
                    .put("description", "Optional for list: skip this many matches for pagination."),
            )
            .put(
                "description",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 240)
                    .put("description", "Required for save: concise one-line summary of what this custom subagent does."),
            )
            .put(
                "when_to_use",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 500)
                    .put("description", "Optional for save: guidance on when the main agent should delegate to this subagent."),
            )
            .put(
                "tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 64)
                    .put("description", "Optional for save: list of allowed tool names for this subagent (e.g. [\"summarize_bills\", \"search_bills\", \"search_personal_orders\"]). Omit or pass [\"*\"] to allow all non-GUI tools."),
            )
            .put(
                "disallowed_tools",
                JSONObject()
                    .put("type", "array")
                    .put("items", JSONObject().put("type", "string").put("maxLength", 80))
                    .put("maxItems", 64)
                    .put("description", "Optional for save: list of tool names to explicitly disallow."),
            )
            .put(
                "prompt",
                JSONObject()
                    .put("type", "string")
                    .put("maxLength", 16_000)
                    .put("description", "Required for save: system instructions / role prompt for the custom subagent."),
            )
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", properties)
            .put("required", JSONArray(listOf("action")))
            .put("additionalProperties", false)
        return AgentToolSchema.function(
            name = PROFILE_TOOL_NAME,
            description = "Manage persistent reusable Subagent templates (`agents/<name>.md`). ONLY call `save` or `delete` when the user explicitly asks to save a reusable custom Subagent template for future sessions. For spawning specialized subagents to do work during a conversation, call `subagent` directly with an ad-hoc `subagent_type` and `role` without saving a profile.",
            parameters = parameters,
        )
    }
}
