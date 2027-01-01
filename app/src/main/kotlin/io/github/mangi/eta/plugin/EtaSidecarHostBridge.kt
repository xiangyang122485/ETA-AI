package io.github.mangi.eta.plugin

import android.content.Context
import io.github.mangi.eta.agent.approval.AgentApprovalCenter
import io.github.mangi.eta.agent.approval.AgentApprovalOutcome
import io.github.mangi.eta.agent.askuser.AgentAskUserCenter
import io.github.mangi.eta.agent.askuser.AgentAskUserOption
import io.github.mangi.eta.agent.askuser.AgentAskUserQuestion
import io.github.mangi.eta.agent.device.LocalNetworkPermission
import io.github.mangi.eta.agent.mcp.McpClientFactory
import io.github.mangi.eta.agent.mcp.McpGuestProcessStarter
import io.github.mangi.eta.agent.terminal.TerminalRuntime
import io.github.mangi.eta.agent.terminal.linux.LinuxEnvironmentPaths
import io.github.mangi.eta.agent.terminal.shellQuote
import io.github.mangi.eta.data.repository.LinuxEnvironmentSettingsRepository
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.agent.model.provider.AgentHttpClient
import io.github.mangi.eta.agent.subagent.SubagentProfile
import io.github.mangi.eta.agent.subagent.SubagentProfileCatalog
import io.github.mangi.eta.agent.subagent.SubagentSessionStore
import io.github.mangi.eta.agent.web.AgentWebTools
import io.github.mangi.eta.agent.web.WebHttpTransport
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.WebToolsSettingsRepository
import io.github.mangi.eta.kernel.EtaCoreKernel
import io.github.mangi.eta.kernel.EtaHostServiceKeys
import io.github.mangi.eta.kernel.EtaSkillCatalog
import java.io.BufferedInputStream
import java.io.File
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

internal class EtaSidecarHostBridgeException(val code: String, message: String) : RuntimeException(message)

/** 侧车通过回环回调读取 Eta 宿主目录的只读视图；不暴露文件路径与密钥。 */
internal interface EtaSidecarHostCatalog {
    fun hostInfo(): JSONObject
    fun listSkills(): List<JSONObject>
    fun readSkill(id: String): JSONObject?
    fun listAgents(): List<JSONObject>
    fun readAgent(id: String): JSONObject?
    fun listSessions(): List<JSONObject>
    /** Eta 主内核已配置的 MCP 服务器（脱敏后的 DSH 形状）；侧车不另存一份配置。 */
    fun listMcpServers(): List<JSONObject> = emptyList()
    /** 用 Eta 原生 MCP 运行时刷新/探测一个服务器；失败抛错。 */
    fun refreshMcpServer(id: String): JSONObject? = null
    /** 开关 Eta 原生 MCP 服务器；只改 enabled，不触碰凭据。 */
    fun setMcpServerEnabled(id: String, enabled: Boolean): Boolean = false
    /** 通过 Eta 原生 MCP 客户端调用一个工具；每次按需连接、用完即关，不在侧车维护连接。 */
    fun callMcpTool(id: String, toolName: String, args: JSONObject): JSONObject? = null
    /** 新增或更新 Eta 原生 MCP 服务器；凭据仍写入 Eta Keystore，侧车不保存副本。 */
    fun saveMcpServer(payload: JSONObject): JSONObject? = null
    /** 删除 Eta 原生 MCP 服务器并清理其凭据。 */
    fun removeMcpServer(id: String): Boolean = false
    /** 直接在 Eta 现有 Linux rootfs 环境里执行命令（不另套沙箱）；环境未就绪返回 null。 */
    fun executeLinuxShell(command: String, timeoutMs: Long, environment: Map<String, String>, workdir: String? = null): JSONObject? = null
    /** 重命名 Eta 主聊天会话；只改标题与更新时间，不触碰置顶与项目归属。 */
    fun renameChatSession(sessionId: String, title: String): JSONObject? = null
    /** 宿主真实网页能力；null 表示当前宿主不提供该服务，侧车将回退到自身实现。 */
    fun searchWeb(params: JSONObject): JSONObject? = null
    fun fetchWeb(params: JSONObject): JSONObject? = null
    /** 宿主原生审批弹窗；null 表示当前宿主不可用。 */
    fun requestApproval(params: JSONObject, pluginId: String): JSONObject? = null
    fun cancelApproval(id: String): Boolean = false
    /** 宿主原生提问弹窗；null 表示当前宿主不可用。 */
    fun requestUserInteraction(params: JSONObject, pluginId: String): JSONObject? = null
    fun cancelUserInteraction(id: String): Boolean = false
}

internal class AndroidSidecarHostCatalog(context: Context) : EtaSidecarHostCatalog {
    private val app = context.applicationContext

    private fun skillCatalog(): EtaSkillCatalog =
        runCatching { EtaCoreKernel.services.get(EtaHostServiceKeys.SKILLS) }.getOrNull()
            ?: AndroidSkillCatalog(app)

    override fun hostInfo(): JSONObject {
        val fromService = runCatching { EtaCoreKernel.services.get(EtaHostServiceKeys.HOST_INFO).info() }.getOrNull()
        if (fromService != null) {
            return JSONObject()
                .put("applicationId", fromService.applicationId)
                .put("versionName", fromService.versionName)
                .put("versionCode", fromService.versionCode)
        }
        val packageInfo = app.packageManager.getPackageInfo(app.packageName, 0)
        return JSONObject()
            .put("applicationId", app.packageName)
            .put("versionName", packageInfo.versionName.orEmpty())
            .put("versionCode", packageInfo.longVersionCode)
    }

    override fun listSkills(): List<JSONObject> = runCatching {
        skillCatalog().list().take(MAX_CATALOG_ITEMS).map { skill ->
            JSONObject()
                .put("id", skill.id)
                .put("name", skill.name)
                .put("description", skill.description)
                .put("source", "eta")
        }
    }.getOrDefault(emptyList())

    override fun readSkill(id: String): JSONObject? = runCatching {
        val skill = skillCatalog().read(id) ?: return@runCatching null
        JSONObject()
            .put("id", skill.id)
            .put("name", skill.name)
            .put("body", skill.bodyMarkdown)
            .put("references", JSONArray(skill.references))
            .put("source", "eta")
    }.getOrNull()

    override fun listAgents(): List<JSONObject> = runCatching {
        SubagentProfileCatalog.listAll()
            .take(MAX_CATALOG_ITEMS)
            .map { profile ->
                JSONObject()
                    .put("id", profile.name)
                    .put("name", profile.displayName)
                    .put("description", profile.localizedSummary())
                    .put("whenToUse", profile.whenToUse)
                    .put("builtin", profile.builtin)
                    .put("source", "eta")
            }
    }.getOrDefault(emptyList())

    override fun readAgent(id: String): JSONObject? = runCatching {
        val profile = SubagentProfileCatalog.get(id) ?: return@runCatching null
        JSONObject()
            .put("id", profile.name)
            .put("name", profile.displayName)
            .put("description", profile.localizedSummary())
            .put("whenToUse", profile.whenToUse)
            .put("prompt", profile.roleInstruction)
            .put("builtin", profile.builtin)
            .put("source", "eta")
    }.getOrNull()

    override fun listSessions(): List<JSONObject> {
        val subagents = runCatching {
            SubagentSessionStore.activeSummaries().take(MAX_CATALOG_ITEMS).map { session ->
                JSONObject()
                    .put("id", session.subagentId)
                    .put("agentId", session.agentId ?: JSONObject.NULL)
                    .put("sessionScopeKey", session.sessionScopeKey)
                    .put("parentRunId", session.parentRunId)
                    .put("running", session.running)
                    .put("source", "eta-subagent")
            }
        }.getOrDefault(emptyList())
        val chats = mainChatSessions().take((MAX_CATALOG_ITEMS - subagents.size).coerceAtLeast(0))
        return subagents + chats
    }

    /**
     * 把 Eta 主聊天的最近会话镜像给侧车（只读）。每个会话附带有限的 user/assistant 事件，
     * 让 DSH 插件的 sessions / sessionQuery / sessionData 能读到真实历史，而不是只看到空目录。
     */
    private fun mainChatSessions(): List<JSONObject> = runCatching {
        val dao = EtaDatabase.get(app).conversationDao()
        runBlocking {
            val rows = dao.conversationMetadataPage(MAX_CHAT_SESSIONS, 0)
            rows.map { meta ->
                val messages = runCatching { dao.legacyMessageRowsPage(meta.id, MAX_CHAT_MESSAGES, 0) }.getOrDefault(emptyList())
                val events = JSONArray()
                for (message in messages) {
                    val text = message.content.trim().take(MAX_CHAT_MESSAGE_CHARS)
                    if (text.isEmpty()) continue
                    val type = when (message.type) {
                        "user" -> "user/message"
                        "assistant" -> "assistant/message"
                        else -> "message"
                    }
                    events.put(
                        JSONObject()
                            .put("type", type)
                            .put("seq", events.length() + 1)
                            .put("time", meta.updatedAt)
                            .put("data", JSONObject().put("content", text).put("text", text).put("messageType", message.type)),
                    )
                }
                val sessionId = "eta-chat:${meta.id}"
                val sessionTitle = meta.title.take(200)
                JSONObject()
                    .put("id", sessionId)
                    .put("title", sessionTitle)
                    .put("source", "eta-chat")
                    .put("createdAt", meta.createdAt)
                    .put("updatedAt", meta.updatedAt)
                    .put("header", JSONObject()
                        .put("id", sessionId)
                        .put("title", sessionTitle)
                        .put("cwd", app.filesDir.absolutePath)
                        .put("createdAt", meta.createdAt)
                        .put("updatedAt", meta.updatedAt))
                    .put("meta", JSONObject()
                        .put("cwd", app.filesDir.absolutePath)
                        .put("createdAt", meta.createdAt)
                        .put("origin", "eta-chat"))
                    .put("events", events)
            }
        }
    }.getOrDefault(emptyList())

    override fun renameChatSession(sessionId: String, title: String): JSONObject? {
        val conversationId = sessionId.removePrefix("eta-chat:")
        if (conversationId.isEmpty() || conversationId == sessionId) return null
        val clean = title.replace(Regex("[\\u0000-\\u001f\\u007f]+"), " ").replace(Regex("\\s+"), " ").trim().take(160)
        if (clean.isEmpty()) throw EtaSidecarHostBridgeException("SESSION_TITLE_INVALID", "session title must contain visible characters")
        return runBlocking {
            val dao = EtaDatabase.get(app).conversationDao()
            val meta = dao.conversationMetadataRow(conversationId) ?: return@runBlocking null
            val now = System.currentTimeMillis()
            dao.updateConversationTitle(conversationId, clean, now, meta.isPinned)
            JSONObject()
                .put("id", sessionId)
                .put("title", clean)
                .put("updatedAt", now)
        }
    }

    override fun listMcpServers(): List<JSONObject> = runCatching {
        val servers = runBlocking { McpServerRepository.servers() }
        val seen = HashMap<String, Int>()
        servers.take(MAX_MCP_SERVERS).map { server ->
            val base = server.name.trim().ifEmpty { "mcp-${server.id.take(8)}" }
            val occurrence = seen.merge(base, 1, Int::plus) ?: 1
            val key = if (occurrence == 1) base else "${base.take(28)}-${server.id.take(8)}"
            mcpServerJson(server, key)
        }
    }.getOrDefault(emptyList())

    override fun refreshMcpServer(id: String): JSONObject? {
        val refreshed = runCatching { runBlocking { McpServerManager.refresh(id) } }.getOrElse { failure ->
            throw EtaSidecarHostBridgeException("MCP_REFRESH_FAILED", failure.message?.take(240) ?: "MCP server refresh failed")
        }
        val tools = JSONArray()
        refreshed.tools.take(MAX_MCP_PROBE_TOOLS).forEach { tool ->
            val parameters = runCatching { JSONObject(tool.inputSchemaJson) }.getOrNull()
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            tools.put(
                JSONObject()
                    .put("name", tool.name)
                    .put("description", tool.description.take(400))
                    .put("parameters", parameters),
            )
        }
        return JSONObject()
            .put("id", refreshed.id)
            .put("name", refreshed.name)
            .put("tools", tools)
            .put("toolCount", refreshed.tools.size)
            .put("connectedAt", refreshed.lastRefreshedAt ?: System.currentTimeMillis())
    }

    override fun setMcpServerEnabled(id: String, enabled: Boolean): Boolean = runBlocking {
        val server = McpServerRepository.serverById(id) ?: return@runBlocking false
        McpServerRepository.update(server.copy(enabled = enabled))
        true
    }

    override fun callMcpTool(id: String, toolName: String, args: JSONObject): JSONObject? {
        val server = runBlocking { McpServerRepository.serverById(id) } ?: return null
        val tool = server.tools.firstOrNull { it.name == toolName }
            ?: throw EtaSidecarHostBridgeException("MCP_TOOL_NOT_FOUND", "MCP tool $toolName is not in the ${server.name} catalog")
        val client = McpClientFactory.open(
            server = server,
            bearerToken = McpServerRepository.connectToken(server),
            environment = McpServerRepository.environment(id),
            customHeaders = if (server.isStdio) emptyMap() else McpServerRepository.headers(id),
            tokenRefresher = if (server.authorizationType == McpAuthorizationType.OAUTH2) {
                { rejected -> McpServerRepository.freshOAuthToken(id, rejected) }
            } else {
                null
            },
            urlKeyValue = if (!server.isStdio && server.authorizationType == McpAuthorizationType.URL_KEY) {
                McpServerRepository.urlKey(id)
            } else {
                null
            },
        )
        try {
            return JSONObject(client.callTool(tool, args).toString())
        } finally {
            runCatching { client.close() }
        }
    }

    override fun saveMcpServer(payload: JSONObject): JSONObject? {
        val existingId = payload.optString("id").trim()
        val existing = if (existingId.isNotEmpty()) runBlocking { McpServerRepository.serverById(existingId) } else null
        if (existingId.isNotEmpty() && existing == null) {
            throw EtaSidecarHostBridgeException("MCP_SERVER_NOT_FOUND", "MCP server is not available")
        }
        val name = payload.optString("name").trim().ifBlank { existing?.name.orEmpty() }.trim()
        if (name.isEmpty()) throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", "MCP server name is required")
        val transportRaw = payload.optString("transport", existing?.transport ?: McpTransportKind.HTTP)
        val transport = if (transportRaw == "stdio" || transportRaw == McpTransportKind.STDIO) {
            McpTransportKind.STDIO
        } else {
            McpTransportKind.HTTP
        }
        val url = payload.optString("url", existing?.url.orEmpty()).trim()
        val command = if (transport == McpTransportKind.STDIO) {
            payload.optString("command", existing?.command.orEmpty()).trim().let { raw ->
                val args = payload.optJSONArray("args")
                if (args == null || args.length() == 0) raw else buildString {
                    append(raw)
                    for (index in 0 until args.length()) {
                        val part = args.optString(index)
                        if (part.isEmpty()) continue
                        append(' ')
                        if (part.any { it.isWhitespace() || it == '"' }) {
                            append('"').append(part.replace("\"", "\\\"")).append('"')
                        } else {
                            append(part)
                        }
                    }
                }.trim()
            }
        } else {
            ""
        }
        if (transport == McpTransportKind.STDIO && command.isBlank()) {
            throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", "MCP stdio server requires a command")
        }
        if (transport != McpTransportKind.STDIO && url.isBlank()) {
            throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", "MCP HTTP server requires a url")
        }
        val headersObject = payload.optJSONObject("headers")
        val environmentObject = payload.optJSONObject("environment") ?: payload.optJSONObject("env")
        val headers = linkedMapOf<String, String>()
        var bearerToken: String? = null
        if (headersObject != null) {
            for (key in headersObject.keys()) {
                val value = headersObject.optString(key)
                if (key.equals("Authorization", ignoreCase = true) && value.startsWith("Bearer ", ignoreCase = true)) {
                    bearerToken = value.substringAfter(' ').trim().ifBlank { null }
                } else if (key.isNotBlank() && value.isNotEmpty()) {
                    headers[key] = value
                }
            }
        }
        val environment = linkedMapOf<String, String>()
        if (environmentObject != null) {
            for (key in environmentObject.keys()) {
                val value = environmentObject.optString(key)
                if (key.isNotBlank() && value.isNotEmpty()) environment[key] = value
            }
        }
        val authorizationType = when {
            bearerToken != null -> McpAuthorizationType.BEARER
            existing != null -> existing.authorizationType
            headers.isNotEmpty() -> McpAuthorizationType.CUSTOM_HEADERS
            else -> McpAuthorizationType.NONE
        }
        val enabled = payload.optBoolean("enabled", existing?.enabled ?: true)
        val customHeaderNames = when (authorizationType) {
            McpAuthorizationType.BEARER -> (listOf("Authorization") + headers.keys).distinct()
            McpAuthorizationType.CUSTOM_HEADERS -> headers.keys.toList()
            else -> existing?.customHeaderNames.orEmpty()
        }
        val saved = try {
            if (existing == null) {
                val added = McpServerSetting(
                    id = "",
                    name = name,
                    url = url,
                    transport = transport,
                    command = command,
                    enabled = enabled,
                    protocolMode = McpProtocolMode.AUTO,
                    authorizationType = authorizationType,
                    customHeaderNames = customHeaderNames,
                )
                runBlocking {
                    McpServerRepository.add(
                        added,
                        bearerToken = bearerToken.orEmpty(),
                        environment = environment,
                        headers = if (headersObject != null) headers else emptyMap(),
                    )
                }
            } else {
                val updated = existing.copy(
                    name = name,
                    url = url,
                    transport = transport,
                    command = command,
                    enabled = enabled,
                    authorizationType = authorizationType,
                    customHeaderNames = customHeaderNames,
                )
                runBlocking {
                    McpServerRepository.update(
                        updated,
                        bearerToken = bearerToken,
                        environment = if (environmentObject != null) environment else null,
                        headers = if (headersObject != null) headers else null,
                    )
                }
                runBlocking { McpServerRepository.serverById(existing.id) } ?: updated
            }
        } catch (failure: IllegalArgumentException) {
            throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", failure.message ?: "invalid MCP server")
        }
        return listMcpServers().firstOrNull { it.optString("id") == saved.id }
            ?: mcpServerJson(saved, saved.name.trim().ifEmpty { "mcp-${saved.id.take(8)}" })
    }

    override fun removeMcpServer(id: String): Boolean {
        val existing = runBlocking { McpServerRepository.serverById(id) } ?: return false
        runBlocking { McpServerRepository.delete(existing.id) }
        return true
    }

    override fun executeLinuxShell(command: String, timeoutMs: Long, environment: Map<String, String>, workdir: String?): JSONObject? {
        val distribution = runBlocking { LinuxEnvironmentSettingsRepository.current(app) }
        val rootfs = LinuxEnvironmentPaths.rootfsDir(app, distribution).absolutePath
        if (!LinuxEnvironmentPaths.rootfsReady(rootfs)) return null
        val guestWorkdir = mapGuestWorkdir(workdir)
        val guestCommand = if (guestWorkdir.isNullOrBlank()) command else "cd ${shellQuote(guestWorkdir)} && " + command
        val process = McpGuestProcessStarter(app).start(listOf("/bin/sh", "-lc", guestCommand), environment)
        val stdout = java.io.ByteArrayOutputStream()
        val reader = Thread {
            runCatching {
                process.fromChild.use { input ->
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (total < 1024 * 1024) {
                            val keep = minOf(read, 1024 * 1024 - total)
                            stdout.write(buffer, 0, keep)
                            total += keep
                        }
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val exitCode = try {
            process.waitForExit(timeoutMs)
        } catch (failure: Throwable) {
            runCatching { process.destroy() }
            throw failure
        }
        val timedOut = exitCode == null
        if (timedOut) runCatching { process.destroy() }
        runCatching { process.toChild.close() }
        runCatching { reader.join(1500) }
        val stderr = runCatching { process.stderrTail() }.getOrDefault("")
        return JSONObject()
            .put("exitCode", if (exitCode == null) JSONObject.NULL else exitCode)
            .put("stdout", stdout.toString("UTF-8"))
            .put("stderr", stderr)
            .put("timedOut", timedOut)
    }

    /** 把 DSH 的工作目录映射到现有 rootfs 的 /workspace；不新建第二层沙箱，也不额外复制文件。 */
    private fun mapGuestWorkdir(rawWorkdir: String?): String? {
        val raw = rawWorkdir?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 4096 || raw.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
        if (raw == "/workspace" || raw.startsWith("/workspace/") || raw == "/root" || raw.startsWith("/root/") || raw == "/tmp" || raw.startsWith("/tmp/")) {
            if (raw.split('/').any { it == ".." }) return null
            return raw.trimEnd('/').ifEmpty { "/workspace" }
        }
        val hostWorkspace = runCatching { File(TerminalRuntime.userWorkspacePath).canonicalFile }.getOrNull() ?: return null
        val candidate = runCatching { File(raw).canonicalFile }.getOrNull() ?: return null
        val relative = when {
            candidate == hostWorkspace -> ""
            candidate.path.startsWith(hostWorkspace.path + File.separator) ->
                candidate.path.removePrefix(hostWorkspace.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            else -> return null
        }
        return if (relative.isEmpty()) "/workspace" else "/workspace/$relative"
    }

    private fun mcpServerJson(server: McpServerSetting, key: String): JSONObject {
        val entry = JSONObject()
            .put("transport", if (server.isStdio) "stdio" else "streamable-http")
            .put("enabled", server.enabled)
            .put("toolLoading", "eager")
            .put("startupTimeoutMs", 30000)
        if (server.isStdio) {
            val parts = splitCommand(server.command)
            entry.put("command", parts.firstOrNull() ?: "")
            entry.put("args", JSONArray(parts.drop(1)))
            entry.put("cwd", "")
            entry.put("env", JSONObject())
        } else {
            entry.put("url", sanitizeMcpUrl(server.url))
            val headers = JSONObject()
            server.customHeaderNames.take(16).forEach { name -> if (name.isNotBlank()) headers.put(name, "***") }
            entry.put("headers", headers)
        }
        val status = when {
            !server.enabled -> JSONObject().put("state", "disabled")
            !server.lastSyncError.isNullOrBlank() -> JSONObject()
                .put("state", "failed")
                .put("reason", "load")
                .put("lastError", server.lastSyncError!!.take(400))
            else -> JSONObject()
                .put("state", "closed")
                .put("result", JSONObject().put("closeConfirmed", true))
        }
        return JSONObject()
            .put("key", key)
            .put("id", server.id)
            .put("name", server.name)
            .put("entry", entry)
            .put("status", status)
            .put("toolCount", server.activeTools.size)
            .put("native", true)
    }

    private fun splitCommand(command: String): List<String> {
        val text = command.trim()
        if (text.isEmpty()) return emptyList()
        val parts = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        for (ch in text) {
            when {
                escaped -> { current.append(ch); escaped = false }
                ch == '\\' && quote != '\'' -> escaped = true
                quote != null && ch == quote -> quote = null
                quote == null && (ch == '\'' || ch == '"') -> quote = ch
                quote == null && ch.isWhitespace() -> {
                    if (current.isNotEmpty()) { parts.add(current.toString()); current.clear() }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) parts.add(current.toString())
        return parts
    }

    private fun sanitizeMcpUrl(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return ""
        return runCatching {
            val uri = java.net.URI(text)
            if (uri.scheme == null || uri.host == null) return@runCatching text.substringBefore('?').substringBefore('#')
            java.net.URI(uri.scheme, null, uri.host, uri.port, uri.path.orEmpty(), null, null).toString()
        }.getOrElse { text.substringBefore('?').substringBefore('#') }
    }

    override fun requestApproval(params: JSONObject, pluginId: String): JSONObject? {
        val outcome = AgentApprovalCenter.requestExternal(
            runId = "sidecar:$pluginId",
            toolName = params.optString("toolName", "plugin-action"),
            detail = buildApprovalDetail(params),
            requestId = params.optString("id").takeIf { it.isNotBlank() },
        )
        val normalized = when (outcome) {
            AgentApprovalOutcome.ALLOW -> "allowed-once"
            AgentApprovalOutcome.DENY -> "rejected"
            AgentApprovalOutcome.CANCELLED -> "cancelled"
            AgentApprovalOutcome.NOT_ANSWERED -> "unavailable"
        }
        return JSONObject().put("outcome", normalized)
    }

    private fun buildApprovalDetail(params: JSONObject): String = buildString {
        val reason = params.optString("reason").trim()
        if (reason.isNotEmpty()) append(reason) else append("插件请求执行需要确认的操作。")
    }

    override fun cancelApproval(id: String): Boolean = AgentApprovalCenter.cancelExternal(id)

    override fun requestUserInteraction(params: JSONObject, pluginId: String): JSONObject? {
        val requestId = params.optString("id").takeIf { it.isNotBlank() }
        val rawQuestions = params.optJSONArray("questions") ?: JSONArray()
        val ids = ArrayList<String>()
        val questions = ArrayList<AgentAskUserQuestion>()
        for (index in 0 until minOf(rawQuestions.length(), 8)) {
            val item = rawQuestions.optJSONObject(index) ?: continue
            val id = item.optString("id").trim().ifEmpty { "q${index + 1}" }.take(80)
            val question = item.optString("question").trim()
            if (question.isEmpty()) continue
            val detail = item.optString("detail").trim()
            val header = item.optString("header").trim()
            val text = buildString {
                if (header.isNotEmpty()) append("[").append(header).append("]\n")
                append(question)
                if (detail.isNotEmpty()) append("\n\n").append(detail)
            }.take(1600)
            val rawOptions = item.optJSONArray("options") ?: JSONArray()
            val options = ArrayList<AgentAskUserOption>()
            for (optionIndex in 0 until minOf(rawOptions.length(), 8)) {
                val option = rawOptions.opt(optionIndex)
                val label = when (option) {
                    is JSONObject -> option.optString("label")
                    is String -> option
                    else -> ""
                }.trim().take(80)
                if (label.isEmpty()) continue
                val description = (option as? JSONObject)?.optString("description").orEmpty().trim().take(200)
                if (options.none { it.label == label }) options.add(AgentAskUserOption(label, description))
            }
            ids.add(id)
            questions.add(
                AgentAskUserQuestion(
                    question = text,
                    options = options.take(4),
                    multiSelect = item.optBoolean("multiSelect", false),
                ),
            )
        }
        if (questions.isEmpty()) {
            throw EtaSidecarHostBridgeException("INVALID_ARGUMENT", "questions must not be empty")
        }
        val result = AgentAskUserCenter.askExternal(
            runId = "sidecar:$pluginId",
            questions = questions,
            requestId = requestId,
        )
        val response = JSONObject().put("status", result.status)
        val answers = JSONArray()
        for (item in result.responses) {
            val originalId = ids.getOrNull(item.questionIndex) ?: "q${item.questionIndex + 1}"
            val answer = JSONObject().put("id", originalId).put("selected", JSONArray(item.selected))
            if (item.otherText.isNotBlank()) answer.put("custom", item.otherText)
            answers.put(answer)
        }
        response.put("answers", answers)
        return response
    }

    override fun cancelUserInteraction(id: String): Boolean = AgentAskUserCenter.cancelExternal(id)

    override fun searchWeb(params: JSONObject): JSONObject? = callHostWeb("web_search") {
        val query = params.optString("query").trim()
        if (query.isEmpty()) throw EtaSidecarHostBridgeException("INVALID_ARGUMENT", "query is required")
        JSONObject()
            .put("query", query.take(2000))
            .put("max_results", params.optInt("maxResults", 8).coerceIn(1, 10))
    }

    override fun fetchWeb(params: JSONObject): JSONObject? = callHostWeb("fetch_url") {
        val url = params.optString("url").trim()
        if (url.isEmpty()) throw EtaSidecarHostBridgeException("INVALID_ARGUMENT", "url is required")
        JSONObject()
            .put("url", url.take(4096))
            .put("offset_chars", 0)
            .put("max_chars", 16_000)
    }

    /**
     * 复用 Eta 宿主的网页搜索/读取通道（用户已配置的搜索后端、密钥和 URL 校验），
     * 按调用创建轻量传输包装并在结束后关闭，避免侧车为插件额外常驻一套网络栈。
     */
    private fun callHostWeb(tool: String, args: () -> JSONObject): JSONObject {
        val tools = AgentWebTools(
            transport = WebHttpTransport(AgentHttpClient.client),
            localNetworkAccess = { LocalNetworkPermission.accessState(app).name.lowercase(Locale.ROOT) },
            runtimeConfig = { runBlocking { WebToolsSettingsRepository.resolveRuntimeConfig(app) } },
        )
        try {
            val result = JSONObject(tools.execute(tool, args()))
            if (!result.optBoolean("ok", false)) {
                throw EtaSidecarHostBridgeException(
                    result.optString("code", "WEB_REQUEST_FAILED"),
                    result.optString("message", "host web request failed").take(240),
                )
            }
            return result
        } finally {
            runCatching { tools.close() }
        }
    }

    private companion object {
        const val MAX_CATALOG_ITEMS = 128
        const val MAX_CHAT_SESSIONS = 16
        const val MAX_CHAT_MESSAGES = 24
        const val MAX_CHAT_MESSAGE_CHARS = 480
        const val MAX_MCP_SERVERS = 64
        const val MAX_MCP_PROBE_TOOLS = 128
    }
}

/**
 * 侧车插件通过宿主回调写回的技能与代理注册表。
 * 条目按 owner + 侧车插件 id 归属，随插件卸载或侧车停止清理，不落盘。
 */
internal object EtaSidecarHostRegistry {
    private const val MAX_SKILLS_PER_PLUGIN = 128
    private const val MAX_AGENTS_PER_PLUGIN = 32
    private const val MAX_TOTAL_SKILLS = 512
    private const val MAX_TOTAL_AGENTS = 128
    private const val MAX_SKILL_BODY_BYTES = 256 * 1024
    private const val MAX_DESCRIPTION_CHARS = 600
    private const val MAX_SKILL_NAME_CHARS = 120
    private const val MAX_REFERENCES = 64
    private const val MAX_REFERENCE_CHARS = 500
    private const val MAX_AGENT_PROMPT_CHARS = 64_000
    private const val MAX_AGENT_TOOLS = 64
    private const val MAX_CONNECTORS_PER_PLUGIN = 16
    private const val MAX_TOTAL_CONNECTORS = 64
    private const val MAX_CONNECTOR_NAME_CHARS = 48
    private const val MAX_CONNECTOR_DESCRIPTION_CHARS = 2_000
    private const val MAX_CONNECTOR_TEMPLATE_CHARS = 4_000
    private const val MAX_CONNECTOR_KEYWORDS = 16
    private const val MAX_CONNECTOR_KEYWORD_CHARS = 40
    private val CONNECTOR_CATEGORIES = setOf("office", "email", "dev", "data", "collab", "design", "commerce", "cloud", "bot", "local")
    private val CONNECTOR_AUTHS = setOf("oauth", "bearer", "headers", "url_key", "public", "command", "manual", "custom")
    private val ORIGIN_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private val PLUGIN_ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val FORBIDDEN_AGENT_PROFILE_PATTERN = Regex("[^a-z0-9-]")

    data class Key(val ownerId: String, val pluginId: String, val id: String)

    data class SkillRecord(
        val ownerId: String,
        val pluginId: String,
        val skillId: String,
        val name: String,
        val description: String,
        val body: String,
        val references: List<String>,
    )

    data class AgentRecord(
        val ownerId: String,
        val pluginId: String,
        val rawId: String,
        val profile: SubagentProfile,
    )

    data class ConnectorRecord(
        val ownerId: String,
        val pluginId: String,
        val connectorId: String,
        val rawId: String,
        val payload: JSONObject,
    ) {
        fun toContribution(): ConnectorCatalogContribution = ConnectorCatalogContribution(
            id = connectorId,
            name = payload.optString("name").take(48),
            description = payload.optString("description").take(2_000),
            category = payload.optString("category", "local").ifBlank { "local" },
            auth = payload.optString("auth", "headers").ifBlank { "headers" },
            keywords = parseConnectorKeywords(payload.optJSONArray("keywords")),
            endpoint = payload.optString("endpoint"),
            monogram = payload.optString("monogram"),
            color = parseConnectorColor(payload.opt("color")),
            domestic = payload.optBoolean("domestic", false),
            tokenUrl = payload.optString("tokenUrl"),
            hint = payload.optString("hint"),
            headersTemplate = payload.optString("headersTemplate"),
            keyParam = payload.optString("keyParam", "key").ifBlank { "key" },
            command = payload.optString("command"),
            environmentTemplate = payload.optString("environmentTemplate"),
            optionalEnvironmentTemplate = payload.optString("optionalEnvironmentTemplate"),
            cookieLoginUrl = payload.optString("cookieLoginUrl"),
            cookieEnvKey = payload.optString("cookieEnvKey"),
            oauthCallbackPath = payload.optString("oauthCallbackPath", "/auth/callback").ifBlank { "/auth/callback" },
        )
    }

    private val lock = Any()
    private val skills = LinkedHashMap<Key, SkillRecord>()
    private val agents = LinkedHashMap<Key, AgentRecord>()
    private val connectors = LinkedHashMap<Key, ConnectorRecord>()

    fun registerSkill(ownerId: String, pluginId: String, payload: JSONObject): SkillRecord {
        requireOrigin(ownerId, pluginId)
        val rawName = firstNonBlank(payload, "name", "id")
            ?: throw IllegalArgumentException("skill name is required")
        val name = rawName.take(MAX_SKILL_NAME_CHARS)
        val slug = slugify(rawName, 40, allowDot = false)
            ?: throw IllegalArgumentException("skill name cannot be normalized")
        val skillId = "$pluginId.$slug".take(120)
        val description = firstNonBlank(payload, "description", "summary", "whenToUse").orEmpty().take(MAX_DESCRIPTION_CHARS)
        val rawBody = firstNonBlank(payload, "body", "content", "instructions", "prompt", "text", "markdown").orEmpty()
        val body = rawBody.ifBlank { description }
        if (body.isBlank()) throw IllegalArgumentException("skill body is required")
        if (body.toByteArray(Charsets.UTF_8).size > MAX_SKILL_BODY_BYTES) {
            throw EtaSidecarHostBridgeException("HOST_SERVICE_LIMIT", "skill body exceeds limit")
        }
        val references = parseStringArray(payload.optJSONArray("references"), MAX_REFERENCES, MAX_REFERENCE_CHARS)
        val record = SkillRecord(ownerId, pluginId, skillId, name, description, body, references)
        val key = Key(ownerId, pluginId, skillId)
        synchronized(lock) {
            val existing = skills[key]
            if (existing == null) {
                val perPlugin = skills.keys.count { it.ownerId == ownerId && it.pluginId == pluginId }
                if (perPlugin >= MAX_SKILLS_PER_PLUGIN || skills.size >= MAX_TOTAL_SKILLS) {
                    throw EtaSidecarHostBridgeException("HOST_SERVICE_LIMIT", "too many sidecar skills")
                }
            }
            skills[key] = record
        }
        return record
    }

    fun unregisterSkill(ownerId: String, pluginId: String, nameOrId: String): Boolean {
        val target = nameOrId.trim()
        if (target.isEmpty()) return false
        synchronized(lock) {
            val key = skills.entries.firstOrNull { (key, value) ->
                key.ownerId == ownerId && key.pluginId == pluginId &&
                    (value.skillId == target || value.name == target || value.name.equals(target, ignoreCase = true))
            }?.key ?: return false
            skills.remove(key)
            return true
        }
    }

    fun listSkills(ownerId: String? = null): List<SkillRecord> = synchronized(lock) {
        skills.values.filter { ownerId == null || it.ownerId == ownerId }
    }

    fun readSkill(ownerId: String, pluginId: String, skillId: String): SkillRecord? = synchronized(lock) {
        skills[Key(ownerId, pluginId, skillId)]
    }

    fun registerAgent(ownerId: String, pluginId: String, payload: JSONObject): AgentRecord {
        requireOrigin(ownerId, pluginId)
        val rawId = firstNonBlank(payload, "id", "name")
            ?: throw IllegalArgumentException("agent id is required")
        val slug = slugify(rawId, 24, allowDot = false)
            ?: throw IllegalArgumentException("agent id cannot be normalized")
        val profileName = agentProfileName(pluginId, slug)
        val displayName = firstNonBlank(payload, "name", "id") ?: rawId
        val description = firstNonBlank(payload, "description", "summary", "whenToUse")
            .orEmpty()
            .ifBlank { displayName }
            .take(MAX_DESCRIPTION_CHARS)
        val whenToUse = firstNonBlank(payload, "whenToUse", "when_to_use", "description", "summary")
            .orEmpty()
            .ifBlank { description }
            .take(MAX_DESCRIPTION_CHARS)
        val prompt = firstNonBlank(payload, "prompt", "systemPrompt", "instructions", "roleInstruction", "body", "content")
            .orEmpty()
            .ifBlank { description }
            .take(MAX_AGENT_PROMPT_CHARS)
        val tools = parseStringArray(payload.optJSONArray("tools"), MAX_AGENT_TOOLS, 80)
        val disallowed = parseStringArray(payload.optJSONArray("disallowedTools"), MAX_AGENT_TOOLS, 80)
        val skillIds = parseStringArray(payload.optJSONArray("skills"), MAX_AGENT_TOOLS, 120)
        val profile = SubagentProfile(
            name = profileName,
            summary = description,
            whenToUse = whenToUse,
            toolHighlights = emptyList(),
            roleInstruction = prompt,
            allowWriteFilesAndTerminal = false,
            builtin = false,
            override = false,
            explicitTools = tools.takeIf { it.isNotEmpty() }?.toSet(),
            disallowedTools = disallowed.toSet(),
            guiAccess = false,
            group = "插件",
            roleName = displayName.take(60),
            emoji = firstNonBlank(payload, "emoji")?.take(8),
            modelId = firstNonBlank(payload, "modelId", "model")?.take(120),
            skillIds = skillIds.takeIf { it.isNotEmpty() }?.toSet(),
        )
        val record = AgentRecord(ownerId, pluginId, rawId, profile)
        val key = Key(ownerId, pluginId, profileName)
        synchronized(lock) {
            val existing = agents[key]
            if (existing == null) {
                val perPlugin = agents.keys.count { it.ownerId == ownerId && it.pluginId == pluginId }
                if (perPlugin >= MAX_AGENTS_PER_PLUGIN || agents.size >= MAX_TOTAL_AGENTS) {
                    throw EtaSidecarHostBridgeException("HOST_SERVICE_LIMIT", "too many sidecar agents")
                }
            }
            agents[key] = record
        }
        return record
    }

    fun unregisterAgent(ownerId: String, pluginId: String, idOrName: String): Boolean {
        val target = idOrName.trim()
        if (target.isEmpty()) return false
        synchronized(lock) {
            val key = agents.entries.firstOrNull { (key, value) ->
                key.ownerId == ownerId && key.pluginId == pluginId &&
                    (value.profile.name == target || value.rawId == target || value.profile.roleName == target)
            }?.key ?: return false
            agents.remove(key)
            return true
        }
    }

    fun listAgents(ownerId: String? = null): List<AgentRecord> = synchronized(lock) {
        agents.values.filter { ownerId == null || it.ownerId == ownerId }
    }

    fun registerConnector(ownerId: String, pluginId: String, payload: JSONObject): ConnectorRecord {
        requireOrigin(ownerId, pluginId)
        val name = firstNonBlank(payload, "name")?.take(MAX_CONNECTOR_NAME_CHARS)
            ?: throw IllegalArgumentException("connector name is required")
        if (name.any { it.isISOControl() }) throw IllegalArgumentException("connector name contains control characters")
        val rawId = firstNonBlank(payload, "id", "name")
            ?: throw IllegalArgumentException("connector id is required")
        val slug = slugify(rawId, 48, allowDot = true)
            ?: throw IllegalArgumentException("connector id cannot be normalized")
        val connectorId = "$pluginId.$slug".take(96)
        val description = firstNonBlank(payload, "description", "summary").orEmpty().take(MAX_CONNECTOR_DESCRIPTION_CHARS)
        val category = firstNonBlank(payload, "category")?.lowercase() ?: "local"
        if (category !in CONNECTOR_CATEGORIES) throw IllegalArgumentException("connector category is invalid: $category")
        val auth = firstNonBlank(payload, "auth")?.lowercase() ?: "headers"
        if (auth !in CONNECTOR_AUTHS) throw IllegalArgumentException("connector auth is invalid: $auth")
        val endpoint = firstNonBlank(payload, "endpoint").orEmpty()
        if (endpoint.isNotEmpty() && (!endpoint.startsWith("https://") || endpoint.length > 2_000 || endpoint.any { it.isISOControl() })) {
            throw IllegalArgumentException("connector endpoint must be https")
        }
        val command = firstNonBlank(payload, "command").orEmpty().take(MAX_CONNECTOR_TEMPLATE_CHARS)
        if (auth == "command" && command.isBlank()) throw IllegalArgumentException("command connector requires command")
        val tokenUrl = firstNonBlank(payload, "tokenUrl").orEmpty()
        if (tokenUrl.isNotEmpty() && (!tokenUrl.startsWith("https://") || tokenUrl.length > 1_000)) {
            throw IllegalArgumentException("connector tokenUrl must be https")
        }
        val cookieLoginUrl = firstNonBlank(payload, "cookieLoginUrl").orEmpty()
        if (cookieLoginUrl.isNotEmpty() && (!cookieLoginUrl.startsWith("https://") || cookieLoginUrl.length > 1_000)) {
            throw IllegalArgumentException("connector cookieLoginUrl must be https")
        }
        val oauthCallbackPath = firstNonBlank(payload, "oauthCallbackPath") ?: "/auth/callback"
        if (!oauthCallbackPath.startsWith("/") || oauthCallbackPath.length > 200 || oauthCallbackPath.any { it.isWhitespace() || it.isISOControl() }) {
            throw IllegalArgumentException("connector oauthCallbackPath is invalid")
        }
        val normalized = JSONObject()
            .put("id", connectorId)
            .put("rawId", rawId.take(80))
            .put("name", name)
            .put("description", description)
            .put("category", category)
            .put("auth", auth)
            .put("endpoint", endpoint)
            .put("monogram", firstNonBlank(payload, "monogram").orEmpty().take(4))
            .put("color", parseConnectorColor(payload.opt("color")))
            .put("domestic", payload.optBoolean("domestic", false))
            .put("tokenUrl", tokenUrl)
            .put("hint", firstNonBlank(payload, "hint").orEmpty().take(MAX_CONNECTOR_DESCRIPTION_CHARS))
            .put("headersTemplate", firstNonBlank(payload, "headersTemplate").orEmpty().take(MAX_CONNECTOR_TEMPLATE_CHARS))
            .put("keyParam", firstNonBlank(payload, "keyParam")?.take(40) ?: "key")
            .put("command", command)
            .put("environmentTemplate", firstNonBlank(payload, "environmentTemplate").orEmpty().take(MAX_CONNECTOR_TEMPLATE_CHARS))
            .put("optionalEnvironmentTemplate", firstNonBlank(payload, "optionalEnvironmentTemplate").orEmpty().take(MAX_CONNECTOR_TEMPLATE_CHARS))
            .put("cookieLoginUrl", cookieLoginUrl)
            .put("cookieEnvKey", firstNonBlank(payload, "cookieEnvKey").orEmpty().take(80))
            .put("oauthCallbackPath", oauthCallbackPath)
            .put("keywords", JSONArray(parseConnectorKeywords(payload.optJSONArray("keywords"))))
        val record = ConnectorRecord(ownerId, pluginId, connectorId, rawId, normalized)
        val key = Key(ownerId, pluginId, connectorId)
        synchronized(lock) {
            if (!connectors.containsKey(key)) {
                val perPlugin = connectors.keys.count { it.ownerId == ownerId && it.pluginId == pluginId }
                if (perPlugin >= MAX_CONNECTORS_PER_PLUGIN || connectors.size >= MAX_TOTAL_CONNECTORS) {
                    throw EtaSidecarHostBridgeException("HOST_SERVICE_LIMIT", "too many sidecar connectors")
                }
            }
            connectors[key] = record
        }
        return record
    }

    fun unregisterConnector(ownerId: String, pluginId: String, idOrName: String): Boolean {
        val target = idOrName.trim()
        if (target.isEmpty()) return false
        synchronized(lock) {
            val key = connectors.entries.firstOrNull { (key, value) ->
                key.ownerId == ownerId && key.pluginId == pluginId &&
                    (value.connectorId == target || value.rawId == target ||
                        value.payload.optString("name").equals(target, ignoreCase = true))
            }?.key ?: return false
            connectors.remove(key)
            return true
        }
    }

    fun listConnectors(ownerId: String? = null): List<ConnectorRecord> = synchronized(lock) {
        connectors.values.filter { ownerId == null || it.ownerId == ownerId }
    }

    fun clear() {
        synchronized(lock) {
            skills.clear()
            agents.clear()
            connectors.clear()
        }
    }

    private fun requireOrigin(ownerId: String, pluginId: String) {
        require(ORIGIN_PATTERN.matches(ownerId)) { "plugin owner is invalid" }
        require(PLUGIN_ID_PATTERN.matches(pluginId)) { "plugin id is invalid" }
    }

    private fun slugify(raw: String, maxChars: Int, allowDot: Boolean): String? {
        val lowered = raw.trim().lowercase()
        if (lowered.isEmpty()) return null
        val kept = buildString {
            var lastWasDash = false
            for (ch in lowered) {
                if (ch in 'a'..'z' || ch in '0'..'9') {
                    append(ch)
                    lastWasDash = false
                } else if (ch == '.' && allowDot) {
                    if (isNotEmpty() && last() != '.') append('.')
                    lastWasDash = false
                } else if (!lastWasDash && isNotEmpty()) {
                    append('-')
                    lastWasDash = true
                }
            }
        }.trim('-', '.')
        if (kept.isEmpty()) return null
        return kept.take(maxChars).trim('-', '.').ifEmpty { null }
    }

    private fun agentProfileName(pluginId: String, slug: String): String {
        val hash = Integer.toHexString((pluginId + ":" + slug).hashCode())
            .padStart(8, '0')
            .takeLast(6)
        val prefix = "plugin-"
        val suffix = "-$hash"
        val room = 48 - prefix.length - suffix.length
        val base = slug.take(room).trim('-').ifEmpty { "agent" }
        return (prefix + base + suffix).replace(FORBIDDEN_AGENT_PROFILE_PATTERN, "-").take(48)
    }

    private fun parseConnectorKeywords(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>(minOf(array.length(), MAX_CONNECTOR_KEYWORDS))
        for (index in 0 until array.length()) {
            if (result.size >= MAX_CONNECTOR_KEYWORDS) break
            val value = array.optString(index).trim()
            if (value.isEmpty()) continue
            if (value.length <= MAX_CONNECTOR_KEYWORD_CHARS && value.none { it.isISOControl() }) result += value
        }
        return result
    }

    private fun parseConnectorColor(raw: Any?): Long {
        if (raw is Number) return raw.toLong() and 0xFFFFFFFFL
        if (raw is String) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("#")) {
                val hex = trimmed.removePrefix("#")
                if (hex.length == 6 || hex.length == 8) {
                    val parsed = hex.toLongOrNull(16) ?: return 0xFF5B6CFFL
                    return if (hex.length == 6) parsed or 0xFF000000L else parsed and 0xFFFFFFFFL
                }
            }
            trimmed.toLongOrNull()?.let { return it and 0xFFFFFFFFL }
        }
        return 0xFF5B6CFFL
    }

    private fun firstNonBlank(payload: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = payload.opt(key)
            if (value is String && value.trim().isNotEmpty()) return value.trim()
        }
        return null
    }

    private fun parseStringArray(array: JSONArray?, maxItems: Int, maxChars: Int): List<String> {
        if (array == null) return emptyList()
        val result = ArrayList<String>()
        for (index in 0 until array.length()) {
            if (result.size >= maxItems) break
            val raw = array.opt(index)
            if (raw is String && raw.trim().isNotEmpty()) result += raw.trim().take(maxChars)
        }
        return result
    }
}

internal object EtaSidecarHostBridgeAuthorization {
    private val ORIGIN_PATTERN = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    private val PLUGIN_ID_PATTERN = Regex("^[a-z][a-z0-9._-]{1,63}$")

    fun authorize(ownerId: String, pluginId: String, capability: String): Boolean {
        if (!ORIGIN_PATTERN.matches(ownerId) || !PLUGIN_ID_PATTERN.matches(pluginId)) return false
        val host = EtaKernel.pluginHost() ?: return false
        if (runCatching { host.activationGeneration(ownerId) }.getOrNull() == null) return false
        val grants = runCatching { host.grantedCapabilities(ownerId) }.getOrNull() ?: return false
        return PluginCapability.SIDECAR_PLUGIN in grants && capability in grants
    }
}

internal class EtaSidecarHostBridgeDispatcher(
    private val catalog: EtaSidecarHostCatalog,
    private val authorize: (ownerId: String, pluginId: String, capability: String) -> Boolean =
        { ownerId, pluginId, capability -> EtaSidecarHostBridgeAuthorization.authorize(ownerId, pluginId, capability) },
) {
    fun handle(method: String, params: JSONObject, pluginId: String?, ownerId: String?): String {
        if (!METHOD_PATTERN.matches(method)) return failure("HOST_METHOD_INVALID", "host method is invalid")
        if (params.toString().toByteArray(Charsets.UTF_8).size > MAX_PAYLOAD_BYTES) {
            return failure("HOST_PAYLOAD_TOO_LARGE", "host payload exceeds limit")
        }
        val envelope = try {
            JSONObject().put("ok", true).put("result", route(method, params, pluginId, ownerId))
        } catch (error: EtaSidecarHostBridgeException) {
            failureJson(error.code, error.message?.take(240) ?: "host call failed")
        } catch (error: IllegalArgumentException) {
            failureJson("HOST_PAYLOAD_INVALID", error.message?.take(240) ?: "host payload is invalid")
        } catch (error: Throwable) {
            failureJson("HOST_SERVICE_FAILED", error.message?.take(240) ?: "host service failed")
        }
        if (envelope.toString().toByteArray(Charsets.UTF_8).size > MAX_RESULT_BYTES) {
            return failure("HOST_RESULT_TOO_LARGE", "host result exceeds limit")
        }
        return envelope.toString()
    }

    private fun route(method: String, params: JSONObject, pluginId: String?, ownerId: String?): Any {
        return when (method) {
            "host.info" -> catalog.hostInfo()
            "skills.list" -> JSONArray(catalog.listSkills())
            "skills.read" -> {
                val id = requireParam(params, "id").take(120)
                catalog.readSkill(id) ?: throw EtaSidecarHostBridgeException("SKILL_NOT_FOUND", "skill $id is not installed")
            }
            "agents.list" -> JSONArray(catalog.listAgents())
            "agents.read" -> {
                val id = requireParam(params, "id").take(120)
                catalog.readAgent(id) ?: throw EtaSidecarHostBridgeException("AGENT_NOT_FOUND", "agent $id is not defined")
            }
            "sessions.rename" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                val title = requireParam(params, "title").take(160)
                catalog.renameChatSession(id, title)
                    ?: throw EtaSidecarHostBridgeException("SESSION_NOT_FOUND", "session $id is not available")
            }
            "sessions.list" -> JSONArray(catalog.listSessions())
            "mcp.servers.list" -> JSONArray(catalog.listMcpServers())
            "mcp.servers.setEnabled" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                val enabled = params.optBoolean("enabled", true)
                JSONObject().put("updated", catalog.setMcpServerEnabled(id, enabled))
            }
            "mcp.servers.refresh" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                catalog.refreshMcpServer(id)
                    ?: throw EtaSidecarHostBridgeException("MCP_SERVER_NOT_FOUND", "MCP server is not available")
            }
            "mcp.servers.callTool" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                val tool = requireParam(params, "tool").take(120)
                val args = params.optJSONObject("args") ?: JSONObject()
                catalog.callMcpTool(id, tool, args)
                    ?: throw EtaSidecarHostBridgeException("MCP_SERVER_NOT_FOUND", "MCP server is not available")
            }
            "mcp.servers.save" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val payload = params.optJSONObject("server") ?: params
                catalog.saveMcpServer(payload)
                    ?: throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", "MCP server could not be saved")
            }
            "mcp.servers.remove" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                runCatching { catalog.removeMcpServer(id) }.getOrElse { failure ->
                    if (failure is EtaSidecarHostBridgeException) throw failure
                    throw EtaSidecarHostBridgeException("MCP_SERVER_INVALID", failure.message ?: "MCP server could not be removed")
                }
            }
            "shell.execute" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val command = requireParam(params, "command").take(131072)
                val timeoutMs = params.optLong("timeoutMs", 120000L).coerceIn(1000L, 600000L)
                val inputEnv = params.optJSONObject("env")
                val environment = linkedMapOf<String, String>()
                if (inputEnv != null) {
                    for (key in inputEnv.keys()) {
                        if (environment.size >= 64) break
                        val name = key.trim()
                        if (!name.matches(Regex("[A-Za-z_][A-Za-z0-9_]{0,63}"))) continue
                        val value = inputEnv.optString(key).take(4000)
                        if (value.isNotEmpty()) environment[name] = value
                    }
                }
                val workdir = params.optString("workdir").trim().takeIf { it.isNotEmpty() }?.take(4096)
                catalog.executeLinuxShell(command, timeoutMs, environment, workdir)
                    ?: throw EtaSidecarHostBridgeException("EXECUTION_ENVIRONMENT_UNAVAILABLE", "Linux environment is not installed")
            }
            "host.snapshot" -> buildSnapshot()
            "skills.register" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val skill = params.optJSONObject("skill")
                    ?: throw IllegalArgumentException("skill must be an object")
                val record = EtaSidecarHostRegistry.registerSkill(owner.first, owner.second, skill)
                JSONObject()
                    .put("registered", true)
                    .put("id", record.skillId)
                    .put("name", record.name)
                    .put("pluginId", record.pluginId)
                    .put("owner", record.ownerId)
            }
            "skills.unregister" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val name = requireParam(params, "name").take(120)
                JSONObject().put("removed", EtaSidecarHostRegistry.unregisterSkill(owner.first, owner.second, name))
            }
            "agents.register" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val agent = params.optJSONObject("agent")
                    ?: throw IllegalArgumentException("agent must be an object")
                val record = EtaSidecarHostRegistry.registerAgent(owner.first, owner.second, agent)
                JSONObject()
                    .put("registered", true)
                    .put("id", record.profile.name)
                    .put("name", record.profile.displayName)
                    .put("pluginId", record.pluginId)
                    .put("owner", record.ownerId)
            }
            "agents.unregister" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                JSONObject().put("removed", EtaSidecarHostRegistry.unregisterAgent(owner.first, owner.second, id))
            }
            "approval.request" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                catalog.requestApproval(params, owner.second)
                    ?: throw EtaSidecarHostBridgeException("APPROVAL_UNAVAILABLE", "host approval UI is unavailable")
            }
            "approval.cancel" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                JSONObject().put("cancelled", catalog.cancelApproval(requireParam(params, "id").take(80)))
            }
            "userInteraction.ask" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                catalog.requestUserInteraction(params, owner.second)
                    ?: throw EtaSidecarHostBridgeException("USER_INTERACTION_UNAVAILABLE", "host question UI is unavailable")
            }
            "userInteraction.cancel" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                JSONObject().put("cancelled", catalog.cancelUserInteraction(requireParam(params, "id").take(80)))
            }
            "web.search" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                catalog.searchWeb(params)
                    ?: throw EtaSidecarHostBridgeException("WEB_UNAVAILABLE", "host web search is unavailable")
            }
            "web.fetch" -> {
                requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                catalog.fetchWeb(params)
                    ?: throw EtaSidecarHostBridgeException("WEB_UNAVAILABLE", "host web fetch is unavailable")
            }
            "connectors.register" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val connector = params.optJSONObject("connector")
                    ?: throw IllegalArgumentException("connector must be an object")
                val record = EtaSidecarHostRegistry.registerConnector(owner.first, owner.second, connector)
                JSONObject()
                    .put("registered", true)
                    .put("id", record.connectorId)
                    .put("name", record.payload.optString("name"))
                    .put("pluginId", record.pluginId)
                    .put("owner", record.ownerId)
            }
            "connectors.unregister" -> {
                val owner = requireAuthorized(ownerId, pluginId, PluginCapability.SIDECAR_PLUGIN)
                val id = requireParam(params, "id").take(120)
                JSONObject().put("removed", EtaSidecarHostRegistry.unregisterConnector(owner.first, owner.second, id))
            }
            else -> throw EtaSidecarHostBridgeException("HOST_METHOD_UNKNOWN", "unknown host method: $method")
        }
    }

    private fun buildSnapshot(): JSONObject {
        val skills = JSONArray()
        for (meta in catalog.listSkills().take(MAX_SNAPSHOT_SKILLS)) {
            val copy = JSONObject(meta.toString())
            val id = meta.optString("id")
            if (id.isNotBlank()) {
                val detail = runCatching { catalog.readSkill(id) }.getOrNull()
                if (detail != null) {
                    val body = detail.optString("body")
                    if (body.isNotBlank()) copy.put("body", body.take(MAX_SNAPSHOT_SKILL_BODY))
                    val references = detail.optJSONArray("references")
                    if (references != null) copy.put("references", references)
                }
            }
            skills.put(copy)
        }
        val agents = JSONArray()
        for (meta in catalog.listAgents().take(MAX_SNAPSHOT_AGENTS)) {
            val copy = JSONObject(meta.toString())
            val id = meta.optString("id")
            if (id.isNotBlank()) {
                val detail = runCatching { catalog.readAgent(id) }.getOrNull()
                val prompt = detail?.optString("prompt").orEmpty()
                if (prompt.isNotBlank()) copy.put("prompt", prompt.take(MAX_SNAPSHOT_AGENT_PROMPT))
            }
            agents.put(copy)
        }
        val sessions = JSONArray()
        catalog.listSessions().take(MAX_SNAPSHOT_SESSIONS).forEach { sessions.put(it) }
        val mcpServers = JSONArray()
        catalog.listMcpServers().take(MAX_SNAPSHOT_MCP_SERVERS).forEach { mcpServers.put(it) }
        return JSONObject()
            .put("host", catalog.hostInfo())
            .put("skills", skills)
            .put("agents", agents)
            .put("sessions", sessions)
            .put("mcpServers", mcpServers)
    }

    private fun requireAuthorized(ownerId: String?, pluginId: String?, capability: String): Pair<String, String> {
        val owner = ownerId?.trim().orEmpty()
        val plugin = pluginId?.trim().orEmpty()
        if (owner.isEmpty() || plugin.isEmpty()) {
            throw EtaSidecarHostBridgeException("HOST_CALL_FORBIDDEN", "host write requires plugin identity")
        }
        if (!authorize(owner, plugin, capability)) {
            throw EtaSidecarHostBridgeException("HOST_CALL_FORBIDDEN", "plugin $owner/$plugin lacks $capability")
        }
        return owner to plugin
    }

    private fun requireParam(params: JSONObject, key: String): String {
        val value = params.optString(key).trim()
        require(value.isNotEmpty()) { "$key is required" }
        return value
    }

    companion object {
        const val MAX_PAYLOAD_BYTES = 1024 * 1024
        const val MAX_RESULT_BYTES = 4 * 1024 * 1024
        private const val MAX_SNAPSHOT_SKILLS = 24
        private const val MAX_SNAPSHOT_SKILL_BODY = 16_000
        private const val MAX_SNAPSHOT_AGENTS = 32
        private const val MAX_SNAPSHOT_AGENT_PROMPT = 4_000
        private const val MAX_SNAPSHOT_SESSIONS = 64
        private const val MAX_SNAPSHOT_MCP_SERVERS = 64
        private val METHOD_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9._-]{0,63}$")

        private fun failureJson(code: String, message: String): JSONObject = JSONObject()
            .put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message))

        private fun failure(code: String, message: String): String = failureJson(code, message).toString()
    }
}

/** 极简回环 HTTP/1.1 服务：只接受带令牌的 POST /host，单请求即关闭连接，不引入 Android 外部依赖。 */
internal class EtaSidecarHostBridgeServer(
    private val dispatcher: EtaSidecarHostBridgeDispatcher,
    private val token: String,
) : Closeable {
    private val running = AtomicBoolean(false)
    @Volatile private var serverSocket: ServerSocket? = null
    private var executor: ExecutorService? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    fun start(): Int {
        require(token.length >= 16) { "host bridge token is too short" }
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16)
        serverSocket = socket
        running.set(true)
        executor = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "eta-sidecar-host-bridge").apply { isDaemon = true }
        }
        Thread({ acceptLoop(socket) }, "eta-sidecar-host-bridge-accept").apply { isDaemon = true }.start()
        return socket.localPort
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (error: SocketException) {
                if (!running.get()) break
                continue
            } catch (_: Throwable) {
                if (!running.get()) break
                continue
            }
            val pool = executor
            if (pool == null || pool.isShutdown) {
                runCatching { client.close() }
                break
            }
            runCatching { pool.execute { handleClient(client) } }.onFailure { runCatching { client.close() } }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            handleClientUnsafe(client)
        } catch (_: IOException) {
            // 侧车提前断开连接（Broken pipe / reset / timeout）属于正常竞态，不能冒泡成未捕获崩溃。
            runCatching { client.close() }
        }
    }

    private fun handleClientUnsafe(client: Socket) {
        client.use { socket ->
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val headerText = readHeaders(input) ?: return
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            val method = requestLine.getOrNull(0).orEmpty()
            val path = requestLine.getOrNull(1).orEmpty().substringBefore('?')
            val headers = HashMap<String, String>()
            for (line in lines.drop(1)) {
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            if (method != "POST" || path != "/host") {
                writeJson(socket, 404, errorEnvelope("HOST_NOT_FOUND", "not found"))
                return
            }
            val provided = headers["x-eta-host-token"].orEmpty()
            if (!MessageDigest.isEqual(provided.toByteArray(Charsets.UTF_8), token.toByteArray(Charsets.UTF_8))) {
                writeJson(socket, 401, errorEnvelope("HOST_UNAUTHORIZED", "invalid host callback token"))
                return
            }
            val length = headers["content-length"]?.toIntOrNull()
            if (length == null || length <= 0) {
                writeJson(socket, 411, errorEnvelope("HOST_PAYLOAD_INVALID", "content-length is required"))
                return
            }
            if (length > MAX_REQUEST_BYTES) {
                writeJson(socket, 413, errorEnvelope("HOST_PAYLOAD_TOO_LARGE", "request body exceeds limit"))
                return
            }
            val body = readFully(input, length) ?: return
            val request = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull()
            if (request == null) {
                writeJson(socket, 400, errorEnvelope("HOST_PAYLOAD_INVALID", "request must be a JSON object"))
                return
            }
            val rpcMethod = request.optString("method").trim()
            val params = when {
                !request.has("params") || request.isNull("params") -> JSONObject()
                request.optJSONObject("params") != null -> request.getJSONObject("params")
                else -> {
                    writeJson(socket, 400, errorEnvelope("HOST_PAYLOAD_INVALID", "params must be a JSON object"))
                    return
                }
            }
            val envelope = runCatching {
                dispatcher.handle(
                    method = rpcMethod,
                    params = params,
                    pluginId = headers["x-eta-plugin-id"],
                    ownerId = headers["x-eta-plugin-owner"],
                )
            }.getOrElse { error ->
                errorEnvelope("HOST_SERVICE_FAILED", error.message?.take(240) ?: "host bridge failed")
            }
            writeJson(socket, 200, envelope)
        }
    }

    private fun readHeaders(input: InputStream): String? {
        val bytes = ArrayList<Byte>(256)
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (bytes.size < MAX_HEADER_BYTES) {
            val next = input.read()
            if (next < 0) return null
            bytes.add(next.toByte())
            if (next.toByte() == terminator[matched]) {
                matched += 1
                if (matched == terminator.size) {
                    val array = bytes.toByteArray()
                    return String(array, 0, array.size - terminator.size, Charsets.ISO_8859_1)
                }
            } else {
                matched = if (next.toByte() == terminator[0]) 1 else 0
            }
        }
        return null
    }

    private fun readFully(input: InputStream, length: Int): ByteArray? {
        val buffer = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buffer, offset, length - offset)
            if (read < 0) return null
            offset += read
        }
        return buffer
    }

    private fun writeJson(socket: Socket, status: Int, body: String) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val reason = when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            411 -> "Length Required"
            413 -> "Payload Too Large"
            else -> "Internal Server Error"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(payload.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        val output = socket.getOutputStream()
        output.write(header)
        output.write(payload)
        output.flush()
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { executor?.shutdownNow() }
        executor = null
    }

    private fun errorEnvelope(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
        .toString()

    private companion object {
        const val MAX_HEADER_BYTES = 16 * 1024
        const val MAX_REQUEST_BYTES = 1024 * 1024
        const val SOCKET_TIMEOUT_MS = 15_000
    }
}

/** Android 主内核侧的回调端点持有者；与内置 Node 侧车同进程生命周期。 */
internal object EtaSidecarHostBridge {
    data class Endpoint(val callbackUrl: String, val port: Int, val token: String)

    private val lock = Any()
    private var server: EtaSidecarHostBridgeServer? = null
    private var endpoint: Endpoint? = null

    fun ensureStarted(context: Context): Endpoint = synchronized(lock) {
        endpoint?.let { return it }
        val app = context.applicationContext
        val freshToken = ByteArray(32).also { SecureRandom().nextBytes(it) }
            .joinToString("") { byte -> "%02x".format(byte) }
        val dispatcher = EtaSidecarHostBridgeDispatcher(AndroidSidecarHostCatalog(app))
        EtaSidecarHostRegistry.clear()
        val created = EtaSidecarHostBridgeServer(dispatcher, freshToken)
        val port = created.start()
        server = created
        val ready = Endpoint(callbackUrl = "http://127.0.0.1:$port/host", port = port, token = freshToken)
        endpoint = ready
        ready
    }

    fun stop() {
        synchronized(lock) {
            runCatching { server?.close() }
            server = null
            endpoint = null
            EtaSidecarHostRegistry.clear()
        }
    }

    fun clearRegistrations() {
        EtaSidecarHostRegistry.clear()
    }

    fun isRunning(): Boolean = synchronized(lock) { server != null }
}
