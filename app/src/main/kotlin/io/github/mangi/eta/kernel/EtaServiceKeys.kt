package io.github.mangi.eta.kernel

/**
 * 主内核与 L1 必需层向插件暴露的稳定服务键。
 *
 * 这些键是 ETAP v2 描述符的静态词汇表；后续主内核服务化会把真实实现注册到
 * [EtaCoreKernel.services]，插件通过能力协议访问，而不是持有宿主对象。
 */
object EtaHostServices {
    const val HOST_INFO = "host.info"
    const val LLM = "llm"
    const val TOOLS = "tools"
    const val SKILLS = "skills"
    const val STORAGE = "storage"
    const val SETTINGS = "settings"
    const val SCHEDULER = "scheduler"
    const val EVENTS = "events"
    const val MCP = "mcp"
    const val SECRETS = "secrets"
    const val UI_SLOTS = "ui.slots"
    const val WEB_SERVER = "web.server"
    const val LOCATION = "location"
    const val AUDIO = "audio"
    const val CAMERA = "camera"
    const val OVERLAY = "overlay"
    const val SIDECAR = "sidecar"
    /** 插件间受控 JSON 服务总线，由宿主注册，不再是散落的字面量键。 */
    const val PLUGIN_SERVICES = "plugin.services"

    val all: Set<String> = setOf(
        HOST_INFO, LLM, TOOLS, SKILLS, STORAGE, SETTINGS, SCHEDULER, EVENTS, MCP, SECRETS,
        UI_SLOTS, WEB_SERVER, LOCATION, AUDIO, CAMERA, OVERLAY, SIDECAR, PLUGIN_SERVICES,
    )

    /** 手机端必须由常驻权威角色吸收的约束；可替换实现，但不可缺失。 */
    val requiredRoles: Set<String> = setOf(
        LLM, TOOLS, SCHEDULER, EVENTS, SECRETS, UI_SLOTS, LOCATION, AUDIO, CAMERA,
    )
}