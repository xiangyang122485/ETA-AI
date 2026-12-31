package io.github.mangi.eta.ui.screens.mcp

import android.app.Activity
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.auth.MicrosoftDeviceCode
import io.github.mangi.eta.agent.auth.MicrosoftGraphAuth
import io.github.mangi.eta.agent.mcp.BuiltinQqMcp
import io.github.mangi.eta.agent.mcp.server.EtaMcpServerHost
import io.github.mangi.eta.agent.mcp.McpCommandLine
import io.github.mangi.eta.agent.mcp.McpCustomHeaders
import io.github.mangi.eta.agent.mcp.McpOAuth
import io.github.mangi.eta.agent.mcp.McpOAuthCredential
import io.github.mangi.eta.agent.mcp.McpOAuthException
import io.github.mangi.eta.agent.mcp.McpServerManager
import io.github.mangi.eta.agent.mcp.validateMcpEndpoint
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.data.model.McpAuthorizationType
import io.github.mangi.eta.data.model.McpProcessHost
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.McpExecutionEnvironmentOption
import io.github.mangi.eta.data.model.QqBotMode
import io.github.mangi.eta.data.model.QqBotSettings
import io.github.mangi.eta.data.repository.QqBotRepository
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.model.McpToolDefinition
import io.github.mangi.eta.data.model.McpTransportKind
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.data.repository.endpointKey
import io.github.mangi.eta.ui.components.PreferenceGroupItem
import io.github.mangi.eta.ui.components.EtaWindowSpinnerPreference
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.markdown.MarkdownTone
import io.github.mangi.eta.ui.markdown.StaticMarkdown
import io.github.mangi.eta.ui.navigation.AppRoute
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.ui.screens.tools.GroupBatchTogglePill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.BasicComponentDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownItem
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.rememberDraftTextFieldState
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.TopBarActionButton
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassSegmentedTabRow
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.glass.Add
import top.yukonga.miuix.kmp.icon.glass.Refresh
import io.github.mangi.eta.ui.screens.mcp.McpConnectorEntry
import io.github.mangi.eta.ui.screens.mcp.McpCredentialMethod
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCategory
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCatalog
import io.github.mangi.eta.ui.screens.mcp.McpConnectorAuth
import io.github.mangi.eta.ui.screens.mcp.McpKeyValueFields
import io.github.mangi.eta.ui.screens.mcp.McpKeyValueField
import io.github.mangi.eta.ui.screens.mcp.credentialMethodFor
import io.github.mangi.eta.ui.screens.mcp.EmailLoginMethod
import io.github.mangi.eta.ui.screens.mcp.McpCredentialDraft
import io.github.mangi.eta.ui.screens.mcp.CredentialDraftError
import io.github.mangi.eta.ui.screens.mcp.buildMcpCredentialDraft
import io.github.mangi.eta.ui.screens.mcp.McpConnectorCatalogPage
import io.github.mangi.eta.ui.screens.mcp.McpConnectorTemplates


@Composable
internal fun McpServersScreen(
    onNavigate: (AppRoute) -> Unit,
    onBack: () -> Unit,
    startInCatalog: Boolean = false,
    catalogIsRoot: Boolean = false,
    initialConnectorId: String? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val servers by remember { McpServerRepository.serversFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val registeredMcpHosts = EtaKernel.mcpExecutionEnvironmentOptions()
    val processHostOptions = remember(registeredMcpHosts, resources) {
        registeredMcpHosts.map { option ->
            val label = when (option.id) {
                "android" -> resources.getString(R.string.mcp_process_host_native)
                "linux" -> resources.getString(R.string.mcp_process_host_linux)
                else -> option.label
            }
            McpProcessHostChoice(
                id = option.id,
                label = label,
                aliases = option.aliases,
                available = true,
                defaultForCommands = option.defaultForCommands,
                preferredExecutables = option.preferredExecutables,
            )
        }.ifEmpty {
            listOf(
                McpProcessHostChoice(
                    id = McpProcessHost.NATIVE,
                    label = resources.getString(R.string.mcp_process_host_native),
                    available = false,
                ),
            )
        }
    }
    var showAdd by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var command by remember { mutableStateOf("") }
    var environment by remember { mutableStateOf("") }
    var headersText by remember { mutableStateOf("") }
    var credentialIndex by rememberSaveable { mutableStateOf(0) }
    // 密钥类输入不进 rememberSaveable：保存态可能被系统落盘，凭证只留在本页面内存里。
    var urlKeyName by remember { mutableStateOf("") }
    var urlKeyValue by remember { mutableStateOf("") }
    var basicUser by remember { mutableStateOf("") }
    var basicPassword by remember { mutableStateOf("") }
    var connectorIndex by rememberSaveable { mutableStateOf(0) }
    var transportIndex by rememberSaveable { mutableStateOf(0) }
    var processHostId by rememberSaveable {
        mutableStateOf(defaultProcessHostId("", processHostOptions))
    }
    val formProcessHostChoices = processHostChoices(processHostOptions, processHostId)
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var jsonText by remember { mutableStateOf("") }
    var jsonError by remember { mutableStateOf<String?>(null) }
    val formScroll = rememberScrollState()
    // 报错落在表单末尾；不自动滚过去，用户点完添加会以为没反应。
    LaunchedEffect(error) {
        if (error != null) {
            withFrameNanos { }
            formScroll.animateScrollTo(formScroll.maxValue)
        }
    }
    var catalogOpen by remember { mutableStateOf(startInCatalog) }
    var catalogHintRes by remember { mutableStateOf<Int?>(null) }
    var catalogHintText by remember { mutableStateOf<String?>(null) }
    // 从连接器市场点进来的这一条带着它自己的最佳配置；表单只留真正需要用户补的那几格。
    var presetEntryId by rememberSaveable { mutableStateOf<String?>(null) }
    var oauthRunning by remember { mutableStateOf(false) }
    var oauthStageRes by remember { mutableStateOf(R.string.mcp_catalog_oauth_preparing) }
    var oauthEntryName by remember { mutableStateOf("") }
    var oauthFailure by remember { mutableStateOf<String?>(null) }
    var oauthFailureEntry by remember { mutableStateOf<McpConnectorEntry?>(null) }
    var formTokenUrl by remember { mutableStateOf<String?>(null) }
    var formTokenLabelRes by remember { mutableStateOf<Int?>(null) }
    var formTokenLabelText by remember { mutableStateOf("") }
    // 邮箱条目走专用表单：只问地址和授权码，服务器/端口/TLS 全在预设里。
    var emailEntry by remember { mutableStateOf<McpConnectorEntry?>(null) }
    // QQ 机器人与邮箱同一套做法：连接弹窗只问协议和凭据，目标去管理页配置。
    var qqConnectOpen by remember { mutableStateOf(false) }
    var qqModeIndex by remember { mutableStateOf(0) }
    var qqAppId by remember { mutableStateOf("") }
    var qqAppSecret by remember { mutableStateOf("") }
    var qqOneBotUrl by remember { mutableStateOf("") }
    var qqOneBotToken by remember { mutableStateOf("") }
    var qqSecretExists by remember { mutableStateOf(false) }
    var qqWorking by remember { mutableStateOf(false) }
    var qqError by remember { mutableStateOf<String?>(null) }
    var oauthController by remember { mutableStateOf(AgentRunController()) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val stdioTransport = transportIndex == 1
    val credentialMethod = McpCredentialMethod.entries[
        credentialIndex.coerceIn(0, McpCredentialMethod.entries.lastIndex)
    ]
    val presetEntry = presetEntryId?.let { McpConnectorCatalog.byId(it) }
    // 登录页只负责拿 Cookie，回填到模板预置的变量；账号密码不进 App。
    val cookieLoginLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val entry = presetEntry
        if (result.resultCode == Activity.RESULT_OK && entry != null) {
            val cookie = result.data?.getStringExtra(CookieLoginActivity.EXTRA_COOKIE).orEmpty()
            if (cookie.isNotBlank()) {
                environment = upsertEnvironmentValue(environment, entry.cookieEnvKey, cookie)
            }
        }
    }
    // 模板预置的变量名固定展示，值单独占满一行；用户新增的自定义变量仍走「名称 + 值」。
    val pinnedEnvironmentKeys = listOf(
        presetEntry?.environmentTemplate.orEmpty(),
        presetEntry?.optionalEnvironmentTemplate.orEmpty(),
    ).joinToString("\n")
        .lineSequence()
        .map { it.substringBefore('=').trim() }
        .filter { it.isNotEmpty() }
        .toSet()
    val dialogTitle = presetEntry?.let { entry ->
        entry.nameRes?.let { resources.getString(it) } ?: entry.name
    } ?: stringResource(R.string.mcp_add_server)

    val totalTools = servers.sumOf { it.tools.size }
    val totalEnabledTools = servers.sumOf { server ->
        server.tools.count { it.name in server.enabledToolNames }
    }
    val allServersToolsEnabled = totalTools > 0 && totalEnabledTools == totalTools
    val onToggleAllServersTools: () -> Unit = {
        val target = !allServersToolsEnabled
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    McpServerRepository.setAllServersToolsEnabled(target)
                }
            }.onFailure { failure ->
                Toast.makeText(
                    context,
                    failure.message ?: resources.getString(R.string.settings_write_failed),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    // 市场层一直垫在表单底下，收表单即可；再动 catalogOpen 会把背景换掉。
    val closeForm: () -> Unit = { showAdd = false }

    val openBrowser: (String) -> Unit = { link ->
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(link))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    // 加完一台就把表单恢复成初始态，下一台从空表单起步。
    val resetForm: () -> Unit = {
        closeForm()
        name = ""
        url = ""
        token = ""
        command = ""
        environment = ""
        headersText = ""
        urlKeyName = ""
        urlKeyValue = ""
        basicUser = ""
        basicPassword = ""
        credentialIndex = 0
        connectorIndex = 0
        transportIndex = 0
        processHostId = defaultProcessHostId("", processHostOptions)
        presetEntryId = null
        error = null
        catalogHintRes = null
        catalogHintText = null
        formTokenUrl = null
        formTokenLabelRes = null
        formTokenLabelText = ""
    }

    val onConfirmAdd: () -> Unit = {
        val normalizedName = name.trim()
        val normalizedUrl = url.trim()
        val normalizedCommand = command.trim()
        val credential = if (stdioTransport) {
            McpCredentialDraft()
        } else {
            buildMcpCredentialDraft(
                method = credentialMethod,
                token = token,
                headersText = headersText,
                urlKeyName = urlKeyName,
                urlKeyValue = urlKeyValue,
                basicUser = basicUser,
                basicPassword = basicPassword,
            )
        }
        error = when {
            normalizedName.isBlank() -> resources.getString(R.string.mcp_name_required)
            stdioTransport && processHostIdForSave(processHostId, processHostOptions) == null ->
                resources.getString(
                    R.string.mcp_process_host_unavailable,
                    processHostId ?: resources.getString(R.string.mcp_process_host),
                )
            stdioTransport -> stdioDraftError(normalizedCommand, environment, resources)
                ?: missingTemplateEnvironmentError(environment, presetEntry, resources)
            else -> runCatching { validateMcpEndpoint(normalizedUrl) }
                .exceptionOrNull()?.message
                ?: credentialErrorMessage(credential, resources)
        }
        // 连上再报“加过了”太浪费，也让人以为连接器坏了；发现之前就拦下同一条。
        if (error == null) {
            val duplicate = servers.firstOrNull { other ->
                other.name.trim().equals(normalizedName, ignoreCase = true) && when {
                    other.isStdio && stdioTransport -> other.command.trim() == normalizedCommand
                    !other.isStdio && !stdioTransport ->
                        endpointKey(other.url) == endpointKey(normalizedUrl)
                    else -> false
                }
            }
            if (duplicate != null) {
                error = resources.getString(R.string.mcp_connector_already_added, normalizedName)
            }
        }
        if (error == null && !stdioTransport &&
            credential.authorizationType == McpAuthorizationType.OAUTH2
        ) {
            // 自定义端点也能走浏览器授权：先登录换令牌，再按普通 HTTP 服务器发现工具。
            if (!oauthRunning) {
                oauthRunning = true
                oauthFailure = null
                oauthFailureEntry = null
                oauthEntryName = normalizedName
                oauthStageRes = R.string.mcp_catalog_oauth_preparing
                val controller = AgentRunController()
                oauthController = controller
                scope.launch {
                    val result = withContext(Dispatchers.IO) {
                        runCatching {
                            val login = McpOAuth.login(
                                endpoint = normalizedUrl,
                                controller = controller,
                                callbackPath = presetEntry?.oauthCallbackPath ?: "/auth/callback",
                                onAuthorize = { link ->
                                    mainHandler.post {
                                        oauthStageRes = R.string.mcp_catalog_oauth_browser
                                        openBrowser(link)
                                    }
                                },
                            )
                            mainHandler.post { oauthStageRes = R.string.mcp_catalog_oauth_verifying }
                            val draft = McpServerSetting(
                                id = "",
                                name = normalizedName,
                                url = normalizedUrl,
                                transport = McpTransportKind.HTTP,
                                command = "",
                                processHost = McpProcessHost.NATIVE,
                                protocolMode = McpProtocolMode.AUTO,
                                authorizationType = McpAuthorizationType.OAUTH2,
                                customHeaderNames = credential.headers.keys.toList(),
                            )
                            val discovered = McpServerManager.discover(
                                draft,
                                login.accessToken,
                                emptyMap(),
                                credential.headers,
                            )
                            McpServerRepository.add(
                                discovered,
                                "",
                                emptyMap(),
                                credential.headers,
                                login,
                            )
                            discovered
                        }
                    }
                    oauthRunning = false
                    result.onSuccess { added ->
                        resetForm()
                        Toast.makeText(
                            context,
                            resources.getString(R.string.mcp_server_added, added.tools.size),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }.onFailure { failure ->
                        val cancelled = failure is AgentRunCancelledException ||
                            failure is CancellationException
                        oauthFailure = when {
                            cancelled -> null
                            failure is McpOAuthException -> failure.message
                            else -> failure.message
                                ?: resources.getString(R.string.mcp_connection_failed)
                        }
                        oauthFailureEntry = null
                    }
                }
            }
        } else if (error == null) {
            scope.launch {
                working = true
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val environmentEntries = if (stdioTransport) {
                            McpCommandLine.parseEnvironment(environment)
                        } else {
                            emptyMap()
                        }
                        val draft = McpServerSetting(
                            id = "",
                            name = normalizedName,
                            url = if (stdioTransport) "" else normalizedUrl,
                            transport = if (stdioTransport) {
                                McpTransportKind.STDIO
                            } else {
                                McpTransportKind.HTTP
                            },
                            command = if (stdioTransport) normalizedCommand else "",
                            processHost = if (stdioTransport) {
                                processHostIdForSave(processHostId, processHostOptions)
                                    ?: throw IllegalStateException("所选 MCP 运行环境当前不可用")
                            } else {
                                McpProcessHost.NATIVE
                            },
                            protocolMode = McpProtocolMode.AUTO,
                            authorizationType = credential.authorizationType,
                            customHeaderNames = credential.headers.keys.toList(),
                            urlKeyParam = credential.urlKeyParam,
                        )
                        val discovered = McpServerManager.discover(
                            draft,
                            credential.bearerToken,
                            environmentEntries,
                            credential.headers,
                            credential.urlKeyValue.ifBlank { null },
                        )
                        McpServerRepository.add(
                            discovered,
                            credential.bearerToken,
                            environmentEntries,
                            credential.headers,
                            urlKey = credential.urlKeyValue,
                        )
                    }
                }
                working = false
                result.onSuccess {
                    resetForm()
                    Toast.makeText(
                        context,
                        resources.getString(R.string.mcp_server_added, it.tools.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure {
                    error = it.message ?: resources.getString(R.string.mcp_connection_failed)
                }
            }
        }
    }

    // 邮箱专用提交：把地址和授权码填进预设骨架，其余变量原样保留。
    val addEmailServer: (McpConnectorEntry, String, String) -> Unit = { entry, address, secret ->
        val displayName = entry.nameRes?.let { resources.getString(it) } ?: entry.name
        if (servers.any { it.name.trim().equals(displayName, ignoreCase = true) }) {
            error = resources.getString(R.string.mcp_connector_already_added, displayName)
        } else {
            error = null
            scope.launch {
                working = true
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val envText = withEmailCredentials(entry.environmentTemplate, address.trim(), secret)
                        val environmentEntries = McpCommandLine.parseEnvironment(envText)
                        val draft = McpServerSetting(
                            id = "",
                            name = displayName,
                            url = "",
                            transport = McpTransportKind.STDIO,
                            command = entry.command,
                            processHost = processHostIdForSave(
                                defaultProcessHostId(entry.command, processHostOptions),
                                processHostOptions,
                            ) ?: throw IllegalStateException("未找到 MCP 命令可用的运行环境"),
                            protocolMode = McpProtocolMode.AUTO,
                            authorizationType = McpAuthorizationType.NONE,
                        )
                        val discovered = McpServerManager.discover(
                            draft,
                            null,
                            environmentEntries,
                            emptyMap(),
                            null,
                        )
                        McpServerRepository.add(
                            discovered,
                            "",
                            environmentEntries,
                            emptyMap(),
                        )
                    }
                }
                working = false
                result.onSuccess {
                    emailEntry = null
                    Toast.makeText(
                        context,
                        resources.getString(R.string.mcp_server_added, it.tools.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure {
                    error = it.message ?: resources.getString(R.string.mcp_connection_failed)
                }
            }
        }
    }

    // Outlook 走 Microsoft Graph：设备代码登录拿到的令牌进 Keystore，服务器由进程内客户端提供。
    val addOutlookServer: (McpConnectorEntry, McpOAuthCredential) -> Unit = { entry, credential ->
        val baseName = entry.nameRes?.let { resources.getString(it) } ?: entry.name
        scope.launch {
            working = true
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val account = MicrosoftGraphAuth.fetchAccount(credential.accessToken, AgentRunController())
                    val displayName = if (account.address.isBlank()) {
                        baseName
                    } else {
                        "$baseName（${account.address}）"
                    }
                    require(servers.none { it.name.trim().equals(displayName, ignoreCase = true) }) {
                        resources.getString(R.string.mcp_connector_already_added, displayName)
                    }
                    val draft = McpServerSetting(
                        id = "",
                        name = displayName,
                        url = "https://graph.microsoft.com/v1.0",
                        transport = McpTransportKind.BUILTIN,
                        protocolMode = McpProtocolMode.LEGACY,
                        authorizationType = McpAuthorizationType.OAUTH2,
                    )
                    val discovered = McpServerManager.discover(draft, credential.accessToken)
                    McpServerRepository.add(discovered, bearerToken = "", oauth = credential)
                }
            }
            working = false
            result.onSuccess {
                emailEntry = null
                error = null
                Toast.makeText(
                    context,
                    resources.getString(R.string.mcp_server_added, it.tools.size),
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure {
                error = it.message ?: resources.getString(R.string.mcp_connection_failed)
            }
        }
    }

    val onSelectConnector: (Int) -> Unit = { index ->
        connectorIndex = index
        presetEntryId = null
        catalogHintRes = null
        catalogHintText = null
        formTokenUrl = null
        formTokenLabelRes = null
        formTokenLabelText = ""
        val template = McpConnectorTemplates.ALL[index]
        if (template.id != McpConnectorTemplates.CUSTOM_ID) {
            name = resources.getString(template.nameRes)
            url = template.url
            headersText = template.headersText
            transportIndex = 0
            // 模板的凭证形态是原始头；留着 Bearer 会被拒或掩盖真正的原因。
            token = ""
            urlKeyName = ""
            urlKeyValue = ""
            basicUser = ""
            basicPassword = ""
            credentialIndex = when {
                template.headersText.isNotBlank() -> McpCredentialMethod.HEADERS.ordinal
                template.url.isBlank() -> McpCredentialMethod.NONE.ordinal
                else -> McpCredentialMethod.BEARER.ordinal
            }
        }
    }

    // 目录条目落到这张通用表单；凭证方式跟着入口走，用户仍可在下拉里换。
    val openEntryForm: (McpConnectorEntry, McpConnectorAuth) -> Unit = openEntry@{ entry, choice ->
        // 邮箱不落通用表单：只保留地址与授权码两个框，服务商预设不可改也不需要改。
        if (choice == McpConnectorAuth.COMMAND && entry.category == McpConnectorCategory.EMAIL) {
            error = null
            emailEntry = entry
            return@openEntry
        }
        val displayName = entry.nameRes?.let { resources.getString(it) } ?: entry.name
        presetEntryId = entry.id
        val template = McpConnectorTemplates.byId(entry.headersTemplateId)
        connectorIndex = McpConnectorTemplates.ALL.indexOf(template).coerceAtLeast(0)
        name = displayName
        error = null
        token = ""
        command = ""
        environment = ""
        headersText = ""
        urlKeyName = ""
        urlKeyValue = ""
        basicUser = ""
        basicPassword = ""
        processHostId = defaultProcessHostId(entry.command, processHostOptions)
        transportIndex = 0
        url = if (entry.endpoint.isNotBlank()) entry.endpoint else template.url
        when (choice) {
            McpConnectorAuth.COMMAND -> {
                transportIndex = 1
                command = entry.command
                environment = listOf(entry.environmentTemplate, entry.optionalEnvironmentTemplate)
                    .filter { it.isNotBlank() }
                    .joinToString("\n")
                url = ""
            }
            McpConnectorAuth.HEADERS -> headersText = entry.headersTemplate.ifBlank { template.headersText }
            McpConnectorAuth.URL_KEY -> urlKeyName = entry.keyParam
            McpConnectorAuth.MANUAL, McpConnectorAuth.CUSTOM -> {
                if (entry.endpoint.isBlank()) url = template.url
                if (choice == McpConnectorAuth.CUSTOM) headersText = template.headersText
            }
            McpConnectorAuth.OAUTH, McpConnectorAuth.BEARER, McpConnectorAuth.PUBLIC,
            McpConnectorAuth.CLOUD_DRIVE -> Unit
        }
        credentialIndex = credentialMethodFor(
            auth = choice,
            hasHeaderTemplate = entry.headersTemplate.ifBlank { template.headersText }.isNotBlank(),
        ).ordinal
        catalogHintRes = entry.hintRes ?: template.hintRes
        catalogHintText = entry.hint.takeIf { it.isNotBlank() }
        formTokenUrl = entry.tokenUrl.takeIf { it.isNotBlank() }
        formTokenLabelRes = entry.tokenLabelRes
        formTokenLabelText = entry.tokenLabel
        showAdd = true
    }

    val startOAuth: (McpConnectorEntry) -> Unit = { entry ->
        val displayName = entry.nameRes?.let { resources.getString(it) } ?: entry.name
        // 已经连着的同一个服务不必再走一遍浏览器；换账号请先改名或删掉旧条目。
        val alreadyAdded = servers.any { server ->
            !server.isStdio &&
                server.name.equals(displayName, ignoreCase = true) &&
                McpConnectorCatalog.isConnected(entry, setOf(server.url))
        }
        if (alreadyAdded) {
            Toast.makeText(
                context,
                resources.getString(R.string.mcp_connector_already_added, displayName),
                Toast.LENGTH_SHORT,
            ).show()
        } else if (!oauthRunning) {
            oauthRunning = true
            oauthFailure = null
            oauthFailureEntry = null
            oauthEntryName = displayName
            oauthStageRes = R.string.mcp_catalog_oauth_preparing
            val controller = AgentRunController()
            oauthController = controller
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val credential = McpOAuth.login(
                            endpoint = entry.endpoint,
                            controller = controller,
                            callbackPath = entry.oauthCallbackPath,
                            onAuthorize = { link ->
                                // 登录页要在主线程拉起；弹窗文案同时切到"去浏览器完成"。
                                mainHandler.post {
                                    oauthStageRes = R.string.mcp_catalog_oauth_browser
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                }
                            },
                        )
                        mainHandler.post { oauthStageRes = R.string.mcp_catalog_oauth_verifying }
                        val draft = McpServerSetting(
                            id = "",
                            name = displayName,
                            url = entry.endpoint,
                            transport = McpTransportKind.HTTP,
                            command = "",
                            processHost = McpProcessHost.NATIVE,
                            protocolMode = McpProtocolMode.AUTO,
                            authorizationType = McpAuthorizationType.OAUTH2,
                        )
                        // 先拿刚换到的令牌发现一次工具；连不上就不落库。
                        val discovered = McpServerManager.discover(
                            draft,
                            credential.accessToken,
                            emptyMap(),
                            emptyMap(),
                        )
                        McpServerRepository.add(discovered, "", emptyMap(), emptyMap(), credential)
                        discovered
                    }
                }
                oauthRunning = false
                result.onSuccess { added ->
                    Toast.makeText(
                        context,
                        resources.getString(R.string.mcp_server_added, added.tools.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { failure ->
                    val cancelled = failure is AgentRunCancelledException ||
                        failure is CancellationException
                    val hasLocalAlternative = entry.localAlternativeId != null
                    oauthFailure = when {
                        cancelled && !hasLocalAlternative -> null
                        cancelled -> resources.getString(R.string.mcp_catalog_oauth_cancelled_with_local)
                        failure is McpOAuthException -> failure.message
                        else -> failure.message ?: resources.getString(R.string.mcp_connection_failed)
                    }
                    oauthFailureEntry = if (cancelled && !hasLocalAlternative) null else entry
                }
            }
        }
    }

    val openQqConnect: () -> Unit = {
        scope.launch {
            val current = runCatching { QqBotRepository.settings() }.getOrNull() ?: QqBotSettings()
            qqModeIndex = if (current.mode == QqBotMode.ONEBOT) 1 else 0
            qqAppId = current.appId
            qqOneBotUrl = current.oneBotBaseUrl
            qqAppSecret = ""
            qqOneBotToken = ""
            qqSecretExists = QqBotRepository.hasSecret()
            qqError = null
            qqConnectOpen = true
        }
    }

    val submitQqConnect: () -> Unit = submit@{
        if (qqWorking) return@submit
        val official = qqModeIndex == 0
        qqWorking = true
        qqError = null
        scope.launch {
            try {
                val current = QqBotRepository.settings()
                val updated = current.copy(
                    mode = if (official) QqBotMode.OFFICIAL else QqBotMode.ONEBOT,
                    appId = qqAppId.trim(),
                    oneBotBaseUrl = qqOneBotUrl.trim(),
                )
                val secret = (if (official) qqAppSecret else qqOneBotToken).trim().ifBlank { null }
                // 先存但别启用；验证通过再开启，避免坏凭据留下一个已启用的机器人。
                QqBotRepository.save(updated.copy(enabled = false), secret)
                QqBotRepository.check()
                QqBotRepository.setEnabled(true)
                BuiltinQqMcp.seedIfNeeded(context)
                qqAppSecret = ""
                qqOneBotToken = ""
                qqConnectOpen = false
                Toast.makeText(context, R.string.qq_connect_success, Toast.LENGTH_SHORT).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                qqError = failure.message ?: failure.javaClass.simpleName
            } finally {
                qqWorking = false
            }
        }
    }

    // 每个连接器只有一条推荐路径：浏览器登录，或进一张已经填好其余各项的表单。
    // 云盘不走 MCP 表单，直接复用内置适配器的账号页。
    val onPickCatalog: (McpConnectorEntry) -> Unit = { entry ->
        when {
            entry.builtinRouteId == "qq" -> openQqConnect()
            entry.cloudProviderId != null ->
                onNavigate(AppRoute.CloudDriveProviderDetail(requireNotNull(entry.cloudProviderId)))
            entry.auth == McpConnectorAuth.OAUTH -> startOAuth(entry)
            else -> openEntryForm(entry, entry.auth)
        }
    }

    // 从聊天推荐点进来时，直接定位并打开对应连接器；没有这个 id 时保持市场列表。
    LaunchedEffect(initialConnectorId) {
        val entryId = initialConnectorId ?: return@LaunchedEffect
        if (showAdd || oauthRunning || presetEntryId == entryId) return@LaunchedEffect
        val entry = McpConnectorCatalog.byId(entryId) ?: return@LaunchedEffect
        onPickCatalog(entry)
    }

    val activeHintRes = catalogHintRes
        ?: McpConnectorTemplates.ALL.getOrNull(connectorIndex)?.hintRes

    // 三层叠放：配置列表垫底，市场盖在上面，表单弹窗再盖一层。
    // 点「+」时市场不能被换掉，否则弹窗背景会瞬间变成列表、取消后又跳回来。
    BackHandler(enabled = catalogOpen && !catalogIsRoot) { catalogOpen = false }
    Box(Modifier.fillMaxSize()) {
        ScaffoldPage(
            title = stringResource(R.string.route_mcp_servers),
            onBack = onBack,
            actions = {
                TopBarActionButton(
                    icon = MiuixIcons.Glass.Add,
                    contentDescription = stringResource(R.string.mcp_catalog_title),
                    onClick = { catalogOpen = true },
                )
            },
        ) {
            item(key = "host") {
                val hostStatus by EtaMcpServerHost.status.collectAsStateWithLifecycle()
                SmallTitle(stringResource(R.string.mcp_group_local_service))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    ArrowPreference(
                        title = stringResource(R.string.mcp_host_title),
                        summary = stringResource(R.string.mcp_host_entry_summary),
                        onClick = { onNavigate(AppRoute.McpServerHost) },
                    )
                }
            }
            item(key = "servers") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        SmallTitle(stringResource(R.string.mcp_configured_servers, servers.size))
                    }
                    if (totalTools > 0) {
                        GroupBatchTogglePill(
                            allEnabled = allServersToolsEnabled,
                            onToggleAll = onToggleAllServersTools,
                        )
                    }
                }
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    if (servers.isEmpty()) {
                        ListEmptyState(
                            title = stringResource(R.string.mcp_empty_title),
                            summary = stringResource(R.string.mcp_empty_summary),
                            icon = Icons.Rounded.Hub,
                            action = {
                                TextButton(
                                    text = stringResource(R.string.mcp_catalog_title),
                                    onClick = { catalogOpen = true },
                                )
                            },
                        )
                    } else {
                        servers.forEach { server ->
                            ArrowPreference(
                                title = server.name,
                                summary = stringResource(
                                    R.string.mcp_server_row_summary,
                                    server.activeTools.size,
                                    server.tools.size,
                                ),
                                onClick = {
                                    // 内置 QQ 机器人不需要通用 MCP 详情页；进它的管理页（启用/测试/发送）。
                                    if (server.id == BuiltinQqMcp.SERVER_ID) {
                                        onNavigate(AppRoute.QqBotSettings())
                                    } else {
                                        onNavigate(AppRoute.McpServerDetail(server.id))
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        GlassDialog(
            show = showAdd,
            backdrop = currentGlassOverlayBackdrop(),
            title = dialogTitle,
            onDismissRequest = { if (!working) closeForm() },
        ) {
            Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .verticalScroll(formScroll),
                ) {
                    TextField(
                        value = name,
                        onValueChange = { name = it },
                        label = stringResource(R.string.mcp_server_name),
                        singleLine = true,
                        enabled = !working,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextField(
                        value = jsonText,
                        onValueChange = {
                            jsonText = it
                            jsonError = null
                        },
                        label = stringResource(R.string.mcp_json_import_label),
                        enabled = !working,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                    )
                    TextButton(
                        text = stringResource(R.string.mcp_json_import_action),
                        onClick = {
                            if (jsonText.isBlank()) {
                                jsonError = resources.getString(R.string.mcp_json_import_empty)
                            } else {
                                runCatching { parseMcpJson(jsonText) }
                                    .onSuccess { config ->
                                        name = config.name
                                        url = config.url
                                        command = config.command
                                        environment = config.environment
                                        headersText = config.headers
                                        transportIndex = if (config.command.isNotBlank() && config.url.isBlank()) 1 else 0
                                        credentialIndex = if (config.headers.isNotBlank()) {
                                            McpCredentialMethod.HEADERS.ordinal
                                        } else {
                                            McpCredentialMethod.NONE.ordinal
                                        }
                                        jsonError = null
                                    }
                                    .onFailure {
                                        jsonError = it.message
                                            ?: resources.getString(R.string.mcp_json_import_invalid)
                                    }
                                if (jsonError == null) jsonText = ""
                            }
                        },
                        enabled = !working,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    jsonError?.let {
                        Text(
                            text = it,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                    EtaWindowSpinnerPreference(
                        title = stringResource(R.string.mcp_connector_template),
                        items = McpConnectorTemplates.ALL.map {
                            DropdownItem(text = stringResource(it.nameRes))
                        },
                        selectedIndex = connectorIndex,
                        enabled = !working,
                        onSelectedIndexChange = onSelectConnector,
                    )
                    (catalogHintText ?: activeHintRes?.let { stringResource(it) })?.let { hint ->
                        Text(
                            text = hint,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                    formTokenUrl?.let { link ->
                        TextButton(
                            text = formTokenLabelText.takeIf { it.isNotBlank() }
                                ?: stringResource(formTokenLabelRes ?: R.string.mcp_catalog_get_token),
                            onClick = { openBrowser(link) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    EtaWindowSpinnerPreference(
                        title = stringResource(R.string.mcp_transport),
                        items = listOf(
                            DropdownItem(text = stringResource(R.string.mcp_transport_http)),
                            DropdownItem(text = stringResource(R.string.mcp_transport_stdio)),
                        ),
                        selectedIndex = transportIndex,
                        enabled = !working,
                        onSelectedIndexChange = { transportIndex = it },
                    )
                    if (stdioTransport) {
                        EtaWindowSpinnerPreference(
                            title = stringResource(R.string.mcp_process_host),
                            summary = stringResource(R.string.mcp_process_host_summary),
                            items = processHostItems(formProcessHostChoices, resources),
                            selectedIndex = processHostChoiceIndex(formProcessHostChoices, processHostId),
                            enabled = !working && formProcessHostChoices.any { it.available },
                            onSelectedIndexChange = { index ->
                                formProcessHostChoices.getOrNull(index)
                                    ?.takeIf { it.available }
                                    ?.let { processHostId = it.id }
                            },
                        )
                        TextField(
                            value = command,
                            onValueChange = { command = it },
                            label = stringResource(R.string.mcp_server_command),
                            singleLine = true,
                            enabled = !working,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                text = stringResource(R.string.mcp_environment_variables),
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                            KeyValueFieldsEditor(
                                text = environment,
                                onTextChange = { environment = it },
                                separator = McpKeyValueFields.ENVIRONMENT_SEPARATOR,
                                enabled = !working,
                                pinnedKeys = pinnedEnvironmentKeys,
                            )
                            if (!presetEntry?.cookieLoginUrl.isNullOrBlank()) {
                                TextButton(
                                    text = stringResource(R.string.mcp_cookie_login_button),
                                    onClick = {
                                        presetEntry?.let { entry ->
                                            cookieLoginLauncher.launch(
                                                Intent(context, CookieLoginActivity::class.java)
                                                    .putExtra(CookieLoginActivity.EXTRA_URL, entry.cookieLoginUrl)
                                                    .putExtra(
                                                        CookieLoginActivity.EXTRA_TITLE,
                                                        entry.nameRes?.let { resources.getString(it) }
                                                            ?: entry.name,
                                                    ),
                                            )
                                        }
                                    },
                                    enabled = !working,
                                )
                            }
                        }
                    } else {
                        TextField(
                            value = url,
                            onValueChange = { url = it },
                            label = stringResource(R.string.mcp_server_url),
                            singleLine = true,
                            enabled = !working,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        EtaWindowSpinnerPreference(
                            title = stringResource(R.string.mcp_credential_method),
                            items = McpCredentialMethod.entries.map {
                                DropdownItem(text = stringResource(it.labelRes))
                            },
                            selectedIndex = credentialIndex,
                            enabled = !working,
                            onSelectedIndexChange = { credentialIndex = it },
                        )
                        CredentialMethodFields(
                            method = credentialMethod,
                            enabled = !working,
                            token = token,
                            onTokenChange = { token = it },
                            headersText = headersText,
                            onHeadersChange = { headersText = it },
                            urlKeyName = urlKeyName,
                            onUrlKeyNameChange = { urlKeyName = it },
                            urlKeyValue = urlKeyValue,
                            onUrlKeyValueChange = { urlKeyValue = it },
                            basicUser = basicUser,
                            onBasicUserChange = { basicUser = it },
                            basicPassword = basicPassword,
                            onBasicPasswordChange = { basicPassword = it },
                        )
                    }
                    error?.let {
                        Text(
                            text = it,
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                }
                DialogActions(
                    modifier = Modifier.padding(top = 16.dp),
                    confirmText = if (working) {
                        stringResource(R.string.mcp_connecting)
                    } else {
                        stringResource(R.string.mcp_add_server)
                    },
                    confirmEnabled = !working,
                    onCancel = { if (!working) closeForm() },
                    onConfirm = onConfirmAdd,
                )
            }
        }

        // 市场盖在列表之上；表单弹窗是独立窗口，仍压在这一层上面。
        if (catalogOpen) {
            McpConnectorCatalogPage(
                connectedEndpoints = McpConnectorCatalog.normalizedEndpoints(servers.map { it.url }),
                onPick = onPickCatalog,
                onBack = { if (catalogIsRoot) onBack() else catalogOpen = false },
            )
        }
    }
    // 邮箱专用弹窗：两个输入框，预设全部藏在下面。
    EmailConnectDialog(
        entry = emailEntry,
        working = working,
        error = error,
        onDismiss = {
            if (!working) {
                emailEntry = null
                error = null
            }
        },
        onOpenSettings = openBrowser,
        onConfirm = addEmailServer,
        onOutlookConnected = addOutlookServer,
    )
    if (qqConnectOpen) {
        val qqOfficial = qqModeIndex == 0
        GlassDialog(
            show = true,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.qq_connect_title),
            onDismissRequest = { if (!qqWorking) qqConnectOpen = false },
        ) {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                EtaWindowSpinnerPreference(
                    title = stringResource(R.string.qq_mode),
                    items = listOf(
                        DropdownItem(text = stringResource(R.string.qq_mode_official)),
                        DropdownItem(text = stringResource(R.string.qq_mode_onebot)),
                    ),
                    selectedIndex = qqModeIndex,
                    enabled = !qqWorking,
                    onSelectedIndexChange = { index -> qqModeIndex = index },
                )
                if (qqOfficial) {
                    SettingsTextField(
                        label = stringResource(R.string.qq_app_id),
                        value = qqAppId,
                        enabled = !qqWorking,
                        onChange = { qqAppId = it },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.qq_app_secret),
                        value = qqAppSecret,
                        secret = true,
                        enabled = !qqWorking,
                        onChange = { qqAppSecret = it },
                    )
                    if (qqSecretExists) {
                        Text(
                            text = stringResource(R.string.qq_secret_saved),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                } else {
                    SettingsTextField(
                        label = stringResource(R.string.qq_onebot_url),
                        value = qqOneBotUrl,
                        enabled = !qqWorking,
                        onChange = { qqOneBotUrl = it },
                    )
                    SettingsTextField(
                        label = stringResource(R.string.qq_onebot_token),
                        value = qqOneBotToken,
                        secret = true,
                        enabled = !qqWorking,
                        onChange = { qqOneBotToken = it },
                    )
                }
                TextButton(
                    text = stringResource(
                        if (qqOfficial) R.string.qq_open_console else R.string.qq_open_onebot_docs,
                    ),
                    onClick = {
                        openBrowser(if (qqOfficial) "https://q.qq.com/" else "https://onebot.dev/")
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.qq_connect_hint),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                qqError?.let {
                    Text(
                        text = it,
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.error,
                    )
                }
            }
            DialogActions(
                confirmText = if (qqWorking) {
                    stringResource(R.string.mcp_connecting)
                } else {
                    stringResource(R.string.qq_verify_connect)
                },
                confirmEnabled = !qqWorking && if (qqOfficial) {
                    qqAppId.isNotBlank() && (qqAppSecret.isNotBlank() || qqSecretExists)
                } else {
                    qqOneBotUrl.isNotBlank()
                },
                cancelEnabled = !qqWorking,
                onCancel = { if (!qqWorking) qqConnectOpen = false },
                onConfirm = submitQqConnect,
            )
        }
    }
    // 登录进度只留一个取消键；划掉与返回都当取消，免得回调会话悬在后台。
    McpOAuthProgressDialog(
        running = oauthRunning,
        title = stringResource(R.string.mcp_catalog_oauth_title, oauthEntryName),
        message = stringResource(oauthStageRes),
        onCancel = { oauthController.cancel() },
    )
    oauthFailure?.let { failure ->
        val failureEntry = oauthFailureEntry
        // 登录失败不等于连不上：用户手里可能已经有令牌或请求头，任何条目都留一条自定义回退。
        val onUseToken: (() -> Unit)? = failureEntry?.let { entry ->
            {
                oauthFailure = null
                oauthFailureEntry = null
                openEntryForm(
                    entry,
                    if (entry.headersTemplateId != null || entry.headersTemplate.isNotBlank()) {
                        McpConnectorAuth.HEADERS
                    } else {
                        McpConnectorAuth.CUSTOM
                    },
                )
            }
        }
        // 账号政策挡住的远程档（例如飞书 MCP），本机版能顶上；直接带去填本机版的表。
        val localEntry = failureEntry?.localAlternativeId?.let(McpConnectorCatalog::byId)
        val onUseLocal: (() -> Unit)? = localEntry?.let { entry ->
            {
                oauthFailure = null
                oauthFailureEntry = null
                openEntryForm(entry, entry.auth)
            }
        }
        McpOAuthFailureDialog(
            title = oauthEntryName,
            message = failure,
            onDismiss = {
                oauthFailure = null
                oauthFailureEntry = null
            },
            tokenActionText = if (onUseToken != null) {
                stringResource(R.string.mcp_catalog_use_token)
            } else {
                null
            },
            onUseToken = onUseToken,
            localActionText = localEntry?.let { entry ->
                val entryName = entry.nameRes?.let { resources.getString(it) } ?: entry.name
                resources.getString(R.string.mcp_catalog_use_local, entryName)
            },
            onUseLocal = onUseLocal,
        )
    }
}

@Composable
internal fun McpServerDetailScreen(
    serverId: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val servers by remember { McpServerRepository.serversFlow() }.collectAsStateWithLifecycle(initialValue = emptyList())
    val registeredMcpHosts = EtaKernel.mcpExecutionEnvironmentOptions()
    val processHostOptions = remember(registeredMcpHosts, resources) {
        registeredMcpHosts.map { option ->
            val label = when (option.id) {
                "android" -> resources.getString(R.string.mcp_process_host_native)
                "linux" -> resources.getString(R.string.mcp_process_host_linux)
                else -> option.label
            }
            McpProcessHostChoice(
                id = option.id,
                label = label,
                aliases = option.aliases,
                available = true,
                defaultForCommands = option.defaultForCommands,
                preferredExecutables = option.preferredExecutables,
            )
        }.ifEmpty {
            listOf(McpProcessHostChoice(McpProcessHost.NATIVE, resources.getString(R.string.mcp_process_host_native), available = false))
        }
    }
    val server = servers.firstOrNull { it.id == serverId }
    var working by remember { mutableStateOf(false) }
    var pendingRiskyTool by remember { mutableStateOf<McpToolDefinition?>(null) }
    var showDelete by remember { mutableStateOf(false) }
    var showToken by remember { mutableStateOf(false) }
    var showCommand by remember { mutableStateOf(false) }
    var showEnvironment by remember { mutableStateOf(false) }
    var showHeaders by remember { mutableStateOf(false) }
    var showUrlKey by remember { mutableStateOf(false) }
    var showUrl by remember { mutableStateOf(false) }
    var commandDraft by remember { mutableStateOf("") }
    var environmentDraft by remember { mutableStateOf("") }
    var headersDraft by remember { mutableStateOf("") }
    var urlKeyNameDraft by remember { mutableStateOf("") }
    var urlKeyValueDraft by remember { mutableStateOf("") }
    var urlDraft by remember { mutableStateOf("") }
    var editorError by remember { mutableStateOf<String?>(null) }
    var token by remember { mutableStateOf("") }
    var reloginRunning by remember { mutableStateOf(false) }
    var reloginStageRes by remember { mutableStateOf(R.string.mcp_catalog_oauth_preparing) }
    var reloginFailure by remember { mutableStateOf<String?>(null) }
    var outlookRelogin by remember { mutableStateOf(false) }
    var reloginController by remember { mutableStateOf(AgentRunController()) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    var optimisticServerEnabled by remember(server?.id, server?.enabled) {
        mutableStateOf(server?.enabled ?: true)
    }
    var optimisticEnabledTools by remember(server?.id, server?.enabledToolNames) {
        mutableStateOf(server?.enabledToolNames.orEmpty())
    }

    val onToggleServerEnabled: (Boolean) -> Unit = { enabled ->
        val current = server
        if (current != null) {
            val previous = optimisticServerEnabled
            optimisticServerEnabled = enabled
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        McpServerRepository.update(current.copy(enabled = enabled))
                    }
                }.onFailure { failure ->
                    optimisticServerEnabled = previous
                    Toast.makeText(
                        context,
                        failure.message ?: resources.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    val onToggleTool: (McpToolDefinition, Boolean) -> Boolean = { tool, enabled ->
        if (enabled && tool.readOnlyHint != true) {
            pendingRiskyTool = tool
            false
        } else {
            val previous = optimisticEnabledTools
            optimisticEnabledTools = previous.toMutableSet().apply {
                if (enabled) add(tool.name) else remove(tool.name)
            }
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        McpServerRepository.setToolEnabled(serverId, tool.name, enabled)
                    }
                }.onFailure { failure ->
                    optimisticEnabledTools = previous
                    Toast.makeText(
                        context,
                        failure.message ?: resources.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            true
        }
    }

    val onChangeProcessHost: (Int) -> Unit = { index ->
        val current = server
        val choice = server?.let {
            processHostChoices(processHostOptions, it.processHost).getOrNull(index)
        }?.takeIf { it.available }
        if (current != null && choice != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        McpServerRepository.update(current.copy(processHost = choice.id))
                    }
                }.onFailure { failure ->
                    Toast.makeText(
                        context,
                        failure.message ?: resources.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    // 建好之后也能换传输方式：url 与 command 各自留着，切过去后对应那一行就能填。
    val onChangeTransport: (Int) -> Unit = { index ->
        val current = server
        if (current != null) {
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        McpServerRepository.update(
                            current.copy(
                                transport = if (index == 1) {
                                    McpTransportKind.STDIO
                                } else {
                                    McpTransportKind.HTTP
                                },
                            ),
                        )
                    }
                }.onFailure { failure ->
                    Toast.makeText(
                        context,
                        failure.message ?: resources.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    val onToggleAllTools: (Boolean) -> Unit = { enabled ->
        val current = server
        if (current != null) {
            val previous = optimisticEnabledTools
            optimisticEnabledTools = if (enabled) {
                current.tools.mapTo(linkedSetOf()) { it.name }
            } else {
                emptySet()
            }
            scope.launch {
                runCatching {
                    withContext(Dispatchers.IO) {
                        McpServerRepository.setAllToolsEnabled(serverId, enabled)
                    }
                }.onFailure { failure ->
                    optimisticEnabledTools = previous
                    Toast.makeText(
                        context,
                        failure.message ?: resources.getString(R.string.settings_write_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    val onRefresh: () -> Unit = {
        scope.launch {
            working = true
            val result = withContext(Dispatchers.IO) {
                runCatching { McpServerManager.refresh(serverId) }
            }
            working = false
            Toast.makeText(
                context,
                result.fold(
                    onSuccess = { resources.getString(R.string.mcp_refreshed, it.tools.size) },
                    onFailure = { it.message ?: resources.getString(R.string.mcp_refresh_failed) },
                ),
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    // 浏览器授权档的凭据只在登录时写回；换令牌或改请求头会把整档鉴权换掉，所以单独给一个重登入口。
    val onRelogin: () -> Unit = {
        val current = server
        if (current != null && current.transport == McpTransportKind.BUILTIN) {
            // 内置 Outlook 没有资源元数据与动态注册，重新登录只能再走一次设备代码流。
            outlookRelogin = true
        } else if (current != null && !reloginRunning) {
            reloginRunning = true
            reloginFailure = null
            reloginStageRes = R.string.mcp_catalog_oauth_preparing
            val controller = AgentRunController()
            reloginController = controller
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val credential = McpOAuth.login(
                            endpoint = current.url,
                            controller = controller,
                            onAuthorize = { link ->
                                mainHandler.post {
                                    reloginStageRes = R.string.mcp_catalog_oauth_browser
                                    runCatching {
                                        context.startActivity(
                                            Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                        )
                                    }
                                }
                            },
                        )
                        mainHandler.post { reloginStageRes = R.string.mcp_catalog_oauth_verifying }
                        val discovered = McpServerManager.discover(current, credential.accessToken)
                        McpServerRepository.update(discovered, oauth = credential)
                    }
                }
                reloginRunning = false
                result.onSuccess {
                    Toast.makeText(
                        context,
                        resources.getString(R.string.mcp_oauth_relogin_done),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { failure ->
                    val cancelled = failure is AgentRunCancelledException ||
                        failure is CancellationException
                    reloginFailure = when {
                        cancelled -> null
                        failure is McpOAuthException -> failure.message
                        else -> failure.message ?: resources.getString(R.string.mcp_connection_failed)
                    }
                }
            }
        }
    }

        ScaffoldPage(
            title = server?.name ?: stringResource(R.string.route_mcp_server_detail),
            onBack = onBack,
            actions = {
                TopBarActionButton(
                    icon = MiuixIcons.Glass.Refresh,
                    contentDescription = stringResource(R.string.mcp_refresh_tools),
                    enabled = server != null && !working,
                    onClick = onRefresh,
                )
            },
        ) {
            if (server == null) {
                item(key = "missing") {
                    ListEmptyState(title = stringResource(R.string.mcp_server_missing))
                }
                return@ScaffoldPage
            }
            item(key = "server") {
                SmallTitle(stringResource(R.string.mcp_server_settings))
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(bottom = 12.dp),
                ) {
                    SwitchPreference(
                        title = stringResource(R.string.mcp_enable_server),
                        summary = if (server.isStdio) server.command else server.url,
                        checked = optimisticServerEnabled,
                        onCheckedChange = onToggleServerEnabled,
                    )
                    if (server.transport == McpTransportKind.BUILTIN) {
                        BasicComponent(
                            title = stringResource(R.string.mcp_transport),
                            summary = stringResource(R.string.mcp_transport_builtin),
                        )
                    } else {
                        EtaWindowSpinnerPreference(
                            title = stringResource(R.string.mcp_transport),
                            items = listOf(
                                DropdownItem(text = stringResource(R.string.mcp_transport_http)),
                                DropdownItem(text = stringResource(R.string.mcp_transport_stdio)),
                            ),
                            selectedIndex = if (server.isStdio) 1 else 0,
                            onSelectedIndexChange = onChangeTransport,
                        )
                    }
                    if (!server.isStdio && server.transport != McpTransportKind.BUILTIN) {
                        ArrowPreference(
                            title = stringResource(R.string.mcp_server_url),
                            summary = server.url,
                            onClick = {
                                editorError = null
                                urlDraft = server.url
                                showUrl = true
                            },
                        )
                    }
                    if (server.isStdio) {
                        ArrowPreference(
                            title = stringResource(R.string.mcp_server_command),
                            summary = server.command,
                            onClick = {
                                editorError = null
                                commandDraft = server.command
                                showCommand = true
                            },
                        )
                        val serverHostChoices = processHostChoices(processHostOptions, server.processHost)
                        EtaWindowSpinnerPreference(
                            title = stringResource(R.string.mcp_process_host),
                            summary = processHostUnavailableSummary(serverHostChoices, server.processHost, resources)
                                ?: stringResource(R.string.mcp_process_host_summary),
                            items = processHostItems(serverHostChoices, resources),
                            selectedIndex = processHostChoiceIndex(serverHostChoices, server.processHost),
                            enabled = serverHostChoices.any { it.available },
                            onSelectedIndexChange = onChangeProcessHost,
                        )
                        ArrowPreference(
                            title = stringResource(R.string.mcp_environment_variables),
                            summary = stringResource(R.string.mcp_environment_row_summary),
                            onClick = {
                                editorError = null
                                scope.launch {
                                    environmentDraft = withContext(Dispatchers.IO) {
                                        McpCommandLine.toEnvironmentText(
                                            McpServerRepository.environment(serverId),
                                        )
                                    }
                                    showEnvironment = true
                                }
                            },
                        )
                    } else if (server.authorizationType == McpAuthorizationType.OAUTH2) {
                        ArrowPreference(
                            title = stringResource(R.string.mcp_oauth_relogin),
                            summary = stringResource(R.string.mcp_oauth_relogin_summary),
                            onClick = onRelogin,
                        )
                    } else {
                        ArrowPreference(
                            title = stringResource(R.string.mcp_url_key_row_title),
                            summary = when {
                                server.authorizationType != McpAuthorizationType.URL_KEY ->
                                    stringResource(R.string.mcp_credential_not_in_use)
                                server.urlKeyParam.isNotBlank() ->
                                    stringResource(R.string.mcp_url_key_configured, server.urlKeyParam)
                                else -> stringResource(R.string.mcp_url_key_missing)
                            },
                            onClick = {
                                editorError = null
                                urlKeyNameDraft = server.urlKeyParam.ifBlank { "key" }
                                urlKeyValueDraft = ""
                                showUrlKey = true
                            },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.mcp_update_token),
                            summary = stringResource(
                                if (server.authorizationType == McpAuthorizationType.BEARER) {
                                    R.string.mcp_token_configured
                                } else {
                                    R.string.mcp_credential_not_in_use
                                },
                            ),
                            onClick = { showToken = true },
                        )
                        ArrowPreference(
                            title = stringResource(R.string.mcp_custom_headers),
                            summary = if (server.customHeaderNames.isNotEmpty()) {
                                stringResource(
                                    R.string.mcp_headers_configured,
                                    server.customHeaderNames.size,
                                )
                            } else {
                                stringResource(R.string.mcp_credential_not_in_use)
                            },
                            onClick = {
                                editorError = null
                                scope.launch {
                                    headersDraft = withContext(Dispatchers.IO) {
                                        McpCustomHeaders.toText(
                                            McpServerRepository.headers(serverId),
                                        )
                                    }
                                    showHeaders = true
                                }
                            },
                        )
                    }
                }
            }

            val enabledCount = server.tools.count { it.name in optimisticEnabledTools }
            val allEnabled = server.tools.isNotEmpty() && enabledCount == server.tools.size
            server.lastSyncError?.let { syncError ->
                item(key = "sync-error") {
                    SmallTitle(stringResource(R.string.mcp_last_sync_failed))
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.mcp_last_sync_failed_line, syncError),
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                        )
                    }
                }
            }
            item(key = "tools-header") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        SmallTitle("${stringResource(R.string.mcp_tools_count, server.tools.size)} · 已启用 $enabledCount")
                    }
                    if (server.tools.isNotEmpty()) {
                        GroupBatchTogglePill(
                            allEnabled = allEnabled,
                            onToggleAll = { onToggleAllTools(!allEnabled) },
                        )
                    }
                }
            }

            if (server.tools.isEmpty()) {
                item(key = "tools-empty") {
                    Card(
                        modifier = Modifier
                            .padding(horizontal = 12.dp)
                            .padding(bottom = 12.dp),
                    ) {
                        ListEmptyState(
                            title = stringResource(R.string.mcp_no_tools),
                            summary = stringResource(R.string.mcp_refresh_tools_hint),
                            icon = Icons.Rounded.Refresh,
                        )
                    }
                }
            } else {
                itemsIndexed(
                    items = server.tools,
                    key = { _, tool -> "mcp-tool-${tool.name}" },
                ) { index, tool ->
                    PreferenceGroupItem(
                        isFirst = index == 0,
                        isLast = index == server.tools.lastIndex,
                    ) {
                        McpToolSwitchRow(
                            tool = tool,
                            checked = tool.name in optimisticEnabledTools,
                            onCheckedChange = { enabled -> onToggleTool(tool, enabled) },
                        )
                    }
                }
            }

            item(key = "delete") {
                Card(
                    modifier = Modifier
                        .padding(horizontal = 12.dp)
                        .padding(top = 4.dp, bottom = 12.dp),
                ) {
                    BasicComponent(
                        title = stringResource(R.string.mcp_delete_server),
                        titleColor = BasicComponentDefaults.titleColor(color = MiuixTheme.colorScheme.error),
                        summary = stringResource(R.string.mcp_delete_server_summary),
                        onClick = { showDelete = true },
                    )
                }
            }
        }

        GlassDialog(
            show = showToken,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_update_token),
            summary = stringResource(R.string.mcp_update_token_summary),
            onDismissRequest = { showToken = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                TextField(
                    value = token,
                    onValueChange = { token = it },
                    label = stringResource(R.string.mcp_bearer_token),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showToken = false },
                    onConfirm = {
                        server?.let { current ->
                            scope.launch(Dispatchers.IO) {
                                McpServerRepository.update(
                                    current.copy(
                                        authorizationType = if (token.isBlank()) {
                                            McpAuthorizationType.NONE
                                        } else {
                                            McpAuthorizationType.BEARER
                                        },
                                    ),
                                    bearerToken = token,
                                )
                            }
                            token = ""
                            showToken = false
                        }
                    },
                )
            }
        }

        GlassDialog(
            show = showCommand,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_server_command),
            summary = stringResource(R.string.mcp_server_command_summary),
            onDismissRequest = { showCommand = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    value = commandDraft,
                    onValueChange = {
                        commandDraft = it
                        editorError = null
                    },
                    label = stringResource(R.string.mcp_server_command),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                editorError?.let { McpFieldError(it) }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showCommand = false },
                    onConfirm = {
                        runCatching { McpCommandLine.normalize(commandDraft) }
                            .onSuccess { value ->
                                server?.let { current ->
                                    scope.launch(Dispatchers.IO) {
                                        McpServerRepository.update(current.copy(command = value))
                                    }
                                }
                                showCommand = false
                            }
                            .onFailure {
                                editorError = it.message
                                    ?: resources.getString(R.string.mcp_command_invalid)
                            }
                    },
                )
            }
        }

        GlassDialog(
            show = showUrl,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_server_url),
            onDismissRequest = { showUrl = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    value = urlDraft,
                    onValueChange = {
                        urlDraft = it
                        editorError = null
                    },
                    label = stringResource(R.string.mcp_server_url),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                editorError?.let { McpFieldError(it) }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showUrl = false },
                    onConfirm = {
                        runCatching { validateMcpEndpoint(urlDraft) }
                            .onSuccess {
                                server?.let { current ->
                                    scope.launch(Dispatchers.IO) {
                                        McpServerRepository.update(
                                            current.copy(url = urlDraft.trim()),
                                        )
                                    }
                                }
                                showUrl = false
                            }
                            .onFailure {
                                editorError = it.message
                                    ?: resources.getString(R.string.mcp_url_invalid)
                            }
                    },
                )
            }
        }

        GlassDialog(
            show = showEnvironment,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_environment_variables),
            summary = stringResource(R.string.mcp_environment_dialog_summary),
            onDismissRequest = { showEnvironment = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                KeyValueFieldsEditor(
                    text = environmentDraft,
                    onTextChange = {
                        environmentDraft = it
                        editorError = null
                    },
                    separator = McpKeyValueFields.ENVIRONMENT_SEPARATOR,
                    enabled = true,
                )
                editorError?.let { McpFieldError(it) }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showEnvironment = false },
                    onConfirm = {
                        runCatching { McpCommandLine.parseEnvironment(environmentDraft) }
                            .onSuccess { entries ->
                                server?.let { current ->
                                    scope.launch(Dispatchers.IO) {
                                        McpServerRepository.update(current, environment = entries)
                                    }
                                }
                                showEnvironment = false
                            }
                            .onFailure {
                                editorError = it.message
                                    ?: resources.getString(R.string.mcp_environment_invalid)
                            }
                    },
                )
            }
        }

        GlassDialog(
            show = showUrlKey,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_url_key_row_title),
            summary = stringResource(R.string.mcp_update_url_key_summary),
            onDismissRequest = { showUrlKey = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                TextField(
                    value = urlKeyNameDraft,
                    onValueChange = {
                        urlKeyNameDraft = it
                        editorError = null
                    },
                    label = stringResource(R.string.mcp_credential_url_key_name),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TextField(
                    value = urlKeyValueDraft,
                    onValueChange = {
                        urlKeyValueDraft = it
                        editorError = null
                    },
                    label = stringResource(R.string.mcp_credential_url_key_value),
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                editorError?.let { McpFieldError(it) }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showUrlKey = false },
                    onConfirm = {
                        val name = urlKeyNameDraft.trim()
                        val value = urlKeyValueDraft.trim()
                        if (name.isEmpty() || value.isEmpty()) {
                            editorError = resources.getString(R.string.mcp_url_key_invalid)
                        } else {
                            server?.let { current ->
                                scope.launch {
                                    runCatching {
                                        withContext(Dispatchers.IO) {
                                            McpServerRepository.update(
                                                current.copy(
                                                    authorizationType = McpAuthorizationType.URL_KEY,
                                                    urlKeyParam = name,
                                                ),
                                                urlKey = value,
                                            )
                                        }
                                    }.onFailure { failure ->
                                        Toast.makeText(
                                            context,
                                            failure.message ?: resources.getString(
                                                R.string.settings_write_failed,
                                            ),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            }
                            urlKeyValueDraft = ""
                            showUrlKey = false
                        }
                    },
                )
            }
        }

        GlassDialog(
            show = showHeaders,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_custom_headers),
            summary = stringResource(R.string.mcp_custom_headers_dialog_summary),
            onDismissRequest = { showHeaders = false },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                KeyValueFieldsEditor(
                    text = headersDraft,
                    onTextChange = {
                        headersDraft = it
                        editorError = null
                    },
                    separator = McpKeyValueFields.HEADER_SEPARATOR,
                    enabled = true,
                )
                editorError?.let { McpFieldError(it) }
                DialogActions(
                    confirmText = stringResource(R.string.action_save),
                    onCancel = { showHeaders = false },
                    onConfirm = {
                        val entriesResult = runCatching { McpCustomHeaders.parse(headersDraft) }
                        entriesResult.onSuccess { entries ->
                            server?.let { current ->
                                val nextAuth = if (
                                    entries.isEmpty() &&
                                    current.authorizationType ==
                                    McpAuthorizationType.CUSTOM_HEADERS
                                ) {
                                    McpAuthorizationType.NONE
                                } else {
                                    current.authorizationType
                                }
                                scope.launch(Dispatchers.IO) {
                                    McpServerRepository.update(
                                        current.copy(
                                            authorizationType = nextAuth,
                                            customHeaderNames = entries.keys.toList(),
                                        ),
                                        headers = entries,
                                    )
                                }
                            }
                            showHeaders = false
                        }.onFailure {
                            editorError = it.message
                                ?: resources.getString(R.string.mcp_custom_headers_invalid)
                        }
                    },
                )
            }
        }

        GlassDialog(
            show = pendingRiskyTool != null,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_enable_risky_tool),
            summary = stringResource(
                R.string.mcp_enable_risky_tool_summary,
                pendingRiskyTool?.name.orEmpty(),
                server?.name.orEmpty(),
            ),
            onDismissRequest = { pendingRiskyTool = null },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.mcp_enable_tool),
                destructive = true,
                onCancel = { pendingRiskyTool = null },
                onConfirm = {
                    val tool = pendingRiskyTool
                    pendingRiskyTool = null
                    tool?.let { onToggleTool(it, true) }
                },
            )
        }

        GlassDialog(
            show = showDelete,
            backdrop = currentGlassOverlayBackdrop(),
            title = stringResource(R.string.mcp_delete_server),
            summary = stringResource(R.string.mcp_delete_confirm, server?.name.orEmpty()),
            onDismissRequest = { showDelete = false },
        ) {
            DialogActions(
                confirmText = stringResource(R.string.ui_delete_3755f5),
                destructive = true,
                onCancel = { showDelete = false },
                onConfirm = {
                    scope.launch {
                        withContext(Dispatchers.IO) { McpServerRepository.delete(serverId) }
                        onBack()
                    }
                },
            )
        }

    if (outlookRelogin) {
        val current = server
        if (current != null) {
            OutlookDeviceCodeDialog(
                title = stringResource(R.string.mcp_catalog_oauth_title, current.name),
                busy = false,
                error = null,
                onDismiss = { outlookRelogin = false },
                onOpenUrl = { link ->
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                },
                onCredential = { credential ->
                    outlookRelogin = false
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                val discovered = McpServerManager.discover(current, credential.accessToken)
                                McpServerRepository.update(discovered, oauth = credential)
                            }
                        }
                        Toast.makeText(
                            context,
                            result.fold(
                                onSuccess = { resources.getString(R.string.mcp_oauth_relogin_done) },
                                onFailure = {
                                    it.message ?: resources.getString(R.string.mcp_connection_failed)
                                },
                            ),
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                },
            )
        }
    }
    McpOAuthProgressDialog(
        running = reloginRunning,
        title = stringResource(R.string.mcp_catalog_oauth_title, server?.name.orEmpty()),
        message = stringResource(reloginStageRes),
        onCancel = { reloginController.cancel() },
    )
    reloginFailure?.let { failure ->
        McpOAuthFailureDialog(
            title = server?.name.orEmpty(),
            message = failure,
            onDismiss = { reloginFailure = null },
        )
    }
}

/**
 * MCP 单个工具行：
 * - 顶行左侧展示工具名称，右侧固定放置开关（展开长说明时开关仍保持在顶行右侧，绝不被长文挤到底部）；
 * - 说明默认折叠为 1～2 行紧凑摘要，长说明提供「展开 / 收起」并按 Markdown 排版展示全文。
 */
@Composable
private fun McpOAuthProgressDialog(
    running: Boolean,
    title: String,
    message: String,
    onCancel: () -> Unit,
) {
GlassDialog(
        show = running,
        backdrop = currentGlassOverlayBackdrop(),
        title = title,
        onDismissRequest = onCancel,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = message,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            DialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = stringResource(R.string.mcp_catalog_oauth_cancel),
                showCancel = false,
                onCancel = onCancel,
                onConfirm = onCancel,
            )
        }
    }
}

@Composable
private fun McpOAuthFailureDialog(
    title: String,
    message: String,
    onDismiss: () -> Unit,
    tokenActionText: String? = null,
    onUseToken: (() -> Unit)? = null,
    localActionText: String? = null,
    onUseLocal: (() -> Unit)? = null,
) {
    val tokenAction = tokenActionText?.takeIf { onUseToken != null }
    val localAction = localActionText?.takeIf { onUseLocal != null }
GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = title,
        onDismissRequest = onDismiss,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = message,
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (localAction != null || tokenAction != null) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                ) {
                    if (localAction != null) {
                        TextButton(
                            text = localAction,
                            onClick = { onUseLocal?.invoke() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (tokenAction != null) {
                        TextButton(
                            text = tokenAction,
                            onClick = { onUseToken?.invoke() },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            DialogActions(
                modifier = Modifier.padding(top = 16.dp),
                confirmText = stringResource(R.string.action_close),
                showCancel = false,
                onCancel = onDismiss,
                onConfirm = onDismiss,
            )
        }
    }
}

@Composable
private fun McpToolSwitchRow(
    tool: McpToolDefinition,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Boolean,
    modifier: Modifier = Modifier,
) {
    val displayTitle = tool.title.ifBlank { tool.name }
    val showRawName = tool.title.isNotBlank() && tool.title != tool.name
    val fallbackSummary = if (tool.readOnlyHint == true) {
        stringResource(R.string.mcp_read_only_tool)
    } else {
        stringResource(R.string.mcp_may_modify_data)
    }
    val rawDescription = tool.description.trim()
    val collapsedPreview = remember(rawDescription, fallbackSummary) {
        if (rawDescription.isBlank()) fallbackSummary else collapseDescriptionPreview(rawDescription)
    }
    val isinherentlyMultiLine = remember(rawDescription) {
        rawDescription.count { it == '\n' } >= 2 || rawDescription.length > 90
    }
    var hasVisualOverflow by remember(collapsedPreview) { mutableStateOf(false) }
    var expanded by rememberSaveable(tool.name) { mutableStateOf(false) }
    val canExpand = rawDescription.isNotBlank() && (isinherentlyMultiLine || hasVisualOverflow || expanded)

        val headerInteraction = remember { MutableInteractionSource() }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .animateContentSize()
                .padding(horizontal = 16.dp, vertical = 13.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = checked,
                        interactionSource = headerInteraction,
                        indication = null,
                        enabled = true,
                        role = Role.Switch,
                        onValueChange = { target -> onCheckedChange(target) },
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayTitle,
                        fontSize = MiuixTheme.textStyles.headline1.fontSize,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onBackground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (showRawName) {
                        Text(
                            text = tool.name,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary.copy(alpha = 0.78f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Switch(
                    checked = checked,
                    onCheckedChange = { target -> onCheckedChange(target) },
                )
            }

            Spacer(Modifier.height(4.dp))

            if (!expanded) {
                Text(
                    text = collapsedPreview,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { result ->
                        if (result.hasVisualOverflow != hasVisualOverflow) {
                            hasVisualOverflow = result.hasVisualOverflow
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(
                            if (canExpand) {
                                Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) { expanded = true }
                            } else {
                                Modifier
                            },
                        ),
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.04f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    StaticMarkdown(
                        content = rawDescription,
                        tone = MarkdownTone.Thinking,
                    )
                }
            }

            if (canExpand) {
                Row(
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(role = Role.Button) { expanded = !expanded }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = if (expanded) "收起说明" else "展开说明",
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        color = MiuixTheme.colorScheme.primary,
                    )
                    Icon(
                        imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = MiuixTheme.colorScheme.primary,
                    )
                }
            }
        }
}

/**
 * 将可能带大量换行、标题井号与列表前缀的 MCP 工具原始说明收敛为紧凑的折叠态预览文本。
 */
internal fun collapseDescriptionPreview(raw: String): String =
    raw.lineSequence()
        .map { line ->
            line.trim()
                .removePrefix("### ")
                .removePrefix("## ")
                .removePrefix("# ")
                .removePrefix("- ")
                .removePrefix("* ")
                .trim()
        }
        .filter { it.isNotEmpty() }
        .joinToString(" · ")

internal data class McpProcessHostChoice(
    val id: String,
    val label: String,
    val aliases: Set<String> = emptySet(),
    val available: Boolean,
    val defaultForCommands: Boolean = false,
    val preferredExecutables: Set<String> = emptySet(),
) {
    fun matches(candidate: String): Boolean = candidate == id || candidate in aliases
}

/** 保留已保存但目前停用或未安装的环境 ID，不将其改映射到另一个执行位置。 */
internal fun processHostChoices(
    available: List<McpProcessHostChoice>,
    selectedId: String? = null,
): List<McpProcessHostChoice> = buildList {
    addAll(available)
    if (selectedId != null && none { it.matches(selectedId) }) {
        add(
            McpProcessHostChoice(
                id = selectedId,
                label = selectedId,
                available = false,
            ),
        )
    }
}

internal fun processHostChoiceIndex(choices: List<McpProcessHostChoice>, selectedId: String?): Int =
    selectedId?.let { id -> choices.indexOfFirst { it.matches(id) }.takeIf { it >= 0 } } ?: 0

internal fun processHostIdForSave(
    selectedId: String?,
    choices: List<McpProcessHostChoice>,
): String? = selectedId?.let { id -> choices.firstOrNull { it.matches(id) && it.available }?.id }

internal fun defaultProcessHostId(
    command: String,
    choices: List<McpProcessHostChoice>,
): String? {
    val executable = command.trim()
        .split(Regex("\\s+"))
        .dropWhile { it.contains('=') }
        .firstOrNull()
        ?.substringAfterLast('/')
        ?.lowercase()
        .orEmpty()
    return choices.firstOrNull { it.available && executable in it.preferredExecutables }?.id
        ?: choices.firstOrNull { it.available && it.defaultForCommands }?.id
}

internal fun processHostUnavailableSummary(
    choices: List<McpProcessHostChoice>,
    selectedId: String,
    resources: Resources,
): String? = choices.firstOrNull { it.matches(selectedId) && !it.available }?.let {
    resources.getString(R.string.mcp_process_host_unavailable, it.id)
}

private fun processHostItems(
    choices: List<McpProcessHostChoice>,
    resources: Resources,
): List<DropdownItem> = choices.map { choice ->
    DropdownItem(
        text = if (choice.available) choice.label
        else resources.getString(R.string.mcp_process_host_unavailable, choice.label),
    )
}

@Composable
private fun McpFieldError(text: String) {
    Text(
        text = text,
        style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.error,
    )
}

/** 把网页登录拿到的 Cookie 写回环境变量文本；已有同名键就地替换，没有就追加。 */
private fun upsertEnvironmentValue(text: String, key: String, value: String): String {
    if (key.isBlank()) return text
    val normalized = value.replace("\r", "").replace("\n", "")
    val lines = text.lines().toMutableList()
    var replaced = false
    for (index in lines.indices) {
        if (lines[index].substringBefore('=').trim() == key) {
            lines[index] = "$key=$normalized"
            replaced = true
        }
    }
    if (!replaced) lines.add("$key=$normalized")
    return lines.filter { it.isNotBlank() }.joinToString("\n")
}

/** 依次校验 stdio 的启动命令与环境变量，返回第一条不成立的说明；全部合法时返回 null。 */
private fun stdioDraftError(command: String, environment: String, resources: Resources): String? {
    runCatching { McpCommandLine.normalize(command) }.onFailure {
        return it.message ?: resources.getString(R.string.mcp_command_invalid)
    }
    runCatching { McpCommandLine.parseEnvironment(environment) }.onFailure {
        return it.message ?: resources.getString(R.string.mcp_environment_invalid)
    }
    return null
}

/**
 * 目录模板里的 KEY=VALUE 只是占位，用户留空等于删掉这个变量；
 * 启动前把还空着的键名顶出来，省得进程起来后只报一句「输出已结束」。
 */
private fun missingTemplateEnvironmentError(
    environment: String,
    entry: McpConnectorEntry?,
    resources: Resources,
): String? {
    val template = entry?.environmentTemplate.orEmpty()
    if (template.isBlank()) return null
    val entries = runCatching { McpCommandLine.parseEnvironment(environment) }.getOrNull() ?: return null
    val missing = McpCommandLine.missingTemplateValues(
        entries,
        template,
        optional = entry?.optionalEnvironmentTemplate.orEmpty(),
    )
    if (missing.isEmpty()) return null
    return resources.getString(R.string.mcp_environment_value_required, missing.joinToString("、"))
}

/** 凭证方式各自的缺值说明；请求头解析失败时直接沿用解析器给的句子。 */
private fun credentialErrorMessage(draft: McpCredentialDraft, resources: Resources): String? =
    when (val failure = draft.error) {
        null -> null
        CredentialDraftError.ValueRequired ->
            resources.getString(R.string.mcp_credential_value_required)
        CredentialDraftError.UrlKeyIncomplete ->
            resources.getString(R.string.mcp_url_key_invalid)
        CredentialDraftError.HeadersEmpty ->
            resources.getString(R.string.mcp_custom_headers_invalid)
        is CredentialDraftError.HeadersInvalid ->
            failure.message ?: resources.getString(R.string.mcp_custom_headers_invalid)
    }

@Composable
private fun CredentialMethodFields(
    method: McpCredentialMethod,
    enabled: Boolean,
    token: String,
    onTokenChange: (String) -> Unit,
    headersText: String,
    onHeadersChange: (String) -> Unit,
    urlKeyName: String,
    onUrlKeyNameChange: (String) -> Unit,
    urlKeyValue: String,
    onUrlKeyValueChange: (String) -> Unit,
    basicUser: String,
    onBasicUserChange: (String) -> Unit,
    basicPassword: String,
    onBasicPasswordChange: (String) -> Unit,
) {
    // 主凭证之外还能叠任意请求头（项目头、客户端版本头……），运行时两者都带上。
    val extraHeaders: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.mcp_custom_headers_optional),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            KeyValueFieldsEditor(
                text = headersText,
                onTextChange = onHeadersChange,
                separator = McpKeyValueFields.HEADER_SEPARATOR,
                enabled = enabled,
            )
        }
    }
    when (method) {
        McpCredentialMethod.NONE -> extraHeaders()
        McpCredentialMethod.BEARER -> {
            CredentialField(
                value = token,
                onValueChange = onTokenChange,
                label = stringResource(R.string.mcp_bearer_token),
                enabled = enabled,
                secret = true,
            )
            extraHeaders()
        }
        McpCredentialMethod.HEADERS -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = stringResource(R.string.mcp_custom_headers_required),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            KeyValueFieldsEditor(
                text = headersText,
                onTextChange = onHeadersChange,
                separator = McpKeyValueFields.HEADER_SEPARATOR,
                enabled = enabled,
            )
        }
        McpCredentialMethod.URL_KEY -> {
            CredentialField(
                value = urlKeyName,
                onValueChange = onUrlKeyNameChange,
                label = stringResource(R.string.mcp_credential_url_key_name),
                enabled = enabled,
            )
            CredentialField(
                value = urlKeyValue,
                onValueChange = onUrlKeyValueChange,
                label = stringResource(R.string.mcp_credential_url_key_value),
                enabled = enabled,
                secret = true,
            )
            extraHeaders()
        }
        McpCredentialMethod.BASIC -> {
            CredentialField(
                value = basicUser,
                onValueChange = onBasicUserChange,
                label = stringResource(R.string.mcp_credential_basic_user),
                enabled = enabled,
            )
            CredentialField(
                value = basicPassword,
                onValueChange = onBasicPasswordChange,
                label = stringResource(R.string.mcp_credential_basic_password),
                enabled = enabled,
                secret = true,
            )
            extraHeaders()
        }
        McpCredentialMethod.OAUTH -> {
            Text(
                text = stringResource(R.string.mcp_credential_oauth_hint),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            extraHeaders()
        }
    }
}

@Composable
private fun CredentialField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    enabled: Boolean,
    secret: Boolean = false,
    multiline: Boolean = false,
    modifier: Modifier = Modifier.fillMaxWidth(),
) {
    val transformation = if (secret) {
        PasswordVisualTransformation()
    } else {
        VisualTransformation.None
    }
TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = !multiline,
        maxLines = if (multiline) 4 else 1,
        enabled = enabled,
        visualTransformation = transformation,
        modifier = modifier,
    )
}

/**
 * 环境变量与请求头的逐项编辑：一行一个「名称 + 值」。工具栏保留完整的本地行状态，
 * 每次编辑都往上抛一份合成文本；名称还没填的行只活在界面上，保存时按原规则被忽略，
 * 因此删空名称不会让整行消失。外部文本被整体重置（弹窗重开）时再按新文本重解析。
 */
@Composable
private fun KeyValueFieldsEditor(
    text: String,
    onTextChange: (String) -> Unit,
    separator: Char,
    enabled: Boolean,
    pinnedKeys: Set<String> = emptySet(),
) {
    val parse: (String) -> List<McpKeyValueField> =
        if (separator == McpKeyValueFields.HEADER_SEPARATOR) {
            McpKeyValueFields::parseHeaders
        } else {
            McpKeyValueFields::parseEnvironment
        }
    val nameLabel = stringResource(R.string.mcp_field_name)
    val valueLabel = stringResource(R.string.mcp_field_value)
    var rows by remember { mutableStateOf(parse(text)) }
    var lastEmitted by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(text) {
        if (text != lastEmitted) {
            rows = parse(text)
            lastEmitted = null
        }
    }
    fun emit(next: List<McpKeyValueField>) {
        rows = next
        val composed = McpKeyValueFields.compose(next, separator)
        lastEmitted = composed
        onTextChange(composed)
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEachIndexed { index, field ->
            val pinned = field.key.trim().isNotEmpty() && field.key.trim() in pinnedKeys
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (pinned) {
                    // 预置变量名分栏放不下（GITEE_AC…），名称直接作标签，只留值输入框。
                    CredentialField(
                        value = field.value,
                        onValueChange = { next ->
                            emit(rows.toMutableList().also { it[index] = field.copy(value = next) })
                        },
                        label = field.key.trim(),
                        enabled = enabled,
                        secret = McpKeyValueFields.isSecretKey(field.key, separator),
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    CredentialField(
                        value = field.key,
                        onValueChange = { next ->
                            emit(rows.toMutableList().also { it[index] = field.copy(key = next) })
                        },
                        label = nameLabel,
                        enabled = enabled,
                        modifier = Modifier.weight(0.9f),
                    )
                    CredentialField(
                        value = field.value,
                        onValueChange = { next ->
                            emit(rows.toMutableList().also { it[index] = field.copy(value = next) })
                        },
                        label = valueLabel,
                        enabled = enabled,
                        secret = McpKeyValueFields.isSecretKey(field.key, separator),
                        modifier = Modifier.weight(1.3f),
                    )
                }
                IconButton(
                    onClick = {
                        emit(rows.filterIndexed { position, _ -> position != index })
                    },
                    enabled = enabled,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = enabled) {
                    rows = rows + McpKeyValueField("", "")
                }
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Add,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MiuixTheme.colorScheme.primary,
            )
            Text(
                text = stringResource(R.string.action_add),
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                color = MiuixTheme.colorScheme.primary,
            )
        }
    }
}

/**
 * 邮箱连接弹窗：只问该邮箱真正支持的登录方式，服务器/端口/TLS 全在目录预设里。
 *
 * 授权码、应用专用密码、邮箱密码各用各的标签；微软这类只认浏览器登录的，
 * 不再摆一个注定失败的密码框。
 */
@Composable
private fun EmailConnectDialog(
    entry: McpConnectorEntry?,
    working: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onOpenSettings: (String) -> Unit,
    onConfirm: (McpConnectorEntry, String, String) -> Unit,
    onOutlookConnected: (McpConnectorEntry, McpOAuthCredential) -> Unit,
) {
    val current = entry ?: return
    val methods = remember(current.id) {
        current.emailLoginMethods.ifEmpty { listOf(EmailLoginMethod.AUTH_CODE) }
    }
    var method by remember(current.id) { mutableStateOf(methods.first()) }
    var address by remember(current.id) { mutableStateOf("") }
    var secret by remember(current.id) { mutableStateOf("") }
    var visible by rememberSaveable(current.id) { mutableStateOf(false) }
    val title = stringResource(R.string.mcp_email_connect_title, current.name)
    if (method == EmailLoginMethod.BROWSER) {
        if (current.id == "outlook_mail") {
            OutlookDeviceCodeDialog(
                title = title,
                busy = working,
                error = error,
                onDismiss = onDismiss,
                onOpenUrl = onOpenSettings,
                onCredential = { onOutlookConnected(current, it) },
            )
        } else {
            val unavailableMessage = stringResource(R.string.mcp_email_intro_browser) + "\n\n" +
                stringResource(R.string.mcp_email_browser_unavailable)
            GlassDialog(
                show = true,
                backdrop = currentGlassOverlayBackdrop(),
                title = title,
                summary = unavailableMessage,
                onDismissRequest = { if (!working) onDismiss() },
            ) {
                TextButton(
                    text = stringResource(R.string.action_close),
                    onClick = { if (!working) onDismiss() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        return
    }
    val introRes = McpConnectorCatalog.loginMethodIntro(method)
    val secretLabelRes = McpConnectorCatalog.loginMethodSecretLabel(method)
    val actionRes = McpConnectorCatalog.loginMethodAction(method)
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = title,
        onDismissRequest = { if (!working) onDismiss() },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            if (methods.size > 1) {
                GlassSegmentedTabRow(
                    tabs = methods.map { stringResource(it.labelRes) },
                    selectedIndex = methods.indexOf(method).coerceAtLeast(0),
                    onSelect = { index ->
                        methods.getOrNull(index)?.let {
                            method = it
                            secret = ""
                        }
                    },
                    backdrop = rememberLayerBackdrop(),
                    surfaceAlpha = 0f,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                text = stringResource(introRes),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (actionRes != null && current.tokenUrl.isNotBlank()) {
                TextButton(
                    text = stringResource(actionRes),
                    onClick = { onOpenSettings(current.tokenUrl) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            SettingsTextField(
                label = stringResource(R.string.mcp_email_address),
                value = address,
                enabled = !working,
                onChange = { address = it },
            )
            SettingsTextField(
                label = stringResource(secretLabelRes),
                value = secret,
                secret = true,
                enabled = !working,
                onChange = { secret = it },
            )
            Text(
                text = stringResource(R.string.mcp_email_secret_saved),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            error?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
        DialogActions(
            confirmText = if (working) {
                stringResource(R.string.mcp_connecting)
            } else {
                stringResource(R.string.mcp_email_verify_connect)
            },
            confirmEnabled = !working && address.isNotBlank() && secret.isNotBlank(),
            cancelEnabled = !working,
            onCancel = { if (!working) onDismiss() },
            onConfirm = { onConfirm(current, address, secret) },
        )
    }
}

/**
 * Outlook 设备代码登录：先显示微软给的验证码，用户在浏览器里输入完成授权。
 * 轮询成功后把凭据交给上层保存，弹窗只在失败时留下原因。
 */
@Composable
private fun OutlookDeviceCodeDialog(
    title: String,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onCredential: (McpOAuthCredential) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val controller = remember { AgentRunController() }
    var device by remember { mutableStateOf<MicrosoftDeviceCode?>(null) }
    var starting by remember { mutableStateOf(false) }
    var loginError by remember { mutableStateOf<String?>(null) }
    var copied by remember { mutableStateOf(false) }

    val cancel: () -> Unit = {
        controller.cancel()
        onDismiss()
    }
    val start: () -> Unit = {
        if (!starting) {
            starting = true
            loginError = null
            copied = false
            scope.launch {
                val started = withContext(Dispatchers.IO) {
                    runCatching { MicrosoftGraphAuth.startDeviceCode(controller) }
                }
                started.onFailure { failure ->
                    starting = false
                    if (failure !is AgentRunCancelledException && failure !is CancellationException) {
                        loginError = failure.message ?: "Microsoft 登录失败，请稍后重试"
                    }
                }.onSuccess { value ->
                    device = value
                    onOpenUrl(value.verificationUri)
                    val result = withContext(Dispatchers.IO) {
                        runCatching { MicrosoftGraphAuth.pollForToken(value, controller) }
                    }
                    starting = false
                    result.onSuccess(onCredential).onFailure { failure ->
                        if (failure !is AgentRunCancelledException && failure !is CancellationException) {
                            loginError = failure.message ?: "Microsoft 登录失败，请稍后重试"
                        }
                    }
                }
            }
        }
    }

    val current = device
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = title,
        onDismissRequest = { if (!busy) cancel() },
    ) {
        Column(
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.mcp_email_outlook_intro),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            if (current != null) {
                Text(
                    text = stringResource(R.string.mcp_email_outlook_code_label),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                )
                Text(
                    text = current.userCode,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
                TextButton(
                    text = stringResource(
                        if (copied) {
                            R.string.mcp_email_outlook_copied
                        } else {
                            R.string.mcp_email_outlook_copy_code
                        },
                    ),
                    onClick = {
                        clipboard.setText(AnnotatedString(current.userCode))
                        copied = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (starting) {
                    Text(
                        text = stringResource(R.string.mcp_email_outlook_waiting),
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
            (loginError ?: error)?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
        }
        DialogActions(
            confirmText = when {
                current == null -> stringResource(R.string.mcp_email_outlook_start)
                busy -> stringResource(R.string.mcp_email_outlook_adding)
                else -> stringResource(R.string.mcp_email_outlook_open_page)
            },
            confirmEnabled = !busy && (current != null || !starting),
            cancelEnabled = !busy,
            onCancel = cancel,
            onConfirm = {
                if (current == null) start() else onOpenUrl(current.verificationUri)
            },
        )
    }
}

/** 把地址与授权码填进预设环境；只替换凭证键与发件地址，其余变量原样保留。 */
internal fun withEmailCredentials(template: String, address: String, secret: String): String =
    template.lineSequence().joinToString("\n") { line ->
        val key = line.substringBefore('=').trim()
        when (key) {
            "IMAP_USER", "SMTP_USER", "SENDER_EMAILS" -> "$key=$address"
            "IMAP_PASSWORD", "SMTP_PASSWORD" -> "$key=$secret"
            else -> line
        }
    }

private data class ImportedMcpConfig(
    val name: String,
    val url: String,
    val command: String,
    val environment: String,
    val headers: String,
)

/**
 * 兼容 Claude Desktop 的 `mcpServers` 结构与扁平结构：
 * `{ "mcpServers": { "name": { "url": "...", "headers": {...} } } }`
 * 或 `{ "name": "...", "url": "...", "command": "...", "args": [...], "env": {...} }`。
 */
private fun parseMcpJson(text: String): ImportedMcpConfig {
    val root = runCatching { JSONObject(text) }.getOrElse {
        throw IllegalArgumentException("不是有效的 JSON")
    }
    val holder = root.optJSONObject("mcpServers") ?: root.optJSONObject("servers")
    val name: String
    val config: JSONObject
    if (holder != null) {
        val key = holder.keys().asSequence().firstOrNull()
            ?: throw IllegalArgumentException("mcpServers 为空")
        name = key
        config = holder.optJSONObject(key)
            ?: throw IllegalArgumentException("$key 不是对象")
    } else {
        name = root.optString("name")
        config = root
    }
    val url = config.optString("url").ifBlank { config.optString("serverUrl") }
    val baseCommand = when (val raw = config.opt("command")) {
        is JSONArray -> (0 until raw.length()).joinToString(" ") { raw.optString(it) }
        else -> config.optString("command")
    }
    val args = config.optJSONArray("args")
    val command = if (args != null && args.length() > 0) {
        (listOf(baseCommand) + (0 until args.length()).map { args.optString(it) })
            .filter { it.isNotBlank() }
            .joinToString(" ")
    } else {
        baseCommand
    }
    if (url.isBlank() && command.isBlank()) {
        throw IllegalArgumentException("JSON 里没有 url 或 command")
    }
    return ImportedMcpConfig(
        name = name.ifBlank { config.optString("name") },
        url = url,
        command = command,
        environment = mapJsonLines(config.optJSONObject("env"), "="),
        headers = mapJsonLines(config.optJSONObject("headers"), ": "),
    )
}

private fun mapJsonLines(obj: JSONObject?, separator: String): String {
    if (obj == null) return ""
    return obj.keys().asSequence().joinToString("\n") { key ->
        "$key$separator${obj.optString(key)}"
    }
}
