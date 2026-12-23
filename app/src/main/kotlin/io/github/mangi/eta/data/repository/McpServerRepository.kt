package io.github.mangi.eta.data.repository

import android.content.Context
import androidx.room.withTransaction
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.auth.MicrosoftGraphAuth
import io.github.mangi.eta.agent.mcp.McpOAuth
import io.github.mangi.eta.agent.mcp.McpOAuthCredential
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.core.AppStrings
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.toDomain
import io.github.mangi.eta.data.db.toEntity
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpServerSetting
import java.util.UUID
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal object McpServerRepository {
    @Volatile
    private lateinit var applicationContext: Context

    fun init(context: Context) {
        applicationContext = context.applicationContext
    }

    fun serversFlow(): Flow<List<McpServerSetting>> = dao().serversFlowRows().map { rows ->
        val db = EtaDatabase.get(context())
        db.withTransaction {
            val serverDao = db.mcpServerDao()
            rows.map { serverDao.restoreServer(it).toDomain() }
        }
    }

    suspend fun servers(): List<McpServerSetting> = dao().servers().map { it.toDomain() }

    suspend fun enabledServers(): List<McpServerSetting> = servers().filter(McpServerSetting::enabled)

    suspend fun serverById(id: String): McpServerSetting? = dao().serverById(id)?.toDomain()

    suspend fun add(
        server: McpServerSetting,
        bearerToken: String,
        environment: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        oauth: McpOAuthCredential? = null,
        urlKey: String = "",
    ): McpServerSetting {
        require(
            server.authorizationType != McpAuthorizationType.CUSTOM_HEADERS || headers.isNotEmpty()
        ) { "自定义请求头不能为空" }
        require(server.authorizationType != McpAuthorizationType.OAUTH2 || oauth != null) {
            "浏览器授权连接缺少登录凭据"
        }
        require(
            server.authorizationType != McpAuthorizationType.URL_KEY ||
                (server.urlKeyParam.isNotBlank() && urlKey.isNotBlank())
        ) { "URL 参数的名称与密钥都要填" }
        val existing = servers()
        val duplicate = existing.firstOrNull { other ->
            other.name.trim().equals(server.name.trim(), ignoreCase = true) &&
                when {
                    other.isStdio && server.isStdio -> other.command.trim() == server.command.trim()
                    !other.isStdio && !server.isStdio -> endpointKey(other.url) == endpointKey(server.url)
                    else -> false
                }
        }
        require(duplicate == null) {
            "「${server.name.trim()}」已经添加过了；要改配置请直接编辑列表里的条目，换账号请先改个名字"
        }
        val added = server.copy(
            id = server.id.ifBlank { UUID.randomUUID().toString() },
            sortOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1,
        ).withSanitizedUrlKey()
        val secretStore = secrets()
        writeSecret(secretStore, added, bearerToken, oauth)
        writeHeaders(secretStore, added, headers)
        writeUrlKey(secretStore, added, urlKey)
        writeEnvironment(secretStore, added, environment)
        try {
            dao().insert(added.toEntity())
        } catch (failure: Throwable) {
            runCatching {
                secretStore.clear(added.id)
                secretStore.clearEnvironment(added.id)
            }
            throw failure
        }
        return added
    }

    /**
     * `bearerToken`/`environment`/`headers` 传 null 表示这一项保持原值，传具体值表示改写；
     * 改写凭据或连接方式（传输、命令、运行环境、地址、协议档、鉴权档、请求头名字）都会作废已缓存的工具目录，
     * 因为服务器要按新配置重新连一次。
     */
    suspend fun update(
        server: McpServerSetting,
        bearerToken: String? = null,
        environment: Map<String, String>? = null,
        headers: Map<String, String>? = null,
        oauth: McpOAuthCredential? = null,
        urlKey: String? = null,
    ) {
        val previous = requireNotNull(serverById(server.id)) {
            AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
        }
        require(
            server.authorizationType != McpAuthorizationType.CUSTOM_HEADERS ||
                headers != null || previous.authorizationType == McpAuthorizationType.CUSTOM_HEADERS
        ) { "自定义请求头不能为空" }
        require(urlKey == null || server.authorizationType == McpAuthorizationType.URL_KEY) {
            "只有 URL 参数档可以保存 URL 密钥"
        }
        require(
            urlKey == null ||
                (server.urlKeyParam.isNotBlank() &&
                    (urlKey.isNotBlank() || previous.authorizationType == McpAuthorizationType.URL_KEY))
        ) { "URL 参数的名称与密钥都要填" }
        require(
            server.authorizationType != McpAuthorizationType.URL_KEY ||
                previous.authorizationType == McpAuthorizationType.URL_KEY ||
                urlKey != null
        ) { "切换到 URL 参数档时必须提供密钥" }
        // 凭据只有真要改时才去读安全存储；改连接方式会作废缓存目录，但不动凭据本身。
        val changesSecret = bearerToken != null ||
            server.authorizationType != McpAuthorizationType.BEARER
        // 请求头可以是 Bearer/URL 密钥之外叠加的附加项，任何 HTTP 服务器都可能带着；
        // 只有传了新值或传输方式切换时才动它，免得切工具这类无关更新把附加头清掉。
        val writesHeaders = headers != null || server.isStdio != previous.isStdio
        val changesOAuth = oauth != null || server.authorizationType != McpAuthorizationType.OAUTH2
        val changesUrlKey = urlKey != null ||
            server.urlKeyParam != previous.urlKeyParam ||
            previous.authorizationType == McpAuthorizationType.URL_KEY &&
            server.authorizationType != McpAuthorizationType.URL_KEY
        val secretStore =
            if (changesSecret || writesHeaders || changesOAuth || changesUrlKey) secrets() else null
        val previousToken = if (changesSecret) secretStore?.bearerToken(server.id) else null
        val previousHeaders = if (writesHeaders) secretStore?.headers(server.id).orEmpty() else emptyMap()
        val previousOAuth = if (changesOAuth) secretStore?.oauth(server.id) else null
        val previousUrlKey = if (changesUrlKey) secretStore?.urlKey(server.id) else null
        val nextUrlKey = if (urlKey != null) urlKey else previousUrlKey.orEmpty()
        val changesEnvironment = environment != null || !server.isStdio
        val previousEnvironment = if (changesEnvironment) secrets().environment(server.id) else emptyMap()
        val changedConnection = server.transport != previous.transport ||
            server.command != previous.command ||
            server.processHost != previous.processHost ||
            server.url != previous.url ||
            server.protocolMode != previous.protocolMode ||
            server.authorizationType != previous.authorizationType ||
            server.customHeaderNames != previous.customHeaderNames ||
            server.urlKeyParam != previous.urlKeyParam
        val updated = if (
            bearerToken != null || environment != null || headers != null || urlKey != null ||
            oauth != null || changedConnection
        ) {
            server.copy(lastProtocolVersion = null, toolsExpireAt = null)
        } else {
            server
        }
        // 普通更新（改开关、改名）不传 oauth：此时必须保留已登录的 refresh token，
        // 否则每次启停都会把浏览器授权档变成一台没有凭据的服务器。
        val preservedOAuth = if (
            changesSecret &&
            updated.authorizationType == McpAuthorizationType.OAUTH2 &&
            oauth == null
        ) {
            McpOAuthCredential.decode(secretStore?.oauth(server.id))
        } else {
            null
        }
        if (changesSecret && secretStore != null) {
            writeSecret(secretStore, updated, bearerToken.orEmpty(), oauth ?: preservedOAuth)
        }
        if (changesOAuth && secretStore != null) {
            if (oauth != null) secretStore.setOAuth(updated.id, oauth.encoded()) else secretStore.clearOAuth(updated.id)
        }
        if (writesHeaders && secretStore != null) {
            writeHeaders(secretStore, updated, headers.orEmpty())
        }
        if (changesUrlKey && secretStore != null) {
            writeUrlKey(secretStore, updated, nextUrlKey)
        }
        if (changesEnvironment) {
            writeEnvironment(secretStore ?: secrets(), updated, environment.orEmpty())
        }
        try {
            require(dao().update(updated.withSanitizedUrlKey().toEntity()) == 1) {
                AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
            }
        } catch (failure: Throwable) {
            runCatching {
                if (changesSecret && secretStore != null) {
                    writeSecret(secretStore, previous, previousToken.orEmpty(), null)
                }
                if (changesOAuth && secretStore != null) {
                    if (previousOAuth != null) {
                        secretStore.setOAuth(previous.id, previousOAuth)
                    } else {
                        secretStore.clearOAuth(previous.id)
                    }
                }
                if (writesHeaders && secretStore != null) {
                    writeHeaders(secretStore, previous, previousHeaders)
                }
                if (changesUrlKey && secretStore != null) {
                    writeUrlKey(secretStore, previous, previousUrlKey.orEmpty())
                }
                if (changesEnvironment) {
                    writeEnvironment(secretStore ?: secrets(), previous, previousEnvironment)
                }
            }
            throw failure
        }
    }

    /**
     * 后台发现的结果只写目录相关列。目录确认用的是联网前的配置快照，整行回写会把用户
     * 在等待期间改的地址/命令/开关一起覆盖回旧值。
     */
    suspend fun updateDiscovery(server: McpServerSetting) {
        val entity = server.toEntity()
        val updated = dao().updateDiscovery(
            id = entity.id,
            toolsJson = entity.toolsJson,
            enabledToolNamesJson = entity.enabledToolNamesJson,
            refreshedAt = entity.lastRefreshedAt,
            protocolVersion = entity.lastProtocolVersion,
            expireAt = entity.toolsExpireAt,
            instructions = entity.serverInstructions,
        )
        require(updated == 1) { "MCP 服务器不存在" }
    }

    suspend fun setToolEnabled(serverId: String, toolName: String, enabled: Boolean) {
        val server = requireNotNull(serverById(serverId)) {
            AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
        }
        val names = server.enabledToolNames.toMutableSet()
        if (enabled) names += toolName else names -= toolName
        update(server.copy(enabledToolNames = names))
    }

    suspend fun setAllToolsEnabled(serverId: String, enabled: Boolean) {
        val server = requireNotNull(serverById(serverId)) {
            AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
        }
        val names = if (enabled) server.tools.mapTo(linkedSetOf()) { it.name } else emptySet()
        update(server.copy(enabledToolNames = names))
    }

    suspend fun setAllServersToolsEnabled(enabled: Boolean) {
        servers().forEach { server ->
            val names = if (enabled) server.tools.mapTo(linkedSetOf()) { it.name } else emptySet()
            if (names != server.enabledToolNames) {
                update(server.copy(enabledToolNames = names))
            }
        }
    }

    /** 运行期同步失败只写失败原因这两列，不重写整行；成功同步会把它们置空。 */
    suspend fun recordSyncFailure(serverId: String, message: String) {
        val bounded = message.trim()
            .replace(Regex("\\s+"), " ")
            .take(MAX_SYNC_ERROR_CHARS)
            .ifBlank { "连接失败" }
        dao().recordSyncFailure(serverId, bounded, System.currentTimeMillis())
    }

    suspend fun clearSyncFailure(serverId: String) {
        dao().clearSyncFailure(serverId)
    }

    suspend fun delete(serverId: String) {
        val previous = requireNotNull(serverById(serverId)) {
            AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
        }
        val secretStore = secrets()
        val previousToken = secretStore.bearerToken(serverId)
        val previousHeaders = secretStore.headers(serverId)
        val previousEnvironment = secretStore.environment(serverId)
        val previousOAuth = secretStore.oauth(serverId)
        val previousUrlKey = secretStore.urlKey(serverId)
        secretStore.clear(serverId)
        secretStore.clearEnvironment(serverId)
        try {
            require(dao().delete(serverId) == 1) {
                AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
            }
        } catch (failure: Throwable) {
            runCatching {
                writeSecret(secretStore, previous, previousToken.orEmpty(), null)
                previousOAuth?.let { secretStore.setOAuth(serverId, it) }
                writeHeaders(secretStore, previous, previousHeaders)
                writeUrlKey(secretStore, previous, previousUrlKey.orEmpty())
                writeEnvironment(secretStore, previous, previousEnvironment)
            }
            throw failure
        }
    }

    fun bearerToken(serverId: String): String? = secrets().bearerToken(serverId)

    fun headers(serverId: String): Map<String, String> = secrets().headers(serverId)

    fun environment(serverId: String): Map<String, String> = secrets().environment(serverId)

    fun urlKey(serverId: String): String? = secrets().urlKey(serverId)

    fun oauthCredential(serverId: String): McpOAuthCredential? =
        McpOAuthCredential.decode(secrets().oauth(serverId))

    fun saveOAuthCredential(serverId: String, credential: McpOAuthCredential) {
        secrets().setOAuth(serverId, credential.encoded())
    }

    /** 一次连接前要的令牌：静态 Bearer 直接给，浏览器授权档先补一次可能过期的刷新。 */
    fun connectToken(server: McpServerSetting): String? = when (server.authorizationType) {
        McpAuthorizationType.BEARER -> bearerToken(server.id)
        McpAuthorizationType.OAUTH2 -> freshOAuthToken(server.id)
        else -> null
    }

    /**
     * 工具调用途中的令牌兜底：过期就同步刷新一次并落盘。
     *
     * 刷新失败返回 null，让调用方按原错误收尾——这里不能吞掉 401 的真实原因，
     * 也不能因为刷新失败把整台服务器标成不可用。
     */
    private val oauthRefreshLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun freshOAuthToken(serverId: String, rejectedToken: String? = null): String? =
        synchronized(oauthRefreshLocks.computeIfAbsent(serverId) { Any() }) {
        val credential = oauthCredential(serverId) ?: return@synchronized null
        if (rejectedToken != null && credential.accessToken != rejectedToken) return@synchronized credential.accessToken
        if (rejectedToken == null && credential.isFresh()) return@synchronized credential.accessToken
        val refreshed = runCatching {
            // 微软的刷新端点不接受 MCP 标准里的 resource 参数；按登录服务器分流，避免 invalid_scope。
            if (credential.tokenEndpoint.startsWith("https://login.microsoftonline.com/")) {
                MicrosoftGraphAuth.refresh(credential)
            } else {
                McpOAuth.refresh(credential, AgentRunController())
            }
        }.getOrElse { failure ->
            AndroidAgentLogger.warn(
                "MCP OAuth refresh failed: server=$serverId, reason=${failure.safeLogType()}"
            )
            return@synchronized null
        }
        runCatching { saveOAuthCredential(serverId, refreshed) }
            .onFailure { AndroidAgentLogger.warn("MCP OAuth credential save failed: server=$serverId") }
        refreshed.accessToken
    }

    private fun writeSecret(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        bearerToken: String,
        oauth: McpOAuthCredential?,
    ) {
        when (server.authorizationType) {
            McpAuthorizationType.BEARER -> {
                secretStore.setBearerToken(server.id, bearerToken)
                secretStore.clearOAuth(server.id)
            }
            McpAuthorizationType.OAUTH2 -> {
                secretStore.clearToken(server.id)
                if (oauth != null) secretStore.setOAuth(server.id, oauth.encoded())
            }
            else -> {
                secretStore.clearToken(server.id)
                secretStore.clearOAuth(server.id)
            }
        }
    }

    private fun writeHeaders(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        headers: Map<String, String>,
    ) {
        // 请求头与主凭证并存：Bearer、URL 密钥、浏览器授权照样可以叠自定义头。
        if (!server.isStdio) {
            secretStore.setHeaders(server.id, headers)
        } else {
            secretStore.clearHeaders(server.id)
        }
    }

    private fun writeEnvironment(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        environment: Map<String, String>,
    ) {
        if (server.isStdio) {
            secretStore.setEnvironment(server.id, environment)
        } else {
            secretStore.clearEnvironment(server.id)
        }
    }

    private fun writeUrlKey(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        value: String,
    ) {
        if (!server.isStdio && server.authorizationType == McpAuthorizationType.URL_KEY) {
            secretStore.setUrlKey(server.id, value)
        } else {
            secretStore.clearUrlKey(server.id)
        }
    }

    private fun dao() = EtaDatabase.get(context()).mcpServerDao()

    private fun secrets() = McpSecretStore(context())

    /** stdio 传输要在本机 Linux 环境里起子进程，需要同一份 Application 上下文。 */
    fun context(): Context {
        check(::applicationContext.isInitialized) {
            "McpServerRepository.init(context) must be called in Application.onCreate()"
        }
        return applicationContext
    }

    private const val MAX_SYNC_ERROR_CHARS = 200
}

/**
 * 目录里的同一个连接器只该有一条：名字与连接目标都相同时拒绝重复添加。
 * 换账号或换配置就改个名字，或者直接编辑已有条目。
 */
internal fun endpointKey(url: String): String =
    url.trim().substringBefore('?').substringBefore('#').trimEnd('/')

/**
 * URL 参数档的密钥只在出站时拼上去。旧版本把 `?key=` 直接写进了地址；
 * 保存前按当前参数名摘掉，避免库里继续留明文。地址本来就没有该参数时原样返回，
 * 免得 OkHttp 的规范化改写地址、把工具缓存白白作废。
 */
internal fun McpServerSetting.withSanitizedUrlKey(): McpServerSetting {
    if (isStdio || authorizationType != McpAuthorizationType.URL_KEY || urlKeyParam.isBlank()) {
        return this
    }
    val parsed = url.trim().toHttpUrlOrNull() ?: return this
    if (urlKeyParam !in parsed.queryParameterNames) return this
    return copy(url = parsed.newBuilder().removeAllQueryParameters(urlKeyParam).build().toString())
}
