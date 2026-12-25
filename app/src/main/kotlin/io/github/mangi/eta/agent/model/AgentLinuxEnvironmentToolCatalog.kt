package io.github.mangi.eta.agent.model

import io.github.mangi.eta.agent.terminal.LinuxEnvironmentTarget
import io.github.mangi.eta.agent.terminal.RuntimeCatalog
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/** `linux_environment` 的参数声明；执行侧在 `agent/terminal/LinuxEnvironmentTool.kt`。 */
internal object AgentLinuxEnvironmentToolCatalog {
    const val TOOL_NAME = "linux_environment"
    val names = setOf(TOOL_NAME)

    /** 运行时清单的唯一来源是 `RuntimeCatalog`；schema 里的版本列表随它生成，避免两处不一致。 */
    private val runtimeFamilies get() = RuntimeCatalog.families
    private val runtimeIds get() = runtimeFamilies.map { it.id }

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "Inspect or install the Linux development environment. action=status returns distribution, backend, base environment, common tools, per-component readiness," +
                    "which targets this distribution supports (targets[].supported), installable/installed/current versions of curated runtimes (Python, Node.js, JDK, Go, Rust, Android SDK, Gradle)," +
                    "and recent package records (package_installations: time, result, exit code, duration, requested packages and installed versions per eta-apt/eta-apk run; the same record is /var/log/eta-packages.tsv inside the Linux environment);" +
                    "action=install installs a target in the background in dependency order, skipping ready steps;" +
                    "if the target or a prerequisite has no spec for this distribution it returns UNSUPPORTED_DISTRIBUTION immediately without installing anything;" +
                    "calling again while installing returns INSTALL_BUSY;" +
                    "action=install_runtime installs one runtime version from the catalog (several can coexist);" +
                    "action=switch_runtime makes an installed version current (command links follow);" +
                    "action=wait waits for an install in progress; a wait timeout does not stop the install." +
                    "Runtimes live in /opt/eta/runtimes/<family>/<version>, with /opt/eta/runtimes/<family>/current pointing at the current version," +
                    "and python3/node/javac/go/rustc work straight from the command line. Runtime install results appear in status runtimes (targets lists whole component sets only).",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                text("Action to run.").put(
                                    "enum",
                                    JSONArray(listOf("status", "install", "install_runtime", "switch_runtime", "wait")),
                                ),
                            )
                            .put(
                                "target",
                                text(
                                    "install: component to install. base = Linux root filesystem; common_tools = base command set;" +
                                        "toolchain = C/C++ compiler and build tools; python, node, ssh, kimi = language and remote tools;" +
                                        "windows_cross = Windows x64 cross toolchain and linux_x86_cross = Linux x86_64 cross toolchain," +
                                        "both Debian-only, producing programs for the target platform that this environment does not run;" +
                                        "ui_preview = headless rendering and screenshot tooling (Xvfb, scrot, ImageMagick, Chinese fonts);" +
                                        "ui_gtk = GTK 3 UI set; ui_qt = Qt 6 UI set, all three Debian-only;" +
                                        "web_ui = web UI component library (Bootstrap, Font Awesome, Animate.css, Tailwind CSS), on Debian and Alpine;" +
                                        "apk_analysis = APK analysis toolset. Other components install base, common_tools and prerequisites first in dependency order.",
                                ).put(
                                    "enum",
                                    JSONArray(
                                        LinuxEnvironmentTarget.entries
                                            .filter { it.publiclyInstallable }
                                            .map { it.wireName },
                                    ),
                                ),
                            )
                            .put("job_id", text("wait: install task ID; omitted waits for the most recent install."))
                            .put(
                                "timeout_ms",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("minimum", 1_000)
                                    .put("maximum", 60_000)
                                    .put("default", 30_000)
                                    .put("description", "wait: wait limit in milliseconds; 30000 when omitted, max 60000. A wait timeout does not stop the install."),
                            )
                            .put(
                                "runtime",
                                text(
                                    "install_runtime and switch_runtime: runtime family, " + runtimeFamilies.joinToString("; ") { family ->
                                        "${family.id} is ${family.displayName} (installable ${family.versions.joinToString("/") { it.version }})"
                                    } + ".",
                                ).put("enum", JSONArray(runtimeIds)),
                            )
                            .put(
                                "runtime_version",
                                text(
                                    "install_runtime and switch_runtime: version number, see the runtime description for allowed values;" +
                                        "switch_runtime accepts installed versions only, install a missing version with install_runtime first.",
                                ),
                            ),
                    )
                    .put("required", JSONArray())
                    .put("additionalProperties", false),
            ),
        )
    }

    private fun text(description: String) = JSONObject().put("type", "string").put("description", description)
}
