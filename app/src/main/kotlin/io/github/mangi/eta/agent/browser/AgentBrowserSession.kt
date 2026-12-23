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
import android.os.SystemClock
import android.util.Base64
import android.view.InputDevice
import android.view.MotionEvent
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
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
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

internal data class BrowserSessionSnapshot(
    val available: Boolean = false,
    val url: String = "",
    val displayUrl: String = "",
    val host: String = "",
    val title: String = "",
    val isLoading: Boolean = false,
    val isPageVisible: Boolean = false,
    val hasCommittedPage: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val error: String? = null,
    val isUserControlling: Boolean = false,
    val isUserViewing: Boolean = false,
    val isAgentActing: Boolean = false,
    val agentActionName: String = "",
    val lastAgentRunId: String? = null,
    val lastAgentToolCallId: String? = null,
)

/** 网页 `alert/confirm/prompt` 要用户回答的东西；回答走 [AgentBrowserSession.respondToJsDialog]。 */
internal enum class BrowserJsDialogKind { Alert, Confirm, Prompt }

internal data class BrowserJsDialog(
    val kind: BrowserJsDialogKind,
    val host: String,
    val message: String,
    val defaultValue: String,
)

/** 网页要用户上传文件。`acceptTypes` 是页面写的类型（常为空），`multiple` 决定能不能选好几个。 */
internal data class BrowserFilePicker(
    val host: String,
    val acceptTypes: List<String>,
    val multiple: Boolean,
)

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
 * 同一会话内由 Agent 与用户共享的浏览器页面。
 *
 * WebView 可以离屏工作，也可以临时挂到 App 的浏览器页面供用户接管。
 */
// 共享 WebView 必须跨工具调用存活；Activity 容器只在浏览器页面可见时持有，并在 dispose 时解绑。
@SuppressLint("StaticFieldLeak")
internal class AgentBrowserSession(
    override val sessionKey: String = "",
    private val onIdle: () -> Unit = {},
    private val isDataClearing: () -> Boolean = { false },
) : BrowserSession {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val operationLock = ReentrantLock()
    private val interrupted = AtomicBoolean(false)
    private val operationEpoch = AtomicLong(0L)
    private val navigationGeneration = AtomicLong(0L)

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
            currentLoading = false
            currentPageVisible = committedMainFrameUrl.isNotBlank()
            publishSnapshotOnMain()
        }
    }

    override fun attachTo(container: ViewGroup, hostContext: Context) {
        if (closed) return
        initialize(hostContext)
        userViewing = true
        runOnMain {
            attachedContainer?.takeIf { it !== container }?.removeAllViews()
            attachedContainer = container
            contextWrapper?.baseContext = hostContext
            webView?.let { attachWebViewOnMain(it, container) }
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
                // 页面回到离屏状态：此刻界面上已没有人能看到弹窗，挂起的必须替用户答复。
                clearPagePromptsOnMain()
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

    /**
     * 聊天页工具卡片的实时预览截图。
     *
     * 只在主线程绘制当前视口，不占用串行操作锁、不中断 Agent 或用户操作；
     * 页面不存在或绘制失败时返回 null，由调用方显示占位。
     */
    override fun capturePreview(): BrowserImage? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        val view = webView ?: return null
        if (currentUrl.isBlank()) return null
        return runCatching {
            captureViewport(view, preview = true)
        }.getOrNull()
    }

    /**
     * 用户回答网页弹窗。必须在主线程调用（回调对象只在创建它的那条线程可用）。
     * 没有待办时静默返回：对话框被系统回收、或代理已经换了页面，都不该再抛错。
     */
    override fun respondToJsDialog(accepted: Boolean, value: String?) {
        val result = pendingJsResult ?: return
        pendingJsResult = null
        mutableJsDialog.value = null
        runCatching {
            when {
                !accepted -> result.cancel()
                result is JsPromptResult -> result.confirm(value.orEmpty())
                else -> result.confirm()
            }
        }
    }

    /** 用户在系统选择器里挑完文件。空列表按"取消"处理：网页拿不到值就会解除挂起的 input。 */
    override fun resolveFilePicker(uris: List<Uri>) {
        val callback = pendingFileCallback ?: return
        pendingFileCallback = null
        mutableFilePicker.value = null
        runCatching { callback.onReceiveValue(uris.takeIf { it.isNotEmpty() }?.toTypedArray()) }
    }

    override fun cancelFilePicker() = resolveFilePicker(emptyList())

    /** 用户退出网页全屏；播放器要拿到 `onCustomViewHidden` 才会把视频交回页面。 */
    override fun exitFullscreen() {
        val callback = pendingFullscreenCallback
        pendingFullscreenCallback = null
        mutableFullscreen.value = null
        runCatching { callback?.onCustomViewHidden() }
    }

    /** 页面有没有真正挂在屏幕上给用户看——只有这时才允许往界面上弹东西。 */
    private fun pageIsOnScreen(): Boolean = attachedContainer != null

    /** 站点常按 UA 分支，代理发起的下载跟着页面自己的 UA 走更不容易被拒。 */
    private fun pageUserAgent(): String {
        val view = webView ?: return ""
        return runCatching { callOnMain { view.settings.userAgentString } }.getOrNull().orEmpty()
    }

    private fun clearPagePromptsOnMain() {
        pendingJsResult?.let { runCatching { it.cancel() } }
        pendingJsResult = null
        pendingFileCallback?.let { runCatching { it.onReceiveValue(null) } }
        pendingFileCallback = null
        pendingFullscreenCallback?.let { runCatching { it.onCustomViewHidden() } }
        pendingFullscreenCallback = null
        mutableJsDialog.value = null
        mutableFilePicker.value = null
        mutableFullscreen.value = null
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
        if (userInitiated) {
            // 用户的地址栏动作排在代理那一步之后，但不许排到看不见的地方：等不到就把话讲明白。
            if (!lockWithin(USER_ACTION_LOCK_WAIT_MS)) {
                return blockedUserResult(action, "BROWSER_AGENT_BUSY", "Agent 正在这个页面上操作，这一步排在它后面还没轮到；要立刻拿回页面就在页顶点「停止并接管」")
            }
        } else {
            // 等待另一动作时也响应本 run 的取消，不能获得锁后清掉已经到达的取消信号。
            while (!operationLock.tryLock(100L, TimeUnit.MILLISECONDS)) checkCancellation()
        }
        return try {
            checkCancellation()
            if (closed) return errorResult(action, "BROWSER_SESSION_CLOSED", "浏览器会话已关闭")
            if (isDataClearing()) return errorResult(action, "BROWSER_DATA_CLEARING", "正在清除浏览器数据，请稍后再试", "blocked")
            if (!userInitiated && userDriving) {
                return errorResult(
                    action = action,
                    code = "USER_CONTROL_ACTIVE",
                    message = "用户按了「停止并接管」，这个页面暂时归用户。等用户离开浏览器页、或在页顶点「交还 Agent」之后这一步再做得到；" +
                        "现在先做别的，或在回复里请用户让开，不要照旧状态重放这一步。",
                    status = "blocked",
                )
            }
            interrupted.set(false)
            val epoch = operationEpoch.incrementAndGet()
            activeOperationEpoch = epoch
            activeActionIsUserInitiated = userInitiated
            activeActionName = action
            activeAgentRunId = agentRunId.takeUnless { userInitiated }
            try {
                checkCancellation()
                callOnMain {
                    currentError = null
                    publishSnapshotOnMain()
                }
                runCatching {
                    when (action) {
                        "navigate" -> navigate(args)
                        "get_readable" -> readPage(args, readable = true)
                        "get_text" -> readPage(args, readable = false)
                        "find_elements" -> findElements(args)
                        "click" -> click(args)
                        "type" -> type(args)
                        "scroll" -> scroll(args)
                        "screenshot" -> screenshot(args)
                        "get_page_info" -> pageInfo()
                        "go_back" -> historyNavigation(action, backwards = true)
                        "go_forward" -> historyNavigation(action, backwards = false)
                        "reload" -> reload()
                        "wait_for_selector" -> waitForSelector(args)
                        "console" -> devtoolsConsole(args)
                        "network" -> devtoolsNetwork(args)
                        "network_body" -> devtoolsNetworkBody(args)
                        "dom" -> devtoolsDom(args)
                        "query" -> devtoolsQuery(args)
                        "act" -> devtoolsAct(args)
                        "touch" -> devtoolsTouch(args)
                        "request" -> devtoolsRequest(args)
                        "eval" -> devtoolsEval(args)
                        "media" -> devtoolsMedia(args)
                        "download" -> devtoolsDownload(args)
                        "download_status" -> devtoolsDownloadStatus(args)
                        "download_cancel" -> devtoolsDownloadCancel(args)
                        else -> throw BrowserFailure("INVALID_ACTION", "浏览器 action 无效")
                    }
                }.getOrElse { throwable -> failureResult(action, throwable) }
            } finally {
                if (activeOperationEpoch == epoch) activeOperationEpoch = 0L
                activeActionIsUserInitiated = false
                activeActionName = ""
                if (activeAgentRunId == agentRunId) activeAgentRunId = null
                // 读正文、找元素这类动作不动页面，没有加载回调替我们发快照；界面要等得到"这一步做完了"。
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
        // 只允许网络页面：file:// 能借 WebView 读应用私有目录，其余 scheme 交给系统应用。
        val scheme = runCatching { Uri.parse(rawUrl).scheme?.lowercase(Locale.ROOT) }.getOrNull()
        if (scheme !in setOf("http", "https", "about")) {
            throw BrowserFailure(
                "INVALID_ARGUMENT",
                "navigate 只接受 http/https 地址；本地文件与其它协议不在代理浏览范围内",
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
        return toolResult(
            baseEnvelope("navigate", ok = true, status = "ok")
                .put("redirected", rawUrl != currentUrl)
        )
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
        val selector = if (readable) null else selectorFrom(args, required = false)
        val value = evaluateObject(
            view,
            if (readable) {
                BrowserDomScripts.readable(offset, maxChars)
            } else {
                BrowserDomScripts.text(selector, offset, maxChars)
            }
        )
        rememberPageStamp(value)
        val action = if (readable) "get_readable" else "get_text"
        return toolResult(
            mergeValue(baseEnvelope(action, true, "ok"), value)
                .put("content_format", if (readable) "markdown" else "text")
        )
    }

    private fun findElements(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val selector = validatedSelector(args, required = false)
        // 分页从网页那边取：一次给的条数有限，但剩下的必须还能翻页取回，不许悄悄丢尾巴。
        DeviceListPaging.rejectOutOfRange(args, Bound("offset", 0, Int.MAX_VALUE))
            ?.let { throw BrowserFailure("INVALID_ARGUMENT", it) }
        val offset = args.optInt("offset", 0).coerceIn(0, MAX_ELEMENT_OFFSET)
        val value = evaluateObject(view, BrowserDomScripts.findElements(selector, offset))
        rememberPageStamp(value)
        val minted = mintElementRefs(value)
        return toolResult(
            mergeValue(baseEnvelope("find_elements", true, "ok"), value)
                .put("refs_minted", minted)
        )
    }

    private fun click(args: JSONObject): BrowserToolResult {
        val target = targetFrom(args)
        val view = requirePage()
        val baseline = stampBaseline()
        val value = evaluateObject(
            view,
            BrowserDomScripts.click(
                selector = target.selector,
                x = target.x,
                y = target.y,
                expect = target.expect,
                strict = args.optBoolean("strict", false),
            )
        )
        waitForPostAction()
        return toolResult(
            mergeValue(baseEnvelope("click", true, "ok"), value)
                .put("side_effect", "possible")
                .put("target_source", target.source)
                .withPageChange(baseline, readStampAfterAction(view))
        )
    }

    private fun type(args: JSONObject): BrowserToolResult {
        val inputText = args.requiredText("text")
        val submit = args.optBoolean("submit", false)
        val target = targetFrom(args)
        val view = requirePage()
        val baseline = stampBaseline()
        val value = evaluateObject(
            view,
            BrowserDomScripts.type(
                selector = target.selector,
                x = target.x,
                y = target.y,
                expect = target.expect,
                text = inputText,
                submit = submit,
                strict = args.optBoolean("strict", false),
            )
        )
        waitForPostAction()
        return toolResult(
            mergeValue(baseEnvelope("type", true, "ok"), value)
                .put("side_effect", if (submit) "possible" else "local_input")
                .put("target_source", target.source)
                .withPageChange(baseline, readStampAfterAction(view))
        )
    }

    private fun scroll(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val direction = args.optString("direction", "down").lowercase(Locale.ROOT)
            .takeIf { it == "up" || it == "down" }
            ?: throw BrowserFailure("INVALID_ARGUMENT", "direction 仅支持 up 或 down")
        val amount = args.optInt("amount", 600).coerceIn(1, 5_000)
        val selector = selectorFrom(args, required = false)
        val value = evaluateObject(view, BrowserDomScripts.scroll(selector, direction, amount))
        Thread.sleep(200)
        return toolResult(mergeValue(baseEnvelope("scroll", true, "ok"), value))
    }

    private fun screenshot(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val captured = captureViewport(view)
        val includeImage = args.optBoolean("read_image", true)
        val envelope = baseEnvelope("screenshot", true, "ok")
            .put("image_width", captured.width)
            .put("image_height", captured.height)
            .put("image_bytes", captured.bytes)
        val image = captured.takeIf { includeImage }
        return toolResult(envelope, listOfNotNull(image))
    }

    private fun pageInfo(): BrowserToolResult {
        val view = requirePage()
        val value = evaluateObject(view, BrowserDomScripts.pageInfo())
        val envelope = mergeValue(baseEnvelope("get_page_info", true, "ok"), value)
        pageDiagnostics.appendTo(envelope)
        return toolResult(envelope)
    }

    private fun devtoolsConsole(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val level = args.optString("level", "all").trim().lowercase(Locale.ROOT)
            .takeIf { it in CONSOLE_LEVELS } ?: "all"
        val since = args.optLong("since_id", 0L).coerceAtLeast(0L)
        val limit = args.optInt("limit", DEVTOOLS_DEFAULT_LIMIT).coerceIn(1, DEVTOOLS_MAX_LIMIT)
        val clear = args.optBoolean("clear", false)
        val value = evaluateObject(
            view,
            BrowserDevtoolsScripts.consoleEntries(level, since, limit, clear),
        )
        return toolResult(mergeValue(baseEnvelope("console", true, "ok"), value))
    }

    private fun devtoolsNetwork(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val needle = args.optString("url_contains").trim().take(200)
        val method = args.optString("method").trim().uppercase(Locale.ROOT)
            .takeIf { it in HTTP_METHODS } ?: ""
        val onlyErrors = args.optBoolean("only_errors", false)
        val since = args.optLong("since_id", 0L).coerceAtLeast(0L)
        val limit = args.optInt("limit", DEVTOOLS_DEFAULT_LIMIT).coerceIn(1, DEVTOOLS_MAX_LIMIT)
        val includeResources = args.optBoolean("include_resources", false)
        val value = evaluateObject(
            view,
            BrowserDevtoolsScripts.networkEntries(
                urlContains = needle,
                method = method,
                onlyErrors = onlyErrors,
                sinceId = since,
                limit = limit,
                includeResources = includeResources,
            ),
        )
        return toolResult(mergeValue(baseEnvelope("network", true, "ok"), value))
    }

    private fun devtoolsNetworkBody(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val id = args.optLong("id", 0L)
        if (id <= 0L) {
            return errorResult("network_body", "INVALID_ARGUMENT", "network_body 需要 network 返回的请求 id")
        }
        ensureDevtools(view)
        val value = evaluateObject(view, BrowserDevtoolsScripts.networkBody(id))
        return toolResult(mergeValue(baseEnvelope("network_body", true, "ok"), value))
    }

    private fun devtoolsDom(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val selector = args.optString("selector").trim().takeIf { it.isNotEmpty() }?.take(MAX_SELECTOR_CHARS)
        val maxChars = args.optInt("max_chars", DOM_DEFAULT_CHARS).coerceIn(DOM_MIN_CHARS, DOM_MAX_CHARS)
        val value = evaluateObject(view, BrowserDevtoolsScripts.dom(selector, maxChars))
        return toolResult(mergeValue(baseEnvelope("dom", true, "ok"), value))
    }

    private fun devtoolsQuery(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val selector = args.optString("selector").trim()
        if (selector.isEmpty()) {
            return errorResult("query", "INVALID_ARGUMENT", "query 需要 selector")
        }
        val limit = args.optInt("limit", QUERY_DEFAULT_LIMIT).coerceIn(1, QUERY_MAX_LIMIT)
        val value = evaluateObject(view, BrowserDevtoolsScripts.query(selector.take(MAX_SELECTOR_CHARS), limit))
        return toolResult(mergeValue(baseEnvelope("query", true, "ok"), value))
    }

    private fun devtoolsAct(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val selector = args.optString("selector").trim()
        if (selector.isEmpty()) {
            return errorResult("act", "INVALID_ARGUMENT", "act 需要 selector")
        }
        val operation = args.optString("operation").trim().lowercase(Locale.ROOT)
        if (operation !in ACT_OPERATIONS) {
            return errorResult(
                "act",
                "INVALID_ARGUMENT",
                "operation 必须是 click、type、select、submit 或 focus",
            )
        }
        val text = args.optString("text").take(EVAL_MAX_CHARS)
        val value = evaluateObject(
            view,
            BrowserDevtoolsScripts.act(
                selector = selector.take(MAX_SELECTOR_CHARS),
                operation = operation,
                text = text,
                submit = args.optBoolean("submit", false),
            ),
        )
        return toolResult(mergeValue(baseEnvelope("act", true, "ok"), value))
    }

    /**
     * 真实触摸兜底：脚本层 click 被站点判为非人工操作时，改由宿主向 WebView 注入
     * DOWN/MOVE/UP，产生与手指触摸同路径的事件。坐标取自元素中心的视口位置。
     */
    private fun devtoolsTouch(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val selector = args.optString("selector").trim()
        if (selector.isEmpty()) {
            return errorResult("touch", "INVALID_ARGUMENT", "touch 需要 selector")
        }
        val baseline = stampBaseline()
        val value = evaluateObject(view, BrowserDevtoolsScripts.touchPoint(selector.take(MAX_SELECTOR_CHARS)))
        val point = BrowserTouchGeometry.toViewPixels(
            cssX = value.optDouble("css_x", Double.NaN),
            cssY = value.optDouble("css_y", Double.NaN),
            devicePixelRatio = value.optDouble("device_pixel_ratio", Double.NaN),
            viewWidth = view.width,
            viewHeight = view.height,
        ) ?: return errorResult(
            action = "touch",
            code = "OUT_OF_VIEWPORT",
            message = "元素中心换算后不在页面视口内；先滚动页面，再确认元素尺寸后调用。",
        )
        if (!dispatchTapOnMain(view, point.x, point.y)) {
            return errorResult(
                action = "touch",
                code = "TOUCH_NOT_HANDLED",
                message = "页面没有接收这次触摸；元素可能被遮挡、在弹层下或不是可交互区域。",
            )
        }
        waitForPostAction()
        return toolResult(
            mergeValue(baseEnvelope("touch", true, "ok"), value)
                .put("view_x", point.x.toDouble())
                .put("view_y", point.y.toDouble())
                .put("dispatched", true)
                .put("side_effect", "possible")
                .withPageChange(baseline, readStampAfterAction(view))
        )
    }

    private fun dispatchTapOnMain(view: WebView, x: Float, y: Float): Boolean {
        val future = CompletableFuture<Boolean>()
        val epoch = activeOperationEpoch
        val downTime = SystemClock.uptimeMillis()
        val stillValid = {
            !closed && webView === view && !interrupted.get() && activeOperationEpoch == epoch
        }
        fun event(at: Long, action: Int): MotionEvent =
            MotionEvent.obtain(downTime, at, action, x, y, 0).apply {
                source = InputDevice.SOURCE_TOUCHSCREEN
            }
        mainHandler.post {
            if (!stillValid()) {
                future.complete(false)
                return@post
            }
            val down = event(downTime, MotionEvent.ACTION_DOWN)
            val downHandled = runCatching { view.dispatchTouchEvent(down) }.getOrDefault(false)
            down.recycle()
            mainHandler.postDelayed({
                if (!stillValid()) return@postDelayed
                val move = event(downTime + 40L, MotionEvent.ACTION_MOVE)
                runCatching { view.dispatchTouchEvent(move) }
                move.recycle()
            }, 40L)
            mainHandler.postDelayed({
                if (!stillValid()) {
                    future.complete(false)
                    return@postDelayed
                }
                val up = event(downTime + 90L, MotionEvent.ACTION_UP)
                val upHandled = runCatching { view.dispatchTouchEvent(up) }.getOrDefault(false)
                up.recycle()
                future.complete(downHandled || upHandled)
            }, 90L)
        }
        return try {
            future.get(TOUCH_DISPATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            future.cancel(true)
            false
        }
    }

    private fun devtoolsRequest(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val method = args.optString("method", "GET").trim().uppercase(Locale.ROOT)
        if (method !in HTTP_METHODS) {
            return errorResult("request", "INVALID_ARGUMENT", "method 无效")
        }
        val url = args.optString("url").trim()
        if (url.isEmpty()) {
            return errorResult("request", "INVALID_ARGUMENT", "request 需要 url")
        }
        val body = args.optString("body").take(REQUEST_MAX_BODY_CHARS)
        val contentType = args.optString("content_type").trim().take(REQUEST_MAX_CONTENT_TYPE_CHARS)
        val credentials = args.optString("credentials", "same-origin").trim().lowercase(Locale.ROOT)
            .takeIf { it in REQUEST_CREDENTIALS } ?: "same-origin"
        BrowserDevtoolsPolicy.requestReason(method, url, body, contentType)?.let { reason ->
            return errorResult("request", "FORBIDDEN", reason)
        }
        val token = UUID.randomUUID().toString()
        var box = evaluateObject(
            view,
            BrowserDevtoolsScripts.requestStart(method, url, body, contentType, credentials, token),
        )
        val deadline = System.currentTimeMillis() + REQUEST_WAIT_MS
        while (!box.optBoolean("done", false) && System.currentTimeMillis() < deadline) {
            throwIfInterrupted()
            Thread.sleep(80L)
            box = evaluateObject(view, BrowserDevtoolsScripts.requestPoll(token))
        }
        if (!box.optBoolean("done", false)) {
            throw BrowserFailure(
                code = "REQUEST_TIMEOUT",
                message = "页面请求在 ${REQUEST_WAIT_MS / 1_000} 秒内没有完成。",
                hint = "先用 network 看这条请求是否还在进行；不要原样重放写操作，确认它没有落地再试。",
            )
        }
        if (!box.optBoolean("ok", false)) {
            val error = box.optString("error")
            if (error.startsWith("FORBIDDEN:")) {
                return errorResult("request", "FORBIDDEN", error.removePrefix("FORBIDDEN:").trim())
            }
            throw BrowserFailure(
                code = "REQUEST_FAILED",
                message = "页面请求失败：" + error.ifBlank { "没有响应" },
                hint = "检查 URL、方法与请求体；需要登录态时确认请求留在同源，跨域只能 credentials=omit。",
            )
        }
        val envelope = baseEnvelope("request", true, "ok")
            .put("method", method)
            .put("status", box.optInt("status", 0))
            .put("type", box.optString("type"))
            .put("body", box.optString("body"))
            .put("truncated", box.optBoolean("truncated", false))
        return toolResult(envelope)
    }

    /**
     * 执行页面脚本：同步结果当场返回；异步结果在 `__etaDevtoolsEvalBox` 里等最多
     * [EVAL_WAIT_MS]。超时只说"还在跑"，不替页面把表达式再执行一遍。
     */
    private fun devtoolsEval(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        val expression = args.optString("expression").trim()
        if (expression.isEmpty()) {
            return errorResult("eval", "INVALID_ARGUMENT", "eval 需要 expression")
        }
        if (expression.length > EVAL_MAX_CHARS) {
            return errorResult(
                action = "eval",
                code = "INVALID_ARGUMENT",
                message = "expression 最多 ${EVAL_MAX_CHARS} 字；把长脚本拆成几步，或先写进页面再调用。",
            )
        }
        BrowserDevtoolsPolicy.expressionReason(expression)?.let { reason ->
            return errorResult("eval", "FORBIDDEN", reason)
        }
        val awaitPromise = args.optBoolean("await_promise", true)
        val token = UUID.randomUUID().toString()
        var box = evaluateObject(view, BrowserDevtoolsScripts.evalStart(expression, awaitPromise, token))
        val deadline = System.currentTimeMillis() + EVAL_WAIT_MS
        while (!box.optBoolean("done", false) && System.currentTimeMillis() < deadline) {
            throwIfInterrupted()
            Thread.sleep(80L)
            box = evaluateObject(view, BrowserDevtoolsScripts.evalPoll(token))
        }
        if (!box.optBoolean("done", false)) {
            throw BrowserFailure(
                code = "SCRIPT_TIMEOUT",
                message = "页面里的表达式在 ${EVAL_WAIT_MS / 1_000} 秒内没有完成，可能还在等一个不会结束的 Promise。",
                hint = "不要把同一条表达式原样重放；先确认它在页面里能结束，或传 await_promise=false 只看同步返回值。",
            )
        }
        if (!box.optBoolean("ok", false)) {
            val detail = box.optString("error").take(400)
            if (detail.startsWith("FORBIDDEN:")) {
                return errorResult("eval", "FORBIDDEN", detail.removePrefix("FORBIDDEN:").trim())
            }
            throw BrowserFailure(
                code = "SCRIPT_FAILED",
                message = "页面脚本执行出错：" + detail.ifBlank { "未知错误" },
                hint = "检查语法和页面里是否真的存在这些名字；action=console 通常有同一条报错。",
            )
        }
        val envelope = baseEnvelope("eval", true, "ok")
            .put("type", box.optString("type"))
            .put("truncated", box.optBoolean("truncated", false))
            .put("await_promise", awaitPromise)
            .put("value", box.opt("value") ?: JSONObject.NULL)
        return toolResult(envelope)
    }

    /**
     * 媒体嗅探：把网络记录、资源计时、`video/audio` 节点与 Blob 合成一张表。
     *
     * 回给模型的 URL 一律脱敏；真正下载时用这里给出的 media_id 让宿主自己解析地址，
     * 带签名的临时地址因此不会进模型上下文。HLS 标成可合并下载，DASH 与单个分片只标出。
     */
    private fun devtoolsMedia(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val limit = args.optInt("limit", 0).let {
            if (it <= 0) BrowserDevtoolsScripts.MEDIA_DEFAULT_LIMIT
            else it.coerceAtMost(BrowserDevtoolsScripts.MEDIA_MAX_LIMIT)
        }
        val value = evaluateObject(view, BrowserDevtoolsScripts.mediaEntries(limit))
        return toolResult(mergeValue(baseEnvelope("media", true, "ok"), value))
    }

    /**
     * 把 [devtoolsMedia] 找到的东西落盘。
     *
     * `media_id` 优先：真实地址由宿主从页面里取，签名的查询串不会落在回包里。
     * `blob:` 交给分片桥（同步，数据在页面里）；HLS 与 DASH 交给后台合并任务，立刻回执任务号；
     * http(s) 交系统下载器，落在公共 `Download/Eta`。单个分片不单独合并，直接说清楚。
     */
    private fun devtoolsDownload(args: JSONObject): BrowserToolResult {
        val view = requirePage()
        ensureDevtools(view)
        val mediaId = args.optLong("media_id", 0L)
        val directUrl = args.optString("url").trim()
        if (mediaId <= 0L && directUrl.isEmpty()) {
            return errorResult("download", "INVALID_ARGUMENT", "download 需要 media_id，或直接给 url")
        }
        val resolved = if (mediaId > 0L) {
            val box = evaluateObject(view, BrowserDevtoolsScripts.mediaResolve(mediaId))
            if (!box.optBoolean("ok", false)) {
                return errorResult(
                    action = "download",
                    code = box.optString("code").ifBlank { "MEDIA_NOT_FOUND" },
                    message = box.optString("error").ifBlank { "这个媒体 id 已失效；先重新 media" },
                )
            }
            box
        } else {
            JSONObject()
        }
        val url = resolved.optString("url").ifBlank { directUrl }
        val mimeType = resolved.optString("type").takeIf { it.isNotBlank() }
        val requestedName = args.optString("filename").trim().take(120)
            .ifBlank { resolved.optString("name") }
            .ifBlank { BrowserDownloadNames.fromUrl(url) ?: "" }
            .ifBlank { "download" }
        val displayName = BrowserDownloadNames.withExtension(requestedName, mimeType)

        if (url.startsWith("blob:", ignoreCase = true)) {
            val exportToken = UUID.randomUUID().toString()
            val started = evaluateObject(
                view,
                BrowserDevtoolsScripts.blobExportStart(
                    exportToken = exportToken,
                    bridgeToken = blobBridgeToken,
                    target = url,
                    fileName = displayName,
                    mimeType = mimeType.orEmpty(),
                    chunkBytes = BrowserBlobBridge.DEFAULT_CHUNK_BYTES,
                ),
            )
            if (!started.optBoolean("started", false)) {
                return errorResult(
                    action = "download",
                    code = "DOWNLOAD_FAILED",
                    message = started.optString("error").ifBlank { "Blob 下载没有开始" },
                )
            }
            val box = pollBlobExport(exportToken, BLOB_WAIT_MS) { body ->
                evaluateObject(view, body)
            }
            if (!box.optBoolean("ok", false)) {
                return errorResult(
                    action = "download",
                    code = "DOWNLOAD_FAILED",
                    message = box.optString("error").ifBlank { "Blob 没有保存成功" },
                )
            }
            val saved = box.optJSONObject("value") ?: JSONObject()
            val envelope = baseEnvelope("download", true, "saved")
                .put("via", "blob")
                .put("name", saved.optString("name").ifBlank { displayName })
                .put("path", saved.optString("relative_path").ifBlank { saved.optString("file") })
                .put("bytes", saved.optLong("bytes", 0L))
            mimeType?.let { envelope.put("mime", it) }
            return toolResult(envelope)
        }

        // HLS 交给宿主合并：播放列表与分片都由宿主请求，页面自己的 CORS 限制不到这里。
        val kind = resolved.optString("kind")
        if (kind == "hls" || looksLikeHlsManifest(url)) {
            return devtoolsHlsDownload(url, displayName)
        }
        if (kind == "dash" || looksLikeDashManifest(url)) {
            return devtoolsDashDownload(url, displayName)
        }
        // 直接给清单地址时同样按分片流处理：下回来一个播不了的清单没有意义。
        if (resolved.optBoolean("segmented", false)) {
            return errorResult(
                action = "download",
                code = "MEDIA_SEGMENTED",
                message = "这是媒体分片本身，单独下载通常不能直接播放。",
                hint = "需要整段视频时先在 media 里找 HLS 或 DASH 清单，再按清单下载。",
            )
        }
        BrowserDevtoolsPolicy.downloadReason(url)?.let { reason ->
            return errorResult("download", "FORBIDDEN", reason)
        }
        val outcome = enqueueHttpDownload(
            rawUrl = url,
            fileName = displayName,
            mimeType = mimeType,
            userAgent = pageUserAgent(),
            visibleNotification = pageIsOnScreen(),
        )
        if (!outcome.ok) {
            return errorResult("download", outcome.code, outcome.message)
        }
        val envelope = baseEnvelope("download", true, "queued")
            .put("via", "system")
            .put("name", outcome.name)
            .put("path", outcome.relativePath)
            .put("download_id", outcome.id)
        mimeType?.let { envelope.put("mime", it) }
        return toolResult(envelope)
    }

    private fun looksLikeHlsManifest(url: String): Boolean {
        val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
        return path.endsWith(".m3u8", ignoreCase = true)
    }

    private fun looksLikeDashManifest(url: String): Boolean {
        val path = runCatching { Uri.parse(url).path }.getOrNull().orEmpty()
        return path.endsWith(".mpd", ignoreCase = true)
    }

    /**
     * HLS 合并下载：交给后台任务，立刻回执任务号。
     *
     * 下载线程自己取播放列表与分片（UA、Cookie、Referer 跟着页面），不占浏览器操作锁；
     * 模型用 `download_status` 查进度，`download_cancel` 或通知栏「停止」结束。
     */
    private fun devtoolsHlsDownload(url: String, fileName: String): BrowserToolResult {
        BrowserDevtoolsPolicy.downloadReason(url)?.let { reason ->
            return errorResult("download", "FORBIDDEN", reason)
        }
        val base = appContext
            ?: return errorResult("download", "BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        val task = BrowserDownloadTasks.startHls(
            context = base,
            manifestUrl = url,
            fileName = fileName,
            userAgent = pageUserAgent(),
            referer = currentUrl,
        )
        return toolResult(
            baseEnvelope("download", true, "accepted")
                .put("via", "hls")
                .put("name", fileName)
                .put("download_id", task.id)
                .put("hint", "已在后台合并下载；用 download_status 查看进度，download_cancel 或通知栏「停止」可结束。"),
        )
    }

    /**
     * DASH 合并下载：与 HLS 一样交给后台任务，立刻回执任务号。
     *
     * DRM 加密的流在后台解析清单时会被明确拒绝，错误码与原因通过 download_status 返回。
     */
    private fun devtoolsDashDownload(url: String, fileName: String): BrowserToolResult {
        BrowserDevtoolsPolicy.downloadReason(url)?.let { reason ->
            return errorResult("download", "FORBIDDEN", reason)
        }
        val base = appContext
            ?: return errorResult("download", "BROWSER_NOT_INITIALIZED", "浏览器尚未初始化")
        val task = BrowserDownloadTasks.startDash(
            context = base,
            manifestUrl = url,
            fileName = fileName,
            userAgent = pageUserAgent(),
            referer = currentUrl,
        )
        return toolResult(
            baseEnvelope("download", true, "accepted")
                .put("via", "dash")
                .put("name", fileName)
                .put("download_id", task.id)
                .put("hint", "已在后台合并下载；用 download_status 查看进度，download_cancel 或通知栏「停止」可结束。"),
        )
    }

    private fun devtoolsDownloadStatus(args: JSONObject): BrowserToolResult {
        val requested = args.optString("download_id").trim()
        val all = BrowserDownloadTasks.snapshots()
        val selected = if (requested.isEmpty()) {
            all.take(DOWNLOAD_STATUS_LIMIT)
        } else {
            all.filter { it.id == requested || it.id.endsWith(requested) }
        }
        if (requested.isNotEmpty() && selected.isEmpty()) {
            return errorResult("download_status", "DOWNLOAD_NOT_FOUND", "没有这个下载任务；先看一次不带 download_id 的列表")
        }
        val tasks = JSONArray()
        selected.forEach { snapshot ->
            tasks.put(
                JSONObject()
                    .put("download_id", snapshot.id)
                    .put("kind", snapshot.kind)
                    .put("state", snapshot.state)
                    .put("name", snapshot.name)
                    .put("bytes", snapshot.bytes)
                    .put("segments", snapshot.segments)
                    .put("total_segments", snapshot.totalSegments)
                    .put("live", snapshot.live)
                    .put("path", snapshot.path)
                    .put("extra_name", snapshot.extraName)
                    .put("extra_path", snapshot.extraPath)
                    .put("warning", snapshot.warning)
                    .put("error_code", snapshot.code)
                    .put("error", snapshot.message),
            )
        }
        val envelope = baseEnvelope("download_status", true, "ok")
            .put("returned", selected.size)
            .put("tasks", tasks)
        if (all.size > selected.size) envelope.put("more", true)
        return toolResult(envelope)
    }

    private fun devtoolsDownloadCancel(args: JSONObject): BrowserToolResult {
        val requested = args.optString("download_id").trim()
        if (requested.isEmpty()) {
            return errorResult("download_cancel", "INVALID_ARGUMENT", "download_cancel 需要 download_id")
        }
        val task = BrowserDownloadTasks.find(requested)
            ?: return errorResult("download_cancel", "DOWNLOAD_NOT_FOUND", "没有这个下载任务")
        if (task.state != BrowserDownloadTask.STATE_RUNNING) {
            return toolResult(
                baseEnvelope("download_cancel", true, "already_finished")
                    .put("download_id", task.id)
                    .put("state", task.state),
            )
        }
        task.cancel()
        return toolResult(
            baseEnvelope("download_cancel", true, "cancelling")
                .put("download_id", task.id)
                .put("hint", "已请求停止；已经下载的部分会保留，用 download_status 看终态。"),
        )
    }

    /**
     * Blob 导出结果由页面写进 `__etaDevtools.blobExports`，这里只轮询。
     * 页面跳转会让结果连同令牌一起消失，这种情况单独报"丢了"，不让人误以为文件下载失败。
     */
    private fun pollBlobExport(
        exportToken: String,
        timeoutMs: Long,
        evaluate: (String) -> JSONObject,
    ): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            throwIfInterrupted()
            val box = evaluate(BrowserDevtoolsScripts.blobExportPoll(exportToken))
            if (box.optBoolean("done", false)) return box
            if (box.optString("error") == "EXPORT_NOT_FOUND") {
                throw BrowserFailure("DOWNLOAD_LOST", "页面已经跳转，Blob 导出结果丢失")
            }
            if (System.currentTimeMillis() >= deadline) {
                throw BrowserFailure(
                    code = "DOWNLOAD_TIMEOUT",
                    message = "Blob 下载在 ${timeoutMs / 1_000} 秒内没有完成，页面里的对象可能太大或连接已断。",
                )
            }
            Thread.sleep(120L)
        }
    }

    /**
     * 页面钩子幂等：主线程调用只排队，不等待页面结果；查询脚本随后排在它后面执行。
     * 页面已经在加载中时才补装，之前已经发出的请求自然看不到，见工具说明里的边界。
     */
    private fun ensureDevtools(view: WebView) {
        callOnMain { runCatching { view.evaluateJavascript(devtoolsHookScript(), null) } }
    }

    private fun devtoolsHookScript(): String = BrowserDevtoolsScripts.install()

    /**
     * 钩子要在页面自己的脚本之前就位，否则解析期同步发出的 fetch/XHR 一条都记不到。
     *
     * document-start 脚本在 WebView 内建支持时生效；不支持的 WebView 仍由 onPageStarted /
     * onPageFinished / 每次调试动作前的幂等注入兜底。注册只做一次，脚本本身也是幂等的。
     */
    private fun installDocumentStartHook(view: WebView) {
        runCatching {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
            WebViewCompat.addDocumentStartJavaScript(
                view,
                devtoolsHookScript(),
                setOf("*"),
            )
        }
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
            currentLoading = true
            currentPageVisible = false
            currentProgress = 0
            publishSnapshotOnMain()
            view.reload()
        }
        waitForPostAction()
        return toolResult(baseEnvelope("reload", true, "ok"))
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
                    mergeValue(baseEnvelope("wait_for_selector", true, "ok"), probe)
                        .put("selector", selector.take(240))
                        .put("waited_ms", (System.currentTimeMillis() - started).coerceAtLeast(0L))
                )
            }
            Thread.sleep(250L)
        } while (System.currentTimeMillis() < deadline)
        return toolResult(
            mergeValue(baseEnvelope("wait_for_selector", false, "not_found"), probe)
                .put("code", "ELEMENT_NOT_FOUND")
                .put("selector", selector.take(240))
                .put("state", state)
                .put("waited_ms", (System.currentTimeMillis() - started).coerceAtLeast(0L))
                .put("message", "等到超时，页面上没有满足「$state」的这条选择器")
                .put(
                    "next_step",
                    "超时不等于失败：页面可能还没加载完或换了结构。" +
                        "先 get_readable/find_elements 看清现在有什么，再决定是重等一次还是换目标。",
                )
        )
    }

    private fun targetFrom(args: JSONObject): BrowserTarget {
        val handle = refHandleFrom(args)
        val selector = handle?.selector ?: validatedSelector(args, required = false)
        val hasX = args.has("coordinate_x") && !args.isNull("coordinate_x")
        val hasY = args.has("coordinate_y") && !args.isNull("coordinate_y")
        if (hasX != hasY) {
            throw BrowserFailure("INVALID_ARGUMENT", "coordinate_x 与 coordinate_y 必须同时提供")
        }
        if (handle == null && selector == null && !hasX) {
            throw BrowserFailure("INVALID_ARGUMENT", "需要 ref、selector 或 coordinate_x/coordinate_y")
        }
        val x = if (hasX && handle == null) coordinateFrom(args, "coordinate_x") else null
        val y = if (hasY && handle == null) coordinateFrom(args, "coordinate_y") else null
        return BrowserTarget(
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

    private fun requirePage(): WebView {
        val view = ensureWebView()
        if (!snapshots.value.available || currentUrl.isBlank()) {
            throw BrowserFailure("NO_PAGE", "当前没有网页，请先调用 navigate")
        }
        throwIfInterrupted()
        return view
    }

    private fun waitForPostAction() {
        Thread.sleep(250L)
        val deadline = System.currentTimeMillis() + POST_ACTION_TIMEOUT_MS
        while (snapshots.value.isLoading && System.currentTimeMillis() < deadline) {
            throwIfInterrupted()
            Thread.sleep(100L)
        }
        if (snapshots.value.isLoading) {
            navigationGeneration.incrementAndGet()
            mainHandler.post { runCatching { webView?.stopLoading() } }
            throw BrowserFailure("ACTION_TIMEOUT", "网页操作后的页面加载超时", "timeout")
        }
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
                    setBackgroundColor(Color.WHITE)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // 代理浏览只该看网络页面：网页不能借 WebView 读本机私有目录或 content://。
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    // 兼容模式仍拦主动混合内容，只放行历史站点里的被动图片，避免整页打不开。
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    settings.safeBrowsingEnabled = true
                    settings.setSupportZoom(true)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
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
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(view, true)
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
                )
            )
        }
    }

    private fun layoutOffscreenOnMain(view: WebView) {
        if (view.width > 0 && view.height > 0) return
        val metrics = (appContext ?: return).resources.displayMetrics
        val width = metrics.widthPixels.coerceIn(720, OFFSCREEN_VIEWPORT_MAX_WIDTH)
        val height = metrics.heightPixels.coerceIn(1_280, OFFSCREEN_VIEWPORT_MAX_HEIGHT)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, width, height)
    }

    private fun destroyWebViewOnMain() {
        blobBridge?.closeAll()
        blobBridge = null
        val view = webView ?: return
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

    private fun evaluateObject(view: WebView, body: String): JSONObject {
        throwIfInterrupted()
        val epoch = activeOperationEpoch
        val future = CompletableFuture<String>()
        mainHandler.post {
            if (isDataClearing() || webView !== view || interrupted.get() || activeOperationEpoch != epoch || epoch == 0L) {
                future.completeExceptionally(BrowserFailure("CANCELLED", "操作已取消", "cancelled"))
            } else {
                runCatching {
                    view.evaluateJavascript(BrowserDomScripts.wrap(body)) { raw ->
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
        if (!envelope.optBoolean("ok", false)) throw scriptFailure(envelope.optString("error"))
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
            .put("message", message)
        if (hint.isNotBlank()) envelope.put("next_step", hint)
        return toolResult(envelope)
    }

    private fun publishSnapshotOnMain() {
        val view = webView
        val pageAvailable = view != null && currentUrl.isNotBlank()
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
        /**
         * 网页里的点击去哪儿由这里裁决：能在 WebView 里走的照常走，走不了的交出去。
         *
         * 交出去这一步只在页面真的挂在屏幕上时发生——用户自己点的链接该到系统应用去；
         * 而代理离屏浏览时，一个 `weixin:` 或 `intent:` 不该在用户的桌面上弹出别人的 App。
         */
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val url = request.url
            if (staysInView(url)) return false
            val scheme = url?.scheme?.lowercase(Locale.ROOT)
            if (scheme == "data" || scheme == "blob" || scheme == "filesystem") return true
            if (!request.isForMainFrame) return true
            return if (pageIsOnScreen()) handOffToSystem(url) else {
                setNavigationErrorOnMain("EXTERNAL_LINK_BLOCKED", "这个链接要打开外部应用，代理浏览时已拦下")
                true
            }
        }

        /** 证书有问题就停手。内置浏览器没有替用户批准自签证书的路径，用户也看不到"继续访问"。 */
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            runCatching { handler.cancel() }
            setNavigationErrorOnMain("SSL_ERROR", "网页证书有问题，已停止打开")
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            if (webView !== view) return
            // 旧页面留下的弹窗、选择器和全屏视图在新页面里没有归属：先替用户答掉。
            clearPagePromptsOnMain()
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

        /**
         * 脚本异常与控制台报错只留错误级别：页面跑不起来时，这是正文里唯一没有的解释。
         * 人类调试面板另存一份全量：用户要看的正是所有级别的输出。
         */
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            if (!closed) {
                val level = when (message.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> "error"
                    ConsoleMessage.MessageLevel.WARNING -> "warning"
                    ConsoleMessage.MessageLevel.DEBUG -> "debug"
                    ConsoleMessage.MessageLevel.TIP -> "tip"
                    else -> "log"
                }
                appendConsole(
                    level = level,
                    message = message.message().orEmpty(),
                    source = message.sourceId().orEmpty(),
                    line = message.lineNumber(),
                )
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    pageDiagnostics.recordConsoleError(
                        message = message.message().orEmpty(),
                        source = message.sourceId().orEmpty(),
                        line = message.lineNumber(),
                    )
                }
            }
            return false
        }

        override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean =
            askUser(view, BrowserJsDialogKind.Alert, url, message, null, result)

        override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean =
            askUser(view, BrowserJsDialogKind.Confirm, url, message, null, result)

        override fun onJsPrompt(
            view: WebView,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult,
        ): Boolean = askUser(view, BrowserJsDialogKind.Prompt, url, message, defaultValue, result)

        /**
         * 网页要用户上传文件。选择器是系统界面，只能出现在用户眼前，所以离屏时直接拒掉。
         */
        override fun onShowFileChooser(
            view: WebView,
            callback: ValueCallback<Array<Uri>>?,
            params: FileChooserParams?,
        ): Boolean {
            val receiver = callback ?: return false
            if (webView !== view || !pageIsOnScreen()) {
                runCatching { receiver.onReceiveValue(null) }
                return false
            }
            pendingFileCallback?.let { runCatching { it.onReceiveValue(null) } }
            pendingFileCallback = receiver
            mutableFilePicker.value = BrowserFilePicker(
                host = hostOf(view.url.orEmpty()),
                acceptTypes = params?.acceptTypes?.filter { it.isNotBlank() }.orEmpty(),
                multiple = params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE,
            )
            return true
        }

        /** 网页请求全屏——视频播放器几乎都走这里，不接住就只有"点了全屏没反应"。 */
        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (webView !== view || !pageIsOnScreen()) {
                runCatching { callback.onCustomViewHidden() }
                return
            }
            pendingFullscreenCallback?.let { runCatching { it.onCustomViewHidden() } }
            pendingFullscreenCallback = callback
            mutableFullscreen.value = view
        }

        override fun onHideCustomView() {
            pendingFullscreenCallback = null
            mutableFullscreen.value = null
        }

        /**
         * 网页弹窗只在页面挂到屏幕上时才交给用户回答；否则替页面答"取消"。
         *
         * 少了这个判断，代理离屏浏览时用户的主屏会凭空弹出别人网站的对话框。
         * 返回 true 是告诉 WebView"这件事我接了"，页面会一直等 [respondToJsDialog]。
         */
        private fun askUser(
            view: WebView,
            kind: BrowserJsDialogKind,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsResult,
        ): Boolean {
            if (webView !== view) {
                runCatching { result.cancel() }
                return false
            }
            if (!pageIsOnScreen()) {
                runCatching { result.cancel() }
                return false
            }
            pendingJsResult?.let { runCatching { it.cancel() } }
            pendingJsResult = result
            mutableJsDialog.value = BrowserJsDialog(
                kind = kind,
                host = hostOf(url.orEmpty()),
                message = message.orEmpty().boundedAt(MAX_PROMPT_MESSAGE_CHARS),
                defaultValue = defaultValue.orEmpty(),
            )
            return true
        }
    }

    private data class BrowserTarget(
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
        /** 页面加载预算：给的是整页可交互的时间，移动网络上重页面常超过 25 秒。 */
        private const val NAVIGATION_TIMEOUT_MS = 60_000L

        /** 单条页面脚本的执行预算；同一常数也用作主线程回调的等待上限。 */
        private const val JAVASCRIPT_TIMEOUT_MS = 20_000L

        /** 点击/输入之后等页面自己加载完的预算，通常对应一次整页导航。 */
        private const val POST_ACTION_TIMEOUT_MS = 20_000L
        private const val USER_ACTION_LOCK_WAIT_MS = 12_000L
        private const val OFFSCREEN_VIEWPORT_MAX_WIDTH = 1_280
        private const val OFFSCREEN_VIEWPORT_MAX_HEIGHT = 2_400
        private const val PREVIEW_MAX_WIDTH = 480
        private const val PREVIEW_MAX_HEIGHT = 900
        private const val PREVIEW_QUALITY = 60

        /** 网页弹窗文字进对话框前的长度上限：页面可以塞进几 KB，界面不该被它撑破。 */
        private const val MAX_PROMPT_MESSAGE_CHARS = 600

        /** 一次 find_elements 发一批句柄；攒到顶就丢最早一半，旧句柄随之按失效处理。 */
        private const val MAX_REF_HANDLES = 160

        /** 元素列表分页的偏移上限：按选择器命中数封顶，给一个够不着的墙就够了。 */
        private const val MAX_ELEMENT_OFFSET = 20_000
        private val WAIT_STATES = setOf("visible", "attached", "enabled")
        private const val DOWNLOAD_STATUS_LIMIT = 10
        private val SUPPORTED_ACTIONS = setOf(
            "navigate",
            "get_readable",
            "get_text",
            "find_elements",
            "click",
            "type",
            "scroll",
            "screenshot",
            "get_page_info",
            "go_back",
            "go_forward",
            "reload",
            "wait_for_selector",
            "console",
            "network",
            "network_body",
            "dom",
            "query",
            "act",
            "touch",
            "request",
            "eval",
            "media",
            "download",
            "download_status",
            "download_cancel",
        )

        /** 只属于 `browser_devtools` 的动作：`browser_use` 不接受这几个名字。 */
        private val DEVTOOLS_ACTIONS = setOf(
            "console", "network", "network_body", "dom", "query", "act", "touch", "request", "eval",
            "media", "download", "download_status", "download_cancel",
        )
    }

}
