package io.github.mangi.eta.ui.model

import io.github.mangi.eta.agent.tool.AgentToolCapabilities
import io.github.mangi.eta.agent.tool.AgentToolRequirements
import io.github.mangi.eta.agent.tool.LocalToolRequirement
import io.github.mangi.eta.agent.tool.RootRequirement
import io.github.mangi.eta.agent.tool.ToolAccessMap

/** 浏览器的几个说明卡展示同一工具的不同操作，要求仍来自实际执行工具。 */
internal fun toolCardRequirement(id: String): LocalToolRequirement {
    val toolName = actualToolName(id)
    return requireNotNull(AgentToolRequirements.find(toolName)) { "Unknown tool card: $id" }
}

internal fun visibleOnCurrentDevice(
    id: String,
    rootGranted: Boolean,
    colorOs: Boolean,
/**
 * 说明卡的可见性和模型目录用同一张归属表：用户看到的"这台机器能做到什么"，
 * 必须和模型能调到的工具是同一份事实，否则他会以为某个开关一开就有了。
 */
internal fun visibleOnCurrentDevice(
    id: String,
    privilegedReady: Boolean,
    colorOs: Boolean,
    appReadable: Boolean = false,
    capabilities: AgentToolCapabilities? = null,
): Boolean {
    if (actualToolName(id) == "app_functions" && capabilities != null) {
        return capabilities.appFunctionsAvailable
    }
    val requirement = toolCardRequirement(id)
    return ToolAccessMap.visible(actualToolName(id), privilegedReady, appReadable) && (colorOs || !requirement.colorOs)
}

internal fun actualToolName(id: String): String = when (id) {
    "browser_read", "browser_interact", "browser_screenshot" -> "browser_use"
    else -> id
}

internal fun projectToolGroups(
    groups: List<ToolGroupUi>,
    showAll: Boolean,
    rootGranted: Boolean,
    colorOs: Boolean,
    capabilities: AgentToolCapabilities? = null,
): List<ToolGroupUi> =
    groups.map { group ->
        group.copy(tools = group.tools.filter { showAll || visibleOnCurrentDevice(it.id, rootGranted, colorOs, capabilities) })
    privilegedReady: Boolean,
    colorOs: Boolean,
    appReadableTools: Set<String> = emptySet(),
    capabilities: AgentToolCapabilities? = null,
): List<ToolGroupUi> =
    groups.map { group ->
        group.copy(
            tools = group.tools.filter {
                showAll || visibleOnCurrentDevice(
                    it.id,
                    privilegedReady,
                    colorOs,
                    ToolAccessMap.canonicalName(actualToolName(it.id)) in appReadableTools,
                    capabilities,
                )
            },
        )
    }.filter { it.tools.isNotEmpty() }

/** 普通权限的缺失优先给出可执行的授权入口，查看增强说明本身不会请求 Root。 */
internal fun toolCardAction(id: String, capabilities: AgentToolCapabilities): AgentToolsAction? {
    val requirement = toolCardRequirement(id)
    return when (capabilities.unavailableCode(actualToolName(id))) {
        "ROOT_REQUIRED", "DEVICE_UNSUPPORTED" -> AgentToolsAction.OpenEnhancements
        "NO_APP_FUNCTION_PROVIDERS" -> null
    val unavailableCode = capabilities.unavailableCode(actualToolName(id))
    if (actualToolName(id) == "app_functions" && unavailableCode == "NO_APP_FUNCTION_PROVIDERS") return null
    return when (unavailableCode) {
        "ROOT_REQUIRED", "SHELL_IDENTITY_REQUIRED", "ADB_IDENTITY_REQUIRED",
        "DEVICE_UNSUPPORTED", "UNSUPPORTED_ON_DEVICE",
        "VENDOR_API_ABSENT", "CLOCK_NO_EXTERNAL_ACTION", "NOTES_NO_DELETE_API" ->
            AgentToolsAction.OpenEnhancements
        null -> when {
            id == "web_search" || id == "fetch_url" -> AgentToolsAction.OpenWebToolsSettings
            id == "generate_image" -> AgentToolsAction.OpenImageGenSettings
            id == "generate_video" -> AgentToolsAction.OpenVideoGenSettings
            id == "generate_audio" -> AgentToolsAction.OpenAudioGenSettings
            id.startsWith("browser_") -> AgentToolsAction.OpenBrowser
            !capabilities.privilegedAvailable && requirement.rootRequirement == RootRequirement.PARTIAL ->
                AgentToolsAction.OpenEnhancements
            else -> null
        }
        else -> AgentToolsAction.OpenPermissions
    }
}
