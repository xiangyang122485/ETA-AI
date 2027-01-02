package io.github.mangi.eta.ui

import android.app.UiModeManager
import android.content.Intent
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.wrapContentSize
import top.yukonga.miuix.kmp.basic.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.sp
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.plugin.ExtensionPoints
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.eta.agent.boot.AutostartVerification
import io.github.mangi.eta.agent.adb.AdbAccess
import io.github.mangi.eta.agent.mcp.server.EtaMcpServerHost
import io.github.mangi.eta.agent.runtime.AgentRuntimeService
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.data.model.AppearanceThemeMode
import io.github.mangi.eta.data.repository.AppearanceSettingsRepository
import io.github.mangi.eta.ui.app.AgentAppRoot
import io.github.mangi.eta.ui.app.AgentAppTheme
import io.github.mangi.eta.ui.app.PredictiveBackController
import io.github.mangi.eta.ui.app.installStartupSplash
import io.github.mangi.eta.ui.screens.mcp.McpHostTouchGuard
import io.github.mangi.eta.ui.screens.onboarding.resolveInitialOnboardingRequired
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private var launchRequests by mutableStateOf(MainActivityLaunchRequests())
    private var appliedPredictiveBackEnabled = true
    private var shouldPlayStartupAnimation = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 只有带着开机标记被拉起，才算系统真的放行了自启动；手动打开不写这条证据。
        if (intent?.getBooleanExtra(AutostartVerification.EXTRA_FROM_BOOT, false) == true) {
            Prefs.initLocal(applicationContext)
            Prefs.markBootVerified()
        }
        AndroidAgentLogger.info("Agent UI created: task=$taskId restored=${savedInstanceState != null}")
        var contentReady = false
        shouldPlayStartupAnimation = savedInstanceState == null
        installStartupSplash { contentReady }
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                AgentRuntimeService.keepScreenOn.collect { enabled ->
                    if (enabled) window.addFlags(FLAG_KEEP_SCREEN_ON) else window.clearFlags(FLAG_KEEP_SCREEN_ON)
                }
            }
        }
        launchRequests = MainActivityLaunchRequests.restore(savedInstanceState, intent)
        lifecycleScope.launch {
            val initialAppearance = AppearanceSettingsRepository.settings()
            val initialShowOnboarding = if (launchRequests.hasDirectTarget) {
                false
            } else {
                withContext(Dispatchers.IO) { resolveInitialOnboardingRequired() }
            }
            appliedPredictiveBackEnabled = initialAppearance.predictiveBackEnabled
            setContent {
                val appearance by AppearanceSettingsRepository.settingsFlow()
                    .collectAsStateWithLifecycle(initialValue = initialAppearance)

                LaunchedEffect(appearance.themeMode) {
                    updateApplicationNightMode(appearance.themeMode)
                }

                LaunchedEffect(appearance.predictiveBackEnabled) {
                    val enabled = appearance.predictiveBackEnabled
                    if (enabled != appliedPredictiveBackEnabled &&
                        PredictiveBackController.apply(applicationInfo, enabled)
                    ) {
                        appliedPredictiveBackEnabled = enabled
                        recreateWithoutTransition()
                    }
                }

                val pluginHost = EtaKernel.pluginHost()
                val pluginSurfaceRevision by (pluginHost?.surfaceRevision ?: kotlinx.coroutines.flow.flowOf(0L))
                    .collectAsStateWithLifecycle(initialValue = 0L)
                val pluginThemes = remember(pluginSurfaceRevision) { EtaKernel.themeContributions(pluginHost) }
                val startupAnimations = remember(pluginSurfaceRevision) { EtaKernel.startupAnimationContributions(pluginHost) }
                val isDarkTheme = when (appearance.themeMode) {
                    AppearanceThemeMode.SYSTEM -> isSystemInDarkTheme()
                    AppearanceThemeMode.LIGHT -> false
                    AppearanceThemeMode.DARK -> true
                }
                val pluginTheme = pluginThemes.firstOrNull { (owner, theme) ->
                    owner == appearance.selectedPluginThemeOwner && theme.id == appearance.selectedPluginThemeId
                }?.second
                val startupAnimation = startupAnimations.firstOrNull { (owner, animation) ->
                    owner == appearance.selectedStartupAnimationOwner && animation.id == appearance.selectedStartupAnimationId
                }?.second
                AgentAppTheme(
                    appearance = appearance,
                    pluginThemeColors = pluginTheme?.let { if (isDarkTheme) it.dark else it.light }.orEmpty(),
                    pluginThemeBackground = pluginTheme?.backgroundImage,
                    pluginThemeBackgroundAlpha = pluginTheme?.backgroundAlpha ?: 0.22f,
                    applyInterfaceScale = true,
                    provideGlassHost = true,
                    onResolvedDarkModeChange = ::updateSystemBars,
                ) {
                    Box(Modifier.fillMaxSize()) {
                    AgentAppRoot(
                        initialShowOnboarding = initialShowOnboarding,
                        assistantConversationKey = launchRequests.assistantConversationKey,
                        requestedConversationId = launchRequests.conversationId,
                        onRequestedConversationOpened = {
                            launchRequests = launchRequests.copy(conversationId = null)
                            intent?.action = null
                        },
                        requestedArchivedConversation = launchRequests.archivedConversation,
                        onArchivedConversationOpened = {
                            launchRequests = launchRequests.copy(archivedConversation = null)
                            intent?.action = null
                        },
                        requestedScheduledTaskId = launchRequests.scheduledTaskId,
                        onScheduledTaskOpened = {
                            launchRequests = launchRequests.copy(scheduledTaskId = null)
                            intent?.action = null
                        },
                        sharedContent = launchRequests.sharedContent,
                        onSharedContentAccepted = {
                            launchRequests = launchRequests.copy(sharedContent = null)
                            intent?.action = null
                        },
                        openSpeechSettings = launchRequests.speechSettings,
                        openTerminal = launchRequests.terminal,
                        openMcpServerHost = launchRequests.mcpServerHost,
                        onTerminalOpened = {
                            launchRequests = launchRequests.copy(terminal = false)
                            intent?.action = null
                        },
                        onSpeechSettingsOpened = {
                            launchRequests = launchRequests.copy(speechSettings = false)
                            intent?.action = null
                        },
                        onMcpServerHostOpened = {
                            launchRequests = launchRequests.copy(mcpServerHost = false)
                            intent?.action = null
                        },
                        openEvolution = launchRequests.evolution,
                        onEvolutionOpened = {
                            launchRequests = launchRequests.copy(evolution = false)
                            intent?.action = null
                        },
                        openScheduledTasks = launchRequests.scheduledTasks,
                        onScheduledTasksOpened = {
                            launchRequests = launchRequests.copy(scheduledTasks = false)
                            intent?.action = null
                        },
                        onAssistantConversationOpened = { opened ->
                            launchRequests = launchRequests.copy(assistantConversationKey = null)
                            intent?.action = null
                            if (opened) {
                                EtaAssistantOverlayService.notifyHandoffReady(this@MainActivity)
                            }
                        },
                    )
                    var startupAnimationVisible by remember(startupAnimation) {
                        mutableStateOf(shouldPlayStartupAnimation && startupAnimation != null)
                    }
                    if (startupAnimationVisible && startupAnimation != null) {
                        val alpha = androidx.compose.runtime.remember(startupAnimation) { Animatable(0f) }
                        val scale = androidx.compose.runtime.remember(startupAnimation) { Animatable(startupAnimation.scaleFrom) }
                        var frameIndex by remember(startupAnimation) { mutableIntStateOf(0) }
                        val frameBytes = startupAnimation.frames.getOrNull(frameIndex)
                        val frameBitmap by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, frameBytes) {
                            value = withContext(Dispatchers.IO) {
                                frameBytes?.let { bytes ->
                                    runCatching {
                                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                                    }.getOrNull()
                                }
                            }
                        }
                        LaunchedEffect(startupAnimation, frameBitmap) {
                            if (startupAnimation.frames.isNotEmpty() && frameBitmap == null) return@LaunchedEffect
                            alpha.snapTo(0f)
                            scale.snapTo(startupAnimation.scaleFrom)
                            alpha.animateTo(1f, tween(startupAnimation.fadeInMs))
                            val deadline = android.os.SystemClock.uptimeMillis() + startupAnimation.durationMs
                            if (startupAnimation.frames.isNotEmpty()) {
                                var nextFrameAt = android.os.SystemClock.uptimeMillis() + startupAnimation.frameDurationMs
                                while (android.os.SystemClock.uptimeMillis() < deadline) {
                                    kotlinx.coroutines.delay((nextFrameAt - android.os.SystemClock.uptimeMillis()).coerceAtLeast(1L))
                                    frameIndex = (frameIndex + 1) % startupAnimation.frames.size
                                    nextFrameAt += startupAnimation.frameDurationMs
                                }
                            } else {
                                kotlinx.coroutines.delay((deadline - android.os.SystemClock.uptimeMillis()).coerceAtLeast(0L))
                            }
                            startupAnimationVisible = false
                            shouldPlayStartupAnimation = false
                        }
                        Box(Modifier.fillMaxSize().background(Color(startupAnimation.backgroundColor)), contentAlignment = Alignment.Center) {
                            val currentFrameBitmap = frameBitmap
                            if (currentFrameBitmap != null) {
                                androidx.compose.foundation.Image(
                                    bitmap = currentFrameBitmap,
                                    contentDescription = startupAnimation.label,
                                    contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize().graphicsLayer(
                                        alpha = alpha.value,
                                        scaleX = scale.value,
                                        scaleY = scale.value,
                                    ),
                                )
                            } else {
                                Text(
                                    startupAnimation.text,
                                    color = Color(startupAnimation.foregroundColor),
                                    fontSize = 28.sp,
                                    modifier = Modifier.wrapContentSize().graphicsLayer(
                                        alpha = alpha.value,
                                        scaleX = scale.value,
                                        scaleY = scale.value,
                                    ),
                                )
                            }
                        }
                    }
                    }
                }
            }
            contentReady = true
        }
    }

    override fun onStart() {
        super.onStart()
        startedInstances.add(this)
        isInForeground = true
        // 进程没死但 adb 会话已断时，回前台补一次自动连接。
        AdbAccess.autoReconnect()
        AgentRuntimeService.onEtaUiVisibilityChanged()
        // 已启用的 Eta MCP 服务在进程重建后于前台恢复；前台服务不能从后台启动
        lifecycleScope.launch(Dispatchers.IO) {
            EtaMcpServerHost.applySettings(applicationContext)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        McpHostTouchGuard.blocks(ev) || super.dispatchTouchEvent(ev)

    override fun onStop() {
        window.clearFlags(FLAG_KEEP_SCREEN_ON)
        startedInstances.remove(this)
        isInForeground = startedInstances.isNotEmpty() || isChangingConfigurations
        AgentRuntimeService.onEtaUiVisibilityChanged()
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val fromLauncher = intent.action == Intent.ACTION_MAIN && intent.hasCategory(Intent.CATEGORY_LAUNCHER)
        AndroidAgentLogger.info("Agent UI new intent: task=$taskId launcher=$fromLauncher")
        setIntent(intent)
        launchRequests = launchRequests.accept(intent)
    }

    override fun onDestroy() {
        startedInstances.remove(this)
        isInForeground = startedInstances.isNotEmpty() || isChangingConfigurations
        AndroidAgentLogger.info(
            "Agent UI destroyed: task=$taskId changing_configuration=$isChangingConfigurations finishing=$isFinishing",
        )
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        launchRequests.saveTo(outState)
        super.onSaveInstanceState(outState)
    }

    private fun updateApplicationNightMode(themeMode: AppearanceThemeMode) {
        val mode = when (themeMode) {
            AppearanceThemeMode.LIGHT -> UiModeManager.MODE_NIGHT_NO
            AppearanceThemeMode.DARK -> UiModeManager.MODE_NIGHT_YES
            // 应用级 AUTO 清除夜间模式覆盖，恢复跟随系统。
            AppearanceThemeMode.SYSTEM -> UiModeManager.MODE_NIGHT_AUTO
        }
        getSystemService(UiModeManager::class.java).setApplicationNightMode(mode)
    }

    private fun updateSystemBars(isDark: Boolean) {
        val style = if (isDark) {
            SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(
                scrim = android.graphics.Color.TRANSPARENT,
                darkScrim = android.graphics.Color.TRANSPARENT,
            )
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
        window.decorView.post {
            WindowInsetsControllerCompat(window, window.decorView).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun recreateWithoutTransition() {
        overridePendingTransition(0, 0)
        recreate()
        overridePendingTransition(0, 0)
    }

    companion object {
        private val startedInstances = Collections.newSetFromMap(IdentityHashMap<MainActivity, Boolean>())

        @Volatile
        internal var isInForeground: Boolean = false
            private set

        const val ACTION_OPEN_TERMINAL = "io.github.mangi.eta.action.OPEN_TERMINAL"
        const val ACTION_OPEN_MCP_SERVER_HOST = "io.github.mangi.eta.action.OPEN_MCP_SERVER_HOST"
        /** 提取结果通知点开后直接落到「进化」分页。 */
        const val ACTION_OPEN_EVOLUTION = "io.github.mangi.eta.action.OPEN_EVOLUTION"
        /** 定时任务结果通知点开后直接落到任务列表。 */
        const val ACTION_OPEN_SCHEDULED_TASKS = "io.github.mangi.eta.action.OPEN_SCHEDULED_TASKS"
        /** 运行浮层的结果卡片回到本体：App 发起的 run 带会话 ID，直接打开该会话。 */
        const val ACTION_OPEN_CONVERSATION_ID = "io.github.mangi.eta.action.OPEN_CONVERSATION_ID"
        const val EXTRA_CONVERSATION_ID = "io.github.mangi.eta.extra.CONVERSATION_ID"
        /** 系统助手等外部入口发起的 run 按来源与会话键归档，回到本体时打开对应的归档会话。 */
        const val ACTION_OPEN_ARCHIVED_CONVERSATION = "io.github.mangi.eta.action.OPEN_ARCHIVED_CONVERSATION"
        const val EXTRA_HANDOFF_SOURCE = "io.github.mangi.eta.extra.HANDOFF_SOURCE"
        const val EXTRA_CONVERSATION_KEY = "io.github.mangi.eta.extra.CONVERSATION_KEY"
        const val ACTION_OPEN_SCHEDULED_TASK_DETAIL = "io.github.mangi.eta.action.OPEN_SCHEDULED_TASK_DETAIL"
        const val EXTRA_SCHEDULED_TASK_ID = "io.github.mangi.eta.extra.SCHEDULED_TASK_ID"
    }
}
