package io.github.mangi.eta.ui.screens.browser

import android.content.Intent
import android.view.View
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.net.toUri
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.browser.BrowserSession
import io.github.mangi.eta.agent.browser.BrowserAssistance
import io.github.mangi.eta.agent.browser.BrowserAssistanceCoordinator
import io.github.mangi.eta.agent.browser.BrowserFilePicker
import io.github.mangi.eta.agent.browser.BrowserJsDialog
import io.github.mangi.eta.agent.browser.BrowserJsDialogKind
import io.github.mangi.eta.agent.browser.BrowserPagePool
import io.github.mangi.eta.agent.browser.BrowserSessionRegistry
import io.github.mangi.eta.agent.browser.BrowserSessionSnapshot
import io.github.mangi.eta.core.AndroidAgentLogger
import io.github.mangi.eta.core.safeLogType
import io.github.mangi.eta.plugin.EtaKernel
import io.github.mangi.eta.ui.components.DialogActions
import io.github.mangi.eta.ui.components.EtaTextButton
import io.github.mangi.eta.ui.screens.plugins.capturePluginFeatureExecutionBinding
import io.github.mangi.eta.ui.screens.plugins.isCurrentPluginFeatureExecution
import io.github.mangi.eta.ui.components.SettingsTextField
import io.github.mangi.eta.ui.components.currentGlassOverlayBackdrop
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close

/** 挂载会话原有的 WebView，页面自身持有地址栏及系统栏 Insets。 */
@Composable
internal fun AgentBrowserScreen(
    session: BrowserSession,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    tabs: List<BrowserPagePool.Page> = listOf(BrowserPagePool.Page(session.sessionKey, isAgentPage = true)),
    activeTabKey: String = session.sessionKey,
    onSelectTab: (String) -> Unit = {},
    onNewTab: () -> Unit = {},
    onCloseTab: (String) -> Unit = {},
    onDataCleared: () -> Unit = {},
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val noExternalAppMessage = stringResource(R.string.browser_no_external_app)
    val snapshot by session.snapshots.collectAsStateWithLifecycle()
    val assistance by BrowserAssistanceCoordinator.active.collectAsStateWithLifecycle()
    val activeAssistance = assistance?.takeIf { it.sessionKey == session.sessionKey }
    val jsDialog by session.jsDialog.collectAsStateWithLifecycle()
    val filePicker by session.filePicker.collectAsStateWithLifecycle()
    val fullscreenView by session.fullscreen.collectAsStateWithLifecycle()
    val consoleEntries by session.consoleEntries.collectAsStateWithLifecycle()
    val networkFailures by session.networkFailures.collectAsStateWithLifecycle()
    val pluginHost = remember { EtaKernel.pluginHost() }
    val surfaceRevision by (pluginHost?.surfaceRevision ?: kotlinx.coroutines.flow.flowOf(0L))
        .collectAsStateWithLifecycle(initialValue = 0L)
    val browserUi = remember(surfaceRevision, session.sessionKey) {
        EtaKernel.browserUiBindings(pluginHost).filter(EtaKernel::isCurrentBrowserUiBinding)
    }
    val address = remember(session) { TextFieldState() }
    var addressFocused by remember(session) { mutableStateOf(false) }
    var actionPending by remember(session) { mutableStateOf(false) }
    var showClearDataDialog by remember { mutableStateOf(false) }
    var showDevtools by remember(session) { mutableStateOf(false) }

    // 网页要上传文件时直接把系统选择器请出来；用户取消等于回给页面"没有文件"，挂起的 input 才会解开。
    val filePickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris -> session.resolveFilePicker(uris.orEmpty()) }
    LaunchedEffect(filePicker) {
        val request = filePicker ?: return@LaunchedEffect
        filePickerLauncher.launch(request.selectableMimeTypes())
    }

    // 编辑期间不覆盖用户输入；非编辑态仅显示域名，进入编辑时还原完整地址。
    LaunchedEffect(address, addressFocused) {
        if (addressFocused) {
            address.setTextAndSelectAll(snapshot.displayUrl)
        }
    }
    LaunchedEffect(address, snapshot.displayUrl, snapshot.host, addressFocused) {
        if (!addressFocused) address.setTextAndPlaceCursorAtEnd(snapshot.host.ifBlank { snapshot.displayUrl })
    }
    LaunchedEffect(snapshot.error) {
        snapshot.error?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }

    // 协助期间离开浏览器等同于中止协助：否则页面关了、代理还停着等一个看不见的按钮。
    val exitBrowser: () -> Unit = {
        activeAssistance?.let { BrowserAssistanceCoordinator.finish(it.id, completed = false) }
        onBack()
    }
    BackHandler(enabled = activeAssistance != null, onBack = exitBrowser)

    fun launchBrowserAction(action: () -> Unit) {
        if (actionPending) return
        actionPending = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { action() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AndroidAgentLogger.warn("Browser user action failed: type=${failure.safeLogType()}")
                Toast.makeText(context, R.string.browser_user_action_failed, Toast.LENGTH_SHORT).show()
            } finally {
                actionPending = false
            }
        }
    }

    fun navigate() {
        val input = address.text.toString().trim()
        val target = if (input.isNotBlank() && input == snapshot.displayUrl) {
            snapshot.url
        } else {
            resolveBrowserAddress(input) ?: return
        }
        if (target.isBlank() || actionPending) return
        focusManager.clearFocus()
        keyboard?.hide()
        launchBrowserAction { session.navigateFromUser(context.applicationContext, target) }
    }

    val onConfirmClear: () -> Unit = {
        showClearDataDialog = false
        launchBrowserAction {
            BrowserSessionRegistry.clearSharedBrowsingData(context.applicationContext)
            onDataCleared()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MiuixTheme.colorScheme.surface)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .imePadding()
            .navigationBarsPadding(),
    ) {
        if (tabs.size > 1) {
            BrowserTabStrip(
                pages = tabs,
                activeKey = activeTabKey,
                onSelect = onSelectTab,
                onClose = onCloseTab,
                onNewTab = onNewTab,
            )
        }
        BrowserAddressBar(
            snapshot = snapshot,
            address = address,
            focused = addressFocused,
            onFocusChange = { addressFocused = it },
            actionPending = actionPending,
            onExit = exitBrowser,
            onGo = ::navigate,
            onBack = { launchBrowserAction { session.goBackFromUser() } },
            onForward = { launchBrowserAction { session.goForwardFromUser() } },
            onRefreshOrStop = {
                if (snapshot.isLoading) {
                    session.stopFromUser()
                } else {
                    launchBrowserAction { session.reloadFromUser() }
                }
            },
            onOpenExternal = {
                if (snapshot.url.startsWith("http://") || snapshot.url.startsWith("https://")) {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, snapshot.url.toUri()))
                    } catch (_: android.content.ActivityNotFoundException) {
                        Toast.makeText(context, noExternalAppMessage, Toast.LENGTH_SHORT).show()
                    }
                }
            },
            onOpenDevtools = {
                focusManager.clearFocus()
                keyboard?.hide()
                showDevtools = true
            },
            onNewTab = {
                focusManager.clearFocus()
                keyboard?.hide()
                onNewTab()
            },
            onClosePage = {
                focusManager.clearFocus()
                keyboard?.hide()
                // 多页时「关闭网页」关的是这一页；只有一页时保持原语义——把页面重置回空白。
                if (tabs.size > 1) onCloseTab(session.sessionKey) else launchBrowserAction { session.resetFromUser() }
            },
            onClearData = { showClearDataDialog = true },
        )
        BrowserOwnershipBar(
            snapshot = snapshot,
            actionPending = actionPending,
            onStopAndTakeOver = { launchBrowserAction { session.takeOverFromUser() } },
            onHandBack = { session.releaseUserControl() },
        )
        browserUi.forEach { binding ->
            if (EtaKernel.isCurrentBrowserUiBinding(binding)) {
                BrowserPluginExtension(
                    sections = binding.contribution.sections,
                    onRunFeature = { featureId ->
                        scope.launch {
                            val featureHost = EtaKernel.pluginHost()
                            val featureBinding = capturePluginFeatureExecutionBinding(featureHost, featureId)
                            val outcome = withContext(Dispatchers.IO) {
                                EtaKernel.runFeature(featureId, featureHost)
                            }
                            if (EtaKernel.isCurrentBrowserUiBinding(binding) &&
                                isCurrentPluginFeatureExecution(featureHost, featureBinding)
                            ) {
                                outcome?.let {
                                    Toast.makeText(context, it.message.take(300), Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                )
            }
        }
        activeAssistance?.let { BrowserAssistanceBanner(it) }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
        ) {
            // 切换页签时整块换掉：容器的 remember 不带 session，复用会把旧页的 WebView 留在新页上。
            key(session.sessionKey) {
                BrowserWebViewHost(session = session, modifier = Modifier.fillMaxSize())
            }
            // 网页全屏：播放器给的视图直接盖住网页区，地址栏留在它外面。
            fullscreenView?.let { view ->
                key(view) {
                    BrowserFullscreenLayer(
                        view = view,
                        onExit = { session.exitFullscreen() },
                    )
                }
            }
            if (showDevtools) {
                BrowserDevtoolsPanel(
                    snapshot = snapshot,
                    console = consoleEntries,
                    networkFailures = networkFailures,
                    onRun = { session.runUserConsoleExpression(it) },
                    onClear = { session.clearUserConsole() },
                    onClose = { showDevtools = false },
                )
            }
        }
    }

    jsDialog?.let { dialog ->
        BrowserJsDialogLayer(
            dialog = dialog,
            onRespond = { accepted, value -> session.respondToJsDialog(accepted, value) },
        )
    }

    GlassDialog(
        show = showClearDataDialog,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(R.string.browser_clear_shared_data),
        summary = stringResource(R.string.browser_clear_shared_data_message),
        onDismissRequest = { showClearDataDialog = false },
    ) {
        DialogActions(
            confirmText = stringResource(R.string.browser_clear_shared_data),
            confirmEnabled = !actionPending,
            destructive = true,
            onCancel = { showClearDataDialog = false },
            onConfirm = onConfirmClear,
        )
    }
}

/**
 * 用户协助期间的操作条：一行说状态、一行按钮，其余让给网页。
 *
 * 完整说明在弹审批卡时已经出现过一次；这里长期挂在网页上方，每多一行就少一行网页，
 * 所以只留一句可省略的详情与两个出口。关掉后代理仍停在等待里，因此不做可关闭浮层。
 */
@Composable
private fun BrowserAssistanceBanner(assistance: BrowserAssistance) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 2.dp, end = 4.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = assistance.detail.ifBlank { stringResource(R.string.browser_assistance_title) },
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            EtaTextButton(
                text = stringResource(R.string.browser_assistance_cancel),
                onClick = { BrowserAssistanceCoordinator.finish(assistance.id, completed = false) },
            )
            EtaTextButton(
                text = stringResource(R.string.browser_assistance_done),
                onClick = { BrowserAssistanceCoordinator.finish(assistance.id, completed = true) },
                colors = ButtonDefaults.textButtonColorsPrimary(),
            )
        }
    }
}

/**
 * 网页 `alert` / `confirm` / `prompt` 的界面。
 *
 * 回答会把 StateFlow 清空，对话框随重组一起消失，所以不需要"只响应一次"的额外标记。
 */
@Composable
private fun BrowserJsDialogLayer(
    dialog: BrowserJsDialog,
    onRespond: (accepted: Boolean, value: String?) -> Unit,
) {
    var draft by remember(dialog) { mutableStateOf(dialog.defaultValue) }
    GlassDialog(
        show = true,
        backdrop = currentGlassOverlayBackdrop(),
        title = stringResource(
            when (dialog.kind) {
                BrowserJsDialogKind.Alert -> R.string.browser_js_alert_title
                BrowserJsDialogKind.Confirm -> R.string.browser_js_confirm_title
                BrowserJsDialogKind.Prompt -> R.string.browser_js_prompt_title
            },
        ),
        summary = dialog.message.ifBlank { dialog.host }.ifBlank { null },
        onDismissRequest = { onRespond(false, null) },
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (dialog.kind == BrowserJsDialogKind.Prompt) {
                SettingsTextField(
                    label = dialog.host,
                    value = draft,
                    onChange = { draft = it },
                )
                Spacer(modifier = Modifier.height(12.dp))
            }
            if (dialog.kind == BrowserJsDialogKind.Alert) {
                EtaTextButton(
                    text = stringResource(R.string.browser_js_ok),
                    onClick = { onRespond(true, null) },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                )
            } else {
                DialogActions(
                    confirmText = stringResource(R.string.browser_js_ok),
                    onCancel = { onRespond(false, null) },
                    onConfirm = { onRespond(true, draft) },
                )
            }
        }
    }
}

/**
 * 谁在驾驶这个页面。
 *
 * 用户打开浏览器、点链接、滚页面、走地址栏都只是**看和用同一个页面**：代理照常跑、照常读。
 * 只有用户按下「停止并接管」才把代理挡在下一步之外，直到点「交还 Agent」或离开浏览器。
 * 私密协助期间的全封锁由 [BrowserAssistanceCoordinator] 单独负责，不靠这条提示条。
 */
@Composable
private fun BrowserOwnershipBar(
    snapshot: BrowserSessionSnapshot,
    actionPending: Boolean,
    onStopAndTakeOver: () -> Unit,
    onHandBack: () -> Unit,
) {
    val agentActing = snapshot.isAgentActing
    val userDriving = snapshot.isUserControlling && !agentActing
    if (!agentActing && !userDriving) return
    val colors = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (agentActing) colors.surfaceContainerHigh else colors.primaryContainer)
            .padding(start = 14.dp, end = 6.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(
                if (agentActing) R.string.browser_agent_is_acting else R.string.browser_user_is_driving,
            ),
            style = MiuixTheme.textStyles.body2,
            color = if (agentActing) colors.onSurfaceVariantSummary else colors.onPrimaryContainer,
            maxLines = 2,
            modifier = Modifier.weight(1f),
        )
        EtaTextButton(
            text = stringResource(
                if (agentActing) R.string.browser_stop_and_take_over else R.string.browser_hand_back_to_agent,
            ),
            onClick = if (agentActing) onStopAndTakeOver else onHandBack,
            enabled = !actionPending,
        )
    }
}

/**
 * 网页全屏：播放器给的视图直接盖住网页区。
 *
 * 右上角的退出是保底——多数播放器自带退出控件，但也有的只等系统返回键，没有按钮就出不来。
 */
@Composable
private fun BrowserFullscreenLayer(
    view: View,
    onExit: () -> Unit,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        AndroidView(
            factory = { view },
            modifier = Modifier.fillMaxSize(),
        )
        IconButton(
            onClick = onExit,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 6.dp, end = 6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = stringResource(R.string.browser_fullscreen_exit),
                modifier = Modifier.size(20.dp),
                tint = Color.White,
            )
        }
    }
}

/**
 * 页面写的 accept 经常是后缀（`.pdf`）甚至自定义串，系统选择器只认 MIME；
 * 一个都认不出来时退回"全部文件"，好过让上传点按下去没反应。
 */
@Composable
private fun BrowserPluginExtension(
    sections: List<org.json.JSONObject>,
    onRunFeature: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MiuixTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        sections.forEach { section ->
            when (section.optString("kind")) {
                "text" -> Text(section.optString("text"), style = MiuixTheme.textStyles.body2)
                "list" -> {
                    val items = section.optJSONArray("items")
                    if (items != null) for (index in 0 until items.length()) {
                        Text("· ${items.optString(index)}", style = MiuixTheme.textStyles.body2)
                    }
                }
                "button" -> EtaTextButton(
                    text = section.optString("label"),
                    onClick = { onRunFeature(section.optString("feature")) },
                )
            }
        }
    }
}

private fun BrowserFilePicker.selectableMimeTypes(): Array<String> {
    val types = acceptTypes.filter { it.contains('/') }.distinct()
    return if (types.isEmpty()) arrayOf("*/*") else types.toTypedArray()
}
