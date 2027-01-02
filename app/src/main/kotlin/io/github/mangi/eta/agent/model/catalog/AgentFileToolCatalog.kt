package io.github.mangi.eta.agent.model.catalog

import io.github.mangi.eta.agent.terminal.files.FileToolSearch
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.AgentIdentitySchema

internal object AgentFileToolCatalog {
    val names = setOf("read_file", "write_file", "edit_file", "stat_file", "list_directory", "glob_files", "grep_files")

    fun appendTo(tools: JSONArray) {
        tools.put(tool("read_file", "Read UTF-8 text. Read a known path directly; next_offset_bytes is the exact position to continue from, and a continued read also passes expected_revision. start_line locates a position; overlong lines can be split, and binaries belong to the matching media tool.", properties()
            .put("path", path())
            .put("offset_bytes", integer("Byte start, default 0; continue with the previous next_offset_bytes, do not compute it yourself.", 0))
            .put("max_bytes", integer("Byte budget for one call, default 50000, max 65536.", 4, 262144))
            .put("start_line", integer("Optional 1-based line number; when reading by line, omit offset_bytes or pass 0. Distant seeks are bound by a scan budget, so check start_line_reached.", 1))
            .put("max_lines", integer("Maximum lines returned, default 2000; an overlong single line is still bound by the byte budget. Small files under 16 KB are normally returned in one call.", 1, 2000))
            .put("expected_revision", revision()), listOf("path")))
        tools.put(tool("write_file", "Create, fully overwrite or append a UTF-8 file; parent directories are created. Use edit_file for partial changes. expected_revision prevents overwriting a file that has changed; atomic reports whether the backend replaces atomically.", properties()
            .put("path", path()).put("content", text("Full file content or appended content, at most 512 KiB once UTF-8 encoded.", 524288))
            .put("append", JSONObject().put("type", "boolean").put("default", false))
            .put("expected_revision", revision()), listOf("path", "content")))
        tools.put(tool("edit_file", "Replace exact text in a UTF-8 file of at most 512 KiB. Use edits for multiple replacements in one call, or old_text/new_text for a single replacement. Each old_text must match exactly once unless replace_all=true; if any edit fails, nothing is written. Old content is checked again before writing; atomic does not mean exclusive against external programs.", properties()
            .put("path", path())
            .put("old_text", text("Single replacement: must match the existing text exactly and must not be empty.", 524288).put("minLength", 1))
            .put("new_text", text("Single replacement text; an empty string deletes the match.", 524288))
            .put("replace_all", JSONObject().put("type", "boolean").put("default", false))
            .put("edits", JSONObject()
                .put("type", "array")
                .put("description", "Batch replacements applied in order to the working text; provide either edits or old_text/new_text.")
                .put("items", JSONObject().put("type", "object")
                    .put("properties", properties()
                        .put("old_text", text("Text to find; must not be empty.", 524288).put("minLength", 1))
                        .put("new_text", text("Replacement text; an empty string deletes the match.", 524288))
                        .put("replace_all", JSONObject().put("type", "boolean").put("default", false)))
                    .put("required", JSONArray().put("old_text").put("new_text"))))
            .put("expected_revision", revision()), listOf("path")))
        tools.put(tool("stat_file", "Report a known file or directory's canonical path, type, size and revision without reading its content.", properties()
            .put("path", path()), listOf("path")))
        tools.put(tool("list_directory", "Page through direct children, returning structured entries and next_offset. The next page uses the same path, next_offset and expected_revision; only has_more=false means the listing is complete.", properties()
            .put("path", path()).put("show_hidden", JSONObject().put("type", "boolean").put("default", false))
            .put("limit", integer("Raw entries per page, default 80; fewer may remain after hidden entries are filtered out.", 1, 200))
            .put("offset", integer("Enumeration position, default 0; continue with next_offset.", 0))
            .put("expected_revision", revision()), emptyList()))
        tools.put(tool("glob_files", "Find files under the working directory recursively by path pattern. Supports *, ? and **; hidden directories are skipped and directory links are not followed by default. Results are bounded; continue with the cursor unchanged, and when partial=true do not claim every file was searched.", properties()
            .put("path", path()).put("pattern", text("Pattern relative to the search directory, e.g. **/*.json.", 500).put("minLength", 1))
            .put("limit", integer("Maximum entries returned, default 80.", 1, 200))
            .put("cursor", text("Opaque continuation cursor from the previous call; keep every other condition unchanged.", FileToolSearch.MAX_CURSOR_CHARS))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("pattern")))
        tools.put(tool("grep_files", "Search literal text in UTF-8 files under the working directory, returning path, line number and matching line. Case-sensitive by default; does not rely on system rg. Scans in entry and byte budgets and continues by cursor; binaries and unreadable items are skipped and the incomplete range is reported.", properties()
            .put("path", path()).put("query", text("Literal text to find, not a regular expression.", 500).put("minLength", 1))
            .put("glob", text("File pattern relative to the directory, default **/*.", 500))
            .put("limit", integer("Maximum matches returned, default 50.", 1, 200))
            .put("cursor", text("Continuation cursor from the previous call; keep every other condition unchanged.", FileToolSearch.MAX_CURSOR_CHARS))
            .put("case_sensitive", JSONObject().put("type", "boolean").put("default", true))
            .put("include_hidden", JSONObject().put("type", "boolean").put("default", false)), listOf("query")))
    }

    private fun properties(): JSONObject = JSONObject()
        .put("backend_id", text("Optional active execution backend ID; when set, the selected backend must be available and is never replaced by the host file backend.", 128))
        .put("backend_owner_id", text("Optional backend owner instance ID when multiple active instances expose the same backend_id.", 128))
        .put("environment", JSONObject().put("type", "string").put("enum", JSONArray(listOf("android", "linux")))
            .put("description", "Environment the paths belong to (default android): pass linux explicitly for paths inside the Linux environment (e.g. /workspace, /workspace/mounts/<name>, /root); android for host Android paths. Never substitute a host rootfs path for a guest path."))
        .put("terminal_profile_id", text("Optional active terminal profile supplied by a host or ETAP execution provider; when set, its environment, rootfs and owner/generation remain authoritative.", 128))
        .put("identity", AgentIdentitySchema.json(AgentIdentitySchema.commandIdentities))
        .put("cwd", text("Optional working directory; when omitted, shares the current environment's default workspace with the terminal; the execution context gives the actual path.", 4096))

    private fun path(): JSONObject = text("Absolute path or a path relative to cwd; filesystem paths only, no content URIs. A path to an imported file operates on that copy.", 4096)
    private fun revision(): JSONObject = text("revision from the last file or directory result; revisions from different environments or identities must not be mixed.", 256)
    private fun text(description: String, max: Int): JSONObject = JSONObject().put("type", "string").put("description", description).put("maxLength", max)
    private fun integer(description: String, minimum: Int, maximum: Int? = null): JSONObject =
        JSONObject().put("type", "integer").put("description", description).put("minimum", minimum)
            .also { if (maximum != null) it.put("maximum", maximum) }

    private fun tool(name: String, description: String, properties: JSONObject, required: List<String>): JSONObject {
        val schema = JSONObject().put("type", "object").put("properties", properties)
            .put("additionalProperties", false).put("required", JSONArray(required))
        return AgentToolSchema.function(name, description, schema)
    }
}
