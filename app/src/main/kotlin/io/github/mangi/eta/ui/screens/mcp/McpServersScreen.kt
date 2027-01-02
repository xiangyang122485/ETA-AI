package io.github.mangi.eta.ui.screens.mcp

import android.app.Activity
import android.content.Intent
import android.content.res.Resources
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.mcp.McpHttpStatusException
import io.github.mangi.eta.agent.mcp.McpOAuthClient
import io.github.mangi.eta.agent.mcp.McpOAuthClientOverrides
import io.github.mangi.eta.agent.mcp.McpOAuthManager
import io.github.mangi.eta.agent.mcp.McpRunSnapshot
import io.github.mangi.eta.agent.mcp.McpServerManager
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
import io.github.mangi.eta.data.model.McpProtocolMode
import io.github.mangi.eta.data.model.McpServerSetting
import io.github.mangi.eta.data.repository.McpServerRepository
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ListEmptyState
import io.github.mangi.eta.ui.components.ScaffoldPage
import io.github.mangi.eta.ui.components.SecretVisibilityToggleButton
import io.github.mangi.eta.ui.components.SecureTextField
import io.github.mangi.eta.ui.components.TopBarActionButton
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.components.glassOverlayTextFieldColors
import io.github.mangi.eta.ui.navigation.AppRoute
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.ui.screens.tools.GroupBatchTogglePill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Add
import top.yukonga.miuix.kmp.icon.symbol.MoreConnections
import top.yukonga.miuix.kmp.preference.ArrowPreference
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
    val nameState = remember { TextFieldState() }
    val urlState = remember { TextFieldState() }
    val tokenState = remember { TextFieldState() }
    val oauthClientIdState = remember { TextFieldState() }
    val oauthClientSecretState = remember { TextFieldState() }
    val oauthScopeState = remember { TextFieldState() }
    var addAuthMode by remember { mutableStateOf(McpAuthorizationType.NONE) }
    var showAddOAuthAdvanced by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var pendingAuthUrl by remember { mutableStateOf<String?>(null) }
    var authController by remember { mutableStateOf<AgentRunController?>(null) }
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

    DisposableEffect(Unit) {
        onDispose { authController?.cancel() }
    }

    var oauthAuthorizedByServerId by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    LaunchedEffect(servers) {
        val oauthServers = servers.filter { it.authorizationType == McpAuthorizationType.OAUTH }
        oauthAuthorizedByServerId = if (oauthServers.isEmpty()) {
            emptyMap()
        } else {
            withContext(Dispatchers.IO) {
                oauthServers.associate { server ->
                    server.id to (McpServerRepository.oauthCredential(server.id)?.isAuthorized == true)
                }
            }
        }
    }

    val totalTools = servers.sumOf { it.tools.size }
    val totalEnabledTools = servers.sumOf { server ->
        server.tools.count { it.name in server.enabledToolNames }
    }
    val activeRunTools = servers.filter { it.enabled }.sumOf { it.activeTools.size }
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

    val cancelAddAuth: () -> Unit = {
        authController?.cancel()
        authController = null
        pendingAuthUrl = null
        working = false
    }

    val resetAddForm: () -> Unit = {
        nameState.clearText()
        urlState.clearText()
        tokenState.clearText()
        oauthClientIdState.clearText()
        oauthClientSecretState.clearText()
        oauthScopeState.clearText()
        addAuthMode = McpAuthorizationType.NONE
        showAddOAuthAdvanced = false
        pendingAuthUrl = null
        error = null
    }

    val onConfirmAdd: () -> Unit = {
        val normalizedName = nameState.text.toString().trim()
        val normalizedUrl = urlState.text.toString().trim()
        val token = tokenState.text.toString()
        val selectedAuthMode = addAuthMode
        val oauthOverrides = McpOAuthClientOverrides(
            clientId = oauthClientIdState.text.toString(),
            clientSecret = oauthClientSecretState.text.toString(),
            scope = oauthScopeState.text.toString(),
        )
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
                pendingAuthUrl = null
                val controller = AgentRunController()
                authController = controller
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        if (selectedAuthMode == McpAuthorizationType.OAUTH) {
                            val credential = McpOAuthManager.authorize(
                                serverUrl = normalizedUrl,
                                overrides = oauthOverrides,
                                controller = controller,
                            ) { authUrl ->
                                scope.launch {
                                    if (!controller.isCancelled) {
                                        pendingAuthUrl = authUrl
                                        openMcpOAuthBrowser(context, authUrl)?.let { browserErr ->
                                            error = browserErr
                                        }
                                    }
                                }
                            }
                            controller.throwIfCancelled()
                            val draft = McpServerSetting(
                                id = "",
                                name = normalizedName,
                                url = normalizedUrl,
                                protocolMode = McpProtocolMode.AUTO,
                                authorizationType = McpAuthorizationType.OAUTH,
                            )
                            val discovered = McpServerManager.discover(draft, credential.accessToken)
                            McpServerRepository.add(discovered, oauthCredential = credential)
                        } else {
                            val effectiveMode = if (selectedAuthMode == McpAuthorizationType.BEARER && token.isNotBlank()) {
                                McpAuthorizationType.BEARER
                            } else {
                                McpAuthorizationType.NONE
                            }
                            val draft = McpServerSetting(
                                id = "",
                                name = normalizedName,
                                url = normalizedUrl,
                                protocolMode = McpProtocolMode.AUTO,
                                authorizationType = effectiveMode,
                            )
                            val discovered = McpServerManager.discover(
                                draft,
                                if (effectiveMode == McpAuthorizationType.BEARER) token else null,
                            )
                            McpServerRepository.add(
                                discovered,
                                bearerToken = if (effectiveMode == McpAuthorizationType.BEARER) token else "",
                            )
                        }
                    }
                }
                if (authController === controller) authController = null
                working = false
                pendingAuthUrl = null
                result.onSuccess {
                    showAdd = false
                    resetAddForm()
                    val messageRes = if (it.toolsTruncationReason != null) {
                        R.string.mcp_server_added_truncated
                    } else {
                        R.string.mcp_server_added
                    }
                    Toast.makeText(
                        context,
                        resources.getString(R.string.mcp_server_added, it.tools.size),
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { failure ->
                    if (failure is AgentRunCancelledException) return@onFailure
                    val requiresOAuth = selectedAuthMode == McpAuthorizationType.NONE &&
                        failure is McpHttpStatusException &&
                        failure.code == 401 &&
                        failure.wwwAuthenticate?.let { McpOAuthClient.parseBearerChallenge(it.lines()) } != null
                    if (requiresOAuth) {
                        addAuthMode = McpAuthorizationType.OAUTH
                        error = resources.getString(R.string.mcp_oauth_detected_hint)
                    } else {
                        error = failure.message ?: resources.getString(R.string.mcp_connection_failed)
                    }
                }
            }
        }
    }

    ScaffoldPage(
        title = stringResource(R.string.route_mcp_servers),
        onBack = onBack,
        actions = {
            TopBarActionButton(
                icon = MiuixIcons.Symbol.Add,
                contentDescription = stringResource(R.string.mcp_add_server),
                onClick = { showAdd = true },
            )
        },
        overlay = {
            GlassDialog(
                show = showAdd,
                backdrop = currentGlassOverlayBackdrop(),
                title = stringResource(R.string.mcp_add_server),
                onDismissRequest = { if (!working) showAdd = false },
            ) {
                Column(modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp)) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        GlassTextField(
                            state = nameState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.mcp_server_name),
                            enabled = !working,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GlassTextField(
                            state = urlState,
                            lineLimits = TextFieldLineLimits.SingleLine,
                            label = stringResource(R.string.mcp_server_url),
                            enabled = !working,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        McpAuthModeSelector(
                            selectedMode = addAuthMode,
                            enabled = !working,
                            onSelect = { mode ->
                                addAuthMode = mode
                                error = null
                            },
                        )
                        when (addAuthMode) {
                            McpAuthorizationType.BEARER -> {
                                var bearerVisible by remember { mutableStateOf(false) }
                                SecureTextField(
                                    state = tokenState,
                                    label = stringResource(R.string.mcp_bearer_optional),
                                    colors = glassOverlayTextFieldColors(),
                                    enabled = !working,
                                    visible = bearerVisible,
                                    trailingIcon = {
                                        SecretVisibilityToggleButton(
                                            visible = bearerVisible,
                                            enabled = !working,
                                            onToggle = { bearerVisible = !bearerVisible },
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                            McpAuthorizationType.OAUTH -> {
                                Text(
                                    text = stringResource(
                                        when {
                                            working && pendingAuthUrl != null -> R.string.mcp_oauth_waiting_browser
                                            working -> R.string.mcp_oauth_discovering
                                            else -> R.string.mcp_oauth_add_hint
                                        },
                                    ),
                                    style = MiuixTheme.textStyles.body2,
                                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                )
                                McpOAuthAdvancedFields(
                                    expanded = showAddOAuthAdvanced,
                                    onToggleExpanded = { showAddOAuthAdvanced = !showAddOAuthAdvanced },
                                    clientIdState = oauthClientIdState,
                                    clientSecretState = oauthClientSecretState,
                                    scopeState = oauthScopeState,
                                    enabled = !working,
                                )
                            }
                        }
                        error?.let {
                            Text(
                                text = it,
                                style = MiuixTheme.textStyles.body2,
                                color = MiuixTheme.colorScheme.error,
                            )
                        }
                    }
                    val activeAuthUrl = pendingAuthUrl
                    DialogActions(
                        modifier = Modifier.padding(top = 16.dp),
                        confirmText = when {
                            working && activeAuthUrl != null -> stringResource(R.string.mcp_oauth_open_browser)
                            working -> stringResource(R.string.mcp_connecting)
                            addAuthMode == McpAuthorizationType.OAUTH -> stringResource(R.string.mcp_oauth_authorize_and_add)
                            else -> stringResource(R.string.mcp_add_server)
                        },
                        confirmEnabled = !working || activeAuthUrl != null,
                        onCancel = {
                            if (working) {
                                cancelAddAuth()
                            } else {
                                showAdd = false
                            }
                        },
                        onConfirm = {
                            if (working && activeAuthUrl != null) {
                                error = openMcpOAuthBrowser(context, activeAuthUrl)
                            } else {
                                onConfirmAdd()
                            }
                        },
                    )
                }
            }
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
                    endActions = {
                        Text(
                            text = if (hostStatus.running) {
                                stringResource(R.string.mcp_host_status_running)
                            } else {
                                stringResource(R.string.status_disabled)
                            },
                            fontSize = MiuixTheme.textStyles.body2.fontSize,
                            color = if (hostStatus.running) {
                                MiuixTheme.colorScheme.primary
                            } else {
                                MiuixTheme.colorScheme.onSurfaceVariantActions
                            },
                        )
                    },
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
                    SmallTitle(
                        if (servers.isEmpty()) {
                            stringResource(R.string.mcp_group_external_servers)
                        } else {
                            stringResource(R.string.mcp_configured_servers, servers.size)
                        },
                    )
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
                        icon = MiuixIcons.Symbol.MoreConnections,
                        action = {
                            TextButton(
                                text = stringResource(R.string.mcp_add_server),
                                onClick = { showAdd = true },
                            )
                        },
                    )
                } else {
                    servers.forEach { server ->
                        val summaryText = if (
                            server.authorizationType == McpAuthorizationType.OAUTH &&
                            oauthAuthorizedByServerId[server.id] == false
                        ) {
                            stringResource(R.string.mcp_server_row_summary_reauth)
                        } else {
                            val summaryRes = if (server.toolsTruncationReason != null) {
                                R.string.mcp_server_row_summary_truncated
                            } else {
                                R.string.mcp_server_row_summary
                            }
                            stringResource(
                                summaryRes,
                                server.activeTools.size,
                                server.tools.size,
                            )
                        }
                        ArrowPreference(
                            title = server.name,
                            summary = summaryText,
                            onClick = { onNavigate(AppRoute.McpServerDetail(server.id)) },
                        )
                    }
                }
            }
            if (activeRunTools > McpRunSnapshot.DIRECT_TOOL_LIMIT) {
                FooterHint(
                    text = stringResource(
                        R.string.mcp_catalog_mode_hint,
                        activeRunTools,
                        McpRunSnapshot.DIRECT_TOOL_LIMIT,
                    ),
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
