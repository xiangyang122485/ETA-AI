package io.github.mangi.eta.agent.model.catalog

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.AgentIdentitySchema

internal object AgentTerminalToolCatalog {
    val names = setOf("terminal", "terminal_job", "terminal_daemon", "termux_run")

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "termux_run",
                description = "Run one-shot commands in the user's installed Termux environment. Termux usually has tools the app sandbox lacks; use it when the user asks for Termux or a command needs their Termux packages." +
                    "No PTY and no stdin: for interactive sessions use terminal, for long-running services use terminal_job or terminal_daemon." +
                    "Strict by default: when Termux is not installed, not authorized or not accepting external commands, this tool fails and does not run the command anywhere else. Only after the user explicitly agrees to fall back, retry with allow_fallback=true; the result then reports backend=android and fallback_reason." +
                    "When permission is missing the app also asks the user for Termux authorization; if permission_requested is true, tell the user to approve it and retry, and never claim the command ran in Termux." +
                    "stdout/stderr are capped at 16000 characters each; truncated=true means content was cut.",
                parameters = parameters(
                    JSONObject()
                        .put("command", text("Command to run with Termux bash."))
                        .put("cwd", text("Optional working directory inside Termux; defaults to the Termux home directory."))
                        .put("timeout_ms", integer("Command timeout in milliseconds, default 60000, max 1800000. On timeout the command may still be running and only current output is returned."))
                        .put("allow_fallback", bool("Default false. Set true only when the user explicitly agrees to run the command outside Termux; otherwise an unavailable Termux returns an error without executing.")),
                    "command",
                ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "terminal",
                description = "Run a shell command; just pass command. Default environment, identity and working directory come from the run context." +
                    "Use action=profiles to list active terminal profiles before opening a persistent session; Android can use the built-in default when terminal_profile_id is omitted, while Linux requires an active profile ID. An explicitly selected profile must be active; invalid profiles are never replaced." +
                    "For shell state that must persist, such as cd or environment variables, use action=open first, then run commands with session_id, then action=close." +
                    "The process is reclaimed when a single command ends, so do not background with &; use terminal_job for long-running or background commands and terminal_daemon for services that outlive the run." +
                    "Prefer the matching file tools for reading, writing, editing and searching known files." +
                    "stdout/stderr come back one page at a time; when the result carries output_id, use action=read_output with output_id and offset for the next page;" +
                    "while output is unread do not re-run the same command or report that it produced nothing, since a re-run may change state and yields a different output." +
                    "Only output_capped=true means later content was dropped during capture; then narrow the pipeline (head/tail/grep).",
                parameters = parameters(
                    commandProperties()
                        .put("action", action("exec", "open", "close", "read_output", "profiles")
                            .put("description", "Default exec runs the command; open creates a persistent shell; close closes the session;" +
                                "read_output continues reading the output_id returned by the last exec at offset; profiles lists active terminal profiles with id, label, environment, supported modes and rootfs_ready (no filesystem paths)." +
                                "Persistent sessions created by open run on a local process and do not support identity=adb."))
                        .put("session_id", text("Session ID returned by open. exec inherits the session's directory, environment, identity and terminal profile; to change directory run cd inside the session."))
                        .put("backend_id", text("Optional execution backend ID for one-shot exec; not supported with sessions or terminal profiles."))
                        .put("backend_owner_id", text("Optional backend owner when multiple active owners provide the same backend ID."))
                        .put("terminal_profile_id", text("Optional for Android action=open (uses the built-in default); required for Linux. An explicit value must identify an active profile that supports block terminal. Optional for one-shot exec; when session_id is supplied, omit this or pass the session's bound profile."))
                        .put("output_id", text("read_output: the output_id returned by the last exec."))
                        .put("stream", text("read_output: which stream to read, stdout (default) or stderr."))
                        .put("offset", integer("read_output: character start offset, pass next_stdout_offset or next_stderr_offset from the last result." +
                            "A continued page may start mid-line with the rest of the previous line; that is not out-of-order output, do not re-run the command because of it.")),
                ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "terminal_job",
                description = "Start a background command that keeps running after this reply ends. Android uses its built-in default when terminal_profile_id is omitted; Linux requires an active profile from terminal action=profiles. Any explicit profile must be active and match the environment. start returns job_id at once and sends a system notification on completion or failure; completion_notifications_enabled says whether notifications are available." +
                    "list shows tasks, read shows current status and logs, wait waits when you need the result, stop terminates the task." +
                    "liveness explains the running column: confirmed_running and confirmed_exited are this round's probe results," +
                    "not_probed means no process for that identity was probed this round, so status and running come from the task record and do not mean the command is still running;" +
                    "liveness_note gives the reason. When timeout_ms is reached and liveness is not_probed," +
                    "this round neither found the process nor stopped the command, so the timeout did not take effect and the record has no end time." +
                    "Logs are saved to a file; read returns output_path and output_bytes; when a read is incomplete continue with next_output_offset_bytes, or read output_path directly with read_file." +
                    "Background commands use their own shell and do not inherit the terminal session. After starting you can do other work or reply; no need to poll.",
                parameters = parameters(
                    executionProperties()
                        .put("action", action("start", "list", "read", "wait", "stop"))
                        .put("command", text("start: the full command to run."))
                        .put("description", text("Optional short task note, used in lists and completion notifications."))
                        .put("timeout_ms", integer("start: command run limit, default 600000 milliseconds; 0 means no timeout."))
                        .put("job_id", text("Task ID returned by start or list; used by read, wait and stop."))
                        .put("active_only", bool("list: whether to return only running tasks, default true."))
                        .put("max_bytes", integer("read: log bytes returned per call, default 16000, max 65536; the full log is kept in output_path."))
                        .put("offset_bytes", integer("read: byte offset to start reading the log from, pass next_output_offset_bytes from the last result; omitted reads the end of the log." +
                            "output_has_more means more follows, output_has_earlier means content precedes."))
                        .put("wait_ms", integer("wait: max wait in milliseconds, default 30000, max 60000; a wait timeout does not stop the command."))
                        .put("terminal_profile_id", text("Optional for Android action=start, which uses the built-in default when omitted. Linux action=start requires an active profile from terminal action=profiles. Any explicitly supplied profile must be active and match the environment; an invalid profile is rejected and never replaced by another environment.")),
                    "action",
                ),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "terminal_daemon",
                description = "Manage background services that must survive across Agent runs, such as web servers. Before start, use terminal action=profiles and pass an active terminal_profile_id. start launches one and returns task_id," +
                    "list shows tasks, logs reads logs, stop terminates the task. The service is not reclaimed when the current run ends," +
                    "but it may still terminate on process exit, system reclaim, permission changes or device reboot." +
                    "For one-shot install, build and test commands that finish, use terminal or terminal_job." +
                    "list liveness on each row explains where the running column comes from: confirmed_running and confirmed_exited are this round's probe results," +
                    "not_probed means no process for that identity was probed this round, so running carries the previous record and means neither that the service is running nor that it stopped;" +
                    "liveness_note gives the reason nothing was probed." +
                    "logs returns the tail by default; to see earlier content move offset_bytes back, log_bytes gives the total length.",
                parameters = parameters(
                    executionProperties()
                        .put("action", action("start", "list", "logs", "stop"))
                        .put("command", text("start: command to run, using shell syntax the actual environment supports."))
                        .put("task_id", text("Task ID returned by start or list; used by logs and stop."))
                        .put("terminal_profile_id", text("Optional for Android action=start (uses the built-in default); required for Linux. Any explicit profile must be active and match the environment; invalid profiles are never replaced."))
                        .put("offset_bytes", integer("logs: byte offset to start reading the log from; omitted reads the end. Use next_log_offset_bytes from the last result to page forward.")),
                    "action",
                ),
            ),
        )
    }

    private fun executionProperties(adbCapable: Boolean = false): JSONObject = JSONObject()
        .put("environment", text("Optional execution environment. A terminal_profile_id selects its provider; without one Android uses the built-in default, while persistent Linux starts require an active profile. Explicit invalid profiles are rejected, never replaced. android is Android system, app and device state; linux selects the configured Linux profile for Git, writing code, Python/Node, jq/rg/curl, package management and APK analysis. The workspace and shared directories map to the same physical folder on both sides; choose by command nature and use matching paths.")
            .put("enum", JSONArray(listOf("android", "linux"))))
        .put("identity", AgentIdentitySchema.json(if (adbCapable) AgentIdentitySchema.commandIdentities else AgentIdentitySchema.hostIdentities))
        .put("cwd", text("Optional working directory, defaulting to the current environment's workspace; relative paths resolve against it."))

    /** 只有单次命令能跑在 adbd 上；持久会话和后台任务由本地进程承载，不声明 adb。 */
    private fun commandProperties(): JSONObject = executionProperties(adbCapable = true)
        .put("backend_id", text("Optional active execution backend ID; when set, the selected backend must be available and is never replaced by the host executor."))
        .put("backend_owner_id", text("Optional backend owner instance ID when multiple active instances expose the same backend_id."))
        .put("command", text("Command to run, using shell syntax the actual environment supports."))
        .put("timeout_ms", integer("Command timeout in milliseconds, default 30000, max 1800000. A timeout terminates the command; a session command timeout also closes the session."))
        .put("merge_stderr", bool("Whether to merge stderr into stdout, default false."))

    private fun parameters(properties: JSONObject, vararg required: String): JSONObject = JSONObject()
        .put("type", "object")
        .put("properties", properties)
        .put("required", JSONArray(required.toList()))
        .put("additionalProperties", false)

    private fun action(vararg values: String): JSONObject = text("Action to run.")
        .put("enum", JSONArray(values.toList()))

    private fun text(description: String) = JSONObject().put("type", "string").put("description", description)
    private fun bool(description: String) = JSONObject().put("type", "boolean").put("description", description)
    private fun integer(description: String) = JSONObject().put("type", "integer").put("description", description)
}
