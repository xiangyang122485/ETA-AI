package io.github.mangi.eta.ui.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.mangi.eta.EtaApp
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.browser.browserPagePool
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.DeviceLocationProvider
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.agent.display.ParkOutcome
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.data.model.Project
import io.github.mangi.eta.ui.screens.projects.MoveToProjectSheet
import io.github.mangi.eta.ui.screens.projects.ProjectEditorSheet
import io.github.mangi.eta.ui.screens.projects.ProjectEmptyChatState
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTaskDetailScreen
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTaskEditorScreen
import io.github.mangi.eta.ui.screens.scheduled.ScheduledTasksScreen
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.repository.FreeModelPoolsRefresher
import io.github.mangi.eta.data.repository.RuntimeConfigRepository
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.ui.screens.settings.AppearanceSettingsScreen
import io.github.mangi.eta.ui.screens.settings.DeveloperOptionsScreen
import io.github.mangi.eta.ui.screens.settings.SidecarSettingsScreen
import io.github.mangi.eta.ui.screens.settings.DeveloperPromptScreen
import io.github.mangi.eta.ui.IncomingShareRequest
import io.github.mangi.eta.ui.ConversationFlowSettingsScreen
import io.github.mangi.eta.ui.WebSearchSettingsScreen
import io.github.mangi.eta.ui.screens.settings.SettingsScreen
import io.github.mangi.eta.ui.screens.plugins.PluginPageScreen
import io.github.mangi.eta.ui.screens.plugins.MarketUploadHost
import io.github.mangi.eta.ui.screens.plugins.PluginMarketScreen
import io.github.mangi.eta.ui.screens.plugins.PluginSettingsScreen
import io.github.mangi.eta.ui.screens.plugins.runPluginFeatureWithFeedback
import io.github.mangi.eta.ui.screens.skills.skillsWithActivePlugins
import io.github.mangi.eta.ui.components.AgentApprovalRequestsDialog
import io.github.mangi.eta.ui.components.pane.DeleteParticleController
import io.github.mangi.eta.ui.components.pane.DeleteParticleHost
import io.github.mangi.eta.ui.components.pane.LocalDeleteParticleController
import io.github.mangi.eta.ui.components.AgentAskUserDialog
import io.github.mangi.eta.ui.components.ChatImagePreviewHost
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.LocalChatImagePreviewer
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import io.github.mangi.eta.ui.model.AUTOSTART_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.AgentCloudDriveAction
import io.github.mangi.eta.ui.model.AgentEvolutionAction
import io.github.mangi.eta.agent.termux.TermuxAccess
import io.github.mangi.eta.ui.model.AgentHomeAction
import io.github.mangi.eta.ui.model.AgentKnowledgeAction
import io.github.mangi.eta.ui.model.AgentMemoryAction
import io.github.mangi.eta.ui.model.AgentSkillsAction
import io.github.mangi.eta.ui.model.AgentSystemEnhanceAction
import io.github.mangi.eta.ui.model.AgentToolsAction
import io.github.mangi.eta.ui.model.ConversationSummaryUi
import io.github.mangi.eta.ui.model.HEALTH_CONNECT_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.LOCAL_NETWORK_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.NOTES_CLI_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.TERMUX_PERMISSION_ITEM_ID
import io.github.mangi.eta.ui.model.PermissionHealthAction
import io.github.mangi.eta.ui.model.PermissionStatusUi
import io.github.mangi.eta.ui.model.roleplayChatUi
import io.github.mangi.eta.ui.navigation.AgentNavigator
import io.github.mangi.eta.ui.navigation.AppRoute
import io.github.mangi.eta.ui.screens.providers.CommunityCatalogProviderScreen
import io.github.mangi.eta.ui.screens.providers.CommunityCatalogScreen
import io.github.mangi.eta.ui.screens.providers.ModelProviderDetailScreen
import io.github.mangi.eta.ui.screens.providers.ModelProviderListScreen
import io.github.mangi.eta.ui.screens.backup.DataBackupScreen
import io.github.mangi.eta.ui.screens.browser.AgentBrowserActivity
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.ui.screens.characters.CharacterDetailScreen
import io.github.mangi.eta.ui.screens.characters.CharacterEditorScreen
import io.github.mangi.eta.ui.screens.characters.CharacterLibraryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterMemoryScreen
import io.github.mangi.eta.ui.screens.characters.CharacterPersonaScreen
import io.github.mangi.eta.ui.screens.cloud.CloudDriveProviderScreen
import io.github.mangi.eta.ui.screens.device.DeviceDetailScreen
import io.github.mangi.eta.ui.screens.device.DevicePairCodeScreen
import io.github.mangi.eta.ui.screens.device.DevicePairScreen
import io.github.mangi.eta.ui.screens.device.DeviceRemoteScreen
import io.github.mangi.eta.ui.screens.device.DeviceSpaceScreen
import io.github.mangi.eta.ui.screens.device.LanDiscoveryScreen
import io.github.mangi.eta.ui.screens.device.PrintServiceScreen
import io.github.mangi.eta.ui.screens.doctor.DoctorScreen
import io.github.mangi.eta.ui.screens.device.HomeDeviceScreen
import io.github.mangi.eta.ui.screens.device.HomePlatformAuthScreen
import io.github.mangi.eta.ui.screens.device.HomePlatformMarketScreen
import io.github.mangi.eta.ui.screens.device.HomePlatformScreen
import io.github.mangi.eta.ui.screens.mcp.QqBotScreen
import io.github.mangi.eta.ui.screens.device.SshHostScreen
import io.github.mangi.eta.ui.screens.enhance.SystemEnhanceScreen
import io.github.mangi.eta.ui.screens.evolution.AgentEvolutionScreen
import io.github.mangi.eta.ui.screens.home.AgentHomeScreen
import io.github.mangi.eta.ui.screens.knowledge.AgentKnowledgeScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerCallsScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerDetailScreen
import io.github.mangi.eta.ui.screens.mcp.McpServerHostScreen
import io.github.mangi.eta.ui.screens.mcp.McpServersScreen
import io.github.mangi.eta.ui.screens.memory.AgentMemoryScreen
import io.github.mangi.eta.ui.screens.permissions.PermissionHealthScreen
import io.github.mangi.eta.ui.screens.settings.AssistantOverlaySettingsScreen
import io.github.mangi.eta.ui.screens.settings.ConversationTitleSettingsScreen
import io.github.mangi.eta.ui.screens.settings.DeviceSecuritySettingsScreen
import io.github.mangi.eta.ui.screens.settings.PetSettingsScreen
import io.github.mangi.eta.ui.screens.skills.AgentSkillsScreen
import io.github.mangi.eta.ui.screens.subagent.ConversationRolePickerSheet
import io.github.mangi.eta.ui.screens.subagent.RoleLibraryScreen
import io.github.mangi.eta.ui.screens.subagent.SubagentSettingsScreen
import io.github.mangi.eta.agent.team.SuperAgentRepository
import io.github.mangi.eta.agent.team.TeamBoardRepository
import io.github.mangi.eta.agent.model.AgentControlCatalog
import io.github.mangi.eta.ui.screens.team.InviteAgentSheet
import io.github.mangi.eta.ui.screens.team.AgentTeamScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxEnvironmentScreen
import io.github.mangi.eta.ui.screens.terminal.LinuxFilesScreen
import io.github.mangi.eta.ui.screens.terminal.RuntimeDetailScreen
import io.github.mangi.eta.ui.screens.terminal.RuntimeMarketScreen
import io.github.mangi.eta.ui.screens.usage.TokenUsageScreen
import io.github.mangi.eta.ui.screens.terminal.SharedFoldersScreen
import io.github.mangi.eta.ui.screens.terminal.TerminalEntryScreen
import io.github.mangi.eta.ui.screens.terminal.WorkspaceScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenGalleryScreen
import io.github.mangi.eta.ui.screens.imagegen.ImageGenSettingsScreen
import io.github.mangi.eta.ui.screens.videogen.VideoGenSettingsScreen
import io.github.mangi.eta.ui.screens.multimodal.MultimodalSettingsScreen
import io.github.mangi.eta.ui.screens.tools.AgentToolsScreen
import io.github.mangi.eta.ui.screens.tools.VirtualScreenSettingsScreen
import io.github.mangi.eta.ui.screens.tools.VirtualScreenViewerScreen
import io.github.mangi.eta.ui.screens.settings.SettingsScreen
import io.github.mangi.eta.ui.screens.voice.SpeechAsrModelMarketScreen
import io.github.mangi.eta.ui.screens.voice.SpeechBroadcastScreen
import io.github.mangi.eta.ui.screens.voice.SpeechOssScreen
import io.github.mangi.eta.ui.screens.voice.SpeechRecognitionScreen
import io.github.mangi.eta.ui.screens.voice.SpeechSettingsScreen
import io.github.mangi.eta.ui.screens.voice.SpeechSynthesisScreen
import io.github.mangi.eta.ui.screens.voice.SpeechTtsModelMarketScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassTextField
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.NavDisplayEffects
import top.yukonga.miuix.kmp.nav.core.rememberNavBackStack
import top.yukonga.miuix.kmp.nav.core.rememberNavSystemCornerRadius
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import io.github.mangi.eta.ui.state.AgentAppState
import io.github.mangi.eta.ui.state.ArchivedConversationRequest
import io.github.mangi.eta.ui.state.CharacterLibraryViewModel
import io.github.mangi.eta.ui.state.CommunityCatalogViewModel
import io.github.mangi.eta.ui.state.ConversationMarkdownExporter
import io.github.mangi.eta.ui.state.TerminalProjectTarget
import io.github.mangi.eta.ui.state.buildToolsState

internal fun shouldReconcilePluginPageRoute(
    route: AppRoute.PluginPage,
    currentRoute: top.yukonga.miuix.kmp.nav.core.NavKey?,
    pageIsActive: Boolean,
): Boolean = currentRoute == route && !pageIsActive

internal fun reconcilePluginPageRoute(
    route: AppRoute.PluginPage,
    currentRoute: top.yukonga.miuix.kmp.nav.core.NavKey?,
    pageIsActive: Boolean,
    navigator: AgentNavigator,
) {
    if (pageIsActive || route !in navigator.backStack) return
    if (currentRoute != route) {
        navigator.backStack.remove(route)
        return
    }
    val routeIndex = navigator.backStack.indexOf(route)
    val previousRoute = navigator.backStack.getOrNull(routeIndex - 1)
    if (previousRoute == AppRoute.PluginSettings || routeIndex == 0) {
        navigator.replace(AppRoute.PluginSettings)
    } else {
        navigator.backStack.remove(route)
    }
}

internal fun reconcileInactivePluginPageRoutes(
    routes: List<AppRoute.PluginPage>,
    activePageIds: Set<String>,
    navigator: AgentNavigator,
) {
    routes.forEach { route ->
        reconcilePluginPageRoute(
            route = route,
            currentRoute = navigator.current(),
            pageIsActive = route.pageId in activePageIds,
            navigator = navigator,
        )
    }
}

@Composable
internal fun PluginPageRoute(
    route: AppRoute.PluginPage,
    navigator: AgentNavigator,
    onBack: () -> Unit,
    onRunFeature: (String) -> Unit,
    pluginHost: PluginHost? = EtaKernel.pluginHost(),
) {
    val surfaceRevision = pluginHost?.surfaceRevision?.collectAsState()?.value ?: 0L
    val page = remember(route, pluginHost, surfaceRevision) {
        EtaKernel.uiPages(pluginHost).firstOrNull { it.id == route.pageId }
    }
    val pageStillActive = EtaKernel.uiPages(pluginHost).any { it.id == route.pageId }
    SideEffect {
        reconcilePluginPageRoute(route, navigator.current(), pageStillActive, navigator)
    }
    LaunchedEffect(surfaceRevision, route.pageId) {
        reconcilePluginPageRoute(
            route,
            navigator.current(),
            EtaKernel.uiPages(pluginHost).any { it.id == route.pageId },
            navigator,
        )
    }
    if (page == null || !pageStillActive) return
    PluginPageScreen(page = page, surfaceRevision = surfaceRevision, onBack = onBack, onRunFeature = onRunFeature)
}

/**
 * Agent App 根组件：持有本地导航栈，并把 Screen actions 交给 [AgentAppState]。
 */
@Composable
fun AgentAppRoot(
    assistantConversationKey: String? = null,
    requestedConversationId: String? = null,
    onRequestedConversationOpened: () -> Unit = {},
    requestedArchivedConversation: ArchivedConversationRequest? = null,
    onArchivedConversationOpened: () -> Unit = {},
    requestedScheduledTaskId: String? = null,
    onScheduledTaskOpened: () -> Unit = {},
    openEvolution: Boolean = false,
    onEvolutionOpened: () -> Unit = {},
    openScheduledTasks: Boolean = false,
    onScheduledTasksOpened: () -> Unit = {},
    sharedContent: IncomingShareRequest? = null,
    onSharedContentAccepted: () -> Unit = {},
    openSpeechSettings: Boolean = false,
    openTerminal: Boolean = false,
    openMcpServerHost: Boolean = false,
    onTerminalOpened: () -> Unit = {},
    onMcpServerHostOpened: () -> Unit = {},
    onSpeechSettingsOpened: () -> Unit = {},
    onAssistantConversationOpened: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val uiScope = rememberCoroutineScope()
    var homeModelPickerRequest by remember { mutableIntStateOf(0) }
    val backStack = rememberNavBackStack<AppRoute>(AppRoute.Home)
    LaunchedEffect(openSpeechSettings) {
        if (openSpeechSettings) {
            // 栈内已有同一路由时再 add 会触发 miuix-nav 的 Duplicate contentKey 崩溃。
            if (AppRoute.SpeechSettings !in backStack) backStack.add(AppRoute.SpeechSettings)
            onSpeechSettingsOpened()
        }
    }
    LaunchedEffect(openTerminal) {
        if (openTerminal) {
            if (AppRoute.Terminal !in backStack) backStack.add(AppRoute.Terminal)
            onTerminalOpened()
        }
    }
    LaunchedEffect(openMcpServerHost) {
        if (openMcpServerHost) {
            if (AppRoute.McpServerHost !in backStack) backStack.add(AppRoute.McpServerHost)
            onMcpServerHostOpened()
        }
    }
    val navigator = remember(backStack) { AgentNavigator(backStack) }
    val routePluginHost = EtaKernel.pluginHost()
    val routeSurfaceRevision = routePluginHost?.surfaceRevision?.collectAsState()?.value ?: 0L
    LaunchedEffect(routeSurfaceRevision, backStack) {
        val activePageIds = EtaKernel.uiPages(routePluginHost).mapTo(mutableSetOf()) { it.id }
        reconcileInactivePluginPageRoutes(
            routes = backStack.filterIsInstance<AppRoute.PluginPage>(),
            activePageIds = activePageIds,
            navigator = navigator,
        )
    }
    var navigationResetKey by rememberSaveable { mutableIntStateOf(0) }
    val appViewModel = viewModel<AgentAppViewModel>()
    val agentState = appViewModel.state
    LaunchedEffect(routeSurfaceRevision) { agentState.reconcileContextSourceSelection() }
    val skills = appViewModel.skills
    val memory = appViewModel.memory
    val permissionHealth = appViewModel.permissionHealth
    val knowledge = appViewModel.knowledge
    val cloudDrives = appViewModel.cloudDrives
    val evolution = appViewModel.evolution
    LaunchedEffect(openEvolution) {
        if (openEvolution) {
            // 页面已在前台时通知仍然要生效：新教训刚写入，重读一次才能看见；重推同一路由会被导航栈忽略。
            if (backStack.lastOrNull() == AppRoute.Evolution) {
                appViewModel.evolution.refresh()
            } else if (AppRoute.Evolution !in backStack) {
                backStack.add(AppRoute.Evolution)
            }
            onEvolutionOpened()
        }
    }
    LaunchedEffect(openScheduledTasks) {
        if (openScheduledTasks) {
            if (AppRoute.ScheduledTasks !in backStack) {
                backStack.add(AppRoute.ScheduledTasks)
            }
            onScheduledTasksOpened()
        }
    }
    val runtimeActive by AgentRuntimeService.keepScreenOn.collectAsState()
    val view = LocalView.current
    val keepScreenOn = backStack.lastOrNull() == AppRoute.Home &&
        agentState.homeState.isStreaming && runtimeActive
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    val configuration = LocalConfiguration.current
    val toolsState = remember(configuration) { buildToolsState(context) }
    val characterStore = viewModel<CharacterLibraryViewModel>().store
    val communityCatalogStore = viewModel<CommunityCatalogViewModel>().store
    val requestExecutionNotifications = rememberExecutionNotificationRequest()
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest(permissionHealth::refreshPermissionHealth)
    val requestHealthConnectPermission = rememberHealthConnectPermissionRequest(permissionHealth::refreshPermissionHealth)
    val requestNotesCliToken = rememberNotesCliTokenRequest(permissionHealth::refreshPermissionHealth)
    val requestTermuxPermission = rememberTermuxPermissionRequest(permissionHealth::refreshPermissionHealth)
    // Agent 在 termux_run 里发现没授权时会发这个请求；当前界面直接弹系统权限框。
    LaunchedEffect(Unit) {
        TermuxAccess.permissionRequests.collect { requestTermuxPermission() }
    }
    val locationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionHealth.refreshPermissionHealth()
    }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                RootAccess.refresh(context)
                permissionHealth.refreshPermissionHealth()
                agentState.refreshRuntimeResults()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var conversationPaneOpen by rememberSaveable { mutableStateOf(false) }
    var characterRoleInviteOpen by rememberSaveable { mutableStateOf(false) }
    var conversationRenameTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var conversationDeleteTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var batchConversationDeleteTarget by remember { mutableStateOf<List<ConversationSummaryUi>?>(null) }
    var batchConversationDeleteDone by remember { mutableStateOf<(() -> Unit)?>(null) }
    var conversationExportTarget by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    var projectEditorRequest by remember { mutableStateOf<ProjectEditorRequest?>(null) }
    var moveToProjectRequest by remember { mutableStateOf<MoveToProjectRequest?>(null) }
    var projectDeleteTarget by remember { mutableStateOf<Project?>(null) }
    var messageDeleteTarget by remember { mutableStateOf<MessageMutationTarget?>(null) }
    var messageRegenerateTarget by remember { mutableStateOf<MessageMutationTarget?>(null) }
    val conversationExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/markdown"),
    ) { uri ->
        val target = conversationExportTarget
        conversationExportTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            try {
                val output = context.contentResolver.openOutputStream(uri)
                    ?: error(resources.getString(R.string.conversation_export_failed))
                try {
                    val exported = agentState.exportConversationMarkdown(target.id, output)
                    if (!exported) error(resources.getString(R.string.conversation_export_failed))
                } finally {
                    output.close()
                }
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_exported),
                    Toast.LENGTH_SHORT,
                ).show()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.conversation_export_failed),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(Unit) {
        RuntimeConfigRepository.ensureDefaults(EtaApp.serviceInstance)
        FreeModelPoolsRefresher.refreshIfStale()
    }

    LaunchedEffect(requestedConversationId) {
        val conversationId = requestedConversationId ?: return@LaunchedEffect
        agentState.selectConversation(conversationId)
        conversationPaneOpen = false
        navigator.popToHome()
        onRequestedConversationOpened()
    }

    LaunchedEffect(requestedArchivedConversation) {
        val request = requestedArchivedConversation ?: return@LaunchedEffect
        // 外部入口的结果要先导入归档才有会话；找不到时停在当前界面，不切到无关的会话。
        if (agentState.openArchivedConversation(request.source, request.conversationKey)) {
            conversationPaneOpen = false
            navigator.popToHome()
        }
        onArchivedConversationOpened()
    }

    LaunchedEffect(requestedScheduledTaskId) {
        val taskId = requestedScheduledTaskId ?: return@LaunchedEffect
        conversationPaneOpen = false
        navigator.push(AppRoute.ScheduledTaskDetail(taskId))
        onScheduledTaskOpened()
    }

    LaunchedEffect(assistantConversationKey) {
        val conversationKey = assistantConversationKey ?: return@LaunchedEffect
        val opened = agentState.openAssistantConversation(conversationKey)
        if (opened) {
            conversationPaneOpen = false
            // 接管落到主聊天舞台：与主界面同一页面、同一侧边对话列表，不再开独立对话页。
            navigator.popToHome()
        }
        onAssistantConversationOpened(opened)
    }

    LaunchedEffect(sharedContent) {
        val request = sharedContent ?: return@LaunchedEffect
        focusManager.clearFocus()
        conversationPaneOpen = false
        if (backStack.lastOrNull() != AppRoute.Home) {
            navigator.popToHome()
            navigationResetKey++
        }
        agentState.acceptSharedContent(request)
        onSharedContentAccepted()
    }

    fun pushRoute(
        route: AppRoute,
        restoreConversationPaneOnBack: Boolean = conversationPaneOpen,
    ) {
        conversationPaneOpen = restoreConversationPaneOnBack
        navigator.push(route)
    }

    /** 从项目进入终端时新会话落在项目目录并复用该项目的会话；无项目入口只清除项目上下文。 */
    fun openTerminal(project: Project?) {
        val target = project?.let { TerminalProjectTarget.of(context, it) }
        appViewModel.terminalStore.focusProject(target)
        appViewModel.consoleStore.focusProject(target)
        pushRoute(AppRoute.Terminal)
    }

    fun popRoute() {
        if (!navigator.pop()) {
            (context as? Activity)?.finish()
        }
    }

    fun selectConversation(conversationId: String) {
        focusManager.clearFocus()
        agentState.selectConversation(conversationId)
        navigator.popToHome()
        conversationPaneOpen = false
    }

    /** 让智能体开专属会话：新建会话、绑定角色、回首页。 */
    fun startAgentConversation(roleId: String) {
        focusManager.clearFocus()
        agentState.createConversation()
        agentState.selectRole(roleId)
        navigator.popToHome()
        conversationPaneOpen = false
        // 与人物卡开新故事一致：重置导航呈现态，避免多层退栈扫过列表。
        navigationResetKey++
    }

    fun createConversation(projectId: String? = null) {
        focusManager.clearFocus()
        agentState.createConversation(projectId = projectId)
        navigator.popToHome()
        conversationPaneOpen = false
    }

    fun removeConversationFromProject(conversation: ConversationSummaryUi) {
        agentState.moveConversationsToProject(listOf(conversation.id), null)
        Toast.makeText(
            context,
            resources.getString(R.string.project_removed_toast),
            Toast.LENGTH_SHORT,
        ).show()
    }

    fun openConversationBrowser() {
        focusManager.clearFocus()
        val sessionKey = agentState.conversationPaneState.selectedConversationId
            ?: BrowserSessionRegistry.MANUAL_SESSION_KEY
        context.startActivity(AgentBrowserActivity.createIntent(context, sessionKey))
    }

    @Composable
    fun RoutedShell(
        route: AppRoute,
        applyShellPadding: Boolean = true,
        content: @Composable (androidx.compose.foundation.layout.PaddingValues) -> Unit,
    ) {
        val isHome = route is AppRoute.Home
        val currentProject = if (isHome) agentState.currentConversationProject else null
        val hasPermissionAttention = permissionHealth.permissionHealthState.items.any { item ->
            item.id in CorePermissionAttentionIds &&
                (item.status == PermissionStatusUi.Missing || item.status == PermissionStatusUi.Warning)
        }
        AgentAppShell(
            currentRoute = route,
            isCurrentRoute = backStack.lastOrNull() == route,
            conversationPaneState = agentState.conversationPaneState,
            isConversationPaneOpen = conversationPaneOpen,
            onBack = { popRoute() },
            onOpenConversationPane = { conversationPaneOpen = true },
            onDismissConversationPane = { conversationPaneOpen = false },
            onSearchConversations = { query -> agentState.updateSearchQuery(query) },
            onNewConversation = { createConversation() },
            onInviteRole = { characterRoleInviteOpen = true },
            onOpenTerminal = { openTerminal(currentProject) },
            onOpenBrowser = { openConversationBrowser() },
            onSelectConversation = { conversationId -> selectConversation(conversationId) },
            onConversationTogglePin = { conversation ->
                agentState.toggleConversationPin(conversation.id)
            },
            onConversationRename = { conversation ->
                conversationRenameTarget = conversation
            },
            onConversationExport = { conversation ->
                conversationExportTarget = conversation
                conversationExportLauncher.launch(
                    ConversationMarkdownExporter.defaultFileName(
                        title = conversation.title.ifBlank { conversation.preview },
                        fallback = resources.getString(R.string.conversation_export_default_name),
                    ),
                )
            },
            onConversationDelete = { conversation ->
                conversationDeleteTarget = conversation
            },
            onConversationQuickDelete = { conversation ->
                agentState.deleteConversation(conversation.id)
            },
            onConversationsDelete = { conversations, onCompleted ->
                if (conversations.isNotEmpty()) {
                    batchConversationDeleteTarget = conversations
                    batchConversationDeleteDone = onCompleted
                }
            },
            onCreateProject = {
                projectEditorRequest = ProjectEditorRequest(
                    editingProject = null,
                    openAfterCreate = true,
                )
            },
            onProjectNewConversation = { projectId -> createConversation(projectId = projectId) },
            onProjectEdit = { projectId ->
                agentState.projects.firstOrNull { it.id == projectId }?.let { project ->
                    projectEditorRequest = ProjectEditorRequest(
                        editingProject = project,
                        openAfterCreate = false,
                    )
                }
            },
            onProjectDelete = { projectId ->
                agentState.projects.firstOrNull { it.id == projectId }?.let { project ->
                    projectDeleteTarget = project
                }
            },
            onOpenProjectFiles = { pushRoute(AppRoute.Workspace) },
            onOpenProjectTerminal = { projectId ->
                agentState.projects.firstOrNull { it.id == projectId }?.let { project ->
                    openTerminal(project)
                }
            },
            onConversationMoveToProject = { conversation ->
                moveToProjectRequest = MoveToProjectRequest(
                    conversations = listOf(conversation),
                    onCompleted = {},
                )
            },
            onConversationRemoveFromProject = { conversation ->
                removeConversationFromProject(conversation)
            },
            onConversationsMoveToProject = { conversations, onCompleted ->
                if (conversations.isNotEmpty()) {
                    moveToProjectRequest = MoveToProjectRequest(
                        conversations = conversations,
                        onCompleted = onCompleted,
                    )
                }
            },
            onOpenTools = { pushRoute(AppRoute.Tools) },
            onOpenSkills = { pushRoute(AppRoute.Skills) },
            onOpenScheduledTasks = { pushRoute(AppRoute.ScheduledTasks) },
            onOpenMcpConnectors = { pushRoute(AppRoute.McpConnectorMarket) },
            onOpenKnowledge = { pushRoute(AppRoute.KnowledgeLibrary) },
            onOpenCharacters = { pushRoute(AppRoute.Characters) },
            onOpenVirtualScreen = {
                // 这一项按设置分派：映射屏走小窗页（一个字节都不动任务栈），打开屏把 App 真搬到主屏。
                // 屏里还没有 App 就只说一句（他是提前点了），搬不成也走小窗页——那一页自己会说清是
                // "此刻没有屏"还是"这一帧没拿到"，比这里弹个错诚实。
                uiScope.launch {
                    when (VirtualScreenCoordinator.openFromMenu()) {
                        ParkOutcome.PARKED -> Unit
                        ParkOutcome.QUEUED -> Toast.makeText(
                            context,
                            R.string.virtual_screen_park_queued,
                            Toast.LENGTH_SHORT,
                        ).show()
                        ParkOutcome.EMPTY -> Toast.makeText(
                            context,
                            R.string.virtual_screen_park_empty,
                            Toast.LENGTH_SHORT,
                        ).show()
                        else -> pushRoute(AppRoute.VirtualScreenViewer)
                    }
                }
            },
            onOpenDeviceSpace = { pushRoute(AppRoute.DeviceSpace) },
            onOpenPermissions = { pushRoute(AppRoute.Permissions) },
            onOpenSettings = { pushRoute(AppRoute.Settings) },
            onOpenModelProviders = { pushRoute(AppRoute.ModelProviders) },
            onOpenHomeModelPicker = { homeModelPickerRequest++ },
            homeModelPickerRequest = homeModelPickerRequest,
            homeTitle = if (isHome) agentState.currentConversationTitle else null,
            homeCharacter = if (isHome) agentState.homeState.roleplayChatUi() else null,
            homeRole = if (isHome) agentState.homeRoleBadge else null,
            homeModelPickerState = if (isHome) agentState.modelPickerState else null,
            isHomeStreaming = isHome && agentState.homeState.isStreaming,
            hasPermissionAttention = isHome && hasPermissionAttention,
            onHomeModelSelected = agentState::selectModel,
            onOpenCharacter = {
                agentState.homeState.roleplay?.let { pushRoute(AppRoute.CharacterDetail(it.characterId)) }
            },
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (applyShellPadding) Modifier.padding(padding) else Modifier)
            ) {
                content(padding)
            }
        }
    }

    val swipeBackDirection = if (LocalLayoutDirection.current == LayoutDirection.Rtl) {
        NavSwipeDirection.RightToLeft
    } else {
        NavSwipeDirection.LeftToRight
    }
    // 链接落点装在整棵导航树的上方：聊天正文、设置页"关于"里的网址都从这一个口子出去。
    val linkHandler = remember(context, navigator, agentState) {
        EtaLinkHandler(context, Prefs::linkBrowserTarget) { url ->
            // 点链接总是开新页：代理的那一页继续跑，用户的阅读不覆盖它。
            val conversationKey = agentState.conversationPaneState.selectedConversationId
                ?: BrowserSessionRegistry.MANUAL_SESSION_KEY
            val pageKey = browserPagePool.openUserPage(conversationKey)
            // 地址先登记到会话上，窗口挂上 WebView 时才取走；抢跑会被挂屏时的接管动作打断。
            BrowserSessionRegistry.get(pageKey).requestUserNavigation(url)
            context.startActivity(AgentBrowserActivity.createIntent(context, pageKey))
        }
    }
    val deleteParticleController = remember { DeleteParticleController() }
    CompositionLocalProvider(LocalDeleteParticleController provides deleteParticleController) {
    ChatImagePreviewHost {
        val previewer = LocalChatImagePreviewer.current
        LaunchedEffect(previewer, navigationResetKey) {
            snapshotFlow { backStack.lastOrNull() }.collect {
                if (previewer?.request != null) {
                    previewer.closeImmediately()
                }
            }
        }
        key(navigationResetKey) {
            val activeSwipeDismiss = LocalAppearanceSettings.current.swipeDismissEnabled
                .let { enabled -> swipeBackDirection.takeIf { enabled } }
            CompositionLocalProvider(LocalUriHandler provides linkHandler) {
            NavDisplay(
                backStack = backStack,
                onBack = { popRoute() },
                effects = NavDisplayEffects(
                    cornerClipRadius = rememberNavSystemCornerRadius(),
                ),
            ) {
                    entry<AppRoute.Home>(swipeDismiss = activeSwipeDismiss) {
                        RoutedShell(route = AppRoute.Home, applyShellPadding = false) { shellPadding ->
                            val activeProject = agentState.currentConversationProject
                            val isBlankProjectDraft = activeProject != null &&
                                agentState.homeState.messages.isEmpty() &&
                                !agentState.homeState.hasEarlierMessages
                            AgentHomeScreen(
                                state = agentState.homeState,
                                modelPickerState = agentState.modelPickerState,
                                contextSources = agentState.activeContextSources,
                                selectedContextSource = agentState.selectedContextSourceDescriptor,
                                workflowDescriptors = agentState.activeAgentWorkflows,
                                selectedWorkflowId = agentState.selectedWorkflowId,
                                agentPreset = agentState.currentAgentPreset,
                                onSelectAgentPreset = agentState::selectAgentPreset,
                                enabledAgentControlIds = agentState.homeState.enabledAgentControlIds,
                                onToggleAgentControl = agentState::toggleAgentControl,
                                goal = agentState.homeState.goal,
                                onClearGoal = agentState::clearGoal,
                                composerReferences = agentState.homeState.composerReferences,
                                onToggleComposerReference = agentState::toggleComposerReference,
                                onRemoveComposerReference = agentState::removeComposerReference,
                                isBranching = agentState.isBranchingCurrentConversation,
                                conversationKey = agentState.conversationPaneState.selectedConversationId,
                                topInset = shellPadding.calculateTopPadding(),
                                connectorSuggestion = agentState.connectorSuggestion,
                                onOpenConnectorSuggestion = {
                                    agentState.acceptConnectorSuggestion()?.let { connectorId ->
                                        pushRoute(AppRoute.McpConnectorPrompt(connectorId))
                                    }
                                },
                                onDismissConnectorSuggestion = { agentState.dismissConnectorSuggestion() },
                                onAction = { action ->
                                    when (action) {
                                        is AgentHomeAction.ReasoningEffortChanged ->
                                            agentState.updateReasoningEffort(action.effort)
                                        AgentHomeAction.CompactContext -> agentState.compactCurrentContext()
                                        AgentHomeAction.LoadEarlierMessages -> agentState.loadEarlierMessages()
                                        is AgentHomeAction.HistoryViewportChanged -> agentState.updateHistoryViewport(action.atLatest)
                                        AgentHomeAction.RetryConversationLoad -> agentState.retryConversationLoad()
                                        is AgentHomeAction.ModelSelected -> agentState.selectModel(action.modelId)
                                        is AgentHomeAction.ContextSourceSelected -> agentState.selectContextSource(action.descriptor)
                                        is AgentHomeAction.WorkflowSelected -> agentState.selectWorkflow(action.workflowKey)
                                        is AgentHomeAction.InsertDraftText -> agentState.insertDraftText(action.text)
                                        is AgentHomeAction.SubmitMessage -> {
                                            requestExecutionNotifications()
                                            agentState.sendCurrentMessage(action.text, action.draftWasCleared)
                                        }
                                        is AgentHomeAction.InterruptAndSubmitMessage -> {
                                            requestExecutionNotifications()
                                            agentState.interruptAndSendCurrentMessage(action.text, action.draftWasCleared)
                                        }
                                        is AgentHomeAction.SteerQueuedMessage -> { requestExecutionNotifications(); agentState.steerQueuedMessage(action.id) }
                                        is AgentHomeAction.GuideQueuedMessage -> { requestExecutionNotifications(); agentState.guideQueuedMessage(action.id) }
                                        is AgentHomeAction.QueueQueuedMessage -> agentState.queueQueuedMessage(action.id)
                                        is AgentHomeAction.RecallQueuedMessage -> agentState.recallQueuedMessage(action.id, action.currentDraftText)
                                        is AgentHomeAction.RemoveQueuedMessage -> agentState.removeQueuedMessage(action.id)
                                        AgentHomeAction.StopRun -> agentState.stopCurrentRun()
                                        is AgentHomeAction.ImageAttached -> agentState.attachImage(action.uri)
                                        is AgentHomeAction.RemoveImage -> agentState.removePendingImage(action.id)
                                        is AgentHomeAction.FilesAttached -> agentState.attachFiles(action.uris)
                                        is AgentHomeAction.FolderAttached -> agentState.attachFolder(action.uri)
                                        is AgentHomeAction.FilePathAttached -> agentState.attachFilePath(action.path)
                                        is AgentHomeAction.RemoveFileReference ->
                                            agentState.removePendingFileReference(action.id)
                                        is AgentHomeAction.EditMessage -> agentState.beginMessageEdit(action.id)
                                        AgentHomeAction.CancelMessageEdit -> agentState.cancelMessageEdit()
                                        is AgentHomeAction.DeleteMessage -> {
                                            agentState.messageRevisionImpact(action.id)?.let { impact ->
                                                messageDeleteTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
                                            }
                                        }
                                        is AgentHomeAction.RegenerateMessage -> {
                                            val impact = agentState.messageRevisionImpact(action.id)
                                            if (agentState.homeState.roleplay != null || impact?.laterTurnCount == 0) {
                                                agentState.regenerateMessage(action.id)
                                            } else if (impact != null) {
                                                messageRegenerateTarget = MessageMutationTarget(action.id, impact.laterTurnCount)
                                            }
                                        }
                                        is AgentHomeAction.BranchConversation ->
                                            agentState.branchConversation(action.conversationId, action.messageId)
                                        is AgentHomeAction.SelectReplyCandidate -> agentState.selectReplyCandidate(action.id, action.index)
                                        AgentHomeAction.OpenTools -> pushRoute(AppRoute.Tools)
                                        AgentHomeAction.OpenSkills -> pushRoute(AppRoute.Skills)
                                        AgentHomeAction.OpenPermissions -> pushRoute(AppRoute.Permissions)
                                        AgentHomeAction.OpenSystemEnhance -> pushRoute(AppRoute.SystemEnhance)
                                        AgentHomeAction.OpenSettings -> pushRoute(AppRoute.Settings)
                                        AgentHomeAction.OpenBrowser -> openConversationBrowser()
                                        AgentHomeAction.ExpandRunTrace -> Unit
                                    }
                                },
                                isLoadingConversation = agentState.isLoadingConversation,
                                conversationLoadFailed = agentState.conversationLoadFailed,
                                historyLoadState = agentState.historyLoadState,
                                isDrawerOpen = conversationPaneOpen,
                                onInviteRole = { characterRoleInviteOpen = true },
                                emptyContent = activeProject?.let { project ->
                                    { emptyModifier ->
                                        ProjectEmptyChatState(
                                            project = project,
                                            onEditProject = {
                                                projectEditorRequest = ProjectEditorRequest(
                                                    editingProject = project,
                                                    openAfterCreate = false,
                                                )
                                            },
                                            onOpenWorkspaceFiles = { pushRoute(AppRoute.Workspace) },
                                            onOpenTerminal = { openTerminal(project) },
                                            modifier = emptyModifier,
                                        )
                                    }
                                },
                                inputPlaceholderOverride = if (isBlankProjectDraft) {
                                    stringResource(R.string.project_hub_input_placeholder, activeProject!!.name)
                                } else null,
                            )
                        }
                    }
                    entry<AppRoute.Browser> { route ->
                        // 保留已保存路由的恢复入口；新打开操作直接进入原生浏览器窗口。
                        LaunchedEffect(route) {
                            context.startActivity(AgentBrowserActivity.createIntent(context, route.sessionKey))
                            backStack.remove(route)
                            if (backStack.isEmpty()) backStack.add(AppRoute.Home)
                        }
                    }
                    entry<AppRoute.Terminal>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) { requestExecutionNotifications() }
                        RoutedShell(route = AppRoute.Terminal) {
                            TerminalEntryScreen(
                                terminalStore = appViewModel.terminalStore,
                                consoleStore = appViewModel.consoleStore,
                                onOpenEnvironment = { pushRoute(AppRoute.LinuxEnvironment) },
                            )
                        }
                    }
                    entry<AppRoute.Tools>(swipeDismiss = activeSwipeDismiss) {
                        AgentToolsScreen(
                            state = toolsState,
                            onAction = { action ->
                                when (action) {
                                    AgentToolsAction.NavigateBack -> popRoute()
                                    AgentToolsAction.OpenBrowser -> openConversationBrowser()
                                    AgentToolsAction.OpenWebToolsSettings -> pushRoute(AppRoute.WebSearchSettings)
                                    AgentToolsAction.OpenImageGenSettings -> pushRoute(AppRoute.ImageGenSettings)
                                    AgentToolsAction.OpenVideoGenSettings -> pushRoute(AppRoute.VideoGenSettings)
                                    AgentToolsAction.OpenAudioGenSettings -> pushRoute(AppRoute.AudioGenSettings)
                                    AgentToolsAction.OpenEnhancements -> pushRoute(AppRoute.SystemEnhance)
                                    AgentToolsAction.OpenPermissions -> pushRoute(AppRoute.Permissions)
                                }
                            },
                        )
                    }
                    entry<AppRoute.AudioGenSettings>(swipeDismiss = activeSwipeDismiss) {
                        MultimodalSettingsScreen(
                            onBack = { popRoute() },
                            onOpenGallery = { pushRoute(AppRoute.ImageGenGallery) },
                            initialTab = 2,
                        )
                    }
                    entry<AppRoute.MultimodalSettings>(swipeDismiss = activeSwipeDismiss) {
                        MultimodalSettingsScreen(
                            onBack = ::popRoute,
                            onOpenGallery = { pushRoute(AppRoute.ImageGenGallery) },
                            initialTab = 0,
                        )
                    }
                    entry<AppRoute.ImageGenSettings>(swipeDismiss = activeSwipeDismiss) {
                        MultimodalSettingsScreen(
                            onBack = ::popRoute,
                            onOpenGallery = { pushRoute(AppRoute.ImageGenGallery) },
                            initialTab = 0,
                        )
                    }
                    entry<AppRoute.ImageGenGallery>(swipeDismiss = activeSwipeDismiss) {
                        ImageGenGalleryScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.VideoGenSettings>(swipeDismiss = activeSwipeDismiss) {
                        MultimodalSettingsScreen(
                            onBack = ::popRoute,
                            onOpenGallery = { pushRoute(AppRoute.ImageGenGallery) },
                            initialTab = 1,
                        )
                    }
                    entry<AppRoute.Subagents>(swipeDismiss = activeSwipeDismiss) {
                        SubagentSettingsScreen(
                            onBack = ::popRoute,
                            onOpenRoleLibrary = { pushRoute(AppRoute.RoleLibrary) },
                        )
                    }
                    entry<AppRoute.AgentTeam>(swipeDismiss = activeSwipeDismiss) {
                        AgentTeamScreen(
                            onBack = ::popRoute,
                            currentConversationId = agentState.conversationPaneState.selectedConversationId,
                            onEnsureTeamConversation = { agentState.ensureTeamConversation() },
                            onSetConversationTeamControl = { enabled ->
                                if (agentState.conversationPaneState.selectedConversationId != null) {
                                    agentState.toggleAgentControl(AgentControlCatalog.TEAM_CONTROL_ID, enabled)
                                }
                            },
                            onInviteToSuperAgent = { profile ->
                                focusManager.clearFocus()
                                agentState.ensureSuperAgentConversation()
                                agentState.selectRole(profile.name)
                                Toast.makeText(
                                    context,
                                    context.getString(R.string.agent_invite_super_done, profile.displayName),
                                    Toast.LENGTH_SHORT,
                                ).show()
                                navigator.popToHome()
                                conversationPaneOpen = false
                                navigationResetKey++
                            },
                            onStartSuperAgent = { mission ->
                                focusManager.clearFocus()
                                val prompt = buildString {
                                    append(SuperAgentRepository.PROMPT_PREFIX)
                                    append(mission.objective)
                                    append("\n\n请以 Super Agent 身份推进这个任务：先调用 super_agent(action=\"get\") ")
                                    append("恢复任务与团队状态，再用 agent_team 拆分任务并用并行 subagent 派发 teammate；")
                                    append("逐项核验结果后调用 super_agent(action=\"complete\") 提交最终报告。")
                                }
                                agentState.createConversation()
                                agentState.toggleAgentControl(AgentControlCatalog.SUPER_AGENT_CONTROL_ID, true)
                                agentState.sendCurrentMessage(prompt)
                                navigator.popToHome()
                                conversationPaneOpen = false
                                navigationResetKey++
                            },
                            onOpenConversation = { conversationId ->
                                focusManager.clearFocus()
                                agentState.selectConversation(conversationId)
                                navigator.popToHome()
                                conversationPaneOpen = false
                                navigationResetKey++
                            },
                        )
                    }
                    entry<AppRoute.RoleLibrary>(swipeDismiss = activeSwipeDismiss) {
                        RoleLibraryScreen(
                            onBack = ::popRoute,
                            onStartChat = ::startAgentConversation,
                            loadModels = agentState::bindableModels,
                            onBindToCurrent = { roleId ->
                                if (agentState.homeState.roleplay != null) {
                                    Toast.makeText(context, R.string.role_picker_roleplay_unavailable, Toast.LENGTH_SHORT).show()
                                } else {
                                    agentState.selectRole(roleId)
                                    popRoute()
                                    navigator.popToHome()
                                    conversationPaneOpen = false
                                }
                            },
                        )
                    }
                    entry<AppRoute.ConversationTitleSettings>(swipeDismiss = activeSwipeDismiss) {
                        ConversationTitleSettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.AssistantOverlaySettings>(swipeDismiss = activeSwipeDismiss) {
                        AssistantOverlaySettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.Skills>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            skills.refreshSkills()
                        }
                        AgentSkillsScreen(
                            state = skills.skillsState,
                            onAction = { action ->
                                when (action) {
                                    AgentSkillsAction.NavigateBack -> popRoute()
                                    AgentSkillsAction.OpenSkillMarket -> pushRoute(AppRoute.SkillMarket)
                                    is AgentSkillsAction.ImportZip -> skills.importSkillZip(action.uri)
                                    AgentSkillsAction.ConfirmZipReplacement -> skills.confirmSkillZipReplacement()
                                    AgentSkillsAction.CancelZipReplacement -> skills.cancelSkillZipReplacement()
                                    AgentSkillsAction.DismissNotice -> skills.dismissSkillNotice()
                                    is AgentSkillsAction.ToggleSkill -> skills.toggleSkill(action.skillId, action.enabled)
                                    is AgentSkillsAction.DeleteSkill -> skills.deleteSkill(action.skillId)
                                    is AgentSkillsAction.ReinstallBuiltin -> skills.reinstallBuiltin(action.skillId)
                                }
                            },
                        )
                    }
                    entry<AppRoute.Characters>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            characterStore.loadLibrary()
                        }
                        CharacterLibraryScreen(
                            characterStore,
                            { if (navigator.current() == AppRoute.Characters) pushRoute(it) },
                            ::popRoute,
                            onOpenAgentStore = { pushRoute(AppRoute.RoleLibrary) },
                        )
                    }
                    entry<AppRoute.CharacterDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        LaunchedEffect(route.characterId) {
                            characterStore.loadDetail(route.characterId)
                        }
                        CharacterDetailScreen(route.characterId, characterStore, { if (navigator.current() == route) pushRoute(it) }, ::popRoute) { binding, greeting ->
                            if (navigator.current() == route) {
                                agentState.startCharacterConversation(binding, greeting)
                                conversationPaneOpen = false
                                navigator.popToHome()
                                // 开始新故事直接呈现首页；重置导航呈现态，避免多层退栈扫过角色列表。
                                navigationResetKey++
                            }
                        }
                    }
                    entry<AppRoute.CharacterEditor>(swipeDismiss = activeSwipeDismiss) { route ->
                        LaunchedEffect(route.characterId) {
                            characterStore.loadEditor(route.characterId)
                        }
                        CharacterEditorScreen(route.characterId, characterStore, ::popRoute) { id ->
                            if (navigator.current() == route) navigator.replace(AppRoute.CharacterDetail(id))
                        }
                    }
                    entry<AppRoute.CharacterPersona>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            characterStore.loadPersona()
                        }
                        CharacterPersonaScreen(characterStore) {
                            if (navigator.current() == AppRoute.CharacterPersona) popRoute()
                        }
                    }
                    entry<AppRoute.CharacterMemory>(swipeDismiss = activeSwipeDismiss) { route ->
                        LaunchedEffect(route.characterId) {
                            characterStore.loadMemory(route.characterId)
                        }
                        CharacterMemoryScreen(route.characterId, characterStore, ::popRoute)
                    }
                    entry<AppRoute.Permissions>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            permissionHealth.refreshPermissionHealth()
                        }
                        PermissionHealthScreen(
                            state = permissionHealth.permissionHealthState,
                            onAction = { action ->
                                when (action) {
                                    PermissionHealthAction.NavigateBack -> popRoute()
                                    is PermissionHealthAction.OpenItemAction -> {
                                        when (action.itemId) {
                                            LOCAL_NETWORK_PERMISSION_ITEM_ID -> requestLocalNetworkPermission()
                                            HEALTH_CONNECT_PERMISSION_ITEM_ID -> requestHealthConnectPermission()
                                            NOTES_CLI_PERMISSION_ITEM_ID -> requestNotesCliToken()
                                            TERMUX_PERMISSION_ITEM_ID -> requestTermuxPermission()
                                            AUTOSTART_PERMISSION_ITEM_ID -> {
                                                requestBootAutostart(context)
                                                permissionHealth.refreshPermissionHealth()
                                            }
                                            PromotedNotificationAccess.PERMISSION_ITEM_ID ->
                                                PromotedNotificationAccess.openSettings(context)
                                            "calendar" -> locationPermissionLauncher.launch(io.github.mangi.eta.agent.device.CalendarPermissions.requested)
                                            "notification_policy" -> context.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                                            "accessibility" -> {
                                                runCatching {
                                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                                }
                                            }
                                            "overlay" -> {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(
                                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                                            Uri.parse("package:${context.packageName}")
                                                        )
                                                    )
                                                }
                                            }
                                            "background" -> {
                                                if (RootAccess.isGranted && Build.MANUFACTURER.lowercase() in setOf("oppo", "realme", "oneplus")) {
                                                    uiScope.launch(Dispatchers.IO) {
                                                        BoundedRootCommandExecutor(AndroidAgentLogger).use {
                                                            it.execute(
                                                                "am start --user current -n " +
                                                                    "com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerControlActivity " +
                                                                    "--es title Eta --es pkgName io.github.mangi.eta --es drainType APP",
                                                            )
                                                        }
                                                    }
                                                } else {
                                                    runCatching {
                                                        context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                                    }
                                                }
                                            }
                                            "app_list" -> {
                                                runCatching {
                                                    context.startActivity(
                                                        Intent(
                                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                            Uri.parse("package:${context.packageName}")
                                                        )
                                                    )
                                                }
                                            }
                                            "location" -> {
                                                when (DeviceLocationProvider.accessState(context)) {
                                                    DeviceLocationProvider.AccessState.DENIED -> {
                                                        locationPermissionLauncher.launch(
                                                            arrayOf(
                                                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                            )
                                                        )
                                                    }
                                                    DeviceLocationProvider.AccessState.FOREGROUND_ONLY -> {
                                                        runCatching {
                                                            context.startActivity(
                                                                Intent(
                                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                                    Uri.parse("package:${context.packageName}")
                                                                )
                                                            )
                                                        }
                                                    }
                                                    DeviceLocationProvider.AccessState.DISABLED -> {
                                                        runCatching {
                                                            context.startActivity(
                                                                Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
                                                            )
                                                        }
                                                    }
                                                    DeviceLocationProvider.AccessState.AVAILABLE -> {
                                                        permissionHealth.refreshPermissionHealth()
                                                    }
                                                }
                                            }
                                            "notification_history" -> {
                                                runCatching {
                                                    context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                                }
                                            }
                                            "usage_access" -> {
                                                runCatching {
                                                    context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                                                }
                                            }
                                            "notifications" -> {
                                                context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
                                            }
                                            "root" -> pushRoute(AppRoute.SystemEnhance)
                                        }
                                    }
                                }
                            },
                        )
                    }
                    entry<AppRoute.SystemEnhance>(swipeDismiss = activeSwipeDismiss) {
                        SystemEnhanceScreen(
                            onAction = { action ->
                                when (action) {
                                    AgentSystemEnhanceAction.NavigateBack -> popRoute()
                                    AgentSystemEnhanceAction.RequestRoot -> { RootAccess.request(context) }
                                    AgentSystemEnhanceAction.RefreshRoot -> { RootAccess.request(context) }
                                    is AgentSystemEnhanceAction.ToggleAdb -> AdbAccess.setEnabled(context, action.enabled)
                                    AgentSystemEnhanceAction.ReconnectAdb -> { AdbAccess.retry() }
                                    is AgentSystemEnhanceAction.PairAdb -> { AdbAccess.pair(action.code) }
                                }
                            },
                        )
                    }
                    entry<AppRoute.Workspace>(swipeDismiss = activeSwipeDismiss) {
                        WorkspaceScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.Doctor>(swipeDismiss = activeSwipeDismiss) {
                        DoctorScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.TokenUsage>(swipeDismiss = activeSwipeDismiss) {
                        TokenUsageScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.Settings>(swipeDismiss = activeSwipeDismiss) {
                        SettingsScreen(
                            context = context,
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute
                        )
                    }
                    entry<AppRoute.SecuritySettings>(swipeDismiss = activeSwipeDismiss) {
                        DeviceSecuritySettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.PetSettings>(swipeDismiss = activeSwipeDismiss) {
                        PetSettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.PluginSettings>(swipeDismiss = activeSwipeDismiss) {
                        PluginSettingsScreen(
                            onBack = ::popRoute,
                            onOpenPage = { pageId -> pushRoute(AppRoute.PluginPage(pageId)) },
                            onOpenRuntimeMarket = { profileId -> pushRoute(AppRoute.RuntimeMarket(profileId)) },
                            onOpenMarket = { pushRoute(AppRoute.PluginMarket) },
                            onOpenNodeCompat = { pushRoute(AppRoute.SidecarSettings) },
                        )
                    }
                    entry<AppRoute.PluginSettingsTarget>(swipeDismiss = activeSwipeDismiss) { route ->
                        PluginSettingsScreen(
                            onBack = ::popRoute,
                            onOpenPage = { pageId -> pushRoute(AppRoute.PluginPage(pageId)) },
                            onOpenRuntimeMarket = { profileId -> pushRoute(AppRoute.RuntimeMarket(profileId)) },
                            onOpenMarket = { pushRoute(AppRoute.PluginMarket) },
                            onOpenNodeCompat = { pushRoute(AppRoute.SidecarSettings) },
                            initialSettingsTarget = route.pluginId,
                        )
                    }
                    entry<AppRoute.SidecarSettings>(swipeDismiss = activeSwipeDismiss) {
                        SidecarSettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.PluginMarket>(swipeDismiss = activeSwipeDismiss) {
                        PluginSettingsScreen(
                            onBack = ::popRoute,
                            onOpenPage = { pageId -> pushRoute(AppRoute.PluginPage(pageId)) },
                            onOpenRuntimeMarket = { profileId -> pushRoute(AppRoute.RuntimeMarket(profileId)) },
                            onOpenMarket = { pushRoute(AppRoute.PluginMarket) },
                            onOpenNodeCompat = { pushRoute(AppRoute.SidecarSettings) },
                            marketOnly = true,
                        )
                    }
                    entry<AppRoute.SkillMarket>(swipeDismiss = activeSwipeDismiss) {
                        PluginSettingsScreen(
                            onBack = ::popRoute,
                            onOpenPage = { pageId -> pushRoute(AppRoute.PluginPage(pageId)) },
                            onOpenRuntimeMarket = { profileId -> pushRoute(AppRoute.RuntimeMarket(profileId)) },
                            onOpenMarket = { pushRoute(AppRoute.PluginMarket) },
                            onOpenNodeCompat = { pushRoute(AppRoute.SidecarSettings) },
                            marketOnly = true,
                            initialMarketKind = "skill",
                        )
                    }
                    entry<AppRoute.PluginPage>(swipeDismiss = activeSwipeDismiss) { route ->
                        PluginPageRoute(
                            route = route,
                            navigator = navigator,
                            onBack = ::popRoute,
                            onRunFeature = { featureId ->
                                uiScope.launch { runPluginFeatureWithFeedback(context, featureId) }
                            },
                        )
                    }
                    entry<AppRoute.DeveloperOptions>(swipeDismiss = activeSwipeDismiss) {
                        DeveloperOptionsScreen(
                            onBack = ::popRoute,
                            onOpenPrompt = { pushRoute(AppRoute.DeveloperPrompt) },
                            onOpenDoctor = { pushRoute(AppRoute.Doctor) },
                        )
                    }
                    entry<AppRoute.DeveloperPrompt>(swipeDismiss = activeSwipeDismiss) {
                        DeveloperPromptScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.ConversationFlowSettings>(swipeDismiss = activeSwipeDismiss) {
                        ConversationFlowSettingsScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.WebSearchSettings>(swipeDismiss = activeSwipeDismiss) {
                        WebSearchSettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.SpeechSettings>(swipeDismiss = activeSwipeDismiss) {
                        SpeechSettingsScreen(
                            onBack = ::popRoute,
                            onNavigate = { route -> pushRoute(route) },
                        )
                    }
                    entry<AppRoute.SpeechRecognition>(swipeDismiss = activeSwipeDismiss) {
                        SpeechRecognitionScreen(
                            onBack = ::popRoute,
                            onOpenOss = { pushRoute(AppRoute.SpeechOss) },
                            onOpenModelMarket = { pushRoute(AppRoute.SpeechAsrMarket) },
                        )
                    }
                    entry<AppRoute.SpeechSynthesis>(swipeDismiss = activeSwipeDismiss) {
                        SpeechSynthesisScreen(
                            onBack = ::popRoute,
                            onOpenModelMarket = { pushRoute(AppRoute.SpeechTtsMarket) },
                        )
                    }
                    entry<AppRoute.SpeechOss>(swipeDismiss = activeSwipeDismiss) {
                        SpeechOssScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.SpeechBroadcastTypes>(swipeDismiss = activeSwipeDismiss) {
                        SpeechBroadcastScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.SpeechAsrMarket>(swipeDismiss = activeSwipeDismiss) {
                        SpeechAsrModelMarketScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.SpeechTtsMarket>(swipeDismiss = activeSwipeDismiss) {
                        SpeechTtsModelMarketScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.AppearanceSettings>(swipeDismiss = activeSwipeDismiss) {
                        AppearanceSettingsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.DataBackup>(swipeDismiss = activeSwipeDismiss) {
                        DataBackupScreen(
                            context = context,
                            onBack = ::popRoute,
                            onExport = agentState::exportBackup,
                            onImport = agentState::importBackup,
                            onExportMigration = agentState::exportMigrationPackage,
                            onInspectMigration = agentState::inspectMigrationPackage,
                            onImportMigration = agentState::importMigrationPackage,
                        )
                    }
                    entry<AppRoute.Memory>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            memory.refreshMemory()
                        }
                        AgentMemoryScreen(
                            state = memory.memoryState,
                            onAction = { action ->
                                when (action) {
                                    AgentMemoryAction.NavigateBack -> popRoute()
                                    is AgentMemoryAction.ToggleEnabled -> memory.setMemoryEnabled(action.enabled)
                                    is AgentMemoryAction.SetPluginKey -> memory.setMemoryPluginKey(action.key)
                                    is AgentMemoryAction.DraftChanged -> memory.updateMemoryDraft(action.content)
                                    AgentMemoryAction.Save -> memory.saveMemory()
                                    AgentMemoryAction.Clear -> memory.clearMemory()
                                    AgentMemoryAction.DismissNotice -> memory.dismissMemoryNotice()
                                    is AgentMemoryAction.AddResource ->
                                        memory.addResource(action.reason, action.type, action.uri, action.link, action.title)
                                    is AgentMemoryAction.ConfirmResource -> memory.confirmResource(action.id)
                                    is AgentMemoryAction.IgnoreResource -> memory.removeResource(action.id)
                                    is AgentMemoryAction.RemoveResource -> memory.removeResource(action.id)
                                }
                            },
                        )
                    }
                    entry<AppRoute.LinuxEnvironment>(swipeDismiss = activeSwipeDismiss) {
                        LinuxEnvironmentScreen(
                            context = context,
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.SharedFolders>(swipeDismiss = activeSwipeDismiss) {
                        SharedFoldersScreen(
                            context = context,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.LinuxFiles>(swipeDismiss = activeSwipeDismiss) { route ->
                        LinuxFilesScreen(
                            context = context,
                            distribution = route.distribution,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.ModelProviders>(swipeDismiss = activeSwipeDismiss) {
                        ModelProviderListScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute
                        )
                    }
                    entry<AppRoute.CommunityCatalog>(swipeDismiss = activeSwipeDismiss) {
                        CommunityCatalogScreen(
                            store = communityCatalogStore,
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.CommunityCatalogProvider>(swipeDismiss = activeSwipeDismiss) { route ->
                        CommunityCatalogProviderScreen(
                            catalogId = route.catalogId,
                            store = communityCatalogStore,
                            onImported = { providerId -> navigator.replace(AppRoute.ModelProviderDetail(providerId)) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.McpServers>(swipeDismiss = activeSwipeDismiss) {
                        McpServersScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.McpServerHost>(swipeDismiss = activeSwipeDismiss) {
                        McpServerHostScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.McpServerCalls>(swipeDismiss = activeSwipeDismiss) {
                        McpServerCallsScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.McpServerDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        McpServerDetailScreen(
                            serverId = route.serverId,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.McpConnectorMarket>(swipeDismiss = activeSwipeDismiss) {
                        McpServersScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                            startInCatalog = true,
                            catalogIsRoot = true,
                        )
                    }
                    entry<AppRoute.McpConnectorPrompt>(swipeDismiss = activeSwipeDismiss) { route ->
                        McpServersScreen(
                            onNavigate = { next -> pushRoute(next) },
                            onBack = ::popRoute,
                            startInCatalog = true,
                            catalogIsRoot = true,
                            initialConnectorId = route.connectorId,
                        )
                    }
                    entry<AppRoute.VirtualScreenSettings>(swipeDismiss = activeSwipeDismiss) {
                        VirtualScreenSettingsScreen(
                            onBack = ::popRoute,
                            onOpenViewer = { pushRoute(AppRoute.VirtualScreenViewer) },
                        )
                    }
                    entry<AppRoute.VirtualScreenViewer>(swipeDismiss = activeSwipeDismiss) {
                        VirtualScreenViewerScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.KnowledgeLibrary>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            knowledge.refresh()
                        }
                        AgentKnowledgeScreen(
                            state = knowledge.state,
                            onAction = { action ->
                                when (action) {
                                    AgentKnowledgeAction.NavigateBack -> popRoute()
                                    AgentKnowledgeAction.Refresh -> knowledge.refresh()
                                    is AgentKnowledgeAction.ToggleEnabled -> knowledge.setEnabled(action.enabled)
                                    is AgentKnowledgeAction.SetParserKey -> knowledge.setParserKey(action.key)
                                    is AgentKnowledgeAction.ImportFile ->
                                        knowledge.importFile(action.uri, action.displayName, action.mime)
                                    is AgentKnowledgeAction.Confirm -> knowledge.confirm(action.id)
                                    is AgentKnowledgeAction.Delete -> knowledge.delete(action.id)
                                    AgentKnowledgeAction.DismissNotice -> knowledge.dismissNotice()
                                }
                            },
                        )
                    }
                    entry<AppRoute.CloudDriveProviderDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        CloudDriveProviderScreen(
                            providerId = route.providerId,
                            state = cloudDrives.state,
                            onAction = { action ->
                                when (action) {
                                    is AgentCloudDriveAction.StartQrLogin -> cloudDrives.startQrLogin(action.clientId)
                                    AgentCloudDriveAction.CancelQrLogin -> cloudDrives.cancelQrLogin()
                                    is AgentCloudDriveAction.Connect123 ->
                                        cloudDrives.connect123(action.clientId, action.clientSecret)
                                    is AgentCloudDriveAction.Disconnect -> cloudDrives.disconnect(action.providerId)
                                    AgentCloudDriveAction.DismissNotice -> cloudDrives.dismissNotice()
                                    AgentCloudDriveAction.Refresh -> cloudDrives.refresh()
                                }
                            },
                            onBack = {
                                if (cloudDrives.state.signingIn) cloudDrives.cancelQrLogin()
                                popRoute()
                            },
                        )
                    }
                    entry<AppRoute.Evolution>(swipeDismiss = activeSwipeDismiss) {
                        LaunchedEffect(Unit) {
                            evolution.refresh()
                        }
                        AgentEvolutionScreen(
                            state = evolution.state,
                            onAction = { action ->
                                when (action) {
                                    AgentEvolutionAction.NavigateBack -> popRoute()
                                    AgentEvolutionAction.Refresh -> evolution.refresh()
                                    is AgentEvolutionAction.ToggleEnabled -> evolution.setEnabled(action.enabled)
                                    is AgentEvolutionAction.ToggleSuggestion ->
                                        evolution.setSuggestionEnabled(action.enabled)
                                    is AgentEvolutionAction.Adopt -> evolution.adopt(action.suggestionId) { suggestion ->
                                        agentState.startEvolutionSkillAdoption(suggestion)
                                        navigator.popToHome()
                                    }
                                    is AgentEvolutionAction.Dismiss -> evolution.dismiss(action.suggestionId)
                                    is AgentEvolutionAction.RevokeLesson -> evolution.revokeLesson(action.lessonId)
                                    AgentEvolutionAction.DismissNotice -> evolution.dismissNotice()
                                }
                            },
                        )
                    }
                    entry<AppRoute.RuntimeMarket>(swipeDismiss = activeSwipeDismiss) { route ->
                        RuntimeMarketScreen(
                            context = context,
                            profileId = route.profileId,
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.RuntimeDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        RuntimeDetailScreen(
                            context = context,
                            familyId = route.family,
                            profileId = route.profileId,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.DeviceSpace>(swipeDismiss = activeSwipeDismiss) {
                        DeviceSpaceScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.DevicePrintServices>(swipeDismiss = activeSwipeDismiss) {
                        PrintServiceScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.DeviceLanDiscovery>(swipeDismiss = activeSwipeDismiss) {
                        LanDiscoveryScreen(
                            onBack = ::popRoute,
                            onConnectHomeAssistant = { url ->
                                pushRoute(AppRoute.HomePlatformAuth("home_assistant", url))
                            },
                        )
                    }
                    entry<AppRoute.DevicePairScan>(swipeDismiss = activeSwipeDismiss) {
                        DevicePairScreen(
                            onPaired = ::popRoute,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.DevicePairCode>(swipeDismiss = activeSwipeDismiss) {
                        DevicePairCodeScreen(
                            onPaired = ::popRoute,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.DeviceSshHost>(swipeDismiss = activeSwipeDismiss) { route ->
                        SshHostScreen(hostId = route.hostId, onBack = ::popRoute)
                    }
                    entry<AppRoute.DeviceDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        DeviceDetailScreen(
                            deviceId = route.deviceId,
                            onOpenRemote = { deviceId -> pushRoute(AppRoute.DeviceRemoteScreen(deviceId)) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.DeviceRemoteScreen>(swipeDismiss = activeSwipeDismiss) { route ->
                        DeviceRemoteScreen(
                            deviceId = route.deviceId,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.HomePlatformDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        HomePlatformScreen(
                            accountId = route.accountId,
                            onOpenDevice = { deviceId -> pushRoute(AppRoute.HomeDeviceDetail(deviceId)) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.HomeDeviceDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        HomeDeviceScreen(
                            deviceId = route.deviceId,
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.HomePlatformMarket>(swipeDismiss = activeSwipeDismiss) {
                        HomePlatformMarketScreen(
                            onOpenAccount = { accountId ->
                                pushRoute(AppRoute.HomePlatformDetail(accountId))
                            },
                            onOpenBrand = { brandId ->
                                pushRoute(AppRoute.HomePlatformAuth(brandId))
                            },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.HomePlatformAuth>(swipeDismiss = activeSwipeDismiss) { route ->
                        HomePlatformAuthScreen(
                            brandId = route.brandId,
                            initialUrl = route.initialUrl,
                            onOpenAccount = { accountId ->
                                pushRoute(AppRoute.HomePlatformDetail(accountId))
                            },
                            onOpenBrand = { brandId ->
                                pushRoute(AppRoute.HomePlatformAuth(brandId))
                            },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.QqBotSettings>(swipeDismiss = activeSwipeDismiss) {
                        QqBotScreen(onBack = ::popRoute)
                    }
                    entry<AppRoute.ScheduledTasks>(swipeDismiss = activeSwipeDismiss) {
                        ScheduledTasksScreen(
                            onNavigate = { route -> pushRoute(route) },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.ScheduledTaskDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        ScheduledTaskDetailScreen(
                            taskId = route.taskId,
                            onNavigate = { target -> pushRoute(target) },
                            onOpenRun = { run, task, isLive ->
                                val archiveKey = run.archiveConversationKey?.takeIf { it.isNotBlank() }
                                    ?: return@ScheduledTaskDetailScreen
                                uiScope.launch {
                                    val opened = agentState.openScheduledTaskRun(
                                        runId = run.id,
                                        archiveConversationKey = archiveKey,
                                        taskTitle = task.name,
                                        taskPrompt = task.prompt,
                                        isRunning = isLive,
                                    )
                                    if (opened) {
                                        focusManager.clearFocus()
                                        conversationPaneOpen = false
                                        navigator.popToHome()
                                        navigationResetKey++
                                    } else {
                                        Toast.makeText(
                                            context,
                                            resources.getString(R.string.ui_misc_scheduled_run_no_conversation),
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                }
                            },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.ScheduledTaskEditor>(swipeDismiss = activeSwipeDismiss) { route ->
                        ScheduledTaskEditorScreen(
                            taskId = route.taskId,
                            presetId = route.presetId,
                            onSaved = { savedId ->
                                if (route.taskId.isNullOrBlank()) {
                                    navigator.replace(AppRoute.ScheduledTaskDetail(savedId))
                                } else {
                                    popRoute()
                                }
                            },
                            onBack = ::popRoute,
                        )
                    }
                    entry<AppRoute.ModelProviderDetail>(swipeDismiss = activeSwipeDismiss) { route ->
                        ModelProviderDetailScreen(
                            providerId = route.providerId,
                            onBack = ::popRoute
                        )
                    }
                    entry<AppRoute.ModelProviderNew>(swipeDismiss = activeSwipeDismiss) { route ->
                        ModelProviderDetailScreen(
                            newType = route.providerType,
                            onBack = ::popRoute
                        )
                    }
            }
            }
        }
    }
    }

    val sceneBackdrop = currentGlassOverlayBackdrop()
    var retainedNotice by remember { mutableStateOf<String?>(null) }
    characterStore.notice?.let { retainedNotice = it }
    GlassDialog(
        show = characterStore.notice != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_dock_characters),
        summary = retainedNotice,
        onDismissRequest = characterStore::dismissNotice,
        onDismissFinished = { if (characterStore.notice == null) retainedNotice = null },
    ) {
        GlassDialogButton(
            onClick = characterStore::dismissNotice,
            role = GlassDialogButtonRole.Normal,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = stringResource(R.string.ui_misc_got_it),
                style = MiuixTheme.textStyles.button,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    InviteAgentSheet(
        show = characterRoleInviteOpen,
        selectedRoleId = agentState.homeState.roleId,
        onInviteToTeam = { profile ->
            characterRoleInviteOpen = false
            val objective = agentState.homeState.input.trim()
            val conversationId = agentState.ensureTeamConversation()
            if (objective.isNotEmpty()) agentState.insertDraftText(objective)
            val now = System.currentTimeMillis()
            TeamBoardRepository.bindConversation(context, conversationId, conversationId, now)
            TeamBoardRepository.inviteAgent(
                context = context,
                scopeKey = conversationId,
                conversationId = conversationId,
                roleId = profile.name,
                displayName = profile.displayName,
                now = now,
            )
            Toast.makeText(
                context,
                context.getString(R.string.agent_invite_team_done, profile.displayName),
                Toast.LENGTH_SHORT,
            ).show()
        },
        onInviteToSuperAgent = { profile ->
            characterRoleInviteOpen = false
            val objective = agentState.homeState.input.trim()
            agentState.ensureSuperAgentConversation()
            if (objective.isNotEmpty()) agentState.insertDraftText(objective)
            agentState.selectRole(profile.name)
            Toast.makeText(
                context,
                context.getString(R.string.agent_invite_super_done, profile.displayName),
                Toast.LENGTH_SHORT,
            ).show()
        },
        onDismissRequest = { characterRoleInviteOpen = false },
    )

    var retainedRename by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    conversationRenameTarget?.let { retainedRename = it }
    val renameInputState = remember(retainedRename?.id) {
        TextFieldState(retainedRename?.title.orEmpty())
    }
    GlassDialog(
        show = conversationRenameTarget != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_rename_title),
        onDismissRequest = { conversationRenameTarget = null },
        onDismissFinished = { if (conversationRenameTarget == null) retainedRename = null },
    ) {
        Column {
            GlassTextField(
                state = renameInputState,
                lineLimits = TextFieldLineLimits.SingleLine,
                label = stringResource(R.string.conversation_rename_hint),
                modifier = Modifier.fillMaxWidth(),
            )
            DialogActions(
                confirmText = stringResource(R.string.action_save),
                confirmEnabled = renameInputState.text.isNotBlank() && retainedRename != null,
                onCancel = { conversationRenameTarget = null },
                onConfirm = {
                    retainedRename?.let { conversation ->
                        agentState.renameConversation(conversation.id, renameInputState.text.toString())
                    }
                    conversationRenameTarget = null
                },
                modifier = Modifier.padding(top = 16.dp),
            )
        }
    }

    var retainedDelete by remember { mutableStateOf<ConversationSummaryUi?>(null) }
    conversationDeleteTarget?.let { retainedDelete = it }
    val deleteMessage = stringResource(
        if (retainedDelete?.isActiveRun == true) {
            R.string.conversation_stop_and_delete_message
        } else {
            R.string.conversation_delete_message
        },
    )
    val deleteConfirmText = stringResource(
        if (retainedDelete?.isActiveRun == true) {
            R.string.conversation_stop_and_delete
        } else {
            R.string.action_delete
        },
    )
    GlassDialog(
        show = conversationDeleteTarget != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_delete_title),
        summary = deleteMessage,
        onDismissRequest = { conversationDeleteTarget = null },
        onDismissFinished = { if (conversationDeleteTarget == null) retainedDelete = null },
    ) {
        DialogActions(
            confirmText = deleteConfirmText,
            destructive = true,
            onCancel = { conversationDeleteTarget = null },
            onConfirm = {
                retainedDelete?.let { conversation ->
                    if ((backStack.lastOrNull() as? AppRoute.Browser)?.sessionKey == conversation.id) {
                        navigator.popToHome()
                    }
                    val anchor = deleteParticleController.anchorFor("conversation:${conversation.id}")
                    deleteParticleController.burst(
                        bounds = anchor,
                        anchorKey = "conversation:${conversation.id}",
                        seed = conversation.id.hashCode(),
                        durationMillis = 1400,
                    )
                    uiScope.launch {
                        delay(610)
                        agentState.deleteConversation(conversation.id)
                    }
                }
                conversationDeleteTarget = null
            },
        )
    }

    var retainedBatchDelete by remember { mutableStateOf<List<ConversationSummaryUi>?>(null) }
    batchConversationDeleteTarget?.let { retainedBatchDelete = it }
    val batchDeleteCount = retainedBatchDelete?.size ?: 0
    GlassDialog(
        show = batchConversationDeleteTarget != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_batch_delete_title),
        summary = stringResource(R.string.conversation_batch_delete_message, batchDeleteCount),
        onDismissRequest = {
            batchConversationDeleteTarget = null
            batchConversationDeleteDone = null
        },
        onDismissFinished = { if (batchConversationDeleteTarget == null) retainedBatchDelete = null },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.action_delete),
            destructive = true,
            onCancel = {
                batchConversationDeleteTarget = null
                batchConversationDeleteDone = null
            },
            onConfirm = {
                val targets = retainedBatchDelete.orEmpty()
                val onDone = batchConversationDeleteDone
                targets.forEach { conversation ->
                    if ((backStack.lastOrNull() as? AppRoute.Browser)?.sessionKey == conversation.id) {
                        navigator.popToHome()
                    }
                }
                if (targets.isNotEmpty()) {
                    deleteParticleController.burst(
                        seed = targets.map { it.id }.hashCode(),
                        expansive = true,
                        durationMillis = 1500,
                    )
                    uiScope.launch {
                        delay(640)
                        targets.forEach { agentState.deleteConversation(it.id) }
                        onDone?.invoke()
                    }
                } else {
                    onDone?.invoke()
                }
                batchConversationDeleteTarget = null
                batchConversationDeleteDone = null
            },
        )
    }

    var retainedDeleteMessage by remember { mutableStateOf<MessageMutationTarget?>(null) }
    messageDeleteTarget?.let { retainedDeleteMessage = it }
    val deleteMessageSummary = retainedDeleteMessage?.let { target ->
        if (target.laterTurnCount == 0) {
            stringResource(R.string.conversation_delete_message_body)
        } else {
            pluralStringResource(
                R.plurals.conversation_delete_later_turns,
                target.laterTurnCount,
                target.laterTurnCount,
            )
        }
    }
    GlassDialog(
        show = messageDeleteTarget != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_delete_message_title),
        summary = deleteMessageSummary,
        onDismissRequest = { messageDeleteTarget = null },
        onDismissFinished = { if (messageDeleteTarget == null) retainedDeleteMessage = null },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.action_delete),
            destructive = true,
            onCancel = { messageDeleteTarget = null },
            onConfirm = {
                retainedDeleteMessage?.let { target ->
                    val messageAnchor = deleteParticleController.anchorFor("message:${target.messageId}")
                    deleteParticleController.burst(
                        bounds = messageAnchor,
                        anchorKey = "message:${target.messageId}",
                        seed = target.messageId.hashCode(),
                        durationMillis = 1400,
                    )
                    uiScope.launch {
                        // 等星尘完全散完再提交删除与空会话背景切换，避免在粒子峰值瞬间
                        // 同时做会话销毁、空态界面挂载和列表重排造成卡顿。
                        delay(1450)
                        agentState.deleteMessageTurn(target.messageId)
                    }
                }
                messageDeleteTarget = null
            },
        )
    }

    var retainedRegenerate by remember { mutableStateOf<MessageMutationTarget?>(null) }
    messageRegenerateTarget?.let { retainedRegenerate = it }
    val regenerateSummary = retainedRegenerate?.let { target ->
        if (target.laterTurnCount == 0) {
            stringResource(R.string.conversation_regenerate_current_turn)
        } else {
            pluralStringResource(
                R.plurals.conversation_regenerate_later_turns,
                target.laterTurnCount,
                target.laterTurnCount,
            )
        }
    }
    GlassDialog(
        show = messageRegenerateTarget != null,
        backdrop = sceneBackdrop,
        title = stringResource(R.string.conversation_regenerate_title),
        summary = regenerateSummary,
        onDismissRequest = { messageRegenerateTarget = null },
        onDismissFinished = { if (messageRegenerateTarget == null) retainedRegenerate = null },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.action_regenerate),
            destructive = true,
            onCancel = { messageRegenerateTarget = null },
            onConfirm = {
                retainedRegenerate?.let { target ->
                    agentState.regenerateMessage(target.messageId)
                }
                messageRegenerateTarget = null
            },
        )
    }

    val activeEditor = projectEditorRequest
    ProjectEditorSheet(
        show = activeEditor != null,
        editingProject = activeEditor?.editingProject,
        onDismiss = { projectEditorRequest = null },
        onSave = { draft ->
            val request = projectEditorRequest
            projectEditorRequest = null
            if (request == null) return@ProjectEditorSheet
            val editing = request.editingProject
            if (editing == null) {
                agentState.createProject(
                    name = draft.name,
                    workingDirKind = draft.workingDirKind,
                    workingDirPath = draft.workingDirPath,
                    createDirIfMissing = draft.createDirIfMissing,
                    openAfterCreate = request.openAfterCreate,
                    moveConversationIds = request.moveConversationIdsAfterCreate,
                                onCreated = { created ->
                        if (request.openAfterCreate) {
                            navigator.popToHome()
                            conversationPaneOpen = false
                        }
                        if (request.moveConversationIdsAfterCreate.isNotEmpty()) {
                            Toast.makeText(
                                context,
                                resources.getString(R.string.project_moved_toast, created.name),
                                Toast.LENGTH_SHORT,
                            ).show()
                        }
                        request.onCompleted()
                    },
                )
            } else {
                agentState.updateProject(
                    project = editing.copy(
                        name = draft.name,
                        workingDirKind = draft.workingDirKind,
                        workingDirPath = draft.workingDirPath,
                    ),
                    createDirIfMissing = draft.createDirIfMissing,
                )
                request.onCompleted()
            }
        },
    )

    val activeMove = moveToProjectRequest
    val moveCurrentProjectId = activeMove?.conversations
        ?.map { it.projectId }
        ?.distinct()
        ?.singleOrNull()
    val moveCanRemove = activeMove?.conversations?.any { it.projectId != null } == true
    MoveToProjectSheet(
        show = activeMove != null,
        projects = agentState.conversationPaneState.projects,
        currentProjectId = moveCurrentProjectId,
        canRemoveFromProject = moveCanRemove,
        onDismiss = { moveToProjectRequest = null },
        onSelectProject = { targetProjectId ->
            val request = moveToProjectRequest
            moveToProjectRequest = null
            if (request == null) return@MoveToProjectSheet
            val ids = request.conversations.map { it.id }
            agentState.moveConversationsToProject(ids, targetProjectId)
            val targetName = agentState.projects.firstOrNull { it.id == targetProjectId }?.name
            if (!targetName.isNullOrBlank()) {
                Toast.makeText(
                    context,
                    resources.getString(R.string.project_moved_toast, targetName),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            request.onCompleted()
        },
        onRemoveFromProject = {
            val request = moveToProjectRequest
            moveToProjectRequest = null
            if (request == null) return@MoveToProjectSheet
            val ids = request.conversations.map { it.id }
            agentState.moveConversationsToProject(ids, null)
            Toast.makeText(
                context,
                resources.getString(R.string.project_removed_toast),
                Toast.LENGTH_SHORT,
            ).show()
            request.onCompleted()
        },
        onCreateProjectAndMove = {
            val request = moveToProjectRequest
            moveToProjectRequest = null
            if (request == null) return@MoveToProjectSheet
            projectEditorRequest = ProjectEditorRequest(
                editingProject = null,
                openAfterCreate = false,
                moveConversationIdsAfterCreate = request.conversations.map { it.id },
                onCompleted = request.onCompleted,
            )
        },
    )

    var retainedProjectDelete by remember { mutableStateOf<Project?>(null) }
    projectDeleteTarget?.let { retainedProjectDelete = it }
    GlassDialog(
        show = projectDeleteTarget != null,
        backdrop = sceneBackdrop,
        title = retainedProjectDelete?.let {
            stringResource(R.string.project_delete_confirm_title, it.name)
        }.orEmpty(),
        summary = stringResource(R.string.project_delete_confirm_message),
        onDismissRequest = { projectDeleteTarget = null },
        onDismissFinished = { if (projectDeleteTarget == null) retainedProjectDelete = null },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.action_delete),
            destructive = true,
            onCancel = { projectDeleteTarget = null },
            onConfirm = {
                retainedProjectDelete?.let { project ->
                    deleteParticleController.burst(
                        seed = project.id.hashCode(),
                        durationMillis = 1400,
                    )
                    uiScope.launch {
                        delay(610)
                        agentState.deleteProject(project.id)
                    }
                }
                projectDeleteTarget = null
            },
        )
    }

    // 插件页上传图标：本地校验并暂存投稿文件，再交给聊天里的模型走 GitHub 连接器提 PR。
    MarketUploadHost(
        onHandoff = { prompt, stagedDirectory ->
            focusManager.clearFocus()
            conversationPaneOpen = false
            navigator.popToHome()
            agentState.submitMarketSubmission(prompt, stagedDirectory)
        },
    )
    // 审批停在两次工具之间等这一声：挂在根节点，用户在哪个页面都能立刻答复。
    AgentApprovalRequestsDialog()
    // 提问同样阻塞运行，也挂在根节点：用户切到设置页、观看页时问题仍然看得见。
    AgentAskUserDialog()
    DeleteParticleHost(
        controller = deleteParticleController,
        modifier = Modifier.fillMaxSize(),
    )
}

private val CorePermissionAttentionIds = setOf(
    "background",
    "overlay",
    "accessibility",
    "notifications",
)

private data class ProjectEditorRequest(
    val editingProject: Project?,
    val openAfterCreate: Boolean = true,
    val moveConversationIdsAfterCreate: List<String> = emptyList(),
    val onCompleted: () -> Unit = {},
)

private data class MoveToProjectRequest(
    val conversations: List<ConversationSummaryUi>,
    val onCompleted: () -> Unit,
)

private data class MessageMutationTarget(
    val messageId: String,
    val laterTurnCount: Int,
)