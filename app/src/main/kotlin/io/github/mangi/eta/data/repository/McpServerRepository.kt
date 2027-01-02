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
import io.github.mangi.eta.data.model.McpOAuthCredential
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
        bearerToken: String = "",
        oauthCredential: McpOAuthCredential? = null,
    ): McpServerSetting {
        val added = server.copy(
            id = server.id.ifBlank { UUID.randomUUID().toString() },
            sortOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1,
        ).withSanitizedUrlKey()
        val secretStore = secrets()
        updateSecret(secretStore, added, bearerToken, oauthCredential)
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

    suspend fun update(
        server: McpServerSetting,
        bearerToken: String? = null,
        oauthCredential: McpOAuthCredential? = null,
    ) {
        val previous = requireNotNull(serverById(server.id)) {
            AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
        }
        val authModeChanged = previous.authorizationType != server.authorizationType
        val changesSecret = bearerToken != null || oauthCredential != null || authModeChanged
        val secretStore = if (changesSecret) secrets() else null
        val previousToken = secretStore?.bearerToken(server.id)
        val previousOAuth = secretStore?.oauthCredential(server.id)
        val updated = if (changesSecret) {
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
            updateSecret(secretStore, updated, bearerToken.orEmpty(), oauthCredential)
        }
        try {
            require(dao().update(updated.withSanitizedUrlKey().toEntity()) == 1) {
                AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
            }
        } catch (failure: Throwable) {
            if (changesSecret && secretStore != null) runCatching {
                restoreSecrets(secretStore, previous.id, previousToken, previousOAuth)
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
        val previousOAuth = secretStore.oauthCredential(serverId)
        secretStore.clear(serverId)
        secretStore.clearEnvironment(serverId)
        try {
            require(dao().delete(serverId) == 1) {
                AppStrings.get(R.string.repo_err_mcp_server_not_found, "MCP 服务器不存在")
            }
        } catch (failure: Throwable) {
            runCatching { restoreSecrets(secretStore, previous.id, previousToken, previousOAuth) }
            throw failure
        }
    }

    fun bearerToken(serverId: String): String? = secrets().bearerToken(serverId)

    fun oauthCredential(serverId: String): McpOAuthCredential? = secrets().oauthCredential(serverId)

    fun saveOAuthCredential(serverId: String, credential: McpOAuthCredential) {
        secrets().setOAuthCredential(serverId, credential)
    }

    fun clearOAuthCredential(serverId: String) {
        secrets().clearOAuthCredential(serverId)
    }

    private fun updateSecret(
        secretStore: McpSecretStore,
        server: McpServerSetting,
        bearerToken: String,
        oauthCredential: McpOAuthCredential?,
    ) {
        when (server.authorizationType) {
            McpAuthorizationType.BEARER -> {
                secretStore.clearOAuthCredential(server.id)
                secretStore.setBearerToken(server.id, bearerToken)
            }
            McpAuthorizationType.OAUTH -> {
                secretStore.clearBearerToken(server.id)
                if (oauthCredential != null) {
                    secretStore.setOAuthCredential(server.id, oauthCredential)
                }
            }
            else -> secretStore.clear(server.id)
        }
    }

    private fun restoreSecrets(
        secretStore: McpSecretStore,
        serverId: String,
        previousToken: String?,
        previousOAuth: McpOAuthCredential?,
    ) {
        secretStore.clear(serverId)
        if (!previousToken.isNullOrBlank()) secretStore.setBearerToken(serverId, previousToken)
        if (previousOAuth != null) secretStore.setOAuthCredential(serverId, previousOAuth)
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
