package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * Frida 动态分析的两条工具：只读观察与可变更操作。
 *
 * 拆成两条而不是一条带开关的工具，是为了让审批档能按后果区分：`frida` 只读目标进程的状态，
 * `frida_instrument` 会重打包、安装、启动目标应用并允许调用写字段、执行方法与任意脚本。
 */
internal object AgentFridaToolCatalog {

    const val READ_ONLY_NAME = "frida"
    const val INSTRUMENT_NAME = "frida_instrument"

    val names: Set<String> = setOf(READ_ONLY_NAME, INSTRUMENT_NAME)

    val readOnlyMethods = listOf("info", "listClasses", "listMembers", "readStatic", "hookCounts")
    val instrumentMethods = readOnlyMethods + listOf("writeStatic", "callStatic", "hook", "unhookAll", "eval")

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = READ_ONLY_NAME,
                description = "Frida read-only observation. action=status returns environment readiness (adb, Linux environment, apk_analysis and jdk components, device ABI)," +
                    "available methods and existing sessions; action=list lists sessions; action=call sends read-only methods to a running session:" +
                    "info (pid, architecture, package name), listClasses (filter by name substring, supports limit/offset paging)," +
                    "listMembers (class declared methods and fields), readStatic (current value of a static field), hookCounts (hit count per hook)." +
                    "This tool does not modify the target process and does not install or start the app; use frida_instrument for start, field writes, method calls or script execution.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("action", enumText("Action to run.", listOf("status", "list", "call")))
                            .put("id", text("Session number, required when action=call."))
                            .put("method", enumText("Read-only method name, required when action=call.", readOnlyMethods))
                            .put(
                                "params",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "description",
                                        "Method parameters. listClasses: filter (name substring), limit (1-1000, default 200), offset;" +
                                            "listMembers, readStatic: class (fully qualified class name), readStatic also needs field; info and hookCounts take no parameters.",
                                    ),
                            )
                            .put("timeout_ms", timeoutProperty()),
                    )
                    .put("required", JSONArray().put("action"))
                    .put("additionalProperties", false),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = INSTRUMENT_NAME,
                description = "Frida dynamic instrumentation. Flow: prepare -> start -> call ... -> stop/delete." +
                    "action=prepare reads the APK of an app installed on the device or the APK given by apk_path, unpacks it in the Linux environment, rewrites the manifest," +
                    "rebuilds it and injects assets, producing a clone package named <original package>.eta.frida.<suffix> plus a self-signed certificate;" +
                    "the clone installs alongside the original; manifest rewriting expands relative component names, replaces authorities and custom permissions that used the old package prefix," +
                    "forces extractNativeLibs=false and adds a bootstrap ContentProvider; apps declaring sharedUserId or hasCode=false are rejected." +
                    "action=start installs the clone on the device, stops the old process and starts it, waits for the script to connect to the control channel and returns process info;" +
                    "a non-zero display_id launches on that display." +
                    "action=call sends methods to the session: besides the read-only methods it allows writeStatic (write a static field), callStatic (invoke a static method)," +
                    "hook (count calls and let the original run), unhookAll (remove all hooks), eval (run JavaScript in the script environment)." +
                    "action=stop stops the clone process and removes the temporary device package, keep_installed=true keeps it installed; action=delete stops it and deletes the session record." +
                    "Preparation is slow (unpack, rebuild, sign) and occupies the Linux environment meanwhile.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                enumText("Action to run.", listOf("prepare", "start", "call", "stop", "delete")),
                            )
                            .put("package", text("action=prepare: target package name; provide this or apk_path, and when both are given they are checked for consistency."))
                            .put(
                                "apk_path",
                                text("action=prepare: source APK path, either a workspace path or a workspace-relative path; omitted reads the package from an app installed on the device."),
                            )
                            .put("suffix", text("action=prepare: clone package name suffix, letters and digits only, default default."))
                            .put("id", text("Session number; required for start, call, stop and delete."))
                            .put(
                                "display_id",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 0)
                                    .put("description", "action=start: display to launch on; omitted or 0 means the main display."),
                            )
                            .put("method", enumText("Method name, required when action=call.", instrumentMethods))
                            .put(
                                "params",
                                JSONObject()
                                    .put("type", "object")
                                    .put(
                                        "description",
                                        "Method parameters. writeStatic: class, field, value, optional type (a type name such as java.lang.String);" +
                                            "callStatic: class, method, argTypes (array of parameter type names), args (array of parameter values);" +
                                            "hook: class, method, optional argTypes; eval: source (JavaScript text);" +
                                            "other methods are documented in the params of " + READ_ONLY_NAME + ".",
                                    ),
                            )
                            .put(
                                "keep_installed",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("default", false)
                                    .put("description", "action=stop: whether to keep the clone installed; default false, which also uninstalls it."),
                            )
                            .put("timeout_ms", timeoutProperty()),
                    )
                    .put("required", JSONArray().put("action"))
                    .put("additionalProperties", false),
            ),
        )
    }

    private fun text(description: String) = JSONObject().put("type", "string").put("description", description)

    private fun enumText(description: String, values: List<String>) =
        text(description).put("enum", JSONArray(values))

    private fun timeoutProperty() =
        JSONObject()
            .put("type", "integer")
            .put("minimum", 1_000)
            .put("maximum", 120_000)
            .put("default", 20_000)
            .put("description", "Method call wait limit in milliseconds; 20000 when omitted, max 120000.")
}
