package io.github.mangi.eta.agent.browser

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.net.http.SslError
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.createBitmap
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.agent.tool.requiredText
import io.github.mangi.eta.core.boundedAt
import io.github.mangi.eta.core.safeLogType
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

internal data class BrowserImage(
    val dataUrl: String,
    val mimeType: String,
    val bytes: Int,
    val width: Int,
    val height: Int,
)

internal data class BrowserToolResult(
    val content: String,
    val images: List<BrowserImage> = emptyList(),
)

internal interface BrowserToolSession {
    val sessionKey: String
    fun execute(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit = {},
    ): BrowserToolResult
    fun executeDevtools(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit = {},
    ): BrowserToolResult
    fun interruptAgentAction(runId: String? = null)
}

internal interface BrowserSession : BrowserToolSession {
    val snapshots: StateFlow<BrowserSessionSnapshot>
    val jsDialog: StateFlow<BrowserJsDialog?>
    val filePicker: StateFlow<BrowserFilePicker?>
    val fullscreen: StateFlow<View?>
    val consoleEntries: StateFlow<List<BrowserConsoleLog.Entry>>
    val networkFailures: StateFlow<List<String>>

    fun initialize(context: Context)
    fun requestUserNavigation(rawUrl: String)
    fun takePendingUserUrl(): String?
    fun navigateFromUser(context: Context, url: String): BrowserToolResult
    fun goBackFromUser(): BrowserToolResult
    fun goForwardFromUser(): BrowserToolResult
    fun reloadFromUser(): BrowserToolResult
    fun stopFromUser(): BrowserToolResult
    fun resetFromUser(): BrowserToolResult
    fun takeOverFromUser()
    fun releaseUserControl()
    fun runUserConsoleExpression(expression: String)
    fun clearUserConsole()
    fun attachTo(container: ViewGroup, hostContext: Context)
    fun detachFrom(container: ViewGroup)
    fun releaseIdlePage(dispose: Boolean = false): Boolean
    fun capturePreview(): BrowserImage?
    fun respondToJsDialog(accepted: Boolean, value: String?)
    fun resolveFilePicker(uris: List<Uri>)
    fun cancelFilePicker()
    fun exitFullscreen()
}

/**
 * 同一会话内由 Agent 与用户共享的浏览器页面控制器。
 *
 * 负责动作串行化、取消与代际守卫、活体渲染宿主协调、跨帧语义快照、双引擎可信输入、
 * 网页弹窗闭环、120fps 归一化轨迹事件发布以及用户无缝接管。
 */
// 共享 WebView 必须跨工具调用存活；宿主容器只在界面可见时附着，并在销毁或解绑时安全摘离。
@SuppressLint("StaticFieldLeak")
internal class AgentBrowserSession(
    override val sessionKey: String = "",
    private val onIdle: () -> Unit = {},
    private val isDataClearing: () -> Boolean = { false },
    private val isolatedProfileName: String? = null,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val operationLock = ReentrantLock()
    private val interrupted = AtomicBoolean(false)
    private val operationEpoch = AtomicLong(0L)
    private val navigationGeneration = AtomicLong(0L)
    private val snapshotSequence = AtomicLong(0L)
    private val effectSequence = AtomicLong(0L)
    private val frameSequence = AtomicLong(0L)
    private val dialogSequence = AtomicLong(0L)
    private val receiptSequence = AtomicLong(0L)

    private val frameBridge = BrowserFrameBridge()
    private val liveSurfaceHost = BrowserLiveSurfaceHost()

    private val mutableSnapshots = MutableStateFlow(BrowserSessionSnapshot())
    override val snapshots: StateFlow<BrowserSessionSnapshot> = mutableSnapshots.asStateFlow()

    /**
     * 网页弹出的、只有用户能回答的东西。三个流各自最多一条待办，且**只在页面已经挂到屏幕上
     * （用户在看着这个浏览器页）时才发布**：代理离屏浏览时同一路回调直接拒掉，
     * 否则就是往用户主屏上弹他没人叫的窗。
     */
    private val mutableJsDialog = MutableStateFlow<BrowserJsDialog?>(null)
    override val jsDialog: StateFlow<BrowserJsDialog?> = mutableJsDialog.asStateFlow()

    private val mutableFilePicker = MutableStateFlow<BrowserFilePicker?>(null)
    override val filePicker: StateFlow<BrowserFilePicker?> = mutableFilePicker.asStateFlow()

    /** 网页要全屏放的视频/播放器，由页面层盖在 WebView 上显示。 */
    private val mutableFullscreen = MutableStateFlow<View?>(null)
    override val fullscreen: StateFlow<View?> = mutableFullscreen.asStateFlow()

    /**
     * 用户点链接进浏览器时想看的地址。
     *
     * 只登记、不自己加载：加载必须在挂好屏之后、且不能在发起 startActivity 的那条线程上跑
     * （主线程会被 executeInternal 直接挡回）。地址由页面层挂好屏之后取走再走。
     */
    @Volatile
    private var pendingUserUrl: String? = null

    override fun requestUserNavigation(rawUrl: String) {
        pendingUserUrl = rawUrl.takeIf { it.isNotBlank() }
    }

    override fun takePendingUserUrl(): String? = pendingUserUrl.also { pendingUserUrl = null }

    @Volatile
    private var pendingJsResult: JsResult? = null

    @Volatile
    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null

    @Volatile
    private var pendingFullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private val mutableLiveFrames = MutableStateFlow<BrowserLiveFrame?>(null)
    val liveFrames: StateFlow<BrowserLiveFrame?> = mutableLiveFrames.asStateFlow()

    private val mutableReceipts = MutableStateFlow<List<BrowserActionReceipt>>(emptyList())
    val receipts: StateFlow<List<BrowserActionReceipt>> = mutableReceipts.asStateFlow()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var contextWrapper: MutableContextWrapper? = null

    @Volatile
    private var webView: WebView? = null

    private val blobBridgeToken = UUID.randomUUID().toString()

    @Volatile
    private var blobBridge: BrowserBlobBridge? = null

    @Volatile
    private var attachedContainer: ViewGroup? = null

    @Volatile
    private var currentLoadWaiter: LoadWaiter? = null

    @Volatile
    private var currentUrl: String = ""

    @Volatile
    private var currentHost: String = ""

    @Volatile
    private var currentTitle: String = ""

    @Volatile
    private var currentError: String? = null

    @Volatile
    private var currentHttpStatus: Int? = null

    @Volatile
    private var currentProgress: Int = 0

    @Volatile
    private var currentLoading: Boolean = false

    @Volatile
    private var currentPageVisible: Boolean = false

    @Volatile
    private var committedMainFrameUrl: String = ""

    /**
     * 页面此刻挂在用户眼前。**只看没接管**：点开浏览器不该打断代理正在跑的那一步，
     * 也不该让代理后面每一步都被挡回去（10 月 29 日用户报的"一点打开就打断 Agent"）。
     */
    @Volatile
    private var userViewing: Boolean = false

    /**
     * 用户明确按了「停止并接管」。**只有这一种情况**会把代理挡在下一步之外：
     * 用户看页面、点链接、滚页面、走地址栏都只是共用这一个页面，代理照常往下跑；
     * 真正的互斥只有私密协助（[BrowserAssistanceCoordinator]）。
     */
    @Volatile
    private var userDriving: Boolean = false

    @Volatile
    private var activeActionIsUserInitiated: Boolean = false

    @Volatile
    private var activeActionName: String = ""

    @Volatile
    private var activeOperationEpoch: Long = 0L

    @Volatile
    private var lastAgentToolCallId: String? = null

    @Volatile
    private var lastAgentRunId: String? = null

    @Volatile
    private var activeAgentRunId: String? = null

    /** [find_elements] 发出去的短句柄（`e1`…）；只在 operationLock 内读写，容量到顶时丢掉最早一半。 */
    private val refHandles = LinkedHashMap<String, BrowserElementRef>()

    @Volatile
    private var refSequence = 0L

    /** 上一次读到的页面指纹，用来回答「这一步做完之后页面到底变了没有」。 */
    @Volatile
    private var lastPageStamp: PageStamp? = null

    /** 页面加载期的脚本报错与失败子资源；正文里看不到，只在 get_page_info 里交代。 */
    private val pageDiagnostics = BrowserPageDiagnostics()

    /** 人类调试面板的完整控制台（所有级别）；与 [pageDiagnostics] 分流，代理永远读不到。 */
    private val consoleLog = BrowserConsoleLog()

    private val mutableConsoleEntries =
        MutableStateFlow<List<BrowserConsoleLog.Entry>>(emptyList())

    /** 调试面板的控制台内容。只供浏览器页面显示，没有任何工具读取它。 */
    override val consoleEntries: StateFlow<List<BrowserConsoleLog.Entry>> = mutableConsoleEntries.asStateFlow()

    private val mutableNetworkFailures = MutableStateFlow<List<String>>(emptyList())

    /** 调试面板的网络页：与 get_page_info 里的 failed_resources 同源。 */
    override val networkFailures: StateFlow<List<String>> = mutableNetworkFailures.asStateFlow()

    @Volatile
    private var activeActionName: String? = null

    @Volatile
    private var activeActionLabel: String? = null

    @Volatile
    private var viewportMode: BrowserViewportMode = BrowserViewportMode.DESKTOP

    @Volatile
    private var logicalViewportWidth: Int = 1_280

    @Volatile
    private var logicalViewportHeight: Int = 800

    @Volatile
    private var audioMuted: Boolean = true

    @Volatile
    private var lastVisualEffect: BrowserLiveVisualEffect? = null

    @Volatile
    private var lastSnapshotId: String? = null

    @Volatile
    private var lastSnapshotElements: List<BrowserSnapshotElement> = emptyList()

    @Volatile
    private var blockedExternalSchemeNotice: String? = null

    @Volatile
    private var pendingDialogHandle: PendingJsDialogHandle? = null

    @Volatile
    private var pendingMainNavigationAtMs: Long = 0L

    @Volatile
    private var livePreviewCanvasWidthPx: Int = 0

    @Volatile
    private var livePreviewCanvasHeightPx: Int = 0

    @Volatile
    private var livePreviewClipToViewport: Boolean = true

    @Volatile
    private var idlePaused: Boolean = false

    @Volatile
    private var closed = false

    override fun initialize(context: Context) {
        if (appContext == null) {
            synchronized(this) {
                if (appContext == null) appContext = context.applicationContext
            }
        }
    }

    override fun execute(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): BrowserToolResult {
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (action in DEVTOOLS_ACTIONS) {
            return errorResult(action, "INVALID_ACTION", "浏览器 action 无效或缺失")
        }
        val result = executeInternal(
            context = context,
            args = args,
            userInitiated = false,
            agentRunId = runId,
            checkCancellation = checkCancellation,
        )
        rememberToolCall(result, runId, toolCallId)
        return result
    }

    /**
     * `browser_devtools` 的执行入口：与 `browser_use` 共用同一把操作锁与页面，
     * 结果只是把 envelope 里的 tool 改成调用方那一个，免得轨迹把这两条工具混在一行。
     */
    override fun executeDevtools(
        context: Context,
        args: JSONObject,
        runId: String,
        toolCallId: String,
        checkCancellation: () -> Unit,
    ): BrowserToolResult {
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (action !in DEVTOOLS_ACTIONS) {
            val invalid = errorResult(action.ifBlank { "unknown" }, "INVALID_ACTION", "浏览器调试 action 无效或缺失")
            return invalid.copy(content = retag(invalid.content))
        }
        val result = executeInternal(
            context = context,
            args = args,
            userInitiated = false,
            agentRunId = runId,
            checkCancellation = checkCancellation,
        )
        rememberToolCall(result, runId, toolCallId)
        return result.copy(content = retag(result.content))
    }

    private fun rememberToolCall(result: BrowserToolResult, runId: String, toolCallId: String) {
        val succeeded = runCatching { JSONObject(result.content).optBoolean("ok", false) }
            .getOrDefault(false)
        if (succeeded && toolCallId.isNotBlank()) {
            runCatching {
                callOnMain {
                    lastAgentRunId = runId.takeIf(String::isNotBlank)
                    lastAgentToolCallId = toolCallId
                    publishSnapshotOnMain()
                }
            }
        }
    }

    private fun retag(content: String): String =
        runCatching { JSONObject(content).put("tool", DEVTOOLS_TOOL_NAME).toString() }.getOrDefault(content)

    override fun navigateFromUser(context: Context, url: String): BrowserToolResult {
        val target = url.trim().let { value ->
            if (value.isNotBlank() && "://" !in value) "https://$value" else value
        }
        return executeInternal(
            context = context,
            args = JSONObject().put("action", "navigate").put("url", target),
            userInitiated = true,
        )
    }

    override fun goBackFromUser(): BrowserToolResult =
        executeFromExistingContext("go_back", userInitiated = true)

    override fun goForwardFromUser(): BrowserToolResult =
        executeFromExistingContext("go_forward", userInitiated = true)

    override fun reloadFromUser(): BrowserToolResult =
        executeFromExistingContext("reload", userInitiated = true)

    fun setViewportModeFromUser(context: Context, mode: BrowserViewportMode): BrowserToolResult =
        executeInternal(
            context = context,
            args = JSONObject().put("action", "set_viewport_mode").put("mode", mode.wireName),
            userInitiated = true,
        )

    fun resolvePendingDialogFromUser(accept: Boolean, promptText: String? = null): Boolean {
        val handle = pendingDialogHandle ?: return false
        return callOnMain {
            if (pendingDialogHandle !== handle) return@callOnMain false
            pendingDialogHandle = null
            handle.settle(accept = accept, promptText = promptText)
            publishSnapshotOnMain()
            true
        }
    }

    /** 切换原地接管态（供平板伴随分屏或手机画中画舞台就地暂停 AI / 交还控制权）。 */
    fun setInlineUserControl(controlling: Boolean) {
        if (closed) return
        val changed = userControlActive != controlling
        userControlActive = controlling
        if (controlling && changed) {
            interruptCurrentAction(force = true)
        }
        runOnMain {
            audioMuted = !controlling
            webView?.let { BrowserWebViewController.applyAudioMuted(it, audioMuted) }
            publishSnapshotOnMain()
            if (!controlling) onIdle()
        }
    }

    /** 停止必须能越过串行操作锁，才能立刻唤醒正在等待导航的工具调用。 */
    override fun stopFromUser(): BrowserToolResult {
        // 只停这一次加载；不因此把后面的代理动作全部挡回去。
        interruptCurrentAction(force = true)
        return toolResult(baseEnvelope("stop", ok = true, status = "ok"))
    }

    override fun resetFromUser(): BrowserToolResult {
        val context = appContext
            ?: return errorResult("reset", "BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        return try {
            operationLock.withLock {
                if (closed) return@withLock errorResult("reset", "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
                interrupted.set(true)
                currentLoadWaiter?.complete(LoadOutcome(false, "CANCELLED", "操作已取消"))
                callOnMain {
                    destroyWebViewOnMain()
                    clearSessionStateOnMain()
                }
                initialize(context)
                toolResult(baseEnvelope("reset", ok = true, status = "ok"))
            }
        } finally {
            onIdle()
        }
    }

    override fun interruptAgentAction(runId: String?) {
        if (userDriving) return
        if (!runId.isNullOrBlank() && activeAgentRunId != runId) return
        interruptCurrentAction(force = false)
    }

    /** 用户按了「停止并接管」：页面归用户，代理下一步让路，直到点「交还 Agent」或离开浏览器。 */
    override fun takeOverFromUser() {
        userDriving = true
        interruptCurrentAction(force = true)
        runOnMain { publishSnapshotOnMain() }
    }

    /** 用户把页面交还给 Agent：接管状态一清，代理下一步就能继续用这个页面。 */
    override fun releaseUserControl() {
        if (!userDriving) return
        userDriving = false
        runOnMain { publishSnapshotOnMain() }
    }

    /**
     * 调试面板里由用户自己执行的表达式。结果只进人类控制台，不进代理的任何回包。
     *
     * 这是 F12 式的控制台：用户看的是自己的页面，执行的是自己写的代码。
     */
    override fun runUserConsoleExpression(expression: String) {
        val code = expression.trim()
        if (code.isEmpty()) return
        runOnMain {
            val view = webView
            if (view == null || closed) {
                appendConsole("error", "页面没有打开")
                return@runOnMain
            }
            appendConsole("input", code)
            runCatching {
                view.evaluateJavascript(code) { raw ->
                    appendConsole("result", decodeConsoleResult(raw))
                }
            }.onFailure { failure ->
                appendConsole("error", "执行失败：${failure.safeLogType()}")
            }
        }
    }

    override fun clearUserConsole() {
        consoleLog.clear()
        mutableConsoleEntries.value = emptyList()
    }

    private fun appendConsole(level: String, message: String, source: String = "", line: Int = 0) {
        consoleLog.record(level, message, source, line)
        mutableConsoleEntries.value = consoleLog.snapshot()
    }

    private fun interruptCurrentAction(force: Boolean) {
        if (!force && activeActionIsUserInitiated) return
        interrupted.set(true)
        operationEpoch.incrementAndGet()
        activeOperationEpoch = 0L
        navigationGeneration.incrementAndGet()
        currentLoadWaiter?.complete(LoadOutcome(false, "CANCELLED", "操作已取消"))
        mainHandler.post {
            runCatching { webView?.stopLoading() }
            pendingMainNavigationAtMs = 0L
            currentLoading = false
            currentPageVisible = committedMainFrameUrl.isNotBlank()
            activeActionName = null
            activeActionLabel = null
            publishSnapshotOnMain()
        }
    }

    /**
     * 将活体渲染输出绑定到前台 Compose `AndroidEmbeddedExternalSurface` 提供的 GPU Surface。
     *
     * 仅在未挂载全屏容器时启用，避免与全屏 `AgentBrowserActivity` 抢占同一 WebView 父容器。
     */
    fun attachLivePreviewSurface(
        hostContext: Context,
        surface: Surface,
        widthPx: Int,
        heightPx: Int,
        densityDpi: Int,
        canvasWidthPx: Int = widthPx,
        canvasHeightPx: Int = heightPx,
        clipToViewport: Boolean = true,
    ): Boolean {
        if (closed || attachedContainer != null) return false
        initialize(hostContext)
        return callOnMain {
            if (closed || attachedContainer != null) return@callOnMain false
            val view = webView ?: return@callOnMain false
            resumeWebViewIfPausedOnMain(view)
            val targetW = widthPx.coerceAtLeast(360)
            val targetH = heightPx.coerceAtLeast(360)
            livePreviewCanvasWidthPx = canvasWidthPx.coerceAtLeast(360)
            livePreviewCanvasHeightPx = canvasHeightPx.coerceAtLeast(200)
            livePreviewClipToViewport = clipToViewport
            logicalViewportWidth = targetW
            logicalViewportHeight = targetH
            val ok = liveSurfaceHost.attachSurfaceOnMain(
                hostContext = hostContext,
                surface = surface,
                widthPx = targetW,
                heightPx = targetH,
                densityDpi = densityDpi,
                webView = view,
            )
            if (ok) {
                liveSurfaceHost.presentationContext?.let { displayCtx ->
                    contextWrapper?.baseContext = displayCtx
                }
            }
            publishSnapshotOnMain()
            ok
        }
    }

    fun resizeLivePreviewSurface(
        widthPx: Int,
        heightPx: Int,
        densityDpi: Int,
        canvasWidthPx: Int = livePreviewCanvasWidthPx,
        canvasHeightPx: Int = livePreviewCanvasHeightPx,
        clipToViewport: Boolean = livePreviewClipToViewport,
    ) {
        if (closed || attachedContainer != null) return
        runOnMain {
            if (closed || attachedContainer != null || !liveSurfaceHost.isActive) return@runOnMain
            val targetW = widthPx.coerceAtLeast(360)
            val targetH = heightPx.coerceAtLeast(360)
            if (canvasWidthPx > 0) livePreviewCanvasWidthPx = canvasWidthPx.coerceAtLeast(360)
            if (canvasHeightPx > 0) livePreviewCanvasHeightPx = canvasHeightPx.coerceAtLeast(200)
            livePreviewClipToViewport = clipToViewport
            logicalViewportWidth = targetW
            logicalViewportHeight = targetH
            liveSurfaceHost.resizeOnMain(targetW, targetH, densityDpi)
            publishSnapshotOnMain()
        }
    }

    fun detachLivePreviewSurface() {
        runOnMain {
            liveSurfaceHost.detachOnMain(webView)
            if (attachedContainer == null) {
                appContext?.let { contextWrapper?.baseContext = it }
            }
            webView?.let { view ->
                if (attachedContainer == null) {
                    layoutOffscreenOnMain(view)
                }
            }
            publishSnapshotOnMain()
        }
    }

    /** 舞台隐藏后暂停后台 WebView 动画与定时器，保留页面状态供多轮连续追问。 */
    fun setIdlePaused(paused: Boolean) {
        if (closed) return
        runOnMain {
            val view = webView ?: return@runOnMain
            if (paused && (userControlActive || activeAgentRunId != null || pendingDialogHandle != null)) {
                return@runOnMain
            }
            if (idlePaused == paused) return@runOnMain
            idlePaused = paused
            runCatching {
                if (paused) view.onPause() else view.onResume()
            }.getOrNull()
        }
    }

    private fun resumeWebViewIfPausedOnMain(view: WebView) {
        if (!idlePaused) return
        idlePaused = false
        runCatching { view.onResume() }.getOrNull()
    }

    /** 对话结束后在主线程安全回收空闲页面，不打断进行中的任务、待处理弹窗或用户接管。 */
    fun releaseIdlePageAsync() {
        runOnMain {
            if (!closed && !userControlActive && activeAgentRunId == null && pendingDialogHandle == null) {
                releaseIdlePage(dispose = false)
            }
        }
    }

    /** 平板伴随分屏下将用户手指触控直接转发到活体 WebView，实现零切页原位接管。 */
    fun forwardInlineTouch(
        action: Int,
        normalizedX: Float,
        normalizedY: Float,
        downTime: Long,
        eventTime: Long,
    ): Boolean {
        val view = webView ?: return false
        return callOnMain {
            if (webView !== view) return@callOnMain false
            liveSurfaceHost.forwardNormalizedMotionOnMain(
                webView = view,
                action = action,
                normalizedX = normalizedX,
                normalizedY = normalizedY,
                downTime = downTime,
                eventTime = eventTime,
            )
        }
    }

    fun attachTo(container: ViewGroup, hostContext: Context) {
        if (closed) return
        initialize(hostContext)
        userViewing = true
        runOnMain {
            liveSurfaceHost.detachOnMain(webView)
            attachedContainer?.takeIf { it !== container }?.removeAllViews()
            attachedContainer = container
            contextWrapper?.baseContext = hostContext
            audioMuted = false
            webView?.let { view ->
                resumeWebViewIfPausedOnMain(view)
                BrowserWebViewController.applyAudioMuted(view, false)
                attachWebViewOnMain(view, container)
            }
            publishSnapshotOnMain()
        }
    }

    override fun detachFrom(container: ViewGroup) {
        runOnMain {
            if (attachedContainer === container) {
                userViewing = false
                userDriving = false
                attachedContainer = null
                webView?.takeIf { it.parent === container }?.let(container::removeView)
                appContext?.let { contextWrapper?.baseContext = it }
                audioMuted = true
                webView?.let { view ->
                    BrowserWebViewController.applyAudioMuted(view, true)
                    layoutOffscreenOnMain(view)
                }
                publishSnapshotOnMain()
                onIdle()
            }
        }
    }

    /** 主线程只尝试回收空闲页面，不等待正在执行的导航或脚本。 */
    override fun releaseIdlePage(dispose: Boolean): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (userViewing || !operationLock.tryLock()) return false
        return try {
            if (dispose) closed = true
            destroyWebViewOnMain()
            clearSessionStateOnMain()
            true
        } finally {
            operationLock.unlock()
        }
    }

    /** 兼容旧调用方的预览截图方法，并同步刷新内存实时帧流。 */
    fun capturePreview(): BrowserImage? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val view = webView ?: return null
        if (currentUrl.isBlank()) return null
        return runCatching {
            captureViewport(view, preview = true)
        }.getOrNull()
    }

    /** 零 JPEG/Base64 编解码的轻量内存帧刷新，用于无 VirtualDisplay 时的预览舞台。 */
    fun refreshLiveFrame(): BrowserLiveFrame? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val view = webView ?: return null
        if (currentUrl.isBlank()) return null
        return runCatching {
            val bitmap = captureViewportBitmap(view, preview = true)
            val seq = frameSequence.incrementAndGet()
            val frame = BrowserLiveFrame(
                sequence = seq,
                bitmap = bitmap.asImageBitmap(),
                width = bitmap.width,
                height = bitmap.height,
            )
            mutableLiveFrames.value = frame
            mainHandler.post { publishSnapshotOnMain() }
            frame
        }.getOrNull()
    }

    private fun executeFromExistingContext(action: String, userInitiated: Boolean): BrowserToolResult {
        val context = appContext
            ?: return errorResult(action, "BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        return executeInternal(
            context = context,
            args = JSONObject().put("action", action),
            userInitiated = userInitiated,
        )
    }

    private fun executeInternal(
        context: Context,
        args: JSONObject,
        userInitiated: Boolean,
        agentRunId: String? = null,
        checkCancellation: () -> Unit = {},
    ): BrowserToolResult {
        initialize(context)
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (action !in SUPPORTED_ACTIONS) {
            return errorResult(action.ifBlank { "unknown" }, "INVALID_ACTION", "浏览器 action 无效或缺失")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return errorResult(action, "MAIN_THREAD_CALL", "浏览器操作不能阻塞主线程")
        }
        // 用户正在本人处理私密步骤：代理连页面都不看；用户自己的地址栏动作不受影响。
        if (!userInitiated && BrowserAssistanceCoordinator.isActive) {
            return errorResult(
                action = action,
                code = "USER_ASSISTANCE_ACTIVE",
                message = "用户正在本人处理私密操作，代理在此期间不能读取或操作页面。等用户点「我已完成协助」后再继续。",
                status = "blocked",
            )
        }
        checkCancellation()
        if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
        while (!operationLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
        return try {
            checkCancellation()
            if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
            if (!userInitiated && userDriving) {
                return errorResult(
                    action = action,
                    code = "USER_CONTROL_ACTIVE",
                    message = "用户正在接管浏览器，请等待用户交还控制权后再继续",
                    status = "blocked",
                )
            }
            // 未处理的 JS 弹窗会阻塞渲染线程，除 handle_dialog 与导航重置外先提醒模型处理弹窗。
            val pending = pendingDialogHandle
            if (!userInitiated && pending != null && action !in setOf("handle_dialog", "navigate", "reload", "get_page_info")) {
                return errorResult(
                    action = action,
                    code = "DIALOG_PENDING",
                    message = "网页正在显示 ${pending.state.kind} 弹窗（${pending.state.message}），请先调用 handle_dialog 处理",
                    status = "blocked",
                )
            }
            interrupted.set(false)
            val epoch = operationEpoch.incrementAndGet()
            activeOperationEpoch = epoch
            activeActionIsUserInitiated = userInitiated
            activeActionName = action
            activeAgentRunId = agentRunId.takeUnless { userInitiated }
            activeActionName = action
            activeActionLabel = defaultActionLabel(action, args)
            try {
                checkCancellation()
                callOnMain {
                    webView?.let(::resumeWebViewIfPausedOnMain)
                    currentError = null
                    publishSnapshotOnMain()
                }
                val result = runCatching {
                    when (action) {
                        "navigate" -> navigate(args)
                        "snapshot" -> captureSemanticSnapshot(args)
                        "get_readable" -> readPage(args, readable = true)
                        "get_text" -> readPage(args, readable = false)
                        "find_elements" -> findElements(args)
                        "click" -> click(args)
                        "fill" -> fillOrTypeAction(args, action = "fill", defaultReplace = true)
                        "type" -> type(args)
                        "select_option" -> selectOption(args)
                        "set_checked" -> setChecked(args)
                        "press_key" -> pressKey(args)
                        "scroll" -> scroll(args)
                        "swipe" -> swipe(args)
                        "screenshot" -> screenshot(args)
                        "get_page_info" -> pageInfo()
                        "go_back" -> historyNavigation(action, backwards = true)
                        "go_forward" -> historyNavigation(action, backwards = false)
                        "reload" -> reload()
                        "wait_for" -> waitForCondition(args)
                        "wait_for_selector" -> waitForSelector(args)
                        "handle_dialog" -> handleDialog(args)
                        "set_viewport_mode" -> setViewportMode(args)
                        else -> throw BrowserFailure("INVALID_ACTION", "浏览器 action 无效")
                    }
                }.getOrElse { throwable -> failureResult(action, throwable) }

                // 非活体 GPU 直通时，在关键动作后异步刷新一次内存预览帧，保持手机/平板预览最新。
                if (!liveSurfaceHost.isActive && action in FRAME_REFRESH_ACTIONS) {
                    runCatching { refreshLiveFrame() }
                }
                result
            } finally {
                if (activeOperationEpoch == epoch) activeOperationEpoch = 0L
                activeActionIsUserInitiated = false
                activeActionName = ""
                if (activeAgentRunId == agentRunId) activeAgentRunId = null
                activeActionName = null
                activeActionLabel = null
                runOnMain { publishSnapshotOnMain() }
            }
        } finally {
            operationLock.unlock()
            onIdle()
        }
    }

    private fun lockWithin(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (operationLock.tryLock()) return true
            Thread.sleep(80L)
        }
        return operationLock.tryLock()
    }

    /** 用户侧的挡回去要让界面看得见：结果之外还把话写进快照的错误里，页面层会把它弹成 Toast。 */
    private fun blockedUserResult(action: String, code: String, message: String): BrowserToolResult {
        runOnMain {
            currentError = message
            publishSnapshotOnMain()
        }
        return errorResult(action, code, message, "blocked")
    }

    private fun navigate(args: JSONObject): BrowserToolResult {
        val rawUrl = args.optString("url").trim()
        if (rawUrl.isBlank()) throw BrowserFailure("INVALID_ARGUMENT", "navigate 缺少 url")
        if (BrowserWebViewController.isExternalAppScheme(rawUrl)) {
            val scheme = BrowserWebViewController.externalSchemeLabel(rawUrl)
            throw BrowserFailure(
                "EXTERNAL_SCHEME_BLOCKED",
                "检测到外部应用协议 $scheme://；内置浏览器仅加载网页，如需拉起外部应用请显式调用 open_uri",
            )
        }
        val view = ensureWebView()
        val epoch = activeOperationEpoch
        val waiter = LoadWaiter()
        currentLoadWaiter = waiter
        val timeout = args.optLong("timeout_ms", NAVIGATION_TIMEOUT_MS)
            .coerceIn(500L, NAVIGATION_TIMEOUT_MS)
        val generation = navigationGeneration.incrementAndGet()
        callOnMain {
            requireActiveOperation(epoch)
            if (navigationGeneration.get() != generation) {
                throw BrowserFailure("NAVIGATION_SUPERSEDED", "页面导航已被新的操作替代", "cancelled")
            }
            dismissPendingDialogOnMain()
            frameBridge.onMainNavigationStarted()
            lastSnapshotId = null
            lastSnapshotElements = emptyList()
            blockedExternalSchemeNotice = null
            currentError = null
            currentHttpStatus = null
            currentUrl = rawUrl
            currentHost = hostOf(rawUrl)
            currentLoading = true
            currentPageVisible = false
            currentProgress = 0
            publishSnapshotOnMain()
            view.loadUrl(rawUrl)
        }

        val outcome = try {
            waiter.await(timeout) ?: run {
                navigationGeneration.incrementAndGet()
                callOnMain {
                    view.stopLoading()
                    currentLoading = false
                    currentPageVisible = committedMainFrameUrl.isNotBlank()
                    currentError = "页面加载超时"
                    publishSnapshotOnMain()
                }
                throw BrowserFailure("NAVIGATION_TIMEOUT", "页面加载超时", status = "timeout")
            }
        } finally {
            if (currentLoadWaiter === waiter) currentLoadWaiter = null
        }
        if (!outcome.ok) throw BrowserFailure(outcome.code, outcome.message)
        throwIfInterrupted()

        currentHttpStatus?.takeIf { it >= 400 }?.let { code ->
            throw BrowserFailure("HTTP_$code", "网页返回 HTTP $code")
        }
        recordReceipt(action = "navigate", label = "打开 ${currentHost.ifBlank { rawUrl.take(40) }}", point = null, rect = null, sensitive = false)
        val envelope = baseEnvelope("navigate", ok = true, status = "ok")
            .put("redirected", rawUrl != currentUrl)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun captureSemanticSnapshot(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val scope = args.optString("scope", "viewport").trim().lowercase(Locale.ROOT)
            .takeIf { it == "viewport" || it == "document" }
            ?: throw BrowserFailure("INVALID_ARGUMENT", "scope 仅支持 viewport 或 document")
        val filterRole = args.optString("filter_role").trim().takeIf(String::isNotBlank)
        val filterText = args.optString("filter_text").trim().takeIf(String::isNotBlank)
        val offset = args.optInt("offset", 0).coerceIn(0, 2_000)
        val limit = args.optInt("limit", 90).coerceIn(1, 150)
        val snapshotId = "snap-${snapshotSequence.incrementAndGet()}"

        emitVisualEffect(BrowserLiveVisualEffect.ScanBeam(effectSequence.incrementAndGet(), label = "扫描页面元素"))
        val raw = evaluateRawObject(
            view,
            BrowserSnapshotScript.captureSnapshot(
                snapshotId = snapshotId,
                scope = scope,
                filterRole = filterRole,
                filterText = filterText,
                offset = offset,
                limit = limit,
            ),
        )
        val vw = raw.optInt("viewport_width", logicalViewportWidth).coerceAtLeast(1)
        val vh = raw.optInt("viewport_height", logicalViewportHeight).coerceAtLeast(1)
        val scrollY = raw.optInt("scroll_y", 0)
        val scrollHeight = raw.optInt("scroll_height", vh)

        val mainElements = BrowserSnapshotScript.parseSnapshotElements(
            array = raw.optJSONArray("elements"),
            viewportWidth = vw.toFloat(),
            viewportHeight = vh.toFloat(),
        )
        val iframeLayouts = BrowserFrameBridge.parseIframeLayouts(raw.optJSONArray("iframes"))
        val subElements = if (offset == 0 && frameBridge.hasSubFrames()) {
            frameBridge.collectSubFrameElements(
                snapshotId = snapshotId,
                iframeLayouts = iframeLayouts,
                viewportWidth = vw.toFloat(),
                viewportHeight = vh.toFloat(),
                filterRole = filterRole,
                filterText = filterText,
            )
        } else {
            emptyList()
        }
        val allElements = mainElements + subElements
        lastSnapshotId = snapshotId
        lastSnapshotElements = allElements

        val compactTree = BrowserSnapshotScript.formatCompactTree(
            url = currentUrl,
            title = currentTitle,
            mode = viewportMode,
            viewportWidth = vw,
            viewportHeight = vh,
            scrollY = scrollY,
            scrollHeight = scrollHeight,
            elements = allElements,
        )
        val envelope = baseEnvelope("snapshot", ok = true, status = "ok")
            .put("snapshot_id", snapshotId)
            .put("scope", scope)
            .put("element_count", allElements.size)
            .put("total", raw.optInt("total", mainElements.size) + subElements.size)
            .put("offset", offset)
            .put("next_offset", if (raw.isNull("next_offset")) JSONObject.NULL else raw.optInt("next_offset"))
            .put("truncated", raw.optBoolean("truncated", false))
            .put("cross_origin_frames", subElements.mapNotNull { it.frameId }.distinct().size)
            .put("text", compactTree)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun readPage(args: JSONObject, readable: Boolean): BrowserToolResult {
        val view = requirePage()
        // 游标必须是收得回来的整数：`optInt` 把 null/"2" 当缺席，模型把空游标传回来却读到第 0 字，
        // 还以为在续读（同 #177 那一族）。
        DeviceListPaging.rejectOutOfRange(args, Bound("offset", 0, Int.MAX_VALUE))
            ?.let { throw BrowserFailure("INVALID_ARGUMENT", it) }
        val offset = args.optInt("offset", 0).coerceIn(0, 200_000)
        val maxChars = args.optInt("max_chars", DEFAULT_TEXT_CHARS)
            .coerceIn(256, MAX_TEXT_CHARS)
        val selector = if (readable) null else validatedSelector(args, required = false)
        emitVisualEffect(
            BrowserLiveVisualEffect.ScanBeam(
                sequence = effectSequence.incrementAndGet(),
                label = if (readable) "提取正文" else "读取文本",
            ),
        )
        val value = evaluateObject(
            view,
            if (readable) {
                BrowserDomScripts.readable(offset, maxChars)
            } else {
                BrowserDomScripts.text(selector, offset, maxChars)
            },
        )
        rememberPageStamp(value)
        val action = if (readable) "get_readable" else "get_text"
        val envelope = mergeValue(baseEnvelope(action, true, "ok"), value)
            .put("content_format", if (readable) "markdown" else "text")
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun findElements(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val selector = validatedSelector(args, required = false)
        emitVisualEffect(BrowserLiveVisualEffect.ScanBeam(effectSequence.incrementAndGet(), label = "查找元素"))
        val value = evaluateObject(view, BrowserDomScripts.findElements(selector))
        return toolResult(mergeValue(baseEnvelope("find_elements", true, "ok"), value))
    }

    private fun click(args: JSONObject): BrowserToolResult {
        val target = targetFrom(args)
        val clickType = args.optString("click_type", "single").trim().lowercase(Locale.ROOT)
            .takeIf { it in setOf("single", "double", "long") }
            ?: throw BrowserFailure("INVALID_ARGUMENT", "click_type 仅支持 single、double 或 long")
        val safeVisual = args.optBoolean("safe_visual", false)
        val view = requirePage()
        val beforeUrl = currentUrl
        val beforeTitle = currentTitle

        // 1. 跨源子帧 ref（如 f1:e2）
        val subFrameTarget = parseSubFrameRef(target.ref)
        if (subFrameTarget != null) {
            return clickInSubFrame(view, subFrameTarget.first, subFrameTarget.second, clickType, beforeUrl, beforeTitle)
        }

        // 2. 坐标安全探测模式：防视觉坐标偏移几像素误点空白
        if (safeVisual && target.ref == null && target.selector == null && target.x != null && target.y != null) {
            val probe = evaluateRawObject(view, BrowserSnapshotScript.probeVisualPoint(target.x, target.y))
            if (!probe.optBoolean("interactive", true)) {
                return toolResult(
                    baseEnvelope("click", ok = false, status = "no_target")
                        .put("code", "NO_INTERACTIVE_TARGET")
                        .put("message", "指定坐标处没有可交互控件，未发送点击；请改用附近候选坐标或先调用 snapshot 获取 ref")
                        .put("nearby", probe.optJSONArray("nearby") ?: JSONArray()),
                )
            }
        }

        // 3. 9 点遮挡检测与坐标归一化准备
        val prepared = evaluateRawObject(
            view,
            BrowserSnapshotScript.prepareTarget(
                ref = target.ref,
                snapshotId = target.snapshotId,
                selector = target.selector,
                x = target.x,
                y = target.y,
                requireEditable = false,
            ),
        )
        val vw = prepared.optDouble("viewport_width", logicalViewportWidth.toDouble()).toFloat().coerceAtLeast(1f)
        val vh = prepared.optDouble("viewport_height", logicalViewportHeight.toDouble()).toFloat().coerceAtLeast(1f)
        val cssX = prepared.optDouble("css_x", (target.x ?: 0).toDouble()).toFloat()
        val cssY = prepared.optDouble("css_y", (target.y ?: 0).toDouble()).toFloat()
        val point = BrowserNormalizedPoint((cssX / vw).coerceIn(0f, 1f), (cssY / vh).coerceIn(0f, 1f))
        val rect = parseNormalizedRect(prepared.optJSONObject("rect"), vw, vh)
        val label = prepared.optString("label", "").take(48)
        val sensitive = prepared.optBoolean("sensitive", false)
        val mayNavigate = prepared.optBoolean("may_navigate", false)
        val actionLabel = if (label.isNotBlank() && !sensitive) "点击「$label」" else "点击网页"
        updateActiveLabel(actionLabel)

        // 先行游走光标 + 高亮目标框，留出 ~140ms 视觉预告，让眼睛跟上 AI 意图
        emitVisualEffect(BrowserLiveVisualEffect.CursorMove(effectSequence.incrementAndGet(), point, actionLabel, rect))
        Thread.sleep(CURSOR_LEAD_IN_MS)
        throwIfInterrupted()

        emitVisualEffect(
            BrowserLiveVisualEffect.TapRipple(
                sequence = effectSequence.incrementAndGet(),
                point = point,
                longPress = clickType == "long",
                doubleTap = clickType == "double",
                label = actionLabel,
                rect = rect,
            ),
        )

        val actionStartMs = SystemClock.uptimeMillis()
        val usedNative = BrowserNativeInputDriver.tap(
            mainHandler = mainHandler,
            view = view,
            point = point,
            longPress = clickType == "long",
            doubleTap = clickType == "double",
            checkInterrupted = ::throwIfInterrupted,
        )
        if (!usedNative) {
            evaluateRawObject(
                view,
                BrowserSnapshotScript.clickFallback(
                    ref = target.ref,
                    snapshotId = target.snapshotId,
                    selector = target.selector,
                    x = target.x,
                    y = target.y,
                    doubleClick = clickType == "double",
                ),
            )
        }

        waitForPostAction(beforeUrl = beforeUrl, actionStartMs = actionStartMs, expectNavigation = mayNavigate)
        recordReceipt("click", actionLabel, point, rect, sensitive)
        val envelope = baseEnvelope("click", ok = true, status = "ok")
            .put("side_effect", "possible")
            .put("input_mode", if (usedNative) "native_touch" else "dom_synthetic")
            .put("click_type", clickType)
            .put("target_label", if (sensitive) "" else label)
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun clickInSubFrame(
        view: WebView,
        frameId: String,
        localRef: String,
        clickType: String,
        beforeUrl: String,
        beforeTitle: String,
    ): BrowserToolResult {
        val cached = lastSnapshotElements.firstOrNull { it.ref == "$frameId:$localRef" }
        val point = cached?.normalizedRect?.let { r ->
            BrowserNormalizedPoint((r.x + r.width / 2f).coerceIn(0f, 1f), (r.y + r.height / 2f).coerceIn(0f, 1f))
        }
        val label = cached?.name.orEmpty().take(48)
        val sensitive = cached?.sensitive == true
        val actionLabel = if (label.isNotBlank() && !sensitive) "点击「$label」" else "点击内嵌区域"
        updateActiveLabel(actionLabel)

        if (point != null) {
            emitVisualEffect(BrowserLiveVisualEffect.CursorMove(effectSequence.incrementAndGet(), point, actionLabel, cached.normalizedRect))
            Thread.sleep(CURSOR_LEAD_IN_MS)
            throwIfInterrupted()
            emitVisualEffect(
                BrowserLiveVisualEffect.TapRipple(
                    sequence = effectSequence.incrementAndGet(),
                    point = point,
                    longPress = clickType == "long",
                    doubleTap = clickType == "double",
                    label = actionLabel,
                    rect = cached.normalizedRect,
                ),
            )
        }

        val usedNative = if (point != null) {
            BrowserNativeInputDriver.tap(
                mainHandler = mainHandler,
                view = view,
                point = point,
                longPress = clickType == "long",
                doubleTap = clickType == "double",
                checkInterrupted = ::throwIfInterrupted,
            )
        } else false

        if (!usedNative) {
            val response = frameBridge.invokeSubFrameCommand(
                frameId,
                JSONObject().put("cmd", "click").put("ref", localRef),
            )
            if (response == null || !response.optBoolean("ok", false)) {
                throw BrowserFailure(
                    response?.optString("code").orEmpty().ifBlank { "SUBFRAME_FAILED" },
                    response?.optString("message").orEmpty().ifBlank { "跨源子框架元素点击失败，请重新 snapshot" },
                )
            }
        }
        waitForPostAction()
        recordReceipt("click", actionLabel, point, cached?.normalizedRect, sensitive)
        val envelope = baseEnvelope("click", ok = true, status = "ok")
            .put("side_effect", "possible")
            .put("frame_id", frameId)
            .put("input_mode", if (usedNative) "native_touch" else "subframe_bridge")
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun type(args: JSONObject): BrowserToolResult =
        fillOrTypeAction(args, action = "type", defaultReplace = !args.optBoolean("append", false))

    private fun fillOrTypeAction(
        args: JSONObject,
        action: String,
        defaultReplace: Boolean,
    ): BrowserToolResult {
        val inputText = args.requiredText("text")
        val submit = args.optBoolean("submit", false)
        val replace = args.optBoolean("replace", defaultReplace)
        val target = targetFrom(args)
        val view = requirePage()
        val beforeUrl = currentUrl
        val beforeTitle = currentTitle

        val subFrameTarget = parseSubFrameRef(target.ref)
        if (subFrameTarget != null) {
            val cached = lastSnapshotElements.firstOrNull { it.ref == target.ref }
            val sensitive = cached?.sensitive == true
            val label = if (sensitive) "输入敏感内容" else "输入内嵌表单"
            updateActiveLabel(label)
            emitVisualEffect(
                BrowserLiveVisualEffect.InputPulse(
                    sequence = effectSequence.incrementAndGet(),
                    rect = cached?.normalizedRect,
                    sensitive = sensitive,
                    label = label,
                ),
            )
            val response = frameBridge.invokeSubFrameCommand(
                subFrameTarget.first,
                JSONObject()
                    .put("cmd", if (replace) "fill" else "type")
                    .put("ref", subFrameTarget.second)
                    .put("text", inputText)
                    .put("submit", submit),
            )
            if (response == null || !response.optBoolean("ok", false)) {
                throw BrowserFailure(
                    response?.optString("code").orEmpty().ifBlank { "SUBFRAME_FAILED" },
                    response?.optString("message").orEmpty().ifBlank { "跨源子框架输入失败，请重新 snapshot" },
                )
            }
            waitForPostAction()
            recordReceipt(action, label, null, cached?.normalizedRect, sensitive)
            val envelope = baseEnvelope(action, ok = true, status = "ok")
                .put("typed_chars", inputText.length)
                .put("submitted", submit)
                .put("frame_id", subFrameTarget.first)
                .put("side_effect", if (submit) "possible" else "local_input")
            appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
            appendPendingNotices(envelope)
            return toolResult(envelope)
        }

        val prepared = evaluateRawObject(
            view,
            BrowserSnapshotScript.prepareTarget(
                ref = target.ref,
                snapshotId = target.snapshotId,
                selector = target.selector,
                x = target.x,
                y = target.y,
                requireEditable = true,
            ),
        )
        val vw = prepared.optDouble("viewport_width", logicalViewportWidth.toDouble()).toFloat().coerceAtLeast(1f)
        val vh = prepared.optDouble("viewport_height", logicalViewportHeight.toDouble()).toFloat().coerceAtLeast(1f)
        val cssX = prepared.optDouble("css_x", (target.x ?: 0).toDouble()).toFloat()
        val cssY = prepared.optDouble("css_y", (target.y ?: 0).toDouble()).toFloat()
        val point = BrowserNormalizedPoint((cssX / vw).coerceIn(0f, 1f), (cssY / vh).coerceIn(0f, 1f))
        val rect = parseNormalizedRect(prepared.optJSONObject("rect"), vw, vh)
        val sensitive = prepared.optBoolean("sensitive", false)
        val fieldLabel = prepared.optString("label", "").take(36)
        val visualLabel = when {
            sensitive -> "输入隐私字段"
            fieldLabel.isNotBlank() -> "输入「$fieldLabel」"
            else -> "输入内容"
        }
        updateActiveLabel(visualLabel)

        emitVisualEffect(BrowserLiveVisualEffect.CursorMove(effectSequence.incrementAndGet(), point, visualLabel, rect))
        Thread.sleep(100L)
        throwIfInterrupted()
        emitVisualEffect(
            BrowserLiveVisualEffect.InputPulse(
                sequence = effectSequence.incrementAndGet(),
                rect = rect,
                point = point,
                sensitive = sensitive,
                label = visualLabel,
            ),
        )

        val actionStartMs = SystemClock.uptimeMillis()
        val value = evaluateRawObject(
            view,
            BrowserSnapshotScript.fillOrType(
                ref = target.ref,
                snapshotId = target.snapshotId,
                selector = target.selector,
                x = target.x,
                y = target.y,
                text = inputText,
                replace = replace,
                submit = submit,
            ),
        )
        waitForPostAction(beforeUrl = beforeUrl, actionStartMs = actionStartMs, expectNavigation = submit)
        recordReceipt(action, visualLabel, point, rect, sensitive)
        val envelope = mergeValue(baseEnvelope(action, ok = true, status = "ok"), value)
            .put("side_effect", if (submit) "possible" else "local_input")
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun selectOption(args: JSONObject): BrowserToolResult {
        val target = targetFrom(args, allowCoordinates = false)
        val valueArg = args.optString("value").takeIf { args.has("value") && !args.isNull("value") }
        val labelArg = args.optString("label").takeIf { args.has("label") && !args.isNull("label") }
        val indexArg = if (args.has("index") && !args.isNull("index")) {
            coordinateFrom(args, "index")
        } else null
        if (valueArg == null && labelArg == null && indexArg == null) {
            throw BrowserFailure("INVALID_ARGUMENT", "select_option 需要 value、label 或 index 之一")
        }
        val view = requirePage()
        val beforeUrl = currentUrl
        val beforeTitle = currentTitle

        val subFrameTarget = parseSubFrameRef(target.ref)
        val result = if (subFrameTarget != null) {
            val cmd = JSONObject().put("cmd", "select_option").put("ref", subFrameTarget.second)
            valueArg?.let { cmd.put("value", it) }
            labelArg?.let { cmd.put("label", it) }
            indexArg?.let { cmd.put("index", it) }
            val resp = frameBridge.invokeSubFrameCommand(subFrameTarget.first, cmd)
            if (resp == null || !resp.optBoolean("ok", false)) {
                throw BrowserFailure(
                    resp?.optString("code").orEmpty().ifBlank { "SELECT_FAILED" },
                    resp?.optString("message").orEmpty().ifBlank { "子框架下拉框选择失败" },
                )
            }
            resp
        } else {
            evaluateRawObject(
                view,
                BrowserSnapshotScript.selectOption(
                    ref = target.ref,
                    snapshotId = target.snapshotId,
                    selector = target.selector,
                    value = valueArg,
                    label = labelArg,
                    index = indexArg,
                ),
            )
        }
        waitForPostAction()
        val envelope = mergeValue(baseEnvelope("select_option", ok = true, status = "ok"), result)
            .put("side_effect", "possible")
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun setChecked(args: JSONObject): BrowserToolResult {
        val target = targetFrom(args, allowCoordinates = false)
        if (!args.has("checked") || args.isNull("checked") || args.opt("checked") !is Boolean) {
            throw BrowserFailure("INVALID_ARGUMENT", "set_checked 缺少布尔参数 checked")
        }
        val checked = args.getBoolean("checked")
        val view = requirePage()
        val beforeUrl = currentUrl
        val beforeTitle = currentTitle

        val subFrameTarget = parseSubFrameRef(target.ref)
        val result = if (subFrameTarget != null) {
            val resp = frameBridge.invokeSubFrameCommand(
                subFrameTarget.first,
                JSONObject().put("cmd", "set_checked").put("ref", subFrameTarget.second).put("checked", checked),
            )
            if (resp == null || !resp.optBoolean("ok", false)) {
                throw BrowserFailure(
                    resp?.optString("code").orEmpty().ifBlank { "CHECK_FAILED" },
                    resp?.optString("message").orEmpty().ifBlank { "子框架勾选控件操作失败" },
                )
            }
            resp
        } else {
            evaluateRawObject(
                view,
                BrowserSnapshotScript.setChecked(
                    ref = target.ref,
                    snapshotId = target.snapshotId,
                    selector = target.selector,
                    checked = checked,
                ),
            )
        }
        waitForPostAction()
        val envelope = mergeValue(baseEnvelope("set_checked", ok = true, status = "ok"), result)
            .put("side_effect", "possible")
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun pressKey(args: JSONObject): BrowserToolResult {
        val key = args.optString("key").trim()
        if (key.isBlank()) throw BrowserFailure("INVALID_ARGUMENT", "press_key 缺少 key")
        val view = requirePage()
        val beforeUrl = currentUrl
        val beforeTitle = currentTitle
        updateActiveLabel("按键 $key")
        val actionStartMs = SystemClock.uptimeMillis()
        val usedNative = BrowserNativeInputDriver.pressKey(mainHandler, view, key)
        if (!usedNative) {
            evaluateRawObject(view, BrowserSnapshotScript.pressKeyFallback(key))
        }
        waitForPostAction(
            beforeUrl = beforeUrl,
            actionStartMs = actionStartMs,
            expectNavigation = key.equals("Enter", ignoreCase = true),
        )
        val envelope = baseEnvelope("press_key", ok = true, status = "ok")
            .put("key", key)
            .put("input_mode", if (usedNative) "native_key" else "dom_synthetic")
            .put("side_effect", "possible")
        appendPostActionDelta(view, envelope, beforeUrl, beforeTitle)
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun scroll(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val direction = args.optString("direction", "down").lowercase(Locale.ROOT)
            .takeIf { it == "up" || it == "down" }
            ?: throw BrowserFailure("INVALID_ARGUMENT", "direction 仅支持 up 或 down")
        val amount = args.optInt("amount", 600).coerceIn(1, 5_000)
        val selector = validatedSelector(args, required = false)
        val start = if (direction == "down") BrowserNormalizedPoint(0.5f, 0.72f) else BrowserNormalizedPoint(0.5f, 0.28f)
        val end = if (direction == "down") BrowserNormalizedPoint(0.5f, 0.28f) else BrowserNormalizedPoint(0.5f, 0.72f)
        emitVisualEffect(
            BrowserLiveVisualEffect.SwipeTrail(
                sequence = effectSequence.incrementAndGet(),
                start = start,
                end = end,
                durationMs = 300,
                label = if (direction == "down") "向下滚动" else "向上滚动",
            ),
        )
        val value = evaluateObject(view, BrowserDomScripts.scroll(selector, direction, amount))
        val moved = value.optBoolean("moved", false)
        val atEdge = (direction == "down" && value.optBoolean("at_bottom", false)) ||
            (direction == "up" && value.optBoolean("at_top", false))
        var scrollMode = "dom_instant"
        // 若页面尚未到顶/到底但 DOM scrollBy 未产生位移（例如视觉视口或自定义手势滚动），自动回退原生手势滑动。
        if (!moved && !atEdge && selector == null) {
            val swiped = BrowserNativeInputDriver.swipe(
                mainHandler = mainHandler,
                view = view,
                start = start,
                end = end,
                durationMs = 300,
                checkInterrupted = ::throwIfInterrupted,
            )
            if (swiped) {
                Thread.sleep(220L)
                val refreshed = runCatching { evaluateObject(view, BrowserDomScripts.pageInfo()) }.getOrNull()
                if (refreshed != null) {
                    val before = value.optInt("before", 0)
                    val after = refreshed.optDouble("scroll_y", before.toDouble()).roundToInt()
                    val maxScroll = (refreshed.optInt("content_height", 0) - refreshed.optInt("viewport_height", 0))
                        .coerceAtLeast(0)
                    value.put("after", after)
                    value.put("moved", kotlin.math.abs(after - before) >= 1)
                    value.put("max_scroll", maxScroll)
                    value.put("at_top", after <= 1)
                    value.put("at_bottom", after >= (maxScroll - 1).coerceAtLeast(0))
                }
                scrollMode = "native_swipe_fallback"
            }
        } else {
            Thread.sleep(100L)
        }
        return toolResult(
            mergeValue(baseEnvelope("scroll", true, "ok"), value)
                .put("scroll_mode", scrollMode),
        )
    }

    private fun swipe(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val direction = args.optString("direction", "").trim().lowercase(Locale.ROOT)
        val (start, end) = when (direction) {
            "up" -> BrowserNormalizedPoint(0.5f, 0.76f) to BrowserNormalizedPoint(0.5f, 0.24f)
            "down" -> BrowserNormalizedPoint(0.5f, 0.24f) to BrowserNormalizedPoint(0.5f, 0.76f)
            "left" -> BrowserNormalizedPoint(0.82f, 0.5f) to BrowserNormalizedPoint(0.18f, 0.5f)
            "right" -> BrowserNormalizedPoint(0.18f, 0.5f) to BrowserNormalizedPoint(0.82f, 0.5f)
            "" -> {
                val sx = args.optDouble("start_x", Double.NaN).toFloat()
                val sy = args.optDouble("start_y", Double.NaN).toFloat()
                val ex = args.optDouble("end_x", Double.NaN).toFloat()
                val ey = args.optDouble("end_y", Double.NaN).toFloat()
                if (listOf(sx, sy, ex, ey).any { it.isNaN() }) {
                    throw BrowserFailure("INVALID_ARGUMENT", "swipe 需要 direction 或 start_x/start_y/end_x/end_y")
                }
                val normalize: (Float, Int) -> Float = { v, dim -> if (v in 0f..1f) v else (v / dim.coerceAtLeast(1)).coerceIn(0f, 1f) }
                BrowserNormalizedPoint(normalize(sx, logicalViewportWidth), normalize(sy, logicalViewportHeight)) to
                    BrowserNormalizedPoint(normalize(ex, logicalViewportWidth), normalize(ey, logicalViewportHeight))
            }
            else -> throw BrowserFailure("INVALID_ARGUMENT", "swipe direction 仅支持 up/down/left/right")
        }
        val durationMs = args.optInt("duration_ms", 340).coerceIn(140, 1_400)
        emitVisualEffect(
            BrowserLiveVisualEffect.SwipeTrail(
                sequence = effectSequence.incrementAndGet(),
                start = start,
                end = end,
                durationMs = durationMs,
                label = "滑动页面",
            ),
        )
        val usedNative = BrowserNativeInputDriver.swipe(
            mainHandler = mainHandler,
            view = view,
            start = start,
            end = end,
            durationMs = durationMs,
            checkInterrupted = ::throwIfInterrupted,
        )
        if (!usedNative) {
            val deltaY = ((start.y - end.y) * logicalViewportHeight).roundToInt()
            val fallbackDir = if (deltaY >= 0) "down" else "up"
            val fallbackAmount = kotlin.math.abs(deltaY).coerceIn(100, 3_000)
            evaluateObject(view, BrowserDomScripts.scroll(null, fallbackDir, fallbackAmount))
        }
        Thread.sleep(200L)
        return toolResult(
            baseEnvelope("swipe", ok = true, status = "ok")
                .put("input_mode", if (usedNative) "native_swipe" else "dom_scroll_fallback"),
        )
    }

    // captureViewportBitmap 经 callOnMain 在主线程绘制 WebView，后续标注、裁剪与位图编码在浏览器执行线程完成；
    // Lint ThreadConstraint 无法识别跨线程同步桥接。
    @SuppressLint("ThreadConstraint")
    private fun screenshot(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val annotate = args.optBoolean("annotate", false)
        val includeImage = args.optBoolean("read_image", true)
        val hasCrop = args.has("crop_x") || args.has("crop_y") || args.has("crop_width") || args.has("crop_height")

        var rawBitmap: Bitmap? = captureViewportBitmap(view, preview = false)
        var marksCount = 0
        var drawnMarks: List<BrowserSnapshotElement> = emptyList()
        try {
            if (annotate) {
                val marks = if (lastSnapshotElements.isNotEmpty()) {
                    lastSnapshotElements
                } else {
                    val snapId = "snap-${snapshotSequence.incrementAndGet()}"
                    val raw = runCatching {
                        evaluateRawObject(view, BrowserSnapshotScript.captureSnapshot(snapId, scope = "viewport", limit = 60))
                    }.getOrNull()
                    if (raw != null) {
                        val vw = raw.optInt("viewport_width", logicalViewportWidth).coerceAtLeast(1).toFloat()
                        val vh = raw.optInt("viewport_height", logicalViewportHeight).coerceAtLeast(1).toFloat()
                        BrowserSnapshotScript.parseSnapshotElements(raw.optJSONArray("elements"), vw, vh).also {
                            lastSnapshotId = snapId
                            lastSnapshotElements = it
                        }
                    } else emptyList()
                }
                if (marks.isNotEmpty()) {
                    val current = checkNotNull(rawBitmap)
                    val annotated = BrowserScreenshotRenderer.annotateSetOfMarks(current, marks)
                    current.recycle()
                    rawBitmap = annotated
                    drawnMarks = marks
                    marksCount = marks.count { it.inViewport && it.normalizedRect != null }.coerceAtMost(60)
                }
            }
            if (hasCrop) {
                val cx = args.optDouble("crop_x", 0.0).toFloat()
                val cy = args.optDouble("crop_y", 0.0).toFloat()
                val cw = args.optDouble("crop_width", 0.0).toFloat()
                val ch = args.optDouble("crop_height", 0.0).toFloat()
                if (cw <= 0f || ch <= 0f) {
                    throw BrowserFailure("INVALID_ARGUMENT", "crop_width 与 crop_height 必须大于 0")
                }
                val normalized = cx in 0f..1f && cy in 0f..1f && cw in 0f..1f && ch in 0f..1f
                val current = checkNotNull(rawBitmap)
                if (annotate && drawnMarks.isNotEmpty()) {
                    marksCount = BrowserScreenshotRenderer.countMarksInRegion(
                        elements = drawnMarks,
                        sourceWidth = current.width,
                        sourceHeight = current.height,
                        x = cx,
                        y = cy,
                        width = cw,
                        height = ch,
                        normalized = normalized,
                    )
                }
                val cropped = BrowserScreenshotRenderer.cropRegion(current, cx, cy, cw, ch, normalized)
                current.recycle()
                rawBitmap = cropped
            }
            val captured = encodeViewportBitmap(checkNotNull(rawBitmap), preview = false)
            rawBitmap = null // encodeViewportBitmap 已回收
            val envelope = baseEnvelope("screenshot", true, "ok")
                .put("image_width", captured.width)
                .put("image_height", captured.height)
                .put("image_bytes", captured.bytes)
                .put("annotated", annotate && marksCount > 0)
                .put("marks_count", marksCount)
                .put("cropped", hasCrop)
            lastSnapshotId?.let { envelope.put("snapshot_id", it) }
            val image = captured.takeIf { includeImage }
            return toolResult(envelope, listOfNotNull(image))
        } finally {
            rawBitmap?.recycle()
        }
    }

    private fun pageInfo(): BrowserToolResult {
        val view = requirePage()
        val value = evaluateObject(view, BrowserDomScripts.pageInfo())
        val envelope = mergeValue(baseEnvelope("get_page_info", true, "ok"), value)
            .put("viewport_mode", viewportMode.wireName)
        lastSnapshotId?.let { envelope.put("snapshot_id", it) }
        appendPendingNotices(envelope)
        return toolResult(envelope)
    }

    private fun historyNavigation(action: String, backwards: Boolean): BrowserToolResult {
        val view = requirePage()
        val hasTarget = callOnMain {
            val history = view.copyBackForwardList()
            val targetIndex = history.currentIndex + if (backwards) -1 else 1
            targetIndex in 0 until history.size
        }
        if (!hasTarget) throw BrowserFailure("HISTORY_UNAVAILABLE", "当前没有可用的浏览记录")
        val epoch = activeOperationEpoch
        val generation = navigationGeneration.incrementAndGet()
        callOnMain {
            requireActiveOperation(epoch)
            if (navigationGeneration.get() != generation) return@callOnMain
            dismissPendingDialogOnMain()
            frameBridge.onMainNavigationStarted()
            currentLoading = true
            currentPageVisible = false
            currentProgress = 0
            publishSnapshotOnMain()
            if (backwards) view.goBack() else view.goForward()
        }
        waitForPostAction()
        return toolResult(baseEnvelope(action, true, "ok"))
    }

    private fun reload(): BrowserToolResult {
        val view = requirePage()
        val epoch = activeOperationEpoch
        val generation = navigationGeneration.incrementAndGet()
        callOnMain {
            requireActiveOperation(epoch)
            if (navigationGeneration.get() != generation) return@callOnMain
            dismissPendingDialogOnMain()
            frameBridge.onMainNavigationStarted()
            currentLoading = true
            currentPageVisible = false
            currentProgress = 0
            publishSnapshotOnMain()
            view.reload()
        }
        waitForPostAction()
        return toolResult(baseEnvelope("reload", true, "ok"))
    }

    private fun waitForCondition(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val selector = validatedSelector(args, required = false)
        val text = args.optString("text").trim().takeIf(String::isNotBlank)
        val role = args.optString("role").trim().takeIf(String::isNotBlank)
        val name = args.optString("name").trim().takeIf(String::isNotBlank)
        val urlContains = args.optString("url_contains").trim().takeIf(String::isNotBlank)
        if (selector == null && text == null && role == null && name == null && urlContains == null) {
            throw BrowserFailure("INVALID_ARGUMENT", "wait_for 需要 selector、text、role/name 或 url_contains 之一")
        }
        val state = args.optString("state", "visible").trim().lowercase(Locale.ROOT)
            .takeIf { it in setOf("visible", "hidden", "enabled", "present", "absent") }
            ?: throw BrowserFailure("INVALID_ARGUMENT", "state 仅支持 visible、hidden、enabled、present 或 absent")
        val timeout = args.optLong("timeout_ms", 6_000L).coerceIn(500L, 30_000L)
        val stableMs = args.optLong("stable_ms", 0L).coerceIn(0L, 3_000L)
        val deadline = System.currentTimeMillis() + timeout
        var matchedSince: Long? = null
        var lastDetail = JSONObject()

        while (System.currentTimeMillis() < deadline) {
            throwIfInterrupted()
            val matched = if (urlContains != null) {
                val hasUrl = currentUrl.contains(urlContains, ignoreCase = true)
                val expectAbsent = state == "absent" || state == "hidden"
                if (expectAbsent) !hasUrl else hasUrl
            } else {
                lastDetail = evaluateRawObject(
                    view,
                    BrowserSnapshotScript.inspectWaitCondition(selector, text, role, name, state),
                )
                lastDetail.optBoolean("matched", false)
            }
            if (matched) {
                val now = System.currentTimeMillis()
                if (matchedSince == null) matchedSince = now
                if (now - matchedSince >= stableMs) {
                    val envelope = mergeValue(baseEnvelope("wait_for", true, "ok"), lastDetail)
                        .put("matched", true)
                    return toolResult(envelope)
                }
            } else {
                matchedSince = null
            }
            Thread.sleep(200L)
        }
        return toolResult(
            mergeValue(baseEnvelope("wait_for", false, "timeout"), lastDetail)
                .put("matched", false)
                .put("code", "WAIT_TIMEOUT")
                .put("message", "等待的网页条件未在时限内达成"),
        )
    }

    private fun waitForSelector(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val selector = selectorFrom(args, required = true)!!
        val state = args.optString("state", "visible").trim().lowercase(Locale.ROOT)
            .takeIf { it in WAIT_STATES } ?: "visible"
        val timeout = args.optLong("timeout_ms", 5_000L).coerceIn(500L, 60_000L)
        val started = System.currentTimeMillis()
        val deadline = started + timeout
        var probe = JSONObject()
        do {
            throwIfInterrupted()
            probe = evaluateObject(view, BrowserDomScripts.selectorState(selector, state))
            if (probe.optBoolean("found")) {
                return toolResult(
                    mergeValue(baseEnvelope("wait_for_selector", true, "ok"), state)
                        .put("selector", selector.take(240)),
                )
            }
            Thread.sleep(250L)
        } while (System.currentTimeMillis() < deadline)
        return toolResult(
            mergeValue(baseEnvelope("wait_for_selector", false, "not_found"), probe)
                .put("code", "ELEMENT_NOT_FOUND")
                .put("message", "等待的网页元素未出现"),
        )
    }

    private fun handleDialog(args: JSONObject): BrowserToolResult {
        val handle = pendingDialogHandle
            ?: throw BrowserFailure("NO_PENDING_DIALOG", "当前没有待处理的网页弹窗")
        val accept = args.optBoolean("accept", true)
        val promptText = if (args.has("text") && !args.isNull("text")) args.optString("text") else null
        val kind = handle.state.kind
        callOnMain {
            if (pendingDialogHandle === handle) {
                pendingDialogHandle = null
                handle.settle(accept = accept, promptText = promptText)
                publishSnapshotOnMain()
            }
        }
        waitForPostAction()
        return toolResult(
            baseEnvelope("handle_dialog", ok = true, status = "ok")
                .put("dialog_kind", kind)
                .put("accepted", accept),
        )
    }

    private fun setViewportMode(args: JSONObject): BrowserToolResult {
        val rawMode = args.optString("mode").trim()
        val nextMode = BrowserViewportMode.fromWire(rawMode)
            ?: throw BrowserFailure("INVALID_ARGUMENT", "mode 仅支持 mobile 或 desktop")
        val view = ensureWebView()
        val changed = viewportMode != nextMode
        val hadPage = currentUrl.isNotBlank()
        val beforeUrl = currentUrl
        val actionStartMs = SystemClock.uptimeMillis()
        viewportMode = nextMode
        callOnMain {
            BrowserWebViewController.applyViewportAndUserAgent(view, nextMode)
            val metrics = (appContext ?: view.context).resources.displayMetrics
            if (liveSurfaceHost.isActive) {
                val canvasW = livePreviewCanvasWidthPx.takeIf { it > 0 } ?: metrics.widthPixels
                val canvasH = livePreviewCanvasHeightPx.takeIf { it > 0 } ?: (canvasW / 2)
                val spec = BrowserWebViewController.liveViewportSpec(
                    mode = nextMode,
                    canvasWidthPx = canvasW,
                    canvasHeightPx = canvasH,
                    fallbackDensityDpi = metrics.densityDpi,
                    clipToViewport = livePreviewClipToViewport,
                )
                logicalViewportWidth = spec.widthPx
                logicalViewportHeight = spec.heightPx
                liveSurfaceHost.resizeOnMain(spec.widthPx, spec.heightPx, spec.densityDpi)
            } else {
                val (w, h) = BrowserWebViewController.logicalViewportPx(nextMode, metrics)
                logicalViewportWidth = w
                logicalViewportHeight = h
                if (attachedContainer == null) {
                    forceLayoutOffscreenOnMain(view, w, h)
                }
            }
            if (changed && hadPage) {
                dismissPendingDialogOnMain()
                frameBridge.onMainNavigationStarted()
                lastSnapshotId = null
                lastSnapshotElements = emptyList()
                pendingMainNavigationAtMs = actionStartMs
                currentLoading = true
                currentPageVisible = false
                currentProgress = 0
                publishSnapshotOnMain()
                view.reload()
            } else {
                if (nextMode == BrowserViewportMode.DESKTOP && hadPage) {
                    view.evaluateJavascript(BrowserWebViewController.DESKTOP_VIEWPORT_META_SCRIPT, null)
                }
                publishSnapshotOnMain()
            }
        }
        if (changed && hadPage) {
            waitForPostAction(beforeUrl = beforeUrl, actionStartMs = actionStartMs, expectNavigation = true)
            if (nextMode == BrowserViewportMode.DESKTOP) {
                callOnMain {
                    view.evaluateJavascript(BrowserWebViewController.DESKTOP_VIEWPORT_META_SCRIPT, null)
                }
                Thread.sleep(80L)
            }
        }
        val envelope = baseEnvelope("set_viewport_mode", ok = true, status = "ok")
            .put("viewport_mode", nextMode.wireName)
            .put("has_page", currentUrl.isNotBlank())
            .put("reloaded", changed && hadPage)
        if (!hadPage) {
            envelope.put("note", "已切换为 ${nextMode.wireName} 视口模式；当前无已打开页面，请调用 navigate 打开网页")
        }
        return toolResult(envelope)
    }

    private fun targetFrom(args: JSONObject, allowCoordinates: Boolean = true): BrowserTarget {
        val ref = args.optString("ref").trim().takeIf(String::isNotBlank)
        val snapshotId = args.optString("snapshot_id").trim().takeIf(String::isNotBlank)
        val selector = validatedSelector(args, required = false)
        val hasX = args.has("coordinate_x") && !args.isNull("coordinate_x")
        val hasY = args.has("coordinate_y") && !args.isNull("coordinate_y")
        if (hasX != hasY) {
            throw BrowserFailure("INVALID_ARGUMENT", "coordinate_x 与 coordinate_y 必须同时提供")
        }
        if (ref == null && selector == null && (!allowCoordinates || !hasX)) {
            throw BrowserFailure(
                "INVALID_ARGUMENT",
                if (allowCoordinates) "需要 ref、selector 或 coordinate_x/coordinate_y" else "需要 ref 或 selector",
            )
        }
        val x = if (hasX && handle == null) coordinateFrom(args, "coordinate_x") else null
        val y = if (hasY && handle == null) coordinateFrom(args, "coordinate_y") else null
        return BrowserTarget(
            ref = ref,
            snapshotId = snapshotId,
            selector = selector,
            x = x,
            y = y,
            expect = handle?.expect(),
            ref = handle?.id,
        )
    }

    /** 读类动作的选择器入口：给了 ref 就用发句柄时那条选择器，模型不必再自己拼。 */
    private fun selectorFrom(args: JSONObject, required: Boolean): String? =
        refHandleFrom(args)?.selector ?: validatedSelector(args, required)

    /**
     * 解析模型交回来的元素句柄。
     *
     * 页号一变就作废：跨导航沿用旧句柄，等于照着模型没见过的页面落点，这正是它最容易反复重放的地方。
     */
    private fun refHandleFrom(args: JSONObject): BrowserElementRef? {
        val ref = args.optString("ref").trim()
        if (ref.isEmpty()) return null
        val handle = synchronized(refHandles) { refHandles[ref] } ?: throw BrowserFailure(
            code = "UNKNOWN_REF",
            message = "没有「$ref」这个元素句柄：它没被 find_elements 返回过，或已随页面清掉。",
            hint = "先 find_elements，再用它返回的 ref。",
        )
        if (handle.generation != navigationGeneration.get()) {
            throw BrowserFailure(
                code = "REF_EXPIRED_AFTER_NAVIGATION",
                message = "元素句柄「${ref}」是在上一个页面上拿的，中间已经走过一次导航，它不再指向任何东西。",
                hint = "在当前页面重新 find_elements 取新句柄；不要照旧页面的状态重放这一步。",
            )
        }
        return handle
    }

    /**
     * 给这一批元素发短句柄，并把网页算好的坐标指纹从给模型的正文里摘掉。
     *
     * 同一条选择器再次被找到时沿用原来的句柄：模型连着读两次页面不必换编号。
     */
    private fun mintElementRefs(value: JSONObject): Int {
        val elements = value.optJSONArray("elements") ?: return 0
        val generation = navigationGeneration.get()
        var minted = 0
        synchronized(refHandles) {
            val previous = refHandles.values.firstOrNull()?.generation
            if (previous != null && previous != generation) refHandles.clear()
            for (index in 0 until elements.length()) {
                val element = elements.optJSONObject(index) ?: continue
                val mark = element.optJSONArray("match_at")
                element.remove("match_at")
                val selector = element.optString("selector").trim()
                val bounds = mark?.let { array ->
                    if (array.length() != 4) null else (0 until array.length()).map(array::optInt)
                } ?: continue
                if (selector.isBlank()) continue
                val existing = refHandles.entries.firstOrNull { it.value.selector == selector }?.key
                val id = existing ?: run {
                    if (refHandles.size >= MAX_REF_HANDLES) {
                        refHandles.keys.take(refHandles.size / 2).toList().forEach(refHandles::remove)
                    }
                    "e${++refSequence}"
                }
                refHandles[id] = BrowserElementRef(
                    id = id,
                    selector = selector,
                    tag = element.optString("tag").trim().lowercase(Locale.ROOT),
                    bounds = bounds,
                    generation = generation,
                )
                element.put("ref", id)
                minted++
            }
        }
        return minted
    }

    /** 网页把指纹夹在读类结果里带回来；收下它，但别让它占模型的字数。 */
    private fun rememberPageStamp(value: JSONObject): JSONObject? {
        val stamp = value.optJSONObject("stamp")
        value.remove("stamp")
        if (stamp != null) lastPageStamp = PageStamp(navigationGeneration.get(), stamp)
        return stamp
    }

    private fun stampBaseline(): JSONObject? =
        lastPageStamp?.takeIf { it.generation == navigationGeneration.get() }?.value

    /** 动作已经落地了，指纹只是回声：读不到就少一句回声，不许把成功的一步报成失败。 */
    private fun readStampAfterAction(view: WebView): JSONObject? =
        runCatching {
            val stamp = evaluateObject(view, BrowserDomScripts.pageStamp())
            // 这一条脚本把指纹本身当成 value 交回来，和读类结果里嵌套的 stamp 不是同一个形状。
            if (stamp.opt("node_count") is Int) {
                lastPageStamp = PageStamp(navigationGeneration.get(), stamp)
                stamp
            } else {
                null
            }
        }.getOrNull()

    private fun JSONObject.withPageChange(baseline: JSONObject?, after: JSONObject?): JSONObject =
        apply {
            val change = pageChange(baseline, after) ?: return@apply
            put("page_change", change)
        }

    private fun pageChange(before: JSONObject?, after: JSONObject?): JSONObject? {
        if (after == null) return null
        val change = JSONObject()
            .put("page_url", after.optString("url"))
            .put("page_title", after.optString("title"))
            .put("ready_state", after.optString("ready_state"))
            .put("node_count", after.optInt("node_count"))
        if (before == null) {
            return change.put("baseline_missing", true)
        }
        val urlChanged = before.optString("url") != after.optString("url")
        val titleChanged = before.optString("title") != after.optString("title")
        val delta = after.optInt("node_count") - before.optInt("node_count")
        change.put("navigated", urlChanged)
            .put("title_changed", titleChanged)
            .put("dom_changed", delta != 0)
            .put("node_count_delta", delta)
        if (urlChanged) change.put("url_before", before.optString("url"))
        return change
    }

    private fun coordinateFrom(args: JSONObject, name: String): Int {
        val value = (args.opt(name) as? Number)?.toDouble()
        if (value == null || value != value.toInt().toDouble()) {
            throw JSONException("$name 必须是整数坐标")
        }
        return value.toInt()
    }

    private fun validatedSelector(args: JSONObject, required: Boolean): String? {
        val selector = args.optString("selector").trim()
        if (selector.isBlank()) {
            if (required) throw BrowserFailure("INVALID_ARGUMENT", "缺少 CSS selector")
            return null
        }
        return selector
    }

    private fun parseSubFrameRef(ref: String?): Pair<String, String>? {
        if (ref == null || ':' !in ref) return null
        val frameId = ref.substringBefore(':').trim()
        val localRef = ref.substringAfter(':').trim()
        return if (frameId.isNotBlank() && localRef.isNotBlank()) frameId to localRef else null
    }

    private fun requirePage(): WebView {
        val view = ensureWebView()
        if (!snapshots.value.available || currentUrl.isBlank()) {
            throw BrowserFailure("NO_PAGE", "当前没有网页，请先调用 navigate")
        }
        throwIfInterrupted()
        return view
    }

    private fun waitForPostAction(
        beforeUrl: String = currentUrl,
        actionStartMs: Long = SystemClock.uptimeMillis(),
        expectNavigation: Boolean = false,
    ) {
        Thread.sleep(240L)
        // 点击链接或提交表单触发外站跳转时，WebView 的 onPageStarted 需等 DNS/TLS/响应头返回后才到达；
        // 在检测到预期导航或 shouldOverrideUrlLoading 已触发主帧跳转时，短暂等待跳转启动后再等加载收尾。
        if (expectNavigation &&
            !snapshots.value.isLoading &&
            pendingMainNavigationAtMs < actionStartMs &&
            currentUrl == beforeUrl &&
            pendingDialogHandle == null
        ) {
            val navStartDeadline = System.currentTimeMillis() + 700L
            while (System.currentTimeMillis() < navStartDeadline) {
                throwIfInterrupted()
                if (snapshots.value.isLoading ||
                    pendingMainNavigationAtMs >= actionStartMs ||
                    currentUrl != beforeUrl ||
                    pendingDialogHandle != null
                ) {
                    break
                }
                Thread.sleep(50L)
            }
        }
        if (pendingMainNavigationAtMs >= actionStartMs &&
            !snapshots.value.isLoading &&
            pendingDialogHandle == null
        ) {
            val commitDeadline = System.currentTimeMillis() + 2_000L
            while (pendingMainNavigationAtMs >= actionStartMs &&
                !snapshots.value.isLoading &&
                System.currentTimeMillis() < commitDeadline
            ) {
                throwIfInterrupted()
                if (pendingDialogHandle != null || currentUrl != beforeUrl) break
                Thread.sleep(50L)
            }
        }
        val deadline = System.currentTimeMillis() + POST_ACTION_TIMEOUT_MS
        while (snapshots.value.isLoading && System.currentTimeMillis() < deadline) {
            throwIfInterrupted()
            if (pendingDialogHandle != null) return
            Thread.sleep(80L)
        }
        if (snapshots.value.isLoading) {
            navigationGeneration.incrementAndGet()
            pendingMainNavigationAtMs = 0L
            mainHandler.post { runCatching { webView?.stopLoading() } }
            throw BrowserFailure("ACTION_TIMEOUT", "网页操作后的页面加载超时", "timeout")
        }
        if (currentUrl != beforeUrl && currentTitle.isBlank() && pendingDialogHandle == null) {
            Thread.sleep(80L)
        }
    }

    private fun appendPostActionDelta(
        view: WebView,
        envelope: JSONObject,
        beforeUrl: String,
        beforeTitle: String,
    ) {
        if (pendingDialogHandle != null) {
            envelope.put("page_changed", true)
            return
        }
        val delta = runCatching {
            evaluateRawObject(view, BrowserSnapshotScript.observePostActionDelta())
        }.getOrNull()
        val liveUrl = delta?.optString("url").orEmpty().takeIf(String::isNotBlank)
        val liveTitle = delta?.optString("title").orEmpty().takeIf(String::isNotBlank)
        val afterUrl = liveUrl ?: currentUrl
        val afterTitle = liveTitle ?: currentTitle
        if (liveUrl != null && liveUrl != currentUrl) {
            envelope.put("url", liveUrl)
            envelope.put("display_url", liveUrl)
            envelope.put("host", hostOf(liveUrl))
        }
        if (liveTitle != null && liveTitle != currentTitle) {
            envelope.put("title", safeTitle(liveTitle))
        }
        envelope.put("page_changed", afterUrl != beforeUrl || afterTitle != beforeTitle)
        if (delta != null) {
            delta.optJSONArray("notices")?.takeIf { it.length() > 0 }?.let { notices ->
                envelope.put("page_notices", notices)
            }
            delta.optString("active_tag").takeIf(String::isNotBlank)?.let { tag ->
                envelope.put("active_element", tag)
            }
        }
    }

    private fun appendPendingNotices(envelope: JSONObject) {
        pendingDialogHandle?.state?.let { dialog ->
            envelope.put(
                "pending_dialog",
                JSONObject()
                    .put("id", dialog.id)
                    .put("kind", dialog.kind)
                    .put("message", dialog.message)
                    .apply { dialog.defaultValue?.let { put("default_value", it) } },
            )
        }
        blockedExternalSchemeNotice?.let { notice ->
            envelope.put("blocked_external_scheme", notice)
            blockedExternalSchemeNotice = null
        }
    }

    private fun emitVisualEffect(effect: BrowserLiveVisualEffect) {
        lastVisualEffect = effect
        runOnMain { publishSnapshotOnMain() }
    }

    private fun updateActiveLabel(label: String) {
        activeActionLabel = label
        runOnMain { publishSnapshotOnMain() }
    }

    private fun recordReceipt(
        action: String,
        label: String,
        point: BrowserNormalizedPoint?,
        rect: BrowserNormalizedRect?,
        sensitive: Boolean,
    ) {
        val view = webView ?: return
        val thumb = if (sensitive) {
            null
        } else {
            runCatching {
                val bmp = captureViewportBitmap(view, preview = true)
                try {
                    BrowserScreenshotRenderer.buildReceiptThumbnail(bmp, point)
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }
        val item = BrowserActionReceipt(
            id = "rcpt-${receiptSequence.incrementAndGet()}",
            action = action,
            label = label.take(48),
            host = currentHost,
            timestampMs = System.currentTimeMillis(),
            thumbnail = thumb,
            focusPoint = point,
            focusRect = rect,
            sensitiveSkipped = sensitive,
        )
        val current = mutableReceipts.value
        mutableReceipts.value = (current + item).takeLast(MAX_RECEIPTS)
    }

    private fun parseNormalizedRect(rect: JSONObject?, vw: Float, vh: Float): BrowserNormalizedRect? {
        if (rect == null) return null
        val w = rect.optDouble("width", 0.0).toFloat()
        val h = rect.optDouble("height", 0.0).toFloat()
        if (w <= 0f || h <= 0f) return null
        return BrowserNormalizedRect(
            x = (rect.optDouble("x", 0.0).toFloat() / vw).coerceIn(0f, 1f),
            y = (rect.optDouble("y", 0.0).toFloat() / vh).coerceIn(0f, 1f),
            width = (w / vw).coerceIn(0f, 1f),
            height = (h / vh).coerceIn(0f, 1f),
        )
    }

    private fun defaultActionLabel(action: String, args: JSONObject): String = when (action) {
        "navigate" -> {
            val host = hostOf(args.optString("url"))
            if (host.isNotBlank()) "打开 $host" else "打开网页"
        }
        "snapshot" -> "扫描页面元素"
        "get_readable" -> "提取正文"
        "get_text" -> "读取文本"
        "find_elements" -> "查找元素"
        "click" -> "点击网页"
        "fill", "type" -> "输入内容"
        "select_option" -> "选择下拉项"
        "set_checked" -> "切换勾选项"
        "press_key" -> "按键 ${args.optString("key")}".trim()
        "scroll" -> if (args.optString("direction", "down") == "up") "向上滚动" else "向下滚动"
        "swipe" -> "滑动页面"
        "screenshot" -> if (args.optBoolean("annotate", false)) "标注截图" else "截取画面"
        "wait_for", "wait_for_selector" -> "等待页面就绪"
        "handle_dialog" -> "处理网页弹窗"
        "set_viewport_mode" -> if (args.optString("mode") == "desktop") "切换桌面视图" else "切换移动视图"
        "go_back" -> "后退"
        "go_forward" -> "前进"
        "reload" -> "刷新页面"
        else -> "浏览网页"
    }

    private fun throwIfInterrupted() {
        if (isDataClearing() || interrupted.get() || activeOperationEpoch == 0L) {
            throw BrowserFailure("CANCELLED", "操作已取消", "cancelled")
        }
    }

    private fun requireActiveOperation(epoch: Long) {
        if (isDataClearing() || epoch == 0L || activeOperationEpoch != epoch || interrupted.get()) {
            throw BrowserFailure("CANCELLED", "操作已取消", "cancelled")
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        return callOnMain {
            webView ?: run {
                val base = appContext ?: error("browser context unavailable")
                val wrapper = MutableContextWrapper(attachedContainer?.context ?: base)
                val view = WebView(wrapper).apply {
                    BrowserWebViewController.configureBaseSettings(
                        view = this,
                        viewportMode = viewportMode,
                        audioMuted = audioMuted,
                        isolatedProfileName = isolatedProfileName,
                    )
                    webViewClient = BrowserClient()
                    webChromeClient = BrowserChrome()
                    val bridge = BrowserBlobBridge(base, blobBridgeToken)
                    blobBridge = bridge
                    addJavascriptInterface(bridge, BrowserBlobBridge.JS_NAME)
                    installDocumentStartHook(this)
                    // 链接指向文件时 WebView 会把它交给下载回调；没有这一步就是"点了没反应"。
                    setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                        startDownload(url, userAgent, contentDisposition, mimeType)
                    }
                }
                frameBridge.attachOnMain(view)
                contextWrapper = wrapper
                webView = view
                layoutOffscreenOnMain(view)
                attachedContainer?.let { attachWebViewOnMain(view, it) }
                publishSnapshotOnMain()
                view
            }
        }
    }

    private fun attachWebViewOnMain(view: WebView, container: ViewGroup) {
        // 前台跟随窗口的硬件加速，不能继承离屏绘制遗留的软件图层。
        view.setLayerType(View.LAYER_TYPE_NONE, null)
        (view.parent as? ViewGroup)?.takeIf { it !== container }?.removeView(view)
        if (view.parent == null) {
            container.removeAllViews()
            container.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
        }
    }

    private fun layoutOffscreenOnMain(view: WebView) {
        if (view.width > 0 && view.height > 0) return
        val metrics = (appContext ?: return).resources.displayMetrics
        val (width, height) = BrowserWebViewController.logicalViewportPx(viewportMode, metrics)
        forceLayoutOffscreenOnMain(view, width, height)
    }

    private fun forceLayoutOffscreenOnMain(view: WebView, width: Int, height: Int) {
        logicalViewportWidth = width
        logicalViewportHeight = height
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun dismissPendingDialogOnMain() {
        val handle = pendingDialogHandle ?: return
        pendingDialogHandle = null
        handle.settle(accept = false, promptText = null)
    }

    private fun destroyWebViewOnMain() {
        dismissPendingDialogOnMain()
        val view = webView ?: return
        liveSurfaceHost.detachOnMain(view)
        frameBridge.detach()
        (view.parent as? ViewGroup)?.removeView(view)
        runCatching { view.stopLoading() }
        runCatching { view.clearHistory() }
        runCatching { view.clearFormData() }
        runCatching { view.destroy() }
        webView = null
        contextWrapper = null
    }

    private fun clearSessionStateOnMain() {
        clearPagePromptsOnMain()
        currentUrl = ""
        currentHost = ""
        currentTitle = ""
        currentError = null
        currentHttpStatus = null
        currentProgress = 0
        currentLoading = false
        currentPageVisible = false
        committedMainFrameUrl = ""
        lastAgentRunId = null
        lastAgentToolCallId = null
        activeActionName = null
        activeActionLabel = null
        lastSnapshotId = null
        lastSnapshotElements = emptyList()
        lastVisualEffect = null
        blockedExternalSchemeNotice = null
        pendingMainNavigationAtMs = 0L
        idlePaused = false
        mutableLiveFrames.value = null
        mutableReceipts.value = emptyList()
        navigationGeneration.incrementAndGet()
        synchronized(refHandles) { refHandles.clear() }
        refSequence = 0L
        lastPageStamp = null
        // 页面已清空：调试面板不应继续展示上一个站点的日志。
        consoleLog.clear()
        mutableConsoleEntries.value = emptyList()
        mutableNetworkFailures.value = emptyList()
        publishSnapshotOnMain()
    }

    private fun evaluateObject(view: WebView, body: String): JSONObject =
        evaluateRawObject(view, BrowserDomScripts.wrap(body))

    private fun evaluateRawObject(view: WebView, fullScript: String): JSONObject {
        throwIfInterrupted()
        val epoch = activeOperationEpoch
        val future = CompletableFuture<String>()
        mainHandler.post {
            if (isDataClearing() || webView !== view || interrupted.get() || activeOperationEpoch != epoch || epoch == 0L) {
                future.completeExceptionally(BrowserFailure("CANCELLED", "操作已取消", "cancelled"))
            } else {
                runCatching {
                    view.evaluateJavascript(fullScript) { raw ->
                        if (!isDataClearing() && !interrupted.get() && activeOperationEpoch == epoch) {
                            future.complete(raw ?: "null")
                        } else {
                            future.completeExceptionally(BrowserFailure("CANCELLED", "操作已取消", "cancelled"))
                        }
                    }
                }.onFailure(future::completeExceptionally)
            }
        }
        val raw = try {
            future.get(JAVASCRIPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            if (activeOperationEpoch == epoch) {
                interrupted.set(true)
                operationEpoch.incrementAndGet()
                activeOperationEpoch = 0L
            }
            mainHandler.post { runCatching { view.stopLoading() } }
            throw BrowserFailure("SCRIPT_TIMEOUT", "网页响应超时", "timeout")
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
        throwIfInterrupted()
        return decodeEvaluation(raw)
    }

    /**
     * 不占操作锁的页面求值：页面自己触发的 Blob 导出要在后台轮询结果。
     *
     * 与 [evaluateObject] 的唯一区别是取消来源：这里没有操作 epoch，只认页面还是当初那一个、
     * 会话有没有关闭；超时也不顺手停页面，免得把用户正在看的东西打断。
     */
    private fun evaluatePageScript(
        view: WebView,
        body: String,
        timeoutMs: Long = JAVASCRIPT_TIMEOUT_MS,
    ): JSONObject {
        val future = CompletableFuture<String>()
        mainHandler.post {
            if (closed || isDataClearing() || webView !== view) {
                future.completeExceptionally(BrowserFailure("CANCELLED", "页面已关闭", "cancelled"))
            } else {
                runCatching {
                    view.evaluateJavascript(BrowserDomScripts.wrap(body)) { raw ->
                        future.complete(raw ?: "null")
                    }
                }.onFailure(future::completeExceptionally)
            }
        }
        val raw = try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            throw BrowserFailure("SCRIPT_TIMEOUT", "网页响应超时", "timeout")
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
        return decodeEvaluation(raw)
    }

    private fun decodeEvaluation(raw: String): JSONObject {
        val outer = runCatching { JSONTokener(raw).nextValue() }.getOrNull()
        val decoded = when (outer) {
            is String -> outer
            null, JSONObject.NULL -> throw BrowserFailure("SCRIPT_FAILED", "网页没有返回可读结果")
            else -> outer.toString()
        }
        val envelope = runCatching { JSONObject(decoded) }
            .getOrElse { throw BrowserFailure("SCRIPT_FAILED", "网页结果格式无效") }
        if (!envelope.optBoolean("ok", false)) {
            val code = envelope.optString("code").ifBlank { envelope.optString("error") }
            val explicitMessage = envelope.optString("message").takeIf(String::isNotBlank)
            val message = explicitMessage ?: when {
                code.contains("TARGET_NOT_FOUND") ||
                    code.contains("TARGET_NOT_VISIBLE") ||
                    code.contains("TARGET_OCCLUDED") -> "目标网页元素不可见或被其他内容遮挡"
                code.contains("TARGET_DISABLED") -> "目标网页元素当前不可操作"
                code.contains("TARGET_NOT_EDITABLE") -> "目标网页元素不可输入"
                code.contains("STALE_SNAPSHOT") || code.contains("STALE_ELEMENT") -> "网页元素快照已过期，请先重新 snapshot"
                code.contains("not a valid selector", ignoreCase = true) -> "CSS selector 无效"
                else -> "网页元素操作失败"
            }
            val failureCode = when {
                code in setOf(
                    "STALE_SNAPSHOT", "STALE_ELEMENT", "TARGET_OCCLUDED",
                    "TARGET_NOT_FOUND", "TARGET_DISABLED", "TARGET_NOT_EDITABLE",
                    "UNSUPPORTED_ELEMENT", "SELECTION_REVERTED", "STATE_UNCHANGED",
                ) -> code
                else -> "SCRIPT_FAILED"
            }
            throw BrowserFailure(failureCode, message)
        }
        val value = envelope.opt("value")
        if (value == null || value === JSONObject.NULL) return JSONObject()
        if (value is JSONObject) return value
        if (value is JSONArray) return JSONObject().put("items", value)
        return JSONObject().put("value", value)
    }

    /**
     * 网页脚本按 `CODE: 细节` 报错，这里把 CODE 原样交出去。
     *
     * 以前什么都压成一句 SCRIPT_FAILED：模型分不清"元素被盖住"和"选择器写错了"，
     * 就只能照旧状态反复重放同一步——归因错位跟吞掉真因一样贵。
     */
    private fun scriptFailure(raw: String): BrowserFailure {
        val code = raw.takeWhile { it.isLetterOrDigit() || it == '_' }.uppercase(Locale.ROOT)
        val detail = raw.drop(code.length).removePrefix(":").trim().take(160)
        return when (code) {
            "STALE_REF" -> BrowserFailure(
                code = code,
                message = "这个元素句柄指向的内容已经变了：节点被换掉、页面重排，或那条选择器现在不止匹配一个。",
                hint = "重新 find_elements 取新句柄再落点；不要照旧页面重放这一步。",
            )
            "TARGET_DETACHED" -> BrowserFailure(
                code = code,
                message = "目标网页元素已经从页面上移除了。",
                hint = "先 find_elements 看清页面现在有什么。",
            )
            "TARGET_NOT_VISIBLE" -> BrowserFailure(
                code = code,
                message = "目标网页元素当前不可见（隐藏、尺寸为 0 或在折叠区外），这一步没有执行。",
                hint = "这是 strict=true 的强判结果：先展开或滚动到它所在区域再点；确认要点隐藏元素就去掉 strict。",
            )
            "TARGET_DISABLED" -> BrowserFailure(
                code = code,
                message = "目标网页元素当前被禁用（disabled 或落在 inert 区里），这一步没有执行。",
                hint = "这是 strict=true 的强判结果：看页面要求先填完什么；去掉 strict 会照旧派发，但禁用的控件通常不响应。",
            )
            "TARGET_POINTER_DISABLED" -> BrowserFailure(
                code = code,
                message = "目标网页元素不收指针事件（pointer-events: none），这一步没有执行。",
                hint = "这是 strict=true 的强判结果：点它真正对应的可见元素；去掉 strict 仍会把事件直接派给它。",
            )
            "TARGET_OUTSIDE_VIEWPORT" -> BrowserFailure(
                code = code,
                message = "目标网页元素落在视口外，落点算不出来，这一步没有执行。",
                hint = "这是 strict=true 的强判结果：先 scroll 把它带进视口再点。",
            )
            "TARGET_OCCLUDED" -> BrowserFailure(
                code = code,
                message = "目标网页元素被别的内容盖住了" +
                    if (detail.isEmpty()) "，这一步没有执行。" else "，盖在上面的是「$detail」，这一步没有执行。",
                hint = "这是 strict=true 的强判结果：先处理盖在上面那层（关掉提示、等它消失或滚开）；" +
                    "去掉 strict 会照旧把事件派发给目标元素。",
            )
            "OPTION_NOT_FOUND" -> BrowserFailure(
                code = code,
                message = "下拉框里没有这个选项。" +
                    if (detail.isEmpty()) "" else "可选项：$detail",
                hint = "照 options 里的 text 或 value 原样再选一次；别自己造一个没见过的标签。",
            )
            "FORBIDDEN" -> BrowserFailure(
                code = code,
                message = detail.ifBlank { "这一步触碰了浏览器凭据隔离，未执行。" },
                hint = "密码、验证码、Cookie、本地存储与访问令牌既不能读也不能写；登录与账号安全交给用户本人操作，用户授权也不解除这条限制。",
            )
            "TARGET_NOT_EDITABLE" -> BrowserFailure(
                code = code,
                message = "目标网页元素不能输入文字。",
                hint = "找真正的输入框（input/textarea/contenteditable）再 type。",
            )
            "TARGET_NOT_FOUND" -> BrowserFailure(
                code = code,
                message = "找不到目标网页元素。",
                hint = "重新 find_elements，或检查 selector 是否还成立。",
            )
            else -> BrowserFailure(
                code = "SCRIPT_FAILED",
                message = when {
                    raw.contains("not a valid selector", ignoreCase = true) -> "CSS selector 无效"
                    else -> "网页元素操作失败"
                },
            )
        }
    }

    // callOnMain 将 WebView 绘制切到主线程，随后的位图编码留在浏览器执行线程；Lint ThreadConstraint 无法识别跨线程同步桥接。
    @SuppressLint("ThreadConstraint")
    private fun captureViewport(view: WebView, preview: Boolean = false): BrowserImage {
        val bitmap = captureViewportBitmap(view, preview)
        return encodeViewportBitmap(bitmap, preview)
    }

    private fun captureViewportBitmap(view: WebView, preview: Boolean): Bitmap = callOnMain {
        layoutOffscreenOnMain(view)
        val sourceWidth = view.width.coerceAtLeast(1)
        val sourceHeight = view.height.coerceAtLeast(1)
        val scale = if (preview) minOf(
            1f,
            PREVIEW_MAX_WIDTH.toFloat() / sourceWidth,
            PREVIEW_MAX_HEIGHT.toFloat() / sourceHeight,
        ) else 1f
        val width = (sourceWidth * scale).roundToInt().coerceAtLeast(1)
        val height = (sourceHeight * scale).roundToInt().coerceAtLeast(1)
        // Bitmap Canvas 已决定截图采用软件绘制，不能修改共享 WebView 的持久图层类型。
        val captured = createBitmap(width, height)
        try {
            Canvas(captured).also { canvas ->
                if (preview) {
                    canvas.drawColor(Color.WHITE)
                    canvas.scale(scale, scale)
                }
                view.draw(canvas)
            }
            captured
        } catch (failure: Throwable) {
            captured.recycle()
            throw failure
        }
    }

    private fun encodeViewportBitmap(bitmap: Bitmap, preview: Boolean): BrowserImage = try {
        if (preview) {
            val bytes = ByteArrayOutputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.JPEG, PREVIEW_QUALITY, stream))
                stream.toByteArray()
            }
            BrowserImage(
                dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP),
                mimeType = "image/jpeg", bytes = bytes.size,
                width = bitmap.width, height = bitmap.height,
            )
        } else {
            val image = AgentImageCodec.fromScreenBitmap(bitmap, source = "agent_browser")
            BrowserImage(
                dataUrl = image.reference, mimeType = image.mimeType, bytes = image.bytes,
                width = bitmap.width, height = bitmap.height,
            )
        }
    } finally { bitmap.recycle() }

    private fun baseEnvelope(action: String, ok: Boolean, status: String): JSONObject {
        val snapshot = snapshots.value
        return JSONObject()
            .put("ok", ok)
            .put("tool", TOOL_NAME)
            .put("action", action)
            .put("status", status)
            .put("url", currentUrl)
            .put("display_url", currentUrl)
            .put("host", snapshot.host)
            .put("title", snapshot.title)
            .put("is_loading", snapshot.isLoading)
            .put("can_go_back", snapshot.canGoBack)
            .put("can_go_forward", snapshot.canGoForward)
            .also { json ->
                currentHttpStatus?.let { json.put("http_status", it) }
            }
    }

    private fun mergeValue(target: JSONObject, value: JSONObject): JSONObject = target.apply {
        value.keys().forEach { key -> put(key, value.opt(key)) }
    }

    private fun toolResult(
        envelope: JSONObject,
        images: List<BrowserImage> = emptyList(),
    ): BrowserToolResult = BrowserToolResult(
        content = BrowserPayloadLimiter.serialize(envelope),
        images = images,
    )

    private fun failureResult(action: String, throwable: Throwable): BrowserToolResult {
        val failure = throwable as? BrowserFailure
        val message = failure?.message ?: if (throwable is JSONException) throwable.message.orEmpty() else "浏览器操作失败"
        if (failure?.code !in setOf("CANCELLED", "USER_CONTROL_ACTIVE")) {
            runCatching {
                callOnMain {
                    currentLoading = false
                    currentPageVisible = committedMainFrameUrl.isNotBlank()
                    currentError = message
                    publishSnapshotOnMain()
                }
            }
        }
        return errorResult(
            action = action,
            code = failure?.code ?: if (throwable is JSONException) "INVALID_ARGUMENT" else "BROWSER_ERROR",
            message = message,
            status = failure?.status ?: "error",
            hint = failure?.hint.orEmpty(),
        )
    }

    private fun errorResult(
        action: String,
        code: String,
        message: String,
        status: String = "error",
        hint: String = "",
    ): BrowserToolResult {
        val envelope = baseEnvelope(action, ok = false, status = status)
            .put("code", code)
            .put("message", message),
    )

    private fun publishSnapshotOnMain() {
        val view = webView
        val pageAvailable = view != null && currentUrl.isNotBlank()
        val dialog = pendingDialogHandle?.state
        val agentRunning = activeAgentRunId != null && !userControlActive
        mutableSnapshots.value = BrowserSessionSnapshot(
            available = pageAvailable,
            url = if (pageAvailable) currentUrl else "",
            displayUrl = if (pageAvailable) currentUrl else "",
            host = if (pageAvailable) currentHost else "",
            title = safeTitle(currentTitle),
            isLoading = currentLoading,
            isPageVisible = currentPageVisible,
            hasCommittedPage = committedMainFrameUrl.isNotBlank(),
            progress = currentProgress.coerceIn(0, 100),
            canGoBack = runCatching { view?.canGoBack() == true }.getOrDefault(false),
            canGoForward = runCatching { view?.canGoForward() == true }.getOrDefault(false),
            error = currentError,
            isUserControlling = userDriving,
            isUserViewing = userViewing,
            isAgentActing = activeOperationEpoch != 0L && !activeActionIsUserInitiated,
            agentActionName = activeActionName,
            lastAgentRunId = lastAgentRunId,
            lastAgentToolCallId = lastAgentToolCallId,
            isAgentActive = agentRunning,
            activeAction = activeActionName,
            activeActionLabel = activeActionLabel,
            viewportMode = viewportMode,
            viewportWidth = logicalViewportWidth,
            viewportHeight = logicalViewportHeight,
            pendingDialog = dialog,
            needsUserAttention = dialog != null,
            attentionMessage = dialog?.message?.take(120),
            audioMuted = audioMuted,
            lastVisualEffect = lastVisualEffect,
            frameSequence = frameSequence.get(),
        )
    }

    private fun safeTitle(value: String): String =
        value.filterNot(Char::isISOControl)
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(160)

    private fun hostOf(url: String): String =
        runCatching { Uri.parse(url).host.orEmpty() }.getOrDefault("")

    /**
     * 能不能在 WebView 里自己走完。其余协议（`weixin:`、`intent:`、`mailto:`…）只能交给系统，
     * 留在 WebView 里唯一的结局是一张错误页。
     */
    private fun staysInView(url: Uri?): Boolean =
        when (url?.scheme?.lowercase(Locale.ROOT)) {
            "http", "https", "about" -> true
            else -> false
        }

    /**
     * 把 WebView 走不通的地址交给系统。调用方保证此刻页面在用户眼前。
     *
     * 没有应用能接住时留下原因，别让用户对着一片安静猜。
     */
    private fun handOffToSystem(uri: Uri?): Boolean {
        val base = appContext ?: return true
        val target = uri ?: return true
        val handled = runCatching {
            base.startActivity(Intent(Intent.ACTION_VIEW, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
        if (!handled) {
            setNavigationErrorOnMain("EXTERNAL_LINK_UNHANDLED", "这台手机没有能打开这个链接的应用")
        }
        return true
    }

    /**
     * 让页面里的"新标签页"在当前页打开。
     *
     * 用户自己的页签由页面池另管；这里管的是**网页自己**要求开的新窗口。SDK 里已经没有公开的
     * `WebChromeClient.ResultMsg`，`onCreateWindow` 拿不到创建窗口的回信，接了就是石沉大海。
     * 改 `target` 和 `window.open` 是唯一能让内容出来的路——用户和代理看到的都是"链接生效了"。
     */
    private fun keepBlankLinksInPlace(view: WebView) {
        runCatching { view.evaluateJavascript(BrowserDomScripts.keepBlankLinksInPlace(), null) }
    }

    private data class DownloadEnqueue(
        val ok: Boolean,
        val code: String = "",
        val message: String = "",
        val name: String = "",
        val relativePath: String = "",
        val id: Long = 0L,
    )

    /**
     * 网页里的文件链接交给系统下载器；`blob:` 交给宿主桥分片落盘。
     *
     * 落点固定是公共下载目录下的 `Eta/`，文件名先洗掉分隔符——页面给的
     * `contentDisposition` 可以写 `../../x`，不洗就等于让它挑我们目录外的位置。
     * 代理离屏下载不再直接拒绝，只把系统通知隐藏：Agent 主动下载本来就不该静默失败。
     */
    private fun startDownload(rawUrl: String, userAgent: String, contentDisposition: String?, mimeType: String?) {
        if (rawUrl.startsWith("blob:", ignoreCase = true)) {
            startPageBlobDownload(rawUrl, contentDisposition, mimeType)
            return
        }
        val outcome = enqueueHttpDownload(
            rawUrl = rawUrl,
            fileName = downloadFileName(rawUrl, contentDisposition, mimeType),
            mimeType = mimeType,
            userAgent = userAgent,
            visibleNotification = pageIsOnScreen(),
        )
        if (!outcome.ok) setNavigationErrorOnMain(outcome.code, outcome.message)
    }

    private fun enqueueHttpDownload(
        rawUrl: String,
        fileName: String?,
        mimeType: String?,
        userAgent: String,
        visibleNotification: Boolean,
    ): DownloadEnqueue {
        val base = appContext ?: return DownloadEnqueue(false, "DOWNLOAD_FAILED", "浏览器尚未初始化")
        val uri = runCatching { Uri.parse(rawUrl) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return DownloadEnqueue(false, "DOWNLOAD_UNSUPPORTED", "这个地址不能下载")
        }
        val requested = fileName?.takeIf { it.isNotBlank() }
            ?: BrowserDownloadNames.fromUrl(rawUrl)
            ?: "download"
        val displayName = BrowserDownloadNames.withExtension(requested, mimeType)
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "Eta",
        )
        if (!directory.exists()) runCatching { directory.mkdirs() }
        val uniqueName = BrowserDownloadNames.unique(directory, displayName)
        val visibility = if (visibleNotification) {
            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
        } else {
            DownloadManager.Request.VISIBILITY_HIDDEN
        }
        val request = DownloadManager.Request(uri)
            .setTitle(uniqueName)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "Eta/$uniqueName")
            .setNotificationVisibility(visibility)
        mimeType?.substringBefore(';')?.trim()?.takeIf { it.isNotBlank() }
            ?.let { runCatching { request.setMimeType(it) } }
        val effectiveUserAgent = userAgent.takeIf { it.isNotBlank() }
            ?: WebSettings.getDefaultUserAgent(base)
        runCatching { request.addRequestHeader("User-Agent", effectiveUserAgent) }
        // 不少媒体源校验收 Referer：下载请求跟着页面走，否则直链会回 403。
        val referer = currentUrl
        if (referer.startsWith("http", ignoreCase = true)) {
            runCatching { request.addRequestHeader("Referer", referer) }
        }
        runCatching { CookieManager.getInstance().getCookie(rawUrl) }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { request.addRequestHeader("Cookie", it) } }
        val manager = base.getSystemService(DownloadManager::class.java)
            ?: return DownloadEnqueue(false, "DOWNLOAD_FAILED", "系统下载器不可用")
        val id = runCatching { manager.enqueue(request) }.getOrNull()
            ?: return DownloadEnqueue(false, "DOWNLOAD_FAILED", "这个文件没能开始下载")
        return DownloadEnqueue(
            ok = true,
            name = uniqueName,
            relativePath = "Download/Eta/$uniqueName",
            id = id,
        )
    }

    /**
     * 页面点下来的 Blob：脚本分片交给 [BrowserBlobBridge]，这里只等结果。
     * 不占操作锁，也不阻塞 WebView 主线程；成功时只在用户正看着页面时弹一个短提示。
     */
    private fun startPageBlobDownload(rawUrl: String, contentDisposition: String?, mimeType: String?) {
        val base = appContext ?: return
        val view = webView ?: return
        val name = BrowserDownloadNames.withExtension(
            downloadFileName(rawUrl, contentDisposition, mimeType),
            mimeType,
        )
        ensureDevtools(view)
        Thread {
            val exportToken = UUID.randomUUID().toString()
            try {
                val started = evaluatePageScript(
                    view,
                    BrowserDevtoolsScripts.blobExportStart(
                        exportToken = exportToken,
                        bridgeToken = blobBridgeToken,
                        target = rawUrl,
                        fileName = name,
                        mimeType = mimeType.orEmpty(),
                        chunkBytes = BrowserBlobBridge.DEFAULT_CHUNK_BYTES,
                    ),
                    BLOB_START_TIMEOUT_MS,
                )
                if (!started.optBoolean("started", false)) {
                    throw BrowserFailure(
                        "DOWNLOAD_FAILED",
                        started.optString("error").ifBlank { "Blob 下载没有开始" },
                    )
                }
                val box = pollBlobExport(exportToken, BLOB_WAIT_MS) { body ->
                    evaluatePageScript(view, body)
                }
                if (!box.optBoolean("ok", false)) {
                    throw BrowserFailure(
                        "DOWNLOAD_FAILED",
                        box.optString("error").ifBlank { "Blob 没有保存成功" },
                    )
                }
                val value = box.optJSONObject("value") ?: JSONObject()
                val savedName = value.optString("name").ifBlank { name }
                mainHandler.post {
                    if (pageIsOnScreen() && !closed) {
                        Toast.makeText(base, "已下载：$savedName", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (failure: Throwable) {
                val message = (failure as? BrowserFailure)?.message ?: "Blob 下载失败"
                mainHandler.post {
                    if (!closed) setNavigationErrorOnMain("DOWNLOAD_FAILED", message)
                }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun downloadFileName(url: String, contentDisposition: String?, mimeType: String?): String {
        // URLUtil 在没有可用路径时会造一个 `downloadfile.bin`：blob: 地址必然走到这一步，
        // 而扩展名一旦被它写死，后面按 MIME 补扩展名的逻辑就失效了。这里退回中性名。
        val guessed = runCatching { URLUtil.guessFileName(url, contentDisposition, mimeType) }.getOrNull()
            ?.takeUnless { it.startsWith("downloadfile") }
        return BrowserDownloadNames.withExtension(guessed, mimeType)
    }

    private fun setNavigationErrorOnMain(code: String, message: String) {
        navigationGeneration.incrementAndGet()
        pendingMainNavigationAtMs = 0L
        currentLoading = false
        currentPageVisible = committedMainFrameUrl.isNotBlank()
        currentError = message
        currentLoadWaiter?.complete(LoadOutcome(false, code, message))
        publishSnapshotOnMain()
    }

    private fun <T> callOnMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val future = CompletableFuture<T>()
        mainHandler.post {
            runCatching(block)
                .onSuccess { value ->
                    // 等待方到点就把这个 future 取消了，而主线程这时才腾开身、把值做完：
                    // complete 对着已作废的 future 返回 false，这份值再没人接手。位图靠 finalizer 收，
                    // 超时那一张整屏 ARGB_8888 必须由这里当场回收。
                    if (future.complete(value)) return@onSuccess
                    (value as? Bitmap)?.takeIf { !it.isRecycled }?.let { runCatching { it.recycle() } }
                }
                .onFailure(future::completeExceptionally)
        }
        return try {
            future.get(JAVASCRIPT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            future.cancel(true)
            throw BrowserFailure("MAIN_THREAD_TIMEOUT", "浏览器主线程响应超时", "timeout")
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private inner class BrowserClient : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (webView !== view) return false
            val targetUrl = request.url?.toString().orEmpty()
            if (BrowserWebViewController.isExternalAppScheme(targetUrl)) {
                val scheme = BrowserWebViewController.externalSchemeLabel(targetUrl)
                blockedExternalSchemeNotice = "已阻止网页自动跳转到外部应用（$scheme://）"
                return true
            }
            if (request.isForMainFrame && targetUrl.isNotBlank()) {
                pendingMainNavigationAtMs = SystemClock.uptimeMillis()
            }
            return false
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (webView !== view) return
            frameBridge.onMainNavigationStarted()
            lastSnapshotId = null
            lastSnapshotElements = emptyList()
            currentUrl = url.orEmpty()
            currentHost = hostOf(currentUrl)
            currentTitle = view.title.orEmpty()
            currentError = null
            currentHttpStatus = null
            currentLoading = true
            currentPageVisible = false
            currentProgress = 0
            pageDiagnostics.clear()
            // 调试面板保留跨页记录：跳转前的日志常常正是要看的东西，用一条分隔标出新页面开始。
            appendConsole("navigation", currentUrl.ifBlank { "about:blank" })
            mutableNetworkFailures.value = emptyList()
            runCatching { view.evaluateJavascript(devtoolsHookScript(), null) }
            publishSnapshotOnMain()
        }

        override fun onPageFinished(view: WebView, url: String?) {
            if (webView !== view) return
            pendingMainNavigationAtMs = 0L
            if (viewportMode == BrowserViewportMode.DESKTOP) {
                runCatching { view.evaluateJavascript(BrowserWebViewController.DESKTOP_VIEWPORT_META_SCRIPT, null) }.getOrNull()
            }
            currentUrl = url.orEmpty()
            currentHost = hostOf(currentUrl)
            committedMainFrameUrl = currentUrl
            currentPageVisible = true
            currentTitle = view.title.orEmpty()
            currentLoading = false
            currentProgress = 100
            publishSnapshotOnMain()
            keepBlankLinksInPlace(view)
            runCatching { view.evaluateJavascript(devtoolsHookScript(), null) }
            currentLoadWaiter?.complete(LoadOutcome(true, "OK", ""))
        }

        override fun onPageCommitVisible(view: WebView, url: String?) {
            if (webView !== view) return
            if (viewportMode == BrowserViewportMode.DESKTOP) {
                runCatching { view.evaluateJavascript(BrowserWebViewController.DESKTOP_VIEWPORT_META_SCRIPT, null) }.getOrNull()
            }
            committedMainFrameUrl = url.orEmpty()
            currentPageVisible = true
            publishSnapshotOnMain()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            if (webView !== view) return
            currentUrl = url.orEmpty()
            currentHost = hostOf(currentUrl)
            currentTitle = view.title.orEmpty()
            publishSnapshotOnMain()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (webView !== view) return
            if (!request.isForMainFrame) {
                pageDiagnostics.recordNetworkFailure(request.url?.toString().orEmpty(), error.errorCode)
                mutableNetworkFailures.value = pageDiagnostics.snapshot().failedResources
                return
            }
            setNavigationErrorOnMain("NETWORK_ERROR", "页面加载失败，请检查网络连接")
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse,
        ) {
            if (webView !== view) return
            if (!request.isForMainFrame) {
                pageDiagnostics.recordHttpFailure(request.url?.toString().orEmpty(), errorResponse.statusCode)
                mutableNetworkFailures.value = pageDiagnostics.snapshot().failedResources
                return
            }
            currentHttpStatus = errorResponse.statusCode
            if (errorResponse.statusCode >= 400) {
                currentError = "网页返回 HTTP ${errorResponse.statusCode}"
            }
            publishSnapshotOnMain()
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (webView !== view) return true
            mainHandler.post {
                if (webView === view) {
                    destroyWebViewOnMain()
                    currentError = "网页渲染进程已退出，请重新打开页面"
                    currentLoading = false
                    currentPageVisible = false
                    committedMainFrameUrl = ""
                    publishSnapshotOnMain()
                }
            }
            currentLoadWaiter?.complete(LoadOutcome(false, "RENDERER_GONE", "网页渲染进程已退出"))
            return true
        }
    }

    private inner class BrowserChrome : WebChromeClient() {
        override fun onReceivedTitle(view: WebView, title: String?) {
            if (webView !== view) return
            currentTitle = title.orEmpty()
            publishSnapshotOnMain()
        }

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (webView !== view) return
            currentProgress = newProgress.coerceIn(0, 100)
            // 进度回调可能在主页面结束后继续到达，不能反复切换导航的加载状态。
            publishSnapshotOnMain()
        }

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            if (webView !== view) {
                result.cancel()
                return true
            }
            enqueuePendingDialog("alert", url, message, null, result, null)
            return true
        }

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
            if (webView !== view) {
                result.cancel()
                return true
            }
            enqueuePendingDialog("confirm", url, message, null, result, null)
            return true
        }

        override fun onJsPrompt(
            view: WebView,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean {
            if (webView !== view) {
                result.cancel()
                return true
            }
            enqueuePendingDialog("prompt", url, message, defaultValue, null, result)
            return true
        }

        /**
         * 承接网页 target="_blank" 或 window.open() 弹窗链接，避免点击新开页链接后毫无反应。
         */
        override fun onCreateWindow(
            view: WebView,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?,
        ): Boolean {
            if (webView !== view || resultMsg == null) return false
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            val relay = WebView(view.context)
            relay.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(popup: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url?.toString().orEmpty()
                    if (url.isNotBlank() && !BrowserWebViewController.isExternalAppScheme(url)) {
                        view.loadUrl(url)
                    }
                    popup.destroy()
                    return true
                }
            }
            transport.webView = relay
            resultMsg.sendToTarget()
            return true
        }

        private fun enqueuePendingDialog(
            kind: String,
            url: String?,
            message: String?,
            defaultValue: String?,
            jsResult: JsResult?,
            promptResult: JsPromptResult?,
        ) {
            dismissPendingDialogOnMain()
            val state = BrowserPendingDialogState(
                id = "dlg-${dialogSequence.incrementAndGet()}",
                kind = kind,
                message = message.orEmpty().trim().take(240),
                defaultValue = defaultValue?.take(120),
                origin = hostOf(url.orEmpty()),
            )
            pendingDialogHandle = PendingJsDialogHandle(state, jsResult, promptResult)
            publishSnapshotOnMain()
        }
    }

    private class PendingJsDialogHandle(
        val state: BrowserPendingDialogState,
        private val jsResult: JsResult?,
        private val promptResult: JsPromptResult?,
    ) {
        private val settled = AtomicBoolean(false)

        fun settle(accept: Boolean, promptText: String?) {
            if (!settled.compareAndSet(false, true)) return
            runCatching {
                if (promptResult != null) {
                    if (accept) promptResult.confirm(promptText ?: state.defaultValue.orEmpty())
                    else promptResult.cancel()
                } else if (jsResult != null) {
                    if (accept) jsResult.confirm() else jsResult.cancel()
                }
            }
        }
    }

    private data class BrowserTarget(
        val ref: String?,
        val snapshotId: String?,
        val selector: String?,
        val x: Int?,
        val y: Int?,
        val expect: JSONObject? = null,
        val ref: String? = null,
    ) {
        /** 这一步到底是按句柄、按选择器还是按坐标落的点——回给模型，出问题能对上号。 */
        val source: String = when {
            ref != null -> "ref"
            selector != null -> "selector"
            else -> "coordinates"
        }
    }

    /**
     * [find_elements] 换一个短句柄给模型用：选择器 + 文档坐标指纹 + 页号。
     *
     * 三者一起才算"还是当初那个节点"——页面重排后同一条选择器指向别的内容时，
     * 这一步要挡下来，而不是照着模型没见过的元素点下去。
     */
    private data class BrowserElementRef(
        val id: String,
        val selector: String,
        val tag: String,
        val bounds: List<Int>,
        val generation: Long,
    ) {
        fun expect(): JSONObject = JSONObject()
            .put("tag", tag)
            .put("at", JSONArray(bounds))
    }

    /** 上一次读到的页面指纹，绑在当时的页号上；导航之后旧指纹不再当基线用。 */
    private data class PageStamp(
        val generation: Long,
        val value: JSONObject,
    )

    private data class LoadOutcome(
        val ok: Boolean,
        val code: String,
        val message: String,
    )

    private class LoadWaiter {
        private val latch = CountDownLatch(1)

        @Volatile
        private var outcome: LoadOutcome? = null

        fun complete(value: LoadOutcome) {
            if (outcome != null) return
            synchronized(this) {
                if (outcome == null) {
                    outcome = value
                    latch.countDown()
                }
            }
        }

        fun await(timeoutMs: Long): LoadOutcome? =
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) outcome else null
    }

    private class BrowserFailure(
        val code: String,
        override val message: String,
        val status: String = "error",
        /** 只给模型看的下一步；不进界面（Toast 只念 message）。 */
        val hint: String = "",
    ) : RuntimeException(message)

    private companion object {
        private const val TOOL_NAME = "browser_use"
        private const val DEVTOOLS_TOOL_NAME = "browser_devtools"
        private const val DEVTOOLS_DEFAULT_LIMIT = 20
        private const val DEVTOOLS_MAX_LIMIT = 50
        private const val DOM_DEFAULT_CHARS = 4_000
        private const val DOM_MIN_CHARS = 200
        private const val DOM_MAX_CHARS = 8_000
        private const val EVAL_MAX_CHARS = 8_000
        private const val EVAL_WAIT_MS = 5_000L
        private const val TOUCH_DISPATCH_TIMEOUT_MS = 5_000L
        private const val REQUEST_WAIT_MS = 10_000L
        /** Blob 导出脚本读取 Blob 并开始往宿主桥送第一片之前的预算。 */
        private const val BLOB_START_TIMEOUT_MS = 15_000L
        /** 从开始到整块落盘的预算；分片速度取决于设备与文件大小，给宽一些。 */
        private const val BLOB_WAIT_MS = 120_000L
        private const val REQUEST_MAX_BODY_CHARS = 8_000
        private const val REQUEST_MAX_CONTENT_TYPE_CHARS = 120
        private const val QUERY_DEFAULT_LIMIT = 30
        private const val QUERY_MAX_LIMIT = 50
        private const val MAX_SELECTOR_CHARS = 240
        private val ACT_OPERATIONS = setOf("click", "type", "select", "submit", "focus")
        private val REQUEST_CREDENTIALS = setOf("omit", "same-origin", "include")
        private val CONSOLE_LEVELS = setOf("all", "error", "warn", "info", "log", "debug")
        private val HTTP_METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS")
        private const val DEFAULT_TEXT_CHARS = 8_000
        private const val MAX_TEXT_CHARS = 12_000
        private const val NAVIGATION_TIMEOUT_MS = 25_000L
        private const val JAVASCRIPT_TIMEOUT_MS = 8_000L
        private const val POST_ACTION_TIMEOUT_MS = 10_000L
        private const val CURSOR_LEAD_IN_MS = 135L
        private const val PREVIEW_MAX_WIDTH = 720
        private const val PREVIEW_MAX_HEIGHT = 1_280
        private const val PREVIEW_QUALITY = 68
        private const val MAX_RECEIPTS = 16

        private val FRAME_REFRESH_ACTIONS = setOf(
            "navigate", "click", "fill", "type", "select_option", "set_checked",
            "press_key", "scroll", "swipe", "go_back", "go_forward", "reload",
            "handle_dialog", "set_viewport_mode",
        )

        private val SUPPORTED_ACTIONS = setOf(
            "navigate",
            "snapshot",
            "get_readable",
            "get_text",
            "find_elements",
            "click",
            "fill",
            "type",
            "select_option",
            "set_checked",
            "press_key",
            "scroll",
            "swipe",
            "screenshot",
            "get_page_info",
            "go_back",
            "go_forward",
            "reload",
            "wait_for",
            "wait_for_selector",
            "handle_dialog",
            "set_viewport_mode",
        )
    }
}
