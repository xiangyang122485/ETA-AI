package io.github.mangi.eta.agent.subagent

import androidx.annotation.StringRes
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.context.PersonalSearchTools
import io.github.mangi.eta.agent.model.catalog.AgentFileToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentPhoneToolCatalog
import io.github.mangi.eta.agent.model.catalog.AgentTerminalToolCatalog
import io.github.mangi.eta.core.AppStrings
import org.json.JSONArray
import org.json.JSONObject

/**
 * Subagent 角色定义与工具白名单（涵盖内置 Profile 与用户在 `agents/<name>.md` 定义的自定义 Profile）。
 *
 * 所有 Subagent 均剥夺 `subagent` / `subagent_profile` 自身（禁止递归派发与自修改）
 * 以及交互式浏览器工具，确保多个 Subagent 并发运行时互不干扰。
 *
 * 屏幕 GUI 工具是唯一的例外：只有内置 `gui` 档案通过 [guiAccess] 拿到
 * [GUI_TOOLS]，并且运行时用一把全局屏幕租约保证同一时刻只有一个 GUI Subagent。
 */
internal data class SubagentProfile(
    val name: String,
    val summary: String,
    val whenToUse: String,
    val toolHighlights: List<String>,
    val roleInstruction: String,
    private val allowWriteFilesAndTerminal: Boolean = false,
    val builtin: Boolean = true,
    val override: Boolean = false,
    val explicitTools: Set<String>? = null,
    val disallowedTools: Set<String> = emptySet(),
    val filePath: String? = null,
    /** 允许使用 [GUI_TOOLS] 里的屏幕工具；仅内置 gui 档案开启。 */
    val guiAccess: Boolean = false,
    /** 角色库部门（如「工程部」）；非空表示来自随 App 内置的角色库。 */
    val group: String? = null,
    /** 角色库中文名（如「代码审查员」）；用户自定义档案为空。 */
    val roleName: String? = null,
    val emoji: String? = null,
    /** 角色绑定的模型 id；非空时会话绑定时优先使用该模型。 */
    val modelId: String? = null,
    /** 允许使用的 Skill id；null 表示不限制。 */
    val skillIds: Set<String>? = null,
    /** 允许使用的 MCP 服务器名；null 表示不限制，空集表示一个都不放。 */
    val mcpServers: Set<String>? = null,
    /** 角色禁用的能力档：terminal/browser/device/sensitiveRead/sensitiveAction/subagent。 */
    val disabledCapabilities: Set<String> = emptySet(),
    @StringRes val summaryRes: Int? = null,
) {
    val displayName: String
        get() = roleName?.takeIf { it.isNotBlank() } ?: name

    fun localizedSummary(): String =
        summaryRes?.let { AppStrings.get(it, summary) } ?: summary

    /** 角色库检索：命中标识、中文名、部门、简介与适用场景。 */
    fun matchesQuery(lowercaseQuery: String): Boolean =
        name.contains(lowercaseQuery) ||
            roleName?.lowercase()?.contains(lowercaseQuery) == true ||
            group?.lowercase()?.contains(lowercaseQuery) == true ||
            summary.lowercase().contains(lowercaseQuery) ||
            whenToUse.lowercase().contains(lowercaseQuery)

    fun buildSystemPrompt(): String = buildString {
        append(SUBAGENT_ROLE_PREFIX)
        if (guiAccess) {
            append("\n\n").append(GUI_ACCESS_NOTE)
        }
        append("\n\n").append(roleInstruction)
    }

    fun filterTools(allTools: JSONArray): JSONArray = JSONArray().also { filtered ->
        for (index in 0 until allTools.length()) {
            val item = allTools.optJSONObject(index) ?: continue
            val toolName = item.optJSONObject("function")?.optString("name").orEmpty()
            if (isToolAllowed(toolName)) {
                filtered.put(JSONObject(item.toString()))
            }
        }
    }

    fun isToolAllowed(toolName: String): Boolean {
        if (toolName.isBlank() || toolName in disallowedTools) {
            return false
        }
        // GUI 工具在禁用名单里，因为绝大多数 Subagent 都不该碰屏幕；
        // 只有开启 guiAccess 的档案能从这里拿回屏幕操作权。
        val guiAllowed = guiAccess && toolName in GUI_TOOLS
        if (toolName in FORBIDDEN_TOOLS && !guiAllowed) {
            return false
        }
        // 屏幕工具不在只读/写入两档里，单独放行，避免继续落到"没写权限就一律拒绝"的分支。
        if (guiAllowed) return true
        // Agent Team 任务板是协作基础设施：只读写 Eta 自己的任务状态，不是设备写入，
        // teammate 无论只读还是可写都要能认领/更新自己的任务并回报 lead。
        if (toolName == "agent_team") return true
        val customAllowlist = explicitTools
        if (customAllowlist != null) {
            if (toolName in customAllowlist) return true
            if ("personal_data" in customAllowlist &&
                (toolName in PersonalSearchTools.names || toolName in AgentPhoneToolCatalog.reads)
            ) {
                return true
            }
            if ("*" in customAllowlist) {
                return toolName !in DEFAULT_DEVICE_WRITE_TOOLS
            }
            return false
        }
        if (toolName in READ_ONLY_TOOLS || toolName in PersonalSearchTools.names || toolName in AgentPhoneToolCatalog.reads) {
            return true
        }
        if (!allowWriteFilesAndTerminal) return false
        return toolName in CODER_EXTRA_TOOLS || toolName.startsWith("mcp_")
    }

    /**
     * 会话绑定的角色只做收窄：只有显式声明了 tools 白名单才按白名单裁剪，
     * `tools: *` 或未声明表示沿用会话自身的工具开关，避免绑定一个角色就把用户的权限锁死。
     */
    fun conversationAllowsTool(toolName: String): Boolean {
        if (toolName.isBlank() || toolName in disallowedTools) return false
        val allowlist = explicitTools ?: return true
        if ("*" in allowlist) return true
        if (toolName in allowlist) return true
        return "personal_data" in allowlist &&
            (toolName in PersonalSearchTools.names || toolName in AgentPhoneToolCatalog.reads)
    }

    fun allowsCapability(key: String): Boolean = key !in disabledCapabilities

    fun allowsSkill(skillId: String): Boolean = skillIds?.contains(skillId) ?: true

    fun allowsMcpServer(serverName: String): Boolean = mcpServers?.contains(serverName) ?: true

    companion object {
        const val TYPE_EXPLORE = "explore"
        const val TYPE_CODER = "coder"
        const val TYPE_PLAN = "plan"
        const val TYPE_GUI = "gui"
        const val TYPE_RESEARCHER = "researcher"
        const val TYPE_REVIEWER = "reviewer"
        const val TYPE_TESTER = "tester"
        const val TYPE_WRITER = "writer"
        const val TYPE_MEDIA = "media"
        const val TYPE_ANALYST = "analyst"
        const val TYPE_DEBUGGER = "debugger"
        const val TYPE_SECURITY = "security"
        const val DEFAULT_TYPE = TYPE_EXPLORE

        /** GUI 子代理默认步数：够走完一个常规流程，又不会让它无限试探。 */
        const val DEFAULT_GUI_STEP_BUDGET = 40

        private const val SUBAGENT_ROLE_PREFIX =
            "你当前作为 Subagent（子智能体）运行。你收到的 user 消息均由主 Agent 派发，而非终端用户直接输入。" +
                "主 Agent 看不到你的中间思考与工具调用过程，只能看到你结束时的最后一条回复（final message）。" +
                "不要向终端用户直接提问；如果任务存在歧义或缺少前置条件，请在最终回复中向主 Agent 清晰说明。" +
                "权限与执行身份优先用 capability_status 读取，不要执行命令、读系统属性或打开设置页去验证。"

        private const val GUI_ACCESS_NOTE =
            "你持有当前手机的屏幕操作权：同一时刻只有一个 GUI Subagent 在操作屏幕，主 Agent 的其他工具调用会排在你之后。" +
                "每一步动作都要基于最近一次 observe_screen 或上一步动作返回的 observation_id；界面已变化或结果不确定时先重新观察，不要凭旧坐标重放。" +
                "遇到登录、支付确认、验证码或系统安全窗口时停下，把卡点写进最终回复。"

        val FORBIDDEN_TOOLS = setOf(
            AgentSubagentToolCatalog.TOOL_NAME,
            AgentSubagentToolCatalog.PROFILE_TOOL_NAME,
            "observe_screen",
            "release_gui",
            "present_to_user",
            "tap",
            "tap_area",
            "tap_element",
            "long_press",
            "long_press_element",
            "swipe",
            "scroll",
            "scroll_element",
            "type_text",
            "input_text",
            "replace_text",
            "clear_text",
            "paste_text",
            "set_clipboard",
            "press_key",
            "open_system_panel",
            "wait",
            "wait_for_text",
            "wait_for_package",
            "launch_app",
            "open_uri",
            "browser_use",
            "memory_write",
            "character_memory_write",
            "skills_install_from_github",
            "terminal_daemon",
            // 进化记录属于主 Agent 的长期积累：子任务既不该翻，也不该替它撤销。
            "evolution_status",
            "evolution_delete",
            // 子代理的上游是主 Agent，不是终端用户；让它擅自提问会同时绕过派发语义与主 Agent 的答复。
            "ask_user",
            // 知识库收录与删除动的是用户的长期资料：子代理的结果不进审批，这条写入通道不开。
            "knowledge_ingest",
            "knowledge_delete",
        )

        /**
         * GUI 子代理可用的屏幕工具：看一屏、点、滑、输、按键、等待、批量动作与退出 GUI 通道。
         * 刻意不含 `release_gui` 与 `present_to_user`：前者会把主 Agent 的屏幕租约误放掉，
         * 后者是主 Agent 面向用户的交接动作，子代理不该替它做决定。
         */
        val GUI_TOOLS = setOf(
            "observe_screen",
            "tap",
            "tap_area",
            "tap_element",
            "long_press",
            "long_press_element",
            "swipe",
            "scroll",
            "scroll_element",
            "scroll_find",
            "set_wheel",
            "type_text",
            "press_key",
            "wait",
            "wait_for_text",
            "wait_for_package",
            "launch_app",
            "open_uri",
            "open_system_panel",
            "do_steps",
        )

        val READ_ONLY_TOOLS = setOf(
            "read_file",
            "stat_file",
            "list_directory",
            "glob_files",
            "grep_files",
            "read_image",
            "read_media_frames",
            "read_document",
            "web_search",
            "fetch_url",
            "get_current_context",
            "search_apps",
            "inspect_app",
            "device_status",
            "capability_status",
            "network_info",
            "top_memory_apps",
            "top_storage_apps",
            "get_setting",
            "get_logcat",
            "get_current_location",
            "get_device_environment",
            "list_alarms",
            "list_active_timers",
            "get_health_summary",
            "recent_notifications",
            "search_notification_history",
            "recent_app_activity",
            "app_usage_summary",
            "search_clipboard_history",
            "get_clipboard",
            "get_flashlight",
            "get_device_state",
            "get_display_state",
            "get_sound_state",
            "get_hotspot",
            "read_personal_item",
            "summarize_bills",
            "search_media",
            "search_audio",
            "search_recordings",
            "search_files",
            "search_calendar_events",
            "search_contacts",
            "search_call_history",
            "search_messages",
            "search_downloads",
            "search_notes",
            "search_coloros_recordings",
            "search_recording_summaries",
            "search_system_memories",
            "search_saved_places",
            "search_personal_orders",
            "search_qq_chat_images",
            "search_wechat_chat_images",
            "memory_get",
            // 档案层同理，而且比 memory_get 更要挡：Subagent 的结果不进审批、正文不落会话库，
            // 让它写档案等于开一条没人核对的长期写入通道。
            "memory_recall",
            "memory_remember",
            "memory_forget",
            "knowledge_search",
            "knowledge_list",
            "character_memory_get",
            "skills_list",
            "skills_read",
            "skills_read_resource",
        )

        /**
         * 设备状态修改与动作类写工具。未显式点名授权时，通配 `*` 默认排除这些工具，
         * 避免多个并发 Subagent 互相修改系统设置、音量或应用状态；仍允许在自定义 Profile
         * 的 `tools` 列表里显式点名放行（`FORBIDDEN_TOOLS` 除外）。
         */
        val DEFAULT_DEVICE_WRITE_TOOLS: Set<String> = AgentPhoneToolCatalog.writes + setOf(
            "set_setting",
            "set_device_state",
            "app_state_control",
            "set_alarm",
            "set_timer",
            "set_volume",
            "media_control",
        )

        /** write_document 与 read_document 一侧在只读名单、一侧在这一档：coder 能读文档也要能生成文档。 */
        private val CODER_EXTRA_TOOLS =
            (AgentFileToolCatalog.names + AgentTerminalToolCatalog.names + setOf("write_document", "edit_document")) - FORBIDDEN_TOOLS

        val EXPLORE = SubagentProfile(
            name = TYPE_EXPLORE,
            summary = "只读探索与多源信息检索",
            whenToUse = "Fast read-only agent specialized for exploring files, personal device data (calendar, notes, messages, notifications, bills, media, system memories), logs, and web pages. Specify desired thoroughness in the prompt: \"quick\", \"medium\", or \"thorough\".",
            toolHighlights = listOf("read_file", "glob_files", "grep_files", "web_search", "fetch_url", "personal_data", "get_logcat"),
            roleInstruction = "你是只读探索 Subagent（explore）。你的职责是快速、准确地检索文件、设备个人数据、系统状态或网页资料，" +
                "严禁尝试修改任何文件或设备状态。在最终回复中直接给出结构化证据、关键路径/时间点与结论摘要。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            summaryRes = R.string.subagent_i18n_explore_summary,
        )

        val CODER = SubagentProfile(
            name = TYPE_CODER,
            summary = "工程执行、文件编辑与终端任务",
            whenToUse = "General engineering and terminal agent with file-editing and shell execution tools; use it for delegated tasks that run commands, analyze APKs, edit files, or execute scripts.",
            toolHighlights = listOf("terminal", "read_file", "write_file", "edit_file", "glob_files", "grep_files", "web_search"),
            roleInstruction = "你是工程与终端执行 Subagent（coder）。执行代码开发、Git、Python/Node 脚本、文本处理或 APK 分析时，终端与文件工具均应显式使用 environment=\"linux\"；操作 Android 系统命令或设备状态时使用 environment=\"android\"；工作区与共享目录在两端对应同一物理文件夹，按操作性质选择环境与对应路径，无需重复搬运文件。你的最后一条消息就是交给主 Agent 的完整交接报告：" +
                "请清楚说明你执行了哪些命令或修改了哪些文件、关键输出与验证结果，以及任何未完成或需后续处理的事项。",
            allowWriteFilesAndTerminal = true,
            builtin = true,
            summaryRes = R.string.subagent_i18n_coder_summary,
        )

        val PLAN = SubagentProfile(
            name = TYPE_PLAN,
            summary = "只读架构分析与分步方案设计",
            whenToUse = "Read-only planning agent. Use when you need a step-by-step implementation or execution plan, key file/data identification, and trade-off analysis before making changes.",
            toolHighlights = listOf("read_file", "glob_files", "grep_files", "web_search", "fetch_url", "skills_read"),
            roleInstruction = "你是只读规划 Subagent（plan）。你拥有只读检索能力，不得修改文件或执行破坏性操作。" +
                "请在最终回复中清晰列出：1. 已确认的上下文事实；2. 仍待核实的关键问题；3. 分步执行方案与风险权衡。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            summaryRes = R.string.subagent_i18n_plan_summary,
        )

        val GUI = SubagentProfile(
            name = TYPE_GUI,
            summary = "在真实界面上完成操作（看屏、点击、输入、滚动）",
            whenToUse = "GUI operator agent that works the phone screen through accessibility: observe, tap, type, scroll, switch apps. " +
                "Use it to carry out a concrete on-screen task in a target app; it reports step count, final screen state, and what it did.",
            toolHighlights = listOf("observe_screen", "tap_element", "type_text", "scroll_find", "do_steps", "launch_app"),
            roleInstruction = "你是 GUI Subagent（gui）。先用 observe_screen 看清界面，再按界面上的文字定位控件；" +
                "一屏之内的连续动作优先收成一次 do_steps。最终回复必须写清三件事：完成了哪些操作、当前停在哪个界面（应用名与关键文字）、" +
                "还有哪些未完成或需要用户本人处理。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            guiAccess = true,
        )

        val RESEARCHER = SubagentProfile(
            name = TYPE_RESEARCHER,
            summary = "深度检索、交叉核验与资料综述",
            whenToUse = "Read-only research specialist for multi-source web and document investigation, fact verification, comparisons and literature-style summaries with citations.",
            toolHighlights = listOf("web_search", "fetch_url", "read_file", "grep_files", "skills_read", "read_document"),
            roleInstruction = "你是研究与核验 Subagent（researcher）。围绕主 Agent 给出的问题，从多个独立来源检索并交叉验证关键事实，区分已证实、存在分歧与仍未知的部分；优先给出可追溯来源链接或文件路径，不编造引用。最终回复按「结论—证据—不确定性」组织。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            summaryRes = R.string.subagent_i18n_researcher_summary,
        )

        val REVIEWER = SubagentProfile(
            name = TYPE_REVIEWER,
            summary = "代码、方案与成果的独立审查",
            whenToUse = "Read-only reviewer for code changes, architecture plans, configuration or documents; identifies defects, risks, regressions and missing validation with actionable findings.",
            toolHighlights = listOf("read_file", "glob_files", "grep_files", "read_document", "skills_read"),
            roleInstruction = "你是审查 Subagent（reviewer）。只读检查主 Agent 提供的代码、配置、方案或文档，重点找真实缺陷、边界条件、安全风险、兼容性回归和缺失的验证步骤。按严重程度列出问题，每条给出位置、原因与可执行修复建议，不做无依据的风格挑刺。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            summaryRes = R.string.subagent_i18n_reviewer_summary,
        )

        val TESTER = SubagentProfile(
            name = TYPE_TESTER,
            summary = "测试设计、回归验证与结果复现",
            whenToUse = "Verification engineer that designs and runs tests, reproduces bugs, checks builds and reports exact commands, outputs and remaining gaps.",
            toolHighlights = listOf("terminal", "read_file", "write_file", "edit_file", "glob_files", "grep_files"),
            roleInstruction = "你是测试与验证 Subagent（tester）。先确认被测目标与验收条件，再设计最小有效测试或复现步骤；运行命令并记录关键输出、退出码与实际结果，不得把未运行的测试说成通过。发现失败时给出可复现步骤与初步定位。最终回复写清：执行了什么、结果如何、仍未验证的范围。",
            allowWriteFilesAndTerminal = true,
            builtin = true,
            summaryRes = R.string.subagent_i18n_tester_summary,
        )

        val WRITER = SubagentProfile(
            name = TYPE_WRITER,
            summary = "文档、报告与说明材料撰写",
            whenToUse = "Writing specialist for reports, technical documentation, release notes, summaries and polished long-form text based on verified facts and source files.",
            toolHighlights = listOf("read_file", "write_file", "edit_file", "read_document", "write_document", "web_search"),
            roleInstruction = "你是文档撰写 Subagent（writer）。基于主 Agent 提供的材料与已核实事实产出结构清晰、可直接使用的文档；保持术语一致、结论前置，不虚构数据或来源。涉及写入文件时使用 write_file 或 write_document，并在最终回复中说明产出路径、内容结构与需要主 Agent 复核的点。",
            allowWriteFilesAndTerminal = true,
            builtin = true,
            summaryRes = R.string.subagent_i18n_writer_summary,
        )

        val MEDIA = SubagentProfile(
            name = TYPE_MEDIA,
            summary = "多模态内容创作（图片、视频、音频）",
            whenToUse = "Creative media specialist that plans prompts and generates images, video or audio with the configured generators, then reports which assets were produced.",
            toolHighlights = listOf("generate_image", "generate_video", "generate_audio", "read_image", "read_document", "write_file"),
            roleInstruction = "你是多模态创作 Subagent（media）。先明确用途、画幅/时长、风格与主体约束，再调用已启用的生成工具；一次只改一个关键变量以便迭代。生成结果会自动展示为卡片，不需要把文件路径当作链接输出。若对应生成器未启用，直接说明缺少哪项配置，不要伪造结果。最终回复概述提示词思路、生成数量与可用产物。",
            explicitTools = setOf("generate_image", "generate_video", "generate_audio", "read_image", "read_file", "write_file", "read_document", "write_document", "skills_list", "skills_read", "web_search", "fetch_url"),
            builtin = true,
            summaryRes = R.string.subagent_i18n_media_summary,
        )

        val ANALYST = SubagentProfile(
            name = TYPE_ANALYST,
            summary = "表格、数据整理与量化分析",
            whenToUse = "Data analysis specialist for inspecting CSV/JSON/tabular files, computing aggregate metrics, detecting anomalies and producing reproducible summaries or charts.",
            toolHighlights = listOf("terminal", "read_file", "write_file", "grep_files", "read_document"),
            roleInstruction = "你是数据分析 Subagent（analyst）。先核对数据口径、字段含义与缺失值，再用可复现的脚本或命令完成计算，区分相关性与因果，不编造数据。最终回复给出核心数字、计算口径、异常点、局限性与产出文件路径。",
            allowWriteFilesAndTerminal = true,
            builtin = true,
            summaryRes = R.string.subagent_i18n_analyst_summary,
        )

        val DEBUGGER = SubagentProfile(
            name = TYPE_DEBUGGER,
            summary = "故障复现、日志定位与根因修复",
            whenToUse = "Debugging specialist for reproducing failures, tracing logs and stack traces to root causes, proposing minimal fixes and verifying the repair.",
            toolHighlights = listOf("terminal", "read_file", "edit_file", "grep_files", "get_logcat", "web_search"),
            roleInstruction = "你是排障 Subagent（debugger）。先稳定复现或收集足够日志与调用链证据，再区分直接原因与根因；修复遵循最小改动原则，并在修改后重新运行相关验证。最终回复写清：现象、根因证据、改动内容、验证结果与仍可能受影响的区域。",
            allowWriteFilesAndTerminal = true,
            builtin = true,
            summaryRes = R.string.subagent_i18n_debugger_summary,
        )

        val SECURITY = SubagentProfile(
            name = TYPE_SECURITY,
            summary = "权限、密钥与安全风险审计",
            whenToUse = "Read-only security auditor for reviewing permissions, secrets handling, network endpoints, exported components, injection risks and unsafe defaults.",
            toolHighlights = listOf("read_file", "glob_files", "grep_files", "read_document", "skills_read"),
            roleInstruction = "你是安全审查 Subagent（security）。只读检查代码、清单、配置与架构中的权限过度申请、密钥泄露、明文传输、导出组件、注入与供应链风险。只报告有具体证据的问题，按风险等级给出触发条件、影响面与修复建议；不要输出真实密钥内容。",
            allowWriteFilesAndTerminal = false,
            builtin = true,
            summaryRes = R.string.subagent_i18n_security_summary,
        )

        val BUILTIN_PROFILES: List<SubagentProfile> = listOf(
            EXPLORE, CODER, PLAN, GUI,
            RESEARCHER, REVIEWER, TESTER, WRITER, MEDIA, ANALYST, DEBUGGER, SECURITY,
        )
        val BUILTIN_NAMES: Set<String> = BUILTIN_PROFILES.mapTo(linkedSetOf()) { it.name }

        fun resolve(
            name: String?,
            catalog: List<SubagentProfile> = SubagentProfileCatalog.listAll(),
            customRole: String? = null,
            customTools: List<String>? = null,
        ): SubagentProfile {
            val normalized = name?.trim()?.lowercase()
                ?.replace(Regex("[^a-z0-9_-]+"), "-")
                ?.trim('-')
                .orEmpty()
            val matched = if (normalized.isEmpty()) {
                catalog.firstOrNull { it.name == DEFAULT_TYPE } ?: EXPLORE
            } else {
                catalog.firstOrNull { it.name == normalized }
            }
            val cleanRole = customRole?.trim().orEmpty()
            val cleanTools = customTools
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() && it !in FORBIDDEN_TOOLS }
                ?.distinct()
                .orEmpty()

            if (matched != null) {
                // 对已有预设（尤其是 explore / plan 等只读预设），附加的 tools 只能收紧原允许集，不能提权扩张。
                val narrowedTools = cleanTools.filter { tool ->
                    when (tool) {
                        "*" -> false
                        "personal_data" -> PersonalSearchTools.names.any(matched::isToolAllowed) ||
                            AgentPhoneToolCatalog.reads.any(matched::isToolAllowed)
                        else -> matched.isToolAllowed(tool)
                    }
                }
                if (cleanRole.isEmpty() && narrowedTools.isEmpty()) return matched
                return matched.copy(
                    roleInstruction = if (cleanRole.isNotEmpty()) {
                        "${matched.roleInstruction}\n\n补充角色要求：$cleanRole"
                    } else {
                        matched.roleInstruction
                    },
                    explicitTools = if (narrowedTools.isNotEmpty()) narrowedTools.toSet() else matched.explicitTools,
                    toolHighlights = if (narrowedTools.isNotEmpty()) narrowedTools.take(8) else matched.toolHighlights,
                )
            }

            // 未命中预设时，当场创建仅用于本次会话的临时专职 Subagent，不落盘保存。
            val ephemeralName = normalized.ifEmpty { "general" }
            val instruction = cleanRole.ifEmpty {
                "你是专职处理当前子任务的 Subagent（$ephemeralName）。请高效利用可用工具收集证据或完成操作，" +
                    "并在最后一条消息中向主 Agent 返回结构化、完整的结论摘要。"
            }
            return SubagentProfile(
                name = ephemeralName,
                summary = cleanRole.ifEmpty { "临时专职 Subagent" },
                whenToUse = cleanRole,
                toolHighlights = if (cleanTools.isNotEmpty()) {
                    cleanTools.take(8)
                } else {
                    listOf("read_file", "glob_files", "grep_files", "web_search", "personal_data", "terminal")
                },
                roleInstruction = instruction,
                allowWriteFilesAndTerminal = true,
                builtin = false,
                explicitTools = if (cleanTools.isNotEmpty()) cleanTools.toSet() else setOf("*"),
                summaryRes = if (cleanRole.isEmpty()) R.string.subagent_i18n_ephemeral_summary else null,
            )
        }
    }
}
