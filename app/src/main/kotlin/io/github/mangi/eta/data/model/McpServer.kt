package io.github.mangi.eta.data.model

import kotlinx.serialization.Serializable

internal object McpProtocolMode {
    const val AUTO = "auto"
    const val LATEST = "2026-07-28"
    const val LEGACY = "2025-11-25"
}

internal object McpAuthorizationType {
    const val NONE = "none"
    const val BEARER = "bearer"
    const val OAUTH = "oauth"
}

/** 单个 MCP 服务器的 OAuth 2.1 加密凭据快照；仅保存于 Android Keystore 密文存储中。 */
@Serializable
internal data class McpOAuthCredential(
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long? = null,
    val scope: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val tokenEndpointAuthMethod: String = "none",
    val issuer: String = "",
    val authorizationEndpoint: String = "",
    val tokenEndpoint: String = "",
    val revocationEndpoint: String? = null,
    val resource: String = "",
    val customClientId: String = "",
    val customClientSecret: String = "",
    val customScope: String = "",
    val needsReauthorization: Boolean = false,
) {
    val isAuthorized: Boolean
        get() = !needsReauthorization && accessToken.isNotBlank()

    fun isExpiredOrExpiring(nowMillis: Long, marginMillis: Long = 60_000L): Boolean {
        val expiry = expiresAt ?: return false
        return expiry <= nowMillis + marginMillis
    }

    fun withoutTokens(needsReauth: Boolean = true): McpOAuthCredential = copy(
        accessToken = "",
        refreshToken = "",
        expiresAt = null,
        needsReauthorization = needsReauth,
    )

    override fun toString(): String =
        "McpOAuthCredential(authorized=$isAuthorized, hasRefresh=${refreshToken.isNotBlank()}, " +
            "needsReauthorization=$needsReauthorization)"
    /** 自定义请求头（如腾讯文档的原始 Authorization、飞书的 X-Lark-MCP-*）。 */
    const val CUSTOM_HEADERS = "headers"
    /** 浏览器授权换到的可刷新令牌；与静态 Bearer 分开，过期时要先刷新再连。 */
    const val OAUTH2 = "oauth2"
    /** 密钥拼在 URL 查询参数里（如 `?key=`）；库里只存参数名，值进 Keystore。 */
    const val URL_KEY = "url_key"
}

internal object McpTransportKind {
    const val HTTP = "http"
    const val SSE = "sse"
    const val STDIO = "stdio"
    /** 由 App 进程内实现的内置服务器（目前是 Outlook / Microsoft Graph）；url 仅作标识与显示。 */
    const val BUILTIN = "builtin"
}

/**
 * stdio 子进程在哪一类运行环境里启动。
 *
 * 安卓原生是默认档，也是主档：子进程直接由 App 自己的 UID 起，不依赖任何附加环境。
 * `linux` 是后加的附加环境（免 Root Linux），只在用户显式选中时才用。
 * 运行环境 ID 由插件内核的 execution-environment registry 解析；这里仅保留兼容旧设置的默认值。
 */
internal object McpProcessHost {
    const val NATIVE = "native"
    const val LINUX = "linux"
}

internal enum class McpDiscoveryTruncation(val wireValue: String) {
    TOOL_LIMIT("tool_limit"),
    PAGE_LIMIT("page_limit"),
    SIZE_LIMIT("size_limit"),
    CURSOR_LOOP("cursor_loop"),
    ;

    companion object {
        fun fromWireValue(value: String?): McpDiscoveryTruncation? =
            entries.firstOrNull { it.wireValue == value }
    }
}

@Serializable
internal data class McpToolDefinition(
    val name: String,
    val title: String = "",
    val description: String = "",
    val inputSchemaJson: String,
    val readOnlyHint: Boolean? = null,
    val destructiveHint: Boolean? = null,
    val idempotentHint: Boolean? = null,
    val openWorldHint: Boolean? = null,
)

@Serializable
internal data class McpServerSetting(
    val id: String,
    val name: String,
    val url: String,
    /** `http` 走远程 Streamable HTTP；`stdio` 通过插件内核选定的运行环境启动子进程。 */
    val transport: String = McpTransportKind.HTTP,
    /** `stdio` 传输要执行的命令行，按空白与引号切成 argv 后直接交给内核执行。 */
    val command: String = "",
    /** stdio 子进程的运行环境；`http` 传输不用这一项。 */
    val processHost: String = McpProcessHost.NATIVE,
    val enabled: Boolean = true,
    val protocolMode: String = McpProtocolMode.AUTO,
    val authorizationType: String = McpAuthorizationType.NONE,
    /** 自定义请求头的名字；头值只保存在 Keystore 密文里，不进数据库。 */
    val customHeaderNames: List<String> = emptyList(),
    /** URL_KEY 档拼在查询参数里的名字；值同样只进 Keystore，数据库里的地址保持干净。 */
    val urlKeyParam: String = "",
    val tools: List<McpToolDefinition> = emptyList(),
    val enabledToolNames: Set<String> = emptySet(),
    val createdAt: Long = System.currentTimeMillis(),
    val sortOrder: Int = 0,
    val lastRefreshedAt: Long? = null,
    val lastProtocolVersion: String? = null,
    val toolsExpireAt: Long? = null,
    /** 最近一次成功同步时服务器在 initialize 里给出的用法说明；运行时注入模型，没有给就是 null。 */
    val serverInstructions: String? = null,
    /** 最近一次连服务器同步目录失败的原因；成功同步一次就清空。设置页据此说明"为什么工具没更新"。 */
    val lastSyncError: String? = null,
    val lastSyncErrorAt: Long? = null,
    val toolsTruncationReason: McpDiscoveryTruncation? = null,
) {
    val isStdio: Boolean
        get() = transport == McpTransportKind.STDIO

    val activeTools: List<McpToolDefinition>
        get() = if (!enabled) {
            emptyList()
        } else {
            tools.filter { it.name in enabledToolNames }
        }
}
