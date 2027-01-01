package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.agent.extension.AgentExtensionToolCatalog
import io.github.mangi.eta.agent.model.AgentBrowserDevtoolsToolCatalog
import io.github.mangi.eta.agent.model.AgentMainScreenReturnToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.AgentUserAssistanceToolCatalog
import io.github.mangi.eta.agent.tool.AgentConsolidatedTools
import io.github.mangi.eta.agent.browser.BrowserAssistance
import io.github.mangi.eta.agent.browser.BrowserAssistanceCoordinator
import io.github.mangi.eta.config.AgentApprovalMode
import io.github.mangi.eta.config.DeviceSecurityMode
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.agent.security.DeviceSecurityDecision
import io.github.mangi.eta.agent.security.DeviceSecurityGuard
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.plugin.PluginToolRisk
import io.github.mangi.eta.core.boundedAt
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject

/** 一次待答复的审批。UI 只认这一份数据。 */
internal data class AgentApprovalRequest(
    val id: String,
    val runId: String,
    val toolName: String,
    val category: AgentApprovalCategory,
    val detail: String,
    val createdAt: Long,
    /** 仅 [AgentApprovalCategory.USER_ASSISTANCE] 使用：接受后把哪个会话的浏览器交给用户。 */
    val assistanceSessionKey: String = "",
)

internal enum class AgentApprovalOutcome {
    ALLOW,
    DENY,
    NOT_ANSWERED,
    CANCELLED,
}

internal enum class AgentAutoReviewFallbackOutcome {
    ALLOW,
    DENY,
    NOT_ANSWERED,
    CANCELLED,
}

/**
 * 一趟交接的等待：一张卡、一份答复、若干条停在上面的运行。
 *
 * [outcome] 是给这一趟全部等待者广播的，谁都不会把它"消耗"掉——第一个拿到答复的运行会去把应用收回
 * 虚拟屏，其余的运行也得同时放开，否则它们会替用户把这张卡再问一遍。
 */
private class HandoverEpisode(val episode: Long, val request: AgentApprovalRequest) {
    var waiters = 0
    var outcome: AgentApprovalOutcome? = null
}

/**
 * 审批的请求队列与等待。
 *
 * 等待点在两次工具调用之间：那一刻模型这一轮的回答已经读完了，socket 上没有任何在途请求，
 * 所以停在这里不会撞上游的连接时限，也不会把思考掐断。换成 `runController.pause()` 那种检查点
 * 就会——那一套在 SSE 读取里也有检查点。取消只有 [AgentRunController.isCancelled] 这一条路能唤醒这里，
 * 所以循环每一轮都自己查一次，不依赖 pauseCondition。
 */
internal object AgentApprovalCenter {

    /** 单次等待上限：超时按"没答复"处理，宁可让这一轮干净地结束，也不让任务无限停在手机上等人。 */
    private const val WAIT_TIMEOUT_MS = 1_800_000L
    private const val POLL_MS = 200L

    /** 已答复的交接代号留几个：比同时能跑的运行数还多，足够让最后一批晚到的趟数重放到答复。 */
    private const val HANDOVER_HISTORY = 8

    private val lock = ReentrantLock()
    private val answered = lock.newCondition()
    private val decisions = mutableMapOf<String, AgentApprovalOutcome>()

    /** 按交接代号存的那一张共用卡（见 [awaitHandoverResume]）；读写都在 [lock] 里。 */
    private val handoverEpisodes = mutableMapOf<Long, HandoverEpisode>()

    private val _pending = MutableStateFlow<List<AgentApprovalRequest>>(emptyList())
    val pending = _pending.asStateFlow()

    /**
     * 需要问就问，答案回来才放行。返回 null 表示这一条不需要审批或用户已允许，调用方照常执行工具。
     *
     * [mainScreenReturnAllowed] 是虚拟屏那一页的「允许请求回退主屏」：关掉以后这条直接不执行，
     * 连问都不问——那是用户明确撤掉的能力，不是风险判断。
     * [approvedByAutoReview] 表示新版自动审批（DSH 风格）已经按响应批次审查通过；只跳过风险审批规则，
     * 主屏回退这类用户能力边界仍然照常检查。
     */
    fun gate(
        mode: AgentApprovalMode,
        runId: String,
        toolCall: AgentModelClient.ToolCall,
        isCancelled: () -> Boolean,
        mainScreenReturnAllowed: Boolean = true,
        mcpTool: McpToolApprovalInfo? = null,
        pluginName: String? = null,
        pluginRisk: PluginToolRisk? = null,
        approvedByAutoReview: Boolean = false,
        securityEnabled: Boolean = Prefs.deviceSecurityEnabled(),
        securityMode: DeviceSecurityMode = Prefs.deviceSecurityMode(),
        onWait: (Long) -> Unit = {},
    ): AgentModelClient.ToolResult? {
        val effectiveCall = AgentConsolidatedTools.find(toolCall.name)?.let { _ ->
            val rawArgs = runCatching { JSONObject(toolCall.argumentsJson.ifBlank { "{}" }) }.getOrNull()
                ?: return null
            when (val resolution = AgentConsolidatedTools.resolve(toolCall.name, rawArgs)) {
                is AgentConsolidatedTools.Resolution.Matched -> toolCall.copy(
                    name = resolution.legacyName,
                    argumentsJson = resolution.legacyArgs.toString(),
                )
                is AgentConsolidatedTools.Resolution.InvalidSelector -> return null
            }
        } ?: toolCall
        val browserAction = effectiveCall.argumentsJson
            .takeIf { effectiveCall.name == AgentBrowserDevtoolsToolCatalog.TOOL_NAME }
            ?.let { json -> runCatching { JSONObject(json).optString("action") }.getOrNull() }
        val category = AgentApprovalPolicy.categoryOf(
            effectiveCall.name,
            mcpTool,
            browserAction,
            pluginRisk,
        ) ?: return null
        val command = effectiveCall.argumentsJson
            .takeIf { effectiveCall.name in AgentApprovalPolicy.commandToolNames }
            ?.let { json -> runCatching { JSONObject(json).optString("command") }.getOrNull() }
        val wantsMainScreen = effectiveCall.name in AgentMainScreenReturnToolCatalog.names ||
            (command != null && category == AgentApprovalCategory.COMMAND &&
                AgentApprovalPolicy.isCrossDisplayMove(command) &&
                AgentApprovalPolicy.movesToMainScreen(command))
        if (!mainScreenReturnAllowed && wantsMainScreen) {
            AndroidAgentLogger.info("Agent approval blocked: run=$runId, tool=${toolCall.name}, main screen return off")
            return rejected(
                "MAIN_SCREEN_RETURN_DISABLED",
                "用户已在「虚拟屏」设置里关掉「允许请求回退主屏」，把任务搬回主屏或往主屏注入事件都不再可用。" +
                    "不要重复提交同一条，改用虚拟屏内的路径继续，或把这一处缺口如实告诉用户后结束本轮。",
            )
        }
        val securityFinding = if (securityEnabled) {
            DeviceSecurityGuard.evaluate(effectiveCall.name, effectiveCall.argumentsJson)
        } else {
            null
        }
        if (securityFinding != null) {
            when (DeviceSecurityGuard.actionFor(securityMode, securityFinding.severity)) {
                DeviceSecurityDecision.BLOCK -> {
                    AndroidAgentLogger.info(
                        "Device security blocked: run=$runId, tool=${effectiveCall.name}, " +
                            "rule=${securityFinding.ruleId}, severity=${securityFinding.severity.name}, mode=${securityMode.name}",
                    )
                    return rejected(
                        "DEVICE_SECURITY_BLOCKED",
                        DeviceSecurityGuard.blockMessage(securityMode, securityFinding),
                    )
                }
                DeviceSecurityDecision.CONFIRM -> {
                    val request = AgentApprovalRequest(
                        id = UUID.randomUUID().toString(),
                        runId = runId,
                        toolName = effectiveCall.name,
                        category = AgentApprovalCategory.DEVICE_SECURITY,
                        detail = DeviceSecurityGuard.confirmDetail(securityMode, securityFinding, effectiveCall.name),
                        createdAt = System.currentTimeMillis(),
                    )
                    AndroidAgentLogger.info(
                        "Device security confirm requested: run=$runId, id=${request.id}, " +
                            "tool=${effectiveCall.name}, rule=${securityFinding.ruleId}, mode=${securityMode.name}",
                    )
                    val waitStartedAt = System.currentTimeMillis()
                    val outcome = await(request, isCancelled)
                    runCatching { onWait(System.currentTimeMillis() - waitStartedAt) }
                    return when (outcome) {
                        AgentApprovalOutcome.ALLOW -> null
                        AgentApprovalOutcome.DENY -> rejected(
                            "USER_DENIED_SECURITY_CONFIRM",
                            "用户在设备安全保护确认里拒绝了这次「${effectiveCall.name}」操作。" +
                                "不要重复提交同一条；请向用户说明风险，或改用不会伤害手机的安全方式继续。",
                        )
                        AgentApprovalOutcome.NOT_ANSWERED -> rejected(
                            "APPROVAL_NOT_ANSWERED",
                            "这次「${effectiveCall.name}」在 ${WAIT_TIMEOUT_MS / 60_000} 分钟内没有人确认，操作未执行。" +
                                "请明确告诉用户哪一步被安全保护挡住并结束本轮，不要重复请求同一条。",
                        )
                        AgentApprovalOutcome.CANCELLED -> rejected(
                            "RUN_CANCELLED",
                            "用户在安全确认等待期间停止了本次运行，操作未执行。",
                        )
                    }
                }
                DeviceSecurityDecision.ALLOW -> Unit
            }
        }
        if (approvedByAutoReview) return null
        if (!AgentApprovalPolicy.requiresApproval(mode, category, command)) return null
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = toolCall.name,
            category = category,
            detail = mcpTool?.let { AgentApprovalPreview.ofMcp(it, effectiveCall.argumentsJson) }
                ?: pluginName?.let { AgentApprovalPreview.ofPlugin(it, effectiveCall.argumentsJson) }
                ?: AgentApprovalPreview.of(effectiveCall.name, effectiveCall.argumentsJson),
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info(
            "Agent approval requested: run=$runId, id=${request.id}, tool=${request.toolName}, " +
                "category=${request.category.name}, mode=${mode.name}",
        )
        // 只有真的问出去了才计入等待；自动放行的档位不该被算成用户介入。
        val waitStartedAt = System.currentTimeMillis()
        val outcome = await(request, isCancelled)
        runCatching { onWait(System.currentTimeMillis() - waitStartedAt) }
        return when (outcome) {
            AgentApprovalOutcome.ALLOW -> null
            AgentApprovalOutcome.DENY -> rejected(
                "USER_DENIED_TOOL",
                "用户在审批里拒绝了这次「${request.toolName}」操作。不要重复提交同一条；" +
                    "请改用其他方式继续，或者把这一处缺口如实告诉用户后结束本轮。",
            )
            AgentApprovalOutcome.NOT_ANSWERED -> rejected(
                "APPROVAL_NOT_ANSWERED",
                "这次「${request.toolName}」在 ${WAIT_TIMEOUT_MS / 60_000} 分钟内没有人答复，操作未执行。" +
                    "请明确告诉用户哪一步被挡住并结束本轮，不要重复请求同一条。",
            )
            AgentApprovalOutcome.CANCELLED -> rejected(
                "RUN_CANCELLED",
                "用户在审批等待期间停止了本次运行，操作未执行。",
            )
        }
    }

    fun requestMcpServerAdd(
        runId: String,
        serverName: String,
        serverTransport: String,
        serverTarget: String,
        browserOAuth: Boolean,
        processHost: String,
        environmentNames: List<String>,
        isCancelled: () -> Boolean,
        hasBearerToken: Boolean = false,
    ): AgentModelClient.ToolResult {
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = AgentExtensionToolCatalog.NAME,
            category = AgentApprovalCategory.EXTENSION_INSTALL,
            detail = buildString {
                append("添加并连接 MCP 服务器：").append(serverName)
                append("\n传输：").append(serverTransport)
                append(if (serverTransport == "stdio") "\n启动命令：" else "\nEndpoint：").append(serverTarget)
                if (serverTransport == "stdio") {
                    append("\n运行环境：").append(if (processHost == "linux") "Linux 附属环境" else "Android 原生")
                    if (environmentNames.isNotEmpty()) append("\n环境变量名：").append(environmentNames.sorted().joinToString(", "))
                }
                append(
                    when {
                        browserOAuth -> "\n授权：打开浏览器登录账号，使用 PKCE 与本机回调；令牌保存至 Keystore。"
                        hasBearerToken -> "\n授权：已配置 Bearer 令牌（值不展示）。"
                        else -> "\n授权：无凭据。"
                    },
                )
                append("\n连接后发现的工具可能读取数据或执行远端操作。")
            },
            createdAt = System.currentTimeMillis(),
        )
        return when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> answered(true, "USER_APPROVED", "用户已批准添加该 MCP 服务器。")
            AgentApprovalOutcome.DENY -> answered(false, "USER_DENIED", "用户拒绝添加该 MCP 服务器。")
            AgentApprovalOutcome.NOT_ANSWERED -> answered(false, "APPROVAL_NOT_ANSWERED", "聊天审批超时；MCP 服务器未添加。")
            AgentApprovalOutcome.CANCELLED -> answered(false, "RUN_CANCELLED", "运行已取消；MCP 服务器未添加。")
        }
    }

    fun requestSkillInstall(
        runId: String,
        skillId: String,
        skillName: String,
        description: String,
        contentSha256: String,
        isCancelled: () -> Boolean,
    ): AgentModelClient.ToolResult {
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = AgentExtensionToolCatalog.NAME,
            category = AgentApprovalCategory.EXTENSION_INSTALL,
            detail = buildString {
                append("安装并启用 Skill：").append(skillName).append("（").append(skillId).append("）")
                if (description.isNotBlank()) append("\n说明：").append(description.take(160))
                append("\nSKILL.md SHA-256：").append(contentSha256)
                append("\nSkill 正文会作为 Agent 指令使用；允许后才写入本地 Skill 库并启用。")
            },
            createdAt = System.currentTimeMillis(),
        )
        return when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> answered(true, "USER_APPROVED", "用户已批准该 Skill。")
            AgentApprovalOutcome.DENY -> answered(false, "USER_DENIED", "用户拒绝安装该 Skill。")
            AgentApprovalOutcome.NOT_ANSWERED -> answered(false, "APPROVAL_NOT_ANSWERED", "聊天审批超时；Skill 未安装。")
            AgentApprovalOutcome.CANCELLED -> answered(false, "RUN_CANCELLED", "运行已取消；Skill 未安装。")
        }
    }

    /** 对确切校验通过的 ETAP 包及其声明能力列表发起聊天确认。 */
    fun requestExtensionInstall(
        runId: String,
        packageId: String,
        packageName: String,
        version: String,
        capabilities: Set<String>,
        fileCount: Int,
        packageSha256: String,
        contributionSummary: String,
        isCancelled: () -> Boolean,
    ): AgentModelClient.ToolResult {
        val detail = buildString {
            append("安装并启用插件：").append(packageName).append("（").append(packageId).append("，v").append(version).append("）")
            append("\n插件将声明以下能力：").append(capabilities.sorted().joinToString("、"))
            append("\n包内文件数：").append(fileCount)
            append("\nSHA-256：").append(packageSha256)
            append("\n扩展内容：").append(contributionSummary)
            append("\n允许后将安装该包、授予所列能力并启用插件；拒绝则不安装、不授权。")
        }
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = AgentExtensionToolCatalog.NAME,
            category = AgentApprovalCategory.EXTENSION_INSTALL,
            detail = detail,
            createdAt = System.currentTimeMillis(),
        )
        return when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> answered(true, "USER_APPROVED", "用户已批准该包及所列能力。")
            AgentApprovalOutcome.DENY -> answered(false, "USER_DENIED", "用户拒绝安装该扩展；不要安装或授权。")
            AgentApprovalOutcome.NOT_ANSWERED -> answered(false, "APPROVAL_NOT_ANSWERED", "聊天审批超时；扩展未安装或授权。")
            AgentApprovalOutcome.CANCELLED -> answered(false, "RUN_CANCELLED", "运行已取消；扩展未安装或授权。")
        }
    }

    /**
     * 新版自动审批 fail-closed 的兜底：审查模型超时、失败或返回无效判定时，就问用户一次整轮调用是否放行；
     * 用户不允许就整轮不执行。不会自动放行。
     */
    fun requestAutoReviewFallback(
        runId: String,
        callCount: Int,
        failureReason: String,
        isCancelled: () -> Boolean,
    ): AgentAutoReviewFallbackOutcome {
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = "auto_review",
            category = AgentApprovalCategory.MODEL_RISK,
            detail = "自动审批审查模型暂时不可用：${failureReason.boundedAt(120)}\n" +
                "是否允许本轮 $callCount 个工具调用跳过自动审查并继续执行？",
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info(
            "Agent auto review fallback requested: run=$runId, id=${request.id}, calls=$callCount",
        )
        return when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> AgentAutoReviewFallbackOutcome.ALLOW
            AgentApprovalOutcome.DENY -> AgentAutoReviewFallbackOutcome.DENY
            AgentApprovalOutcome.NOT_ANSWERED -> AgentAutoReviewFallbackOutcome.NOT_ANSWERED
            AgentApprovalOutcome.CANCELLED -> AgentAutoReviewFallbackOutcome.CANCELLED
        }
    }

    /**
     * 规则没覆盖到的那一类：代理自己判断这一步有代价，先问再动（他 2026-10-26 23:40 要求的"规则判定与
     * 模型判定并存"）。完全访问一档不打断用户——那一档说的是"都不用问"，所以直接回"本来就允许"。
     */
    fun requestFromModel(
        mode: AgentApprovalMode,
        runId: String,
        argumentsJson: String,
        isCancelled: () -> Boolean,
    ): AgentModelClient.ToolResult {
        val args = runCatching { JSONObject(argumentsJson) }.getOrNull() ?: JSONObject()
        val action = args.optString("action").trim().boundedAt(MAX_MODEL_ACTION_CHARS)
        val reason = args.optString("reason").trim().boundedAt(MAX_MODEL_ACTION_CHARS)
        if (mode == AgentApprovalMode.FULL_ACCESS) {
            return answered(
                allowed = true,
                code = "FULL_ACCESS",
                message = "用户设的是完全访问，不需要征求同意，直接执行。",
            )
        }
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = AgentApprovalRequestToolCatalog.NAME,
            category = AgentApprovalCategory.MODEL_RISK,
            detail = action + if (reason.isBlank()) "" else "\n理由：$reason",
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info(
            "Agent approval requested by model: run=$runId, id=${request.id}, mode=${mode.name}",
        )
        return when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> answered(
                allowed = true,
                code = "USER_APPROVED",
                message = "用户已允许，按本次请求继续执行。",
            )
            AgentApprovalOutcome.DENY -> answered(
                allowed = false,
                code = "USER_DENIED",
                message = "用户拒绝了这一步。不要重复请求同一条；改用其他方式继续，" +
                    "或者把这一处缺口如实告诉用户后结束本轮。",
            )
            AgentApprovalOutcome.NOT_ANSWERED -> answered(
                allowed = false,
                code = "APPROVAL_NOT_ANSWERED",
                message = "这次请求在 ${WAIT_TIMEOUT_MS / 60_000} 分钟内没有人答复，按未允许处理。" +
                    "请明确告诉用户哪一步被挡住并结束本轮，不要重复请求同一条。",
            )
            AgentApprovalOutcome.CANCELLED -> answered(
                allowed = false,
                code = "RUN_CANCELLED",
                message = "用户在审批等待期间停止了本次运行，操作未执行。",
            )
        }
    }

    /**
     * 交接中的那一次停靠：应用已经在用户主屏上，等他亲手点「继续」或「结束」。
     *
     * 等的方式跟 [gate] 一模一样——停在两次工具调用之间，模型这一轮的回答已经读完、socket 上没有
     * 在途请求，所以停多久都不撞上游时限，也不会把思考掐断。不一样的只有问句：这里问的不是
     * "能不能做"，而是"这一步他做完了没有、接下来归谁"。
     *
     * 与 [gate] 第二处不一样：这张卡按 [episode] 共享。多会话之后同一块主屏上可能同时停着好几趟
     * 运行（上限 8），一人一张会让他看到几张一模一样的卡、点一次只解一架；同一趟交接只发一张，
     * 答复一次所有停在上面的运行一起放行。已经答过的代号连结果留一小段，晚到的趟数重放同一个答复，
     * 不再另开一张。
     */
    fun awaitHandoverResume(
        runId: String,
        episode: Long,
        detail: String,
        isCancelled: () -> Boolean,
    ): AgentApprovalOutcome {
        // 这一趟已经有人答过了：晚到的运行把同一个答复重放给自己，一张新卡都不开。
        // 不这么做会漏：第一个等待者离开时把卡摘掉（waiters 归零），可它紧接着才去 resumeHandover
        // 把 handoverOpen 关掉——就在这两条语句之间，晚到的那一趟读到的还是"交接开着"，于是按同一个
        // 代号重开一张谁都不会再答的卡，白停到等待上限；他刚点过「继续」，看见的却是卡又冒回来。
        lock.withLock { handoverEpisodes[episode]?.outcome }?.let { settled ->
            AndroidAgentLogger.info(
                "Agent handover replayed: run=$runId episode=$episode outcome=$settled",
            )
            return settled
        }
        val state = lock.withLock {
            handoverEpisodes[episode]?.also { existing ->
                existing.waiters++
                AndroidAgentLogger.info(
                    "Agent handover joined: run=$runId episode=$episode " +
                        "id=${existing.request.id} waiters=${existing.waiters}",
                )
            } ?: HandoverEpisode(
                episode,
                AgentApprovalRequest(
                    id = UUID.randomUUID().toString(),
                    runId = runId,
                    toolName = AgentMainScreenReturnToolCatalog.NAME,
                    category = AgentApprovalCategory.HANDOVER_RESUME,
                    detail = detail,
                    createdAt = System.currentTimeMillis(),
                ),
            ).also {
                handoverEpisodes[episode] = it
                it.waiters = 1
                _pending.update { list -> list + it.request }
                AndroidAgentLogger.info("Agent handover card opened: run=$runId episode=$episode id=${it.request.id}")
                pruneHandoverEpisodes()
            }
        }
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        try {
            while (true) {
                lock.withLock {
                    state.outcome?.let { return it }
                    if (isCancelled()) return AgentApprovalOutcome.CANCELLED
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return AgentApprovalOutcome.NOT_ANSWERED
                    runCatching {
                        answered.await(remaining.coerceAtMost(POLL_MS), TimeUnit.MILLISECONDS)
                    }
                }
            }
        } finally {
            lock.withLock {
                state.waiters--
                if (state.waiters <= 0) {
                    _pending.update { list -> list.filterNot { it.id == state.request.id } }
                    // 答过的代号连结果一起留着（只留最近几个，见 [pruneHandoverEpisodes]）：
                    // 晚到的运行靠它重放答复，而不是另开一张没人能答的卡。
                    // 没答过的（全员取消或超时）整条删掉——交接此刻还开着，下一次就该重新问。
                    if (state.outcome == null) handoverEpisodes.remove(episode)
                }
            }
        }
    }

    /** 已答复且没人等的交接代号只保留最近 [HANDOVER_HISTORY] 个，按最小的先丢。调用方已持 [lock]。 */
    private fun pruneHandoverEpisodes() {
        val settled = handoverEpisodes.filterValues { it.outcome != null && it.waiters <= 0 }.keys
        if (settled.size <= HANDOVER_HISTORY) return
        settled.sorted().take(settled.size - HANDOVER_HISTORY).forEach { handoverEpisodes.remove(it) }
    }

    /**
     * 请用户本人完成一步私密操作：先问去不去，去了以后代理对所有工具停读，直到用户点「我已完成协助」。
     *
     * 与 [gate] 的区别在问题本身：这里问的不是"准不准代理做"，而是"这一步只能你做"。所以它不受
     * 审批档位影响，完全访问档也照问；用户拒绝时任务不会退化成"代理换个方式代填"。
     */
    fun requestUserAssistance(
        runId: String,
        sessionKey: String,
        detail: String,
        isCancelled: () -> Boolean,
    ): AgentModelClient.ToolResult {
        if (BrowserAssistanceCoordinator.isActive) {
            return assistanceResult(
                ok = false,
                code = "USER_ASSISTANCE_BUSY",
                message = "已有另一轮运行正在等待用户本人处理，本次未发起。请等待那一轮结束，或如实告诉用户当前任务被挡住。",
            )
        }
        val request = AgentApprovalRequest(
            id = UUID.randomUUID().toString(),
            runId = runId,
            toolName = AgentUserAssistanceToolCatalog.NAME,
            category = AgentApprovalCategory.USER_ASSISTANCE,
            detail = detail.boundedAt(MAX_ASSISTANCE_DETAIL_CHARS),
            createdAt = System.currentTimeMillis(),
            assistanceSessionKey = sessionKey,
        )
        AndroidAgentLogger.info(
            "Agent user assistance requested: run=$runId, id=${request.id}, session=$sessionKey",
        )
        when (await(request, isCancelled)) {
            AgentApprovalOutcome.ALLOW -> Unit
            AgentApprovalOutcome.DENY -> return assistanceResult(
                ok = false,
                code = "USER_DECLINED_ASSISTANCE",
                message = "用户拒绝本人处理这一步。不要改用脚本、请求或其他方式代填或读取凭据；" +
                    "请说明受阻的步骤并结束本轮，或改用不需要凭据的路径继续。",
            )
            AgentApprovalOutcome.NOT_ANSWERED -> return assistanceResult(
                ok = false,
                code = "ASSISTANCE_NOT_ANSWERED",
                message = "用户没有在限定时间内答复，这一步未执行。请说明受阻原因并结束本轮。",
            )
            AgentApprovalOutcome.CANCELLED -> return assistanceResult(
                ok = false,
                code = "RUN_CANCELLED",
                message = "用户在等待期间停止了本次运行。",
            )
        }

        val assistance = BrowserAssistance(
            id = request.id,
            runId = runId,
            sessionKey = sessionKey,
            detail = request.detail,
        )
        if (!BrowserAssistanceCoordinator.begin(assistance)) {
            return assistanceResult(
                ok = false,
                code = "USER_ASSISTANCE_BUSY",
                message = "已有另一轮运行正在等待用户本人处理，本次未发起。",
            )
        }
        AndroidAgentLogger.info(
            "Agent user assistance started: run=$runId, id=${assistance.id}, session=$sessionKey",
        )
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        try {
            while (true) {
                if (isCancelled()) return assistanceResult(
                    ok = false,
                    code = "RUN_CANCELLED",
                    message = "用户在协助期间停止了本次运行。",
                )
                when (BrowserAssistanceCoordinator.outcome(assistance.id)) {
                    true -> return assistanceResult(
                        ok = true,
                        code = "USER_ASSISTANCE_COMPLETED",
                        message = "用户已完成本人操作。页面可能已经变化：" +
                            "先重新 get_page_info 或读取页面状态，再继续；不要尝试读取或复述用户输入的密码、验证码或凭据。",
                    )
                    false -> return assistanceResult(
                        ok = false,
                        code = "USER_ASSISTANCE_ENDED",
                        message = "用户中止了协助，这一步未完成。不要改用其他方式代填或读取凭据；" +
                            "请说明受阻的步骤并结束本轮，或改用不需要凭据的路径继续。",
                    )
                    null -> Unit
                }
                if (System.currentTimeMillis() >= deadline) {
                    return assistanceResult(
                        ok = false,
                        code = "ASSISTANCE_NOT_ANSWERED",
                        message = "协助在 ${WAIT_TIMEOUT_MS / 60_000} 分钟内没有结束，页面仍由用户处理。请结束本轮并说明状态。",
                    )
                }
                Thread.sleep(POLL_MS)
            }
        } finally {
            BrowserAssistanceCoordinator.cancel(assistance.id)
            BrowserAssistanceCoordinator.forget(assistance.id)
        }
    }

    private fun assistanceResult(ok: Boolean, code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", ok)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    /** 工作线程在这里等；UI 用 [answer] 递交结果。 */
    private fun await(
        request: AgentApprovalRequest,
        isCancelled: () -> Boolean,
    ): AgentApprovalOutcome {
        _pending.update { it + request }
        val deadline = System.currentTimeMillis() + WAIT_TIMEOUT_MS
        try {
            while (true) {
                lock.withLock {
                    decisions.remove(request.id)?.let { return it }
                    if (isCancelled()) return AgentApprovalOutcome.CANCELLED
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0L) return AgentApprovalOutcome.NOT_ANSWERED
                    runCatching {
                        answered.await(remaining.coerceAtMost(POLL_MS), TimeUnit.MILLISECONDS)
                    }
                }
            }
        } finally {
            lock.withLock { decisions.remove(request.id) }
            _pending.update { list -> list.filterNot { it.id == request.id } }
        }
    }

    /**
     * 侧车插件（DSH `ctx.approval`）经宿主桥接发起的审批：复用聊天里的同一张审批卡，
     * 等待结果按四态闭集返回。超时/取消由侧车 AbortSignal 或宿主回答驱动。
     */
    fun requestExternal(
        runId: String,
        toolName: String,
        detail: String,
        requestId: String? = null,
        isCancelled: () -> Boolean = { false },
    ): AgentApprovalOutcome {
        val normalizedId = requestId?.trim()?.takeIf { it.matches(EXTERNAL_ID_PATTERN) }
        val uniqueId = normalizedId?.takeIf { candidate -> lock.withLock { _pending.value.none { it.id == candidate } } }
            ?: UUID.randomUUID().toString()
        val request = AgentApprovalRequest(
            id = uniqueId,
            runId = runId.take(120),
            toolName = toolName.trim().take(120).ifEmpty { "plugin-action" },
            category = AgentApprovalCategory.EXTERNAL_ACTION,
            detail = detail.trim().take(MAX_EXTERNAL_DETAIL_CHARS).ifEmpty { "插件请求执行需要确认的操作。" },
            createdAt = System.currentTimeMillis(),
        )
        AndroidAgentLogger.info("External approval requested: id=${request.id}, tool=${request.toolName}, run=${request.runId}")
        return await(request, isCancelled)
    }

    /** 侧车客户端超时/断开时撤回自己的审批，避免 UI 上残留无人领取的卡。 */
    fun cancelExternal(id: String): Boolean = lock.withLock {
        if (_pending.value.none { it.id == id } || id in decisions) return false
        decisions[id] = AgentApprovalOutcome.CANCELLED
        answered.signalAll()
        true
    }

    /** 用户点了"允许/拒绝"。同一 id 只认第一次答复。 */
    fun answer(id: String, allow: Boolean) {
        AndroidAgentLogger.info("Agent approval answered: id=$id, allow=$allow")
        lock.withLock {
            if (_pending.value.none { it.id == id } || id in decisions) return
            val outcome = if (allow) AgentApprovalOutcome.ALLOW else AgentApprovalOutcome.DENY
            handoverEpisodes.values.firstOrNull { it.request.id == id }?.let { episode ->
                // 一张卡只认第一次答复，跟普通审批那条 `id in decisions` 同一个口径：交接的答复是给
                // 所有停在上面运行广播的，第一次已经有人取走了。快速连点两下（或通知栏那颗按钮迟到）
                // 若在这里改写，先醒的那条已经按「继续」把应用收回虚拟屏，后醒的那条却收到
                // "用户按了「结束」"——同一次用户动作给出两个相反的答案。
                if (episode.outcome != null) return
                episode.outcome = outcome
                answered.signalAll()
                AndroidAgentLogger.info(
                    "Agent handover answered: episode=${episode.episode} allow=$allow waiters=${episode.waiters}",
                )
                return
            }
            decisions[id] = outcome
            answered.signalAll()
        }
    }

    /** 运行结束了但线程没停在等待里（例如先被取消）：清掉残留，避免 UI 上还挂着一张没人答复的卡。 */
    fun clearRun(runId: String) {
        lock.withLock {
            // 交接卡不属于"这一条运行"：它是整趟交接共用的，按 runId 摘掉会让别的停在同一趟交接里的
            // 运行等到超时都等不到答复。它自己的收尾由停在上面的线程一起清（见 awaitHandoverResume）。
            val handoverIds = handoverEpisodes.values.mapTo(mutableSetOf()) { it.request.id }
            _pending.update { list -> list.filterNot { it.runId == runId && it.id !in handoverIds } }
        }
    }

    private fun rejected(code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject().put("ok", false).put("code", code).put("message", message).toString(),
        )

    /** 模型主动请求批准的那一条：`ok` 说的是"问到了答复"，`allowed` 才是答复本身。 */
    private fun answered(allowed: Boolean, code: String, message: String): AgentModelClient.ToolResult =
        AgentModelClient.ToolResult(
            content = JSONObject()
                .put("ok", true)
                .put("allowed", allowed)
                .put("code", code)
                .put("message", message)
                .toString(),
        )

    private const val MAX_MODEL_ACTION_CHARS = 200
    private const val MAX_ASSISTANCE_DETAIL_CHARS = 400
    private const val MAX_EXTERNAL_DETAIL_CHARS = 4000
    private val EXTERNAL_ID_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{3,79}$")
}