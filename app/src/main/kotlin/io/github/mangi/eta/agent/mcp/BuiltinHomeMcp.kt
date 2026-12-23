package io.github.mangi.eta.agent.mcp

import android.content.Context
import io.github.mangi.eta.agent.device.StandardSsh
import io.github.mangi.eta.agent.home.HomePlatformException
import io.github.mangi.eta.agent.home.TuyaHomeProvider
import io.github.mangi.eta.data.model.HomeCapability
import io.github.mangi.eta.data.model.HomeDevice
import io.github.mangi.eta.data.model.HomePlatform
import io.github.mangi.eta.data.model.HomePlatformAccount
import io.github.mangi.eta.data.model.SshAuth
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.DeviceSpaceRepository
import io.github.mangi.eta.data.repository.HomeDeviceRepository
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.screens.device.HomePlatformBrand
import io.github.mangi.eta.ui.screens.device.HomePlatformCatalog
import io.github.mangi.eta.ui.screens.device.localFirst
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 内置家居设备 MCP：把设备空间的涂鸦 / Home Assistant 设备直接交给 Agent。
 *
 * 只暴露三个工具：列设备、读实时状态、控制。控制必须由模型显式传 confirm=true，
 * 也就是先向用户确认；这比只依赖 destructive 提示更硬。
 */
internal object BuiltinHomeMcp {
    const val SERVER_ID = "builtin-home-mcp"
    const val URL = "builtin://home"
    const val SERVER_NAME = "Home devices"
    const val PROTOCOL_VERSION = "2025-06-18"

    const val USAGE_NOTE =
        "Home devices come from the device space (Tuya and Home Assistant). " +
            "Use home_list_devices to find the device id, home_get_state to read live values, " +
            "and home_control to change one capability. Always ask the user before calling " +
            "home_control and pass confirm=true only after they agree. " +
            "For setup use device_search_integrations and device_describe_integration; to add a " +
            "platform use device_connect_tuya or device_connect_ha, then device_list_accounts or " +
            "device_sync_account. SSH uses device_add_ssh_host and device_ssh_exec. " +
            "Every mutating device_* tool rejects calls without confirm=true. If this runtime " +
            "exposes MCP tools through mcp_tools/mcp_call, use the same names there."

    val TOOLS: List<McpToolDefinition> = listOf(
        tool(
            name = "home_list_devices",
            title = "List home devices",
            description = "List Tuya and Home Assistant devices cached in the device space. " +
                "Each row has id, name, platform, category, online and a short capability summary. " +
                "If the cache is empty this refreshes every connected account first.",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put(
                            "platform",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Optional platform filter: tuya or home_assistant"),
                        )
                        .put(
                            "query",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "Optional name or category keyword"),
                        ),
                ),
            readOnly = true,
        ),
        tool(
            name = "home_get_state",
            title = "Read home device state",
            description = "Read the live capabilities and values of one home device by device id. " +
                "Call this before controlling so you use current keys and values.",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject().put(
                        "device_id",
                        JSONObject().put("type", "string").put("description", "Device id from home_list_devices"),
                    ),
                )
                .put("required", JSONArray().put("device_id")),
            readOnly = true,
        ),
        tool(
            name = "home_control",
            title = "Control home device",
            description = "Change one capability of a home device, then read the device back. " +
                "Ask the user first. confirm=true is mandatory; without it the call is rejected. " +
                "Use capability keys and allowed values returned by home_get_state. " +
                "Locks, vacuum actions and cover positions are user-visible actions: explain them before sending.",
            schema = JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    JSONObject()
                        .put("device_id", JSONObject().put("type", "string").put("description", "Device id"))
                        .put("capability", JSONObject().put("type", "string").put("description", "Capability key such as power, temperature, hvac_mode, brightness"))
                        .put(
                            "value",
                            JSONObject()
                                .put("type", "string")
                                .put("description", "New value as text: true/false, a number, or one of the enum options"),
                        )
                        .put(
                            "confirm",
                            JSONObject()
                                .put("type", "boolean")
                                .put("description", "Set true only after the user explicitly agreed to this change"),
                        ),
                )
                .put("required", JSONArray().put("device_id").put("capability").put("value").put("confirm")),
            readOnly = false,
        ),
        tool(
            name = "device_search_integrations",
            title = "Search integration catalog",
            description = "Search the 79-brand Tuya/Home Assistant setup catalog by keyword or product category. " +
                "Use it to explain how a brand is connected before touching an account.",
            schema = schema(
                JSONObject()
                    .put("query", JSONObject().put("type", "string").put("description", "Brand, integration or product keyword"))
                    .put("use_case", JSONObject().put("type", "string").put("description", "Optional: home, vehicle, wearable, camera, av, security, printer")),
            ),
            readOnly = true,
        ),
        tool(
            name = "device_describe_integration",
            title = "Describe integration",
            description = "Show one brand's access path, docs, repository and token page.",
            schema = schema(
                JSONObject().put("id", JSONObject().put("type", "string").put("description", "Brand id from device_search_integrations")),
                "id",
            ),
            readOnly = true,
        ),
        tool(
            name = "device_list_accounts",
            title = "List platform accounts",
            description = "List connected Tuya/Home Assistant accounts without any secrets.",
            schema = schema(JSONObject()),
            readOnly = true,
        ),
        tool(
            name = "device_connect_tuya",
            title = "Connect Tuya",
            description = "Add a Tuya IoT cloud account, verify it and import its devices. Ask the user first; " +
                "confirm=true is mandatory. Credentials go to the app keystore and are never returned.",
            schema = schema(
                JSONObject()
                    .put("access_id", JSONObject().put("type", "string").put("description", "Tuya IoT Access ID"))
                    .put("access_secret", JSONObject().put("type", "string").put("description", "Tuya IoT Access Secret"))
                    .put("region", JSONObject().put("type", "string").put("description", "cn, us, eu or in; default cn"))
                    .put("name", JSONObject().put("type", "string").put("description", "Optional account display name"))
                    .put("confirm", JSONObject().put("type", "boolean").put("description", "True only after user agreement")),
                "access_id", "access_secret", "confirm",
            ),
            readOnly = false,
        ),
        tool(
            name = "device_connect_ha",
            title = "Connect Home Assistant",
            description = "Add a Home Assistant instance, verify it and import its entities. Ask the user first; " +
                "confirm=true is mandatory. The token goes to the app keystore.",
            schema = schema(
                JSONObject()
                    .put("url", JSONObject().put("type", "string").put("description", "Instance URL, e.g. http://192.168.1.10:8123"))
                    .put("token", JSONObject().put("type", "string").put("description", "Long-lived access token"))
                    .put("insecure_tls", JSONObject().put("type", "boolean").put("description", "Allow a self-signed HTTPS certificate"))
                    .put("name", JSONObject().put("type", "string").put("description", "Optional account display name"))
                    .put("confirm", JSONObject().put("type", "boolean").put("description", "True only after user agreement")),
                "url", "token", "confirm",
            ),
            readOnly = false,
        ),
        tool(
            name = "device_sync_account",
            title = "Sync platform account",
            description = "Refresh one connected account and return the device count.",
            schema = schema(
                JSONObject().put("account_id", JSONObject().put("type", "string").put("description", "Account id from device_list_accounts")),
                "account_id",
            ),
            readOnly = true,
        ),
        tool(
            name = "device_add_ssh_host",
            title = "Add SSH host",
            description = "Add a standard SSH host with password or private key. Ask the user first; " +
                "confirm=true is mandatory. The secret is stored in the keystore.",
            schema = schema(
                JSONObject()
                    .put("name", JSONObject().put("type", "string").put("description", "Optional display name"))
                    .put("host", JSONObject().put("type", "string").put("description", "Hostname or IP"))
                    .put("port", JSONObject().put("type", "integer").put("description", "Default 22"))
                    .put("user", JSONObject().put("type", "string").put("description", "SSH user"))
                    .put("password", JSONObject().put("type", "string").put("description", "Password; leave empty when using a key"))
                    .put("private_key", JSONObject().put("type", "string").put("description", "PEM private key; takes precedence over password"))
                    .put("confirm", JSONObject().put("type", "boolean").put("description", "True only after user agreement")),
                "host", "user", "confirm",
            ),
            readOnly = false,
        ),
        tool(
            name = "device_ssh_exec",
            title = "Run SSH command",
            description = "Run one command on a saved SSH host. Ask the user first; confirm=true is mandatory. " +
                "The host fingerprint must be trusted in the device space first.",
            schema = schema(
                JSONObject()
                    .put("host_id", JSONObject().put("type", "string").put("description", "SSH host id"))
                    .put("command", JSONObject().put("type", "string").put("description", "Shell command to run"))
                    .put("timeout_ms", JSONObject().put("type", "integer").put("description", "3000-60000; default 20000"))
                    .put("confirm", JSONObject().put("type", "boolean").put("description", "True only after user agreement")),
                "host_id", "command", "confirm",
            ),
            readOnly = false,
        ),
    )

    suspend fun seedIfNeeded(context: Context) {
        // 设备工具已改为原生工具目录，不再注册成 MCP 服务器。
        // 旧版本留下的 builtin-home-mcp 要删掉，否则它会继续出现在 MCP 目录里并造成重复。
        if (McpServerRepository.serverById(SERVER_ID) != null) {
            McpServerRepository.delete(SERVER_ID)
        }
    }

    internal fun call(toolName: String, arguments: JSONObject): JSONObject = when (toolName) {
        "home_list_devices" -> listDevices(arguments)
        "home_get_state" -> getState(arguments)
        "home_control" -> control(arguments)
        "device_search_integrations" -> searchIntegrations(arguments)
        "device_describe_integration" -> describeIntegration(arguments)
        "device_list_accounts" -> listAccounts(arguments)
        "device_connect_tuya" -> connectTuya(arguments)
        "device_connect_ha" -> connectHomeAssistant(arguments)
        "device_sync_account" -> syncAccount(arguments)
        "device_add_ssh_host" -> addSshHost(arguments)
        "device_ssh_exec" -> runSshCommand(arguments)
        else -> failure("UNKNOWN_TOOL", "未知的家居工具：$toolName")
    }

    private fun listDevices(arguments: JSONObject): JSONObject = runBlocking {
        var devices = HomeDeviceRepository.devices()
        if (devices.isEmpty()) {
            devices = HomeDeviceRepository.accounts().flatMap { account ->
                runCatching { HomeDeviceRepository.refreshAccount(account.id) }.getOrElse { emptyList() }
            }
        }
        val platform = arguments.optString("platform").lowercase()
        val query = arguments.optString("query").lowercase()
        val filtered = devices.filter { device ->
            (platform.isBlank() || device.platform.name.lowercase() == platform ||
                (platform == "home_assistant" && device.platform.name == "HOME_ASSISTANT")) &&
                (query.isBlank() || device.name.lowercase().contains(query) ||
                    device.category.name.lowercase().contains(query))
        }
        val array = JSONArray()
        filtered.forEach { device -> array.put(deviceJson(device)) }
        JSONObject()
            .put("ok", true)
            .put("count", array.length())
            .put("devices", array)
    }

    private fun getState(arguments: JSONObject): JSONObject = runBlocking {
        val id = arguments.optString("device_id")
        if (id.isBlank()) return@runBlocking failure("INVALID_ARGUMENT", "device_id 不能为空")
        try {
            val device = HomeDeviceRepository.refreshDevice(id)
            JSONObject().put("ok", true).put("device", deviceJson(device))
        } catch (error: HomePlatformException) {
            BuiltinHomeMcp.failure(error.code, error.message ?: "读取失败")
        } catch (error: Throwable) {
            BuiltinHomeMcp.failure("HOME_READ_FAILED", error.message ?: "读取失败")
        }
    }

    private fun control(arguments: JSONObject): JSONObject = runBlocking {
        val id = arguments.optString("device_id")
        val capability = arguments.optString("capability")
        val value = valueText(arguments.opt("value"))
        if (!arguments.optBoolean("confirm", false)) {
            return@runBlocking failure(
                "CONFIRMATION_REQUIRED",
                "控制设备前必须先征得用户同意，确认后再以 confirm=true 调用",
            )
        }
        if (id.isBlank() || capability.isBlank()) {
            return@runBlocking failure("INVALID_ARGUMENT", "device_id 与 capability 不能为空")
        }
        try {
            val device = HomeDeviceRepository.control(id, capability, value)
            JSONObject().put("ok", true).put("device", deviceJson(device))
        } catch (error: HomePlatformException) {
            BuiltinHomeMcp.failure(error.code, error.message ?: "控制失败")
        } catch (error: Throwable) {
            BuiltinHomeMcp.failure("HOME_CONTROL_FAILED", error.message ?: "控制失败")
        }
    }

    // ------------------------------------------------- on-demand capabilities

    private fun schema(properties: JSONObject, vararg required: String): JSONObject {
        val result = JSONObject().put("type", "object").put("properties", properties)
        if (required.isNotEmpty()) {
            result.put("required", JSONArray(required.toList()))
        }
        return result
    }

    private fun confirmFailure(arguments: JSONObject): JSONObject? =
        if (arguments.optBoolean("confirm", false)) {
            null
        } else {
            failure(
                "CONFIRMATION_REQUIRED",
                "这个操作会改动设备或凭据，先征得用户同意，再以 confirm=true 调用",
            )
        }

    private fun searchIntegrations(arguments: JSONObject): JSONObject {
        val query = arguments.optString("query").trim().lowercase()
        val useCase = arguments.optString("use_case").trim().uppercase()
        val brands = HomePlatformCatalog.brands.filter { brand ->
            val text = buildString {
                append(brand.name).append(' ')
                append(brand.integrationName).append(' ')
                brand.products.forEach { append(it.name).append(' ') }
            }.lowercase()
            (query.isBlank() || text.contains(query)) &&
                (useCase.isBlank() || brand.products.any { it.name == useCase })
        }.take(40)
        val array = JSONArray()
        brands.forEach { brand -> array.put(brandJson(brand)) }
        return JSONObject().put("ok", true).put("count", array.length()).put("brands", array)
    }

    private fun describeIntegration(arguments: JSONObject): JSONObject {
        val id = arguments.optString("id").trim()
        val brand = HomePlatformCatalog.brand(id)
            ?: return failure("BRAND_NOT_FOUND", "未知品牌：$id")
        return JSONObject().put("ok", true).put("brand", brandJson(brand))
    }

    private fun brandJson(brand: HomePlatformBrand): JSONObject =
        JSONObject()
            .put("id", brand.id)
            .put("name", brand.name)
            .put("path", brand.path.name.lowercase())
            .put("integration", brand.integrationName)
            .put("products", JSONArray(brand.products.map { it.name.lowercase() }))
            .put("docs_url", brand.docsUrl)
            .put("repo_url", brand.repoUrl)
            .put("token_url", brand.tokenUrl)
            .put("min_ha_version", brand.minHaVersion)
            .put("local_first", brand.localFirst)
            .put("domestic", brand.domestic)

    private fun listAccounts(arguments: JSONObject): JSONObject = runBlocking {
        val array = JSONArray()
        HomeDeviceRepository.accounts().forEach { account -> array.put(accountJson(account)) }
        JSONObject().put("ok", true).put("count", array.length()).put("accounts", array)
    }

    private fun connectTuya(arguments: JSONObject): JSONObject {
        confirmFailure(arguments)?.let { return it }
        val accessId = arguments.optString("access_id").trim()
        val accessSecret = arguments.optString("access_secret").trim()
        if (accessId.isBlank() || accessSecret.isBlank()) {
            return failure("INVALID_ARGUMENT", "access_id 与 access_secret 不能为空")
        }
        val region = arguments.optString("region").trim().lowercase().ifBlank { "cn" }
        val account = HomePlatformAccount(
            id = UUID.randomUUID().toString(),
            platform = HomePlatform.TUYA,
            name = arguments.optString("name").trim().ifBlank { "Tuya" },
            endpoint = TuyaHomeProvider.endpointFor(region),
            clientId = accessId,
            region = region,
        )
        val saved = runBlocking { HomeDeviceRepository.addAccount(account, accessSecret) }
        return JSONObject().put("ok", true).put("account", accountJson(saved))
    }

    private fun connectHomeAssistant(arguments: JSONObject): JSONObject {
        confirmFailure(arguments)?.let { return it }
        val url = arguments.optString("url").trim()
        val token = arguments.optString("token").trim()
        if (url.isBlank() || token.isBlank()) {
            return failure("INVALID_ARGUMENT", "url 与 token 不能为空")
        }
        val account = HomePlatformAccount(
            id = UUID.randomUUID().toString(),
            platform = HomePlatform.HOME_ASSISTANT,
            name = arguments.optString("name").trim().ifBlank { "Home Assistant" },
            endpoint = url,
            insecureTls = arguments.optBoolean("insecure_tls", false),
        )
        val saved = runBlocking { HomeDeviceRepository.addAccount(account, token) }
        return JSONObject().put("ok", true).put("account", accountJson(saved))
    }

    private fun syncAccount(arguments: JSONObject): JSONObject {
        val accountId = arguments.optString("account_id").trim()
        if (accountId.isBlank()) return failure("INVALID_ARGUMENT", "account_id 不能为空")
        val devices = runBlocking { HomeDeviceRepository.refreshAccount(accountId) }
        return JSONObject().put("ok", true).put("count", devices.size)
    }

    private fun addSshHost(arguments: JSONObject): JSONObject {
        confirmFailure(arguments)?.let { return it }
        val host = arguments.optString("host").trim()
        val user = arguments.optString("user").trim()
        val password = arguments.optString("password")
        val privateKey = arguments.optString("private_key")
        if (host.isBlank() || user.isBlank()) {
            return failure("INVALID_ARGUMENT", "host 与 user 不能为空")
        }
        if (password.isBlank() && privateKey.isBlank()) {
            return failure("INVALID_ARGUMENT", "password 与 private_key 至少填一个")
        }
        val auth = if (privateKey.isNotBlank()) SshAuth.KEY else SshAuth.PASSWORD
        val port = arguments.optInt("port", 22).coerceIn(1, 65_535)
        val saved = runBlocking {
            DeviceSpaceRepository.addSshHost(
                name = arguments.optString("name"),
                host = host,
                port = port,
                user = user,
                auth = auth,
                secret = if (auth == SshAuth.KEY) privateKey else password,
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("id", saved.id)
            .put("name", saved.name)
            .put("host", saved.host)
            .put("port", saved.port)
            .put("user", saved.user)
            .put("auth", saved.auth.name.lowercase())
    }

    private fun runSshCommand(arguments: JSONObject): JSONObject {
        confirmFailure(arguments)?.let { return it }
        val hostId = arguments.optString("host_id").trim()
        val command = arguments.optString("command").trim()
        if (hostId.isBlank() || command.isBlank()) {
            return failure("INVALID_ARGUMENT", "host_id 与 command 不能为空")
        }
        val timeoutMs = arguments.optInt("timeout_ms", 20_000).coerceIn(3_000, 60_000)
        val host = runBlocking { DeviceSpaceRepository.sshHost(hostId) }
            ?: return failure("SSH_HOST_NOT_FOUND", "SSH 主机不存在：$hostId")
        if (host.fingerprint == null) {
            return failure(
                "SSH_HOST_UNTRUSTED",
                "先在设备空间打开这台主机并确认主机指纹，之后才能由 Agent 执行命令",
            )
        }
        val client = StandardSsh(
            host = host,
            password = DeviceSpaceRepository.sshPassword(hostId),
            privateKeyPem = DeviceSpaceRepository.privateKey(hostId),
        )
        return try {
            client.connect()
            val stdout = StringBuilder()
            val stderr = StringBuilder()
            val executor = Executors.newSingleThreadExecutor()
            val future = executor.submit<Int> {
                client.exec(command) { text, isError ->
                    (if (isError) stderr else stdout).append(text)
                }
            }
            val code = try {
                future.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            } catch (timeout: TimeoutException) {
                client.close()
                future.cancel(true)
                return failure("SSH_TIMEOUT", "命令超过 ${timeoutMs}ms 未结束")
            } finally {
                executor.shutdownNow()
            }
            JSONObject()
                .put("ok", true)
                .put("exit_code", code)
                .put("stdout", clip(stdout.toString()))
                .put("stderr", clip(stderr.toString()))
        } catch (error: Throwable) {
            failure("SSH_EXEC_FAILED", error.message ?: error.javaClass.simpleName)
        } finally {
            client.close()
        }
    }

    private fun clip(text: String): String =
        if (text.length <= MAX_OUTPUT_CHARS) text else text.take(MAX_OUTPUT_CHARS) + "\n…(truncated)"

    private fun accountJson(account: HomePlatformAccount): JSONObject =
        JSONObject()
            .put("id", account.id)
            .put("name", account.name)
            .put("platform", account.platform.name.lowercase())
            .put("endpoint", account.endpoint)
            .put("device_count", account.deviceCount)
            .put("last_error", account.lastError ?: "")

    private fun deviceJson(device: HomeDevice): JSONObject {
        val capabilities = JSONArray()
        device.capabilities.forEach { capability ->
            capabilities.put(capabilityJson(capability))
        }
        return JSONObject()
            .put("id", device.id)
            .put("name", device.name)
            .put("platform", device.platform.name.lowercase())
            .put("category", device.category.name.lowercase())
            .put("room", device.room)
            .put("online", device.online)
            .put("capabilities", capabilities)
    }

    private fun capabilityJson(capability: HomeCapability): JSONObject {
        val json = JSONObject()
            .put("key", capability.key)
            .put("label", capability.label)
            .put("kind", capability.kind.name.lowercase())
            .put("value", capability.value)
            .put("writable", capability.writable)
        if (capability.unit.isNotBlank()) json.put("unit", capability.unit)
        capability.min?.let { json.put("min", it) }
        capability.max?.let { json.put("max", it) }
        capability.step?.let { json.put("step", it) }
        if (capability.options.isNotEmpty()) {
            json.put("options", JSONArray(capability.options))
        }
        return json
    }

    private fun valueText(raw: Any?): String = when (raw) {
        null, JSONObject.NULL -> ""
        is Boolean -> raw.toString()
        is Number -> {
            val double = raw.toDouble()
            if (double % 1.0 == 0.0) double.toLong().toString() else double.toString()
        }
        else -> raw.toString()
    }

    private const val MAX_OUTPUT_CHARS = 20_000

    fun failure(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("code", code).put("message", message)

    private fun tool(
        name: String,
        title: String,
        description: String,
        schema: JSONObject,
        readOnly: Boolean,
    ) = McpToolDefinition(
        name = name,
        title = title,
        description = description,
        inputSchemaJson = schema.toString(),
        readOnlyHint = readOnly,
        destructiveHint = !readOnly,
        idempotentHint = readOnly,
        openWorldHint = true,
    )
}

/** 进程内客户端：目录静态，调用直接落 [HomeDeviceRepository]。 */
internal class BuiltinHomeMcpClient : McpClient {
    override fun discoverTools(): McpToolDiscovery = McpToolDiscovery(
        protocolVersion = BuiltinHomeMcp.PROTOCOL_VERSION,
        tools = BuiltinHomeMcp.TOOLS,
        cacheTtlMs = null,
        instructions = BuiltinHomeMcp.USAGE_NOTE,
    )

    override fun callTool(tool: McpToolDefinition, arguments: JSONObject): JSONObject {
        val payload = runCatching { BuiltinHomeMcp.call(tool.name, arguments) }
            .getOrElse { error ->
                BuiltinHomeMcp.failure(
                    "HOME_TOOL_FAILED",
                    error.message ?: error.javaClass.simpleName,
                )
            }
        val failed = !payload.optBoolean("ok", true)
        return JSONObject()
            .put(
                "content",
                JSONArray().put(JSONObject().put("type", "text").put("text", payload.toString())),
            )
            .put("isError", failed)
    }

    override fun close() = Unit
}
