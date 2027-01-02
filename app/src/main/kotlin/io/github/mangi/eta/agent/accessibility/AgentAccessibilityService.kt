package io.github.mangi.eta.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Point
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.mangi.eta.agent.device.ScrollAxis
import io.github.mangi.eta.agent.device.ScrollAmount
import io.github.mangi.eta.agent.device.ScrollDirection
import io.github.mangi.eta.agent.device.ScrollEvidence
import io.github.mangi.eta.agent.device.ScrollEvidenceContract
import io.github.mangi.eta.agent.device.ScrollMovementSource
import io.github.mangi.eta.agent.display.VirtualScreenCoordinator
import io.github.mangi.eta.agent.accessibility.AccessibilityScrollHeuristics.exposesOnlyOppositeAxis
import io.github.mangi.eta.core.AndroidAgentLogger
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import org.json.JSONObject

class AgentAccessibilityService : AccessibilityService() {

    private data class ScreenshotWindow(
        val id: Int,
        val layer: Int,
        val type: Int,
        val bounds: Rect,
        val active: Boolean,
        val focused: Boolean,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor: ExecutorService = SCREENSHOT_EXECUTOR
    private val windowChangeLock = ReentrantLock()
    private val windowChanged = windowChangeLock.newCondition()
    private val scrollEventLock = ReentrantLock()
    private val scrollEventArrived = scrollEventLock.newCondition()
    private val scrollActionLock = ReentrantLock()
    private var scrollEventSequence = 0L
    private val recentScrollSignals = ArrayDeque<ScrollSignal>()
    private val scrollEventObservationGate = ScrollEventObservationGate(
        uptimeMillis = SystemClock::uptimeMillis,
    )
    // 远端节点查询可能占住线程数秒；只保留一个最新候选，禁止滚动事件形成积压。
    private val scrollEventExecutor = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(SCROLL_EVENT_QUEUE_CAPACITY),
        { runnable ->
            Thread(runnable, "agent-scroll-event").apply { isDaemon = true }
        },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )
    private val windowContentGenerations = WindowContentGenerations()
    private val uiSettleGate = UiSettleGate()
    private val queryExecutor = AccessibilityQueryExecutor()
    @Volatile
    private var lastEmptyWindowKey: Pair<String, Int>? = null
    @Volatile
    private var serviceToken = SERVICE_TOKENS.incrementAndGet()

    /**
     * 逐窗口截图这一趟要把系统那道**全局**截图门占住一阵：一次 `observe_screen` 连着发好几扇窗，最长等两秒。
     *
     * 记"到什么时候为止"而不是计数器：计数器要在每一条提前返回和异常路径上配对收回，
     * 漏一次就永久误判成"门一直忙"，映射屏再也不会退回抓屏那条兜底——那正是兜底最不该静默失效的地方。
     * 时间戳到点自己失效，最坏只是观看页多让一帧。
     */
    @Volatile private var windowScreenshotBusyUntilMs = 0L

    /** 无障碍那道截图门此刻是不是被代理那头的合并截图占着；只用来给 [captureDisplayFrame] 分辨超时。 */
    internal val windowScreenshotBurstActive: Boolean
        get() = SystemClock.elapsedRealtime() <= windowScreenshotBusyUntilMs

    override fun onServiceConnected() {
        serviceToken = SERVICE_TOKENS.incrementAndGet()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearCurrentInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearCurrentInstance()
        scrollEventExecutor.shutdownNow()
        windowPruneExecutor.shutdownNow()
        queryExecutor.close()
        super.onDestroy()
    }

    private fun clearCurrentInstance() {
        if (instance === this) instance = null
        serviceToken = SERVICE_TOKENS.incrementAndGet()
        scrollEventObservationGate.clear()
        windowContentGenerations.clear()
        signalWindowChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        when (event?.eventType) {
            AccessibilityEvent.TYPE_WINDOWS_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (
                    event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                    event.windowChanges and AccessibilityEvent.WINDOWS_CHANGE_REMOVED != 0
                ) {
                    windowContentGenerations.remove(event.windowId)
                } else {
                    bumpWindowContentGeneration(event.windowId)
                }
                uiSettleGate.recordActivity()
                signalWindowChanged()
                markSettleChange(event.windowId)
            }
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                bumpWindowContentGeneration(event.windowId)
                uiSettleGate.recordActivity()
                observeScrollEvent(event)
            }
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> {
                bumpWindowContentGeneration(event.windowId)
                uiSettleGate.recordActivity()
            }
        }
    }

    private fun markSettleChange(windowId: Int) {
        if (windowId >= 0 && windowId == settleWindowId) contentChangeStamp.incrementAndGet()
    }

    override fun onInterrupt() = Unit

    /**
     * 代理此刻在操作哪块屏的根。
     *
     * 有 adb 建的虚拟屏时只认那块屏的树；那块屏此刻取不到树就返回 null，
     * **不回落到默认屏**——回落等于把动作打到用户正在看的屏幕上，
     * 而调用方拿到 null 会按「窗口不可访问」重试或改走截图路径。
     * 没有虚拟屏时沿用 `rootInActiveWindow`，行为与今天一致。
     */
    private fun activeRoot(): AccessibilityNodeInfo? {
        val display = AgentDisplayTarget.find(this) ?: return rootInActiveWindow
        return AgentDisplayTarget.rootIn(this, display.displayId)
    }

    /** 快照校验必须回到取它的那块屏：副屏快照的 windowId 永远对不上默认屏的活动窗口。 */
    private fun rootForDisplay(displayId: Int): AccessibilityNodeInfo? =
        if (displayId == Display.DEFAULT_DISPLAY) {
            rootInActiveWindow
        } else {
            AgentDisplayTarget.rootIn(this, displayId)
        }

    /** 代理此刻的目标屏 id；没有虚拟屏就是默认屏。 */
    private fun activeDisplayId(): Int {
        AgentDisplayTarget.find(this)?.let { return it.displayId }
        if (!VirtualScreenCoordinator.isFeatureEnabled()) return Display.DEFAULT_DISPLAY
        val tracked = VirtualScreenCoordinator.displayState.value
        val visible = AgentDisplayTarget.peek(this)
        if (tracked?.parked == true && visible?.displayId == tracked.displayId) {
            return Display.DEFAULT_DISPLAY
        }
        return -1
    }

    /**
     * 一次观察只查询目标显示屏，窗口、包名与节点来自同一次选窗。
     * 节点动作必须传回同一快照实例，避免其他运行或 wait_for_text 改写 index 含义。
     */
    fun observeNodeSnapshot(
        maxNodes: Int,
        displayId: Int = android.view.Display.DEFAULT_DISPLAY,
        includeNodes: Boolean = true,
        timeoutMillis: Long = 3_000L,
    ): NodeSnapshotObservation {
        if (instance !== this) return NodeSnapshotObservation(NodeSnapshotStatus.SERVICE_UNAVAILABLE)
        // 同步 API 仅供 Runtime 工作线程使用，不能把等待后台 Binder 重新带回主线程。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return NodeSnapshotObservation(NodeSnapshotStatus.BUSY)
        }
        val connectionToken = serviceToken
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + timeoutMillis.coerceIn(1L, 3_000L)
        val retryDeadline = minOf(deadline, startedAt + 850L)
        while (true) {
            val result = queryExecutor.query(
                (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(1L),
                isActive = { instance === this && connectionToken == serviceToken },
            ) {
                captureNodeObservationOnce(maxNodes, displayId, includeNodes, connectionToken)
            }
            val observation = when (result) {
                is AccessibilityQueryExecutor.Result.Completed -> result.value
                is AccessibilityQueryExecutor.Result.Failed -> {
                    AndroidAgentLogger.warnThrottled("accessibility_query") {
                        "Agent accessibility action=observe_tree outcome=query_failed " +
                            "error=${result.error.javaClass.simpleName}"
                    }
                    NodeSnapshotObservation(NodeSnapshotStatus.QUERY_FAILED)
                }
                AccessibilityQueryExecutor.Result.Busy -> NodeSnapshotObservation(NodeSnapshotStatus.BUSY)
                AccessibilityQueryExecutor.Result.TimedOut -> NodeSnapshotObservation(NodeSnapshotStatus.TIMEOUT)
                AccessibilityQueryExecutor.Result.Closed -> NodeSnapshotObservation(NodeSnapshotStatus.SERVICE_UNAVAILABLE)
            }
            if (Thread.currentThread().isInterrupted) return NodeSnapshotObservation(NodeSnapshotStatus.TIMEOUT)
            if (instance !== this || connectionToken != serviceToken) {
                return NodeSnapshotObservation(NodeSnapshotStatus.SERVICE_UNAVAILABLE)
            }
            val observedKey = observation.window?.let { w ->
                w.packageName?.takeIf(String::isNotBlank)?.let { pkg -> pkg to w.windowId }
            }
            val repeatEmptySameWindow = observation.status == NodeSnapshotStatus.EMPTY &&
                observedKey != null &&
                observedKey == lastEmptyWindowKey
            if (observation.status == NodeSnapshotStatus.EMPTY) {
                lastEmptyWindowKey = observedKey
            } else if (observation.status == NodeSnapshotStatus.AVAILABLE) {
                lastEmptyWindowKey = null
            }
            val retryable = observation.status == NodeSnapshotStatus.NO_WINDOW ||
                observation.status == NodeSnapshotStatus.ROOT_UNAVAILABLE ||
                (observation.status == NodeSnapshotStatus.EMPTY && !repeatEmptySameWindow)
            val remaining = retryDeadline - SystemClock.elapsedRealtime()
            if (!includeNodes || displayId == android.view.Display.DEFAULT_DISPLAY || !retryable || remaining <= 0L) {
                return observation
            }
            try {
                Thread.sleep(minOf(120L, remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return NodeSnapshotObservation(NodeSnapshotStatus.TIMEOUT)
            }
        }
    }

    fun captureNodeSnapshot(
        maxNodes: Int,
        displayId: Int = activeDisplayId(),
    ): NodeSnapshot? = observeNodeSnapshot(maxNodes, displayId).snapshot

    private fun captureNodeObservationOnce(
        maxNodes: Int,
        displayId: Int,
        includeNodes: Boolean,
        connectionToken: Long,
    ): NodeSnapshotObservation {
        val startedAt = SystemClock.elapsedRealtime()
        val window = selectedWindowOnDisplay(displayId)
            ?: return NodeSnapshotObservation(NodeSnapshotStatus.NO_WINDOW)
        queryExecutor.ensureActive()
        val root = window.root
        queryExecutor.ensureActive()
        val observedWindow = ObservedWindow(
            packageName = root?.packageName?.toString()?.takeIf(String::isNotBlank),
            windowId = window.id,
            displayId = displayId,
            focused = window.isFocused,
            active = window.isActive,
        )
        if (root == null) return NodeSnapshotObservation(NodeSnapshotStatus.ROOT_UNAVAILABLE, window = observedWindow)
        if (!includeNodes) return NodeSnapshotObservation(NodeSnapshotStatus.AVAILABLE, window = observedWindow)
        val contentGeneration = windowContentGeneration(root.windowId)
        val nodeLimit = maxNodes.coerceIn(1, 120)
        val indexedNodes = mutableListOf<IndexedNode>()
        val traversal = NodeTraversalState(
            maxVisitedNodes = (nodeLimit * UI_TREE_VISIT_MULTIPLIER)
                .coerceIn(MIN_UI_TREE_VISITED_NODES, MAX_UI_TREE_VISITED_NODES),
        )
        val screenBounds = displaySize(displayId)?.let { (w, h) -> Rect(0, 0, w, h) }
        AccessibilityNodeTreeCollector.collectNodes(
            node = root,
            out = indexedNodes,
            maxNodes = nodeLimit,
            depth = 0,
            traversal = traversal,
            ensureActive = queryExecutor::ensureActive,
            screenBounds = screenBounds,
        )
        // 同一块屏上还可能有别的应用窗口（分屏的另一半、弹窗、浮层）。主窗口没占满额度时把它们也并进来，
        // 模型才能看到"叠在界面上但不在活动窗口里"的内容。输入法、无障碍浮层与状态栏/导航栏不在此列：
        // 前者不是任务目标，后者每一屏都在，并进来只会给每次观察加一堆时钟与电量噪音。
        if (!traversal.truncated && indexedNodes.size < nodeLimit) {
            mergeOtherWindowNodes(displayId, window.id, indexedNodes, nodeLimit, traversal)
        }
        val snapshot = NodeSnapshot(
            id = "o${SNAPSHOT_IDS.incrementAndGet()}",
            serviceToken = connectionToken,
            packageName = root.packageName?.toString().orEmpty(),
            windowId = root.windowId,
            contentGeneration = contentGeneration,
            capturedAtElapsedMs = startedAt,
            truncated = traversal.truncated,
            indexedNodes = indexedNodes.toList(),
            displayId = displayId,
        )
        AndroidAgentLogger.debug {
            "Agent accessibility action=observe_tree observation=${snapshot.id} " +
                "display=$displayId nodes=${snapshot.nodes.size} visited=${traversal.visitedNodes} " +
                "truncated=${traversal.truncated} elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
        }
        return NodeSnapshotObservation(
            status = if (snapshot.nodes.isEmpty()) NodeSnapshotStatus.EMPTY else NodeSnapshotStatus.AVAILABLE,
            snapshot = snapshot,
            window = observedWindow,
        )
    }

    /** 临时查询不发布任何全局节点状态，适用于 wait_for_text。 */
    fun queryNodes(
        maxNodes: Int,
        displayId: Int = activeDisplayId(),
    ): List<UiNode> = captureNodeSnapshot(maxNodes, displayId)?.nodes.orEmpty()

    fun currentPackageName(displayId: Int = activeDisplayId()): String? =
        observeNodeSnapshot(maxNodes = 1, displayId = displayId, includeNodes = false).window?.packageName

    /** 这一下动作落在哪个窗口上；静默等待只认这个窗口，别的屏动得再欢也不算。 */
    fun activeWindowIdForSettle(): Int = runCatching { activeRoot()?.windowId ?: -1 }.getOrDefault(-1)

    /**
     * 等到 [windowId] 的内容先变过、再静默下来，最多等 [maxMillis]（上限与旧的固定睡眠一致）。
     * 返回是否真看到变化：没看到就按旧定额等满，宁可慢一点，也不能在界面还没动时就交卷。
     */
    fun awaitContentQuiet(windowId: Int, maxMillis: Long): Boolean {
        settleWindowId = windowId
        try {
            val startedAt = SystemClock.elapsedRealtime()
            var lastStamp = contentChangeStamp.get()
            var lastChangeAt = startedAt
            var sawChange = false
            while (true) {
                val now = SystemClock.elapsedRealtime()
                if (now - startedAt >= maxMillis) return sawChange
                val stamp = contentChangeStamp.get()
                if (stamp != lastStamp) {
                    lastStamp = stamp
                    lastChangeAt = now
                    sawChange = true
                }
                if (
                    sawChange &&
                    now - startedAt >= SETTLE_MIN_WAIT_MS &&
                    now - lastChangeAt >= SETTLE_QUIET_GAP_MS
                ) {
                    return true
                }
                Thread.sleep(SETTLE_POLL_MS)
            }
        } finally {
            settleWindowId = -1
        }
    }

    /**
     * 代理此刻那块屏的像素尺寸。截图与坐标换算都按这块屏来，
     * 因为虚拟屏的分辨率与默认屏可以不同；没有虚拟屏时就是默认屏，与今天一致。
     */
    fun displaySize(displayId: Int = activeDisplayId()): Pair<Int, Int>? = runCatching {
        if (displayId != android.view.Display.DEFAULT_DISPLAY) {
            val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
            val targetDisplay = dm?.getDisplay(displayId)
            if (targetDisplay != null) {
                val point = Point()
                @Suppress("DEPRECATION")
                targetDisplay.getRealSize(point)
                if (point.x > 0 && point.y > 0) return@runCatching point.x to point.y
            }
        }
        AgentDisplayTarget.find(this)?.let { target -> AgentDisplayTarget.size(target) } ?: run {
            val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val point = Point()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealSize(point)
            if (point.x > 0 && point.y > 0) point.x to point.y else null
        }
    }.getOrNull()

    private fun candidateWindowsOnDisplay(displayId: Int): List<AccessibilityWindowInfo> {
        val comparator = if (displayId == android.view.Display.DEFAULT_DISPLAY) {
            // 物理主屏优先选择真正持有焦点或活跃的窗口，防止应用弹出的非获焦高 layer 空壳浮层遮蔽主窗口。
            compareByDescending<AccessibilityWindowInfo> { it.isFocused || it.isActive }
                .thenByDescending { it.layer }
        } else {
            // 后台虚拟屏不会抢全局焦点，以窗口层级为先。
            compareByDescending<AccessibilityWindowInfo> { it.layer }
                .thenByDescending { it.isFocused || it.isActive }
        }
        return windowsOnAllDisplays.get(displayId).orEmpty()
            .asSequence()
            .filter { window ->
                window.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                    window.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    (window.type == AccessibilityWindowInfo.TYPE_APPLICATION || window.isFocused || window.isActive)
            }
            .sortedWith(comparator)
            .toList()
    }

    private fun selectedWindowOnDisplay(displayId: Int): AccessibilityWindowInfo? =
        candidateWindowsOnDisplay(displayId).firstOrNull()

    private fun activeRootOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        val window = selectedWindowOnDisplay(displayId) ?: return null
        queryExecutor.ensureActive()
        return window.root
    }

    /**
     * 只看代理正在操作的那块屏：一次运行不许跨屏，主屏上还有一个同名窗口
     * 不代表副屏上的那个还活着，反之亦然。
     */
    internal fun packageWindowVisibility(packageName: String): PackageWindowVisibility =
        runAccessibilityQuery {
            var inspectedRoot = false
            var hasUnknownRelevantWindow = false
            val displayWindows = windowsOnAllDisplays.get(activeDisplayId()).orEmpty()
            for (window in displayWindows) {
                queryExecutor.ensureActive()
                val root = window.root
                if (root == null) {
                    if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION || window.isActive || window.isFocused) {
                        hasUnknownRelevantWindow = true
                    }
                    continue
                }
                inspectedRoot = true
                if (root.packageName?.toString() == packageName) {
                    return@runAccessibilityQuery PackageWindowVisibility.VISIBLE
                }
            }
            if (inspectedRoot && !hasUnknownRelevantWindow) PackageWindowVisibility.GONE else PackageWindowVisibility.UNKNOWN
        } ?: PackageWindowVisibility.UNKNOWN

    /**
     * BACK 只表示系统接收了退出动作；浮窗通常还会执行退出动画。
     * 等待目标包窗口真正消失并稳定两个采样周期，避免下一步截图抢在 removeView 之前执行。
     */
    fun awaitPackageWindowGone(
        packageName: String,
        timeoutMillis: Long = 1_000L,
        minimumWaitMillis: Long = 160L,
        stableMillis: Long = 80L,
    ): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return false
        }
        val startedAt = SystemClock.elapsedRealtime()
        val deadline = startedAt + timeoutMillis.coerceIn(200L, 2_000L)
        var absentSince = 0L
        do {
            val now = SystemClock.elapsedRealtime()
            when (packageWindowVisibility(packageName)) {
                PackageWindowVisibility.VISIBLE,
                PackageWindowVisibility.UNKNOWN -> absentSince = 0L
                PackageWindowVisibility.GONE -> {
                    if (absentSince == 0L) absentSince = now
                    if (
                        now - startedAt >= minimumWaitMillis &&
                        now - absentSince >= stableMillis
                    ) {
                        return true
                    }
                }
            }
            val remainingMillis = deadline - SystemClock.elapsedRealtime()
            if (remainingMillis > 0L) {
                awaitWindowChanged(remainingMillis.coerceAtMost(WINDOW_POLL_FALLBACK_MS))
            }
        } while (SystemClock.elapsedRealtime() < deadline)
        return false
    }

    internal fun currentUiActivitySequence(): Long = uiSettleGate.currentSequence()

    internal fun awaitUiSettle(sinceSequence: Long, tool: String): Long {
        if (Looper.myLooper() == Looper.getMainLooper()) return 0L
        return uiSettleGate.awaitSettled(sinceSequence, UiSettleProfile.forTool(tool))
    }

    private fun signalWindowChanged() {
        windowChangeLock.lock()
        try {
            windowChanged.signalAll()
        } finally {
            windowChangeLock.unlock()
        }
    }

    private fun awaitWindowChanged(timeoutMillis: Long) {
        windowChangeLock.lock()
        try {
            windowChanged.await(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            windowChangeLock.unlock()
        }
    }

    private fun observeScrollEvent(event: AccessibilityEvent) {
        scrollEventObservationGate.withMatchingObservation(
            packageName = event.packageName?.toString().orEmpty(),
            windowId = event.windowId,
            eventTimeMillis = event.eventTime,
        ) { observation ->
            // 系统可能在滚动后清掉节点缓存，source 必须复制事件后在后台解析。
            val eventCopy = try {
                AccessibilityEvent(event)
            } catch (error: RuntimeException) {
                AndroidAgentLogger.warnThrottled("scroll_event_copy") {
                    "Agent accessibility action=observe_scroll_event " +
                        "outcome=copy_failed error=${error.javaClass.simpleName}"
                }
                return@withMatchingObservation
            }
            scrollEventExecutor.execute {
                if (!scrollEventObservationGate.isActive(observation)) return@execute
                val signal = resolveScrollSignal(eventCopy) ?: return@execute
                if (scrollEventObservationGate.isActive(observation)) {
                    recordScrollSignal(signal)
                }
            }
        }
    }

    private fun resolveScrollSignal(event: AccessibilityEvent): ScrollSignal? {
        val source = try {
            event.getSource(0)
        } catch (error: RuntimeException) {
            AndroidAgentLogger.warnThrottled("scroll_event_source") {
                "Agent accessibility action=resolve_scroll_event " +
                    "outcome=source_failed error=${error.javaClass.simpleName}"
            }
            null
        } ?: return null
        return ScrollSignal(
            sequence = 0L,
            packageName = event.packageName?.toString().orEmpty(),
            windowId = event.windowId,
            deltaX = event.scrollDeltaX,
            deltaY = event.scrollDeltaY,
            scrollX = event.scrollX,
            scrollY = event.scrollY,
            maxScrollX = event.maxScrollX,
            maxScrollY = event.maxScrollY,
            fromIndex = event.fromIndex,
            toIndex = event.toIndex,
            sourceUniqueId = source.uniqueId.orEmpty(),
            sourceViewId = source.viewIdResourceName.orEmpty(),
            sourceClassName = source.className?.toString().orEmpty(),
            sourceBounds = source.boundsInScreenRect(),
        )
    }

    private fun recordScrollSignal(signal: ScrollSignal) {
        scrollEventLock.lock()
        try {
            scrollEventSequence++
            recentScrollSignals.addLast(signal.copy(sequence = scrollEventSequence))
            while (recentScrollSignals.size > MAX_SCROLL_SIGNALS) {
                recentScrollSignals.removeFirst()
            }
            scrollEventArrived.signalAll()
        } finally {
            scrollEventLock.unlock()
        }
    }

    private fun bumpWindowContentGeneration(windowId: Int) {
        if (windowId >= 0) windowContentGenerations.advance(windowId)
    }

    private fun windowContentGeneration(windowId: Int): Long = windowContentGenerations.current(windowId)

    /**
     * 只保留系统里仍然存在的窗口：窗口号会被复用，留着上一世窗口的代号会让回退截图的稳定 id 命中旧内容。
     *
     * 这一步绝不能留在 `onAccessibilityEvent` 里做。无障碍回调跑在 App 主线程上，而取全部窗口是一次
     * 同步 binder 调用；2026-10-27 23:02 的 `data_app_anr` 里主线程（tid=1）正停在
     * `pruneWindowContentGenerations → AgentDisplayTarget.allWindows → IPCThreadState::transact`，
     * 键盘事件等了 5001 ms 没被处理，Input dispatching timed out，进程被系统按错误杀掉，
     * 正在跑的那轮 Agent 一起没了。窗口状态事件是最高频的几种事件之一，所以这里只把执行挪出主线程，
     * 触发条件一条不改：有窗口事件就发一次修剪，同一时刻最多排一次队（还没跑完时后来的事件不必各排一遍，
     * 排队那次看到的已经是最新窗口状态）。不限频、不降级，修剪的覆盖范围与挪线程之前完全一致。
     */
    private fun requestWindowContentPrune() {
        if (windowContentGenerations.isEmpty() || !windowPrunePending.compareAndSet(false, true)) return
        val submitted =
            runCatching {
                windowPruneExecutor.execute {
                    windowPrunePending.set(false)
                    pruneWindowContentGenerations()
                }
            }.isSuccess
        if (!submitted) windowPrunePending.set(false)
    }

    private fun pruneWindowContentGenerations() {
        val windows = AgentDisplayTarget.allWindows(this)
        try {
            windowContentGenerations.retainAll(windows.mapTo(hashSetOf()) { window -> window.id })
        } finally {
            windows.forEach { window -> runCatching { window.recycle() } }
        }
    }

    private fun <T> runAccessibilityQuery(block: () -> T): T? {
        if (instance !== this || Looper.myLooper() == Looper.getMainLooper()) return null
        val connectionToken = serviceToken
        return when (val result = queryExecutor.query(
            MAIN_SYNC_TIMEOUT_SECONDS * 1_000L,
            isActive = { instance === this && connectionToken == serviceToken },
            block = block,
        )) {
            is AccessibilityQueryExecutor.Result.Completed ->
                result.value.takeIf { instance === this && connectionToken == serviceToken && !Thread.currentThread().isInterrupted }
            is AccessibilityQueryExecutor.Result.Failed -> {
                AndroidAgentLogger.warnThrottled("accessibility_query") {
                    "Agent accessibility action=query outcome=failed error=${result.error.javaClass.simpleName}"
                }
                null
            }
            else -> null
        }
    }

    private fun currentScrollEventSequence(): Long {
        scrollEventLock.lock()
        return try {
            scrollEventSequence
        } finally {
            scrollEventLock.unlock()
        }
    }

    private fun awaitScrollSignal(
        afterSequence: Long,
        packageName: String,
        windowId: Int,
        targetIdentity: ScrollTargetIdentity,
        timeoutMillis: Long,
        allowDescendantMatch: Boolean = false,
        axis: ScrollAxis? = null,
    ): ScrollSignal? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        scrollEventLock.lock()
        try {
            while (true) {
                val signal = recentScrollSignals.firstOrNull { candidate ->
                    candidate.sequence > afterSequence &&
                        candidate.windowId == windowId &&
                        candidate.packageName == packageName &&
                        candidate.matchesTarget(
                            target = targetIdentity,
                            allowDescendantMatch = allowDescendantMatch,
                            axis = axis,
                        )
                }
                if (
                    signal != null
                ) {
                    return signal
                }
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining <= 0L) return null
                try {
                    scrollEventArrived.await(remaining, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
        } finally {
            scrollEventLock.unlock()
        }
    }

    fun clickNode(
        snapshot: NodeSnapshot,
        index: Int,
        onDispatch: ((Rect) -> Unit)? = null,
    ): NodeActionResult =
        withValidatedIndexedNode(snapshot, index) { indexed ->
            val node = indexed.node
            val actionable = indexed.clickTarget?.resolveFor(node)
            if (indexed.clickTarget != null && actionable == null) {
                NodeActionResult.failure(
                    "STALE_ACTION_TARGET",
                    "节点的可点击目标已经变化，请重新观察屏幕",
                )
            } else if (actionable != null) {
                val targetBounds = clippedNodeBounds(node, snapshot.displayId).takeUnless(Rect::isEmpty)
                    ?: clippedNodeBounds(actionable, snapshot.displayId)
                if (!targetBounds.isEmpty) onDispatch?.invoke(targetBounds)
                when (performNodeAction(actionable, AccessibilityNodeInfo.ACTION_CLICK, connectionToken = snapshot.serviceToken)) {
                    ActionDispatch.ACCEPTED -> NodeActionResult.success(method = "ACTION_CLICK")
                    ActionDispatch.REJECTED ->
                        NodeActionResult.failure("ACTION_FAILED", "目标节点拒绝点击动作")
                    ActionDispatch.NOT_DISPATCHED -> NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍动作未派发，请重新观察屏幕")
                    ActionDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
                }
            } else {
                val bounds = clippedNodeBounds(node, snapshot.displayId)
                if (bounds.isEmpty) {
                    NodeActionResult.failure("INVALID_NODE_BOUNDS", "目标节点没有可点击区域")
                } else {
                    onDispatch?.invoke(bounds)
                    gestureTapOnConnection(
                        bounds.centerX().toFloat(), bounds.centerY().toFloat(), 50L, snapshot.displayId, snapshot.serviceToken,
                    )
                }
            }
        }.also { result ->
            AndroidAgentLogger.info(
                "Agent node action=tap_element observation=${snapshot.id} index=$index " +
                    "display=${snapshot.displayId} window=${snapshot.windowId} ok=${result.ok} " +
                    "method=${result.method.ifBlank { "-" }} code=${result.code.ifBlank { "-" }}",
            )
        }

    fun longClickNode(
        snapshot: NodeSnapshot,
        index: Int,
        durationMs: Long,
        onDispatch: ((bounds: Rect, visualHoldMs: Int) -> Unit)? = null,
    ): NodeActionResult = withValidatedIndexedNode(snapshot, index) { indexed ->
        val node = indexed.node
        val actionable = indexed.longClickTarget?.resolveFor(node)
        if (indexed.longClickTarget != null && actionable == null) {
            NodeActionResult.failure(
                "STALE_ACTION_TARGET",
                "节点的可长按目标已经变化，请重新观察屏幕",
            )
        } else if (actionable != null) {
            val targetBounds = clippedNodeBounds(node, snapshot.displayId).takeUnless(Rect::isEmpty)
                ?: clippedNodeBounds(actionable, snapshot.displayId)
            if (!targetBounds.isEmpty) onDispatch?.invoke(targetBounds, NODE_LONG_PRESS_VISUAL_MS)
            when (performNodeAction(actionable, AccessibilityNodeInfo.ACTION_LONG_CLICK, connectionToken = snapshot.serviceToken)) {
                ActionDispatch.ACCEPTED -> NodeActionResult.success(method = "ACTION_LONG_CLICK")
                ActionDispatch.REJECTED ->
                    NodeActionResult.failure("ACTION_FAILED", "目标节点拒绝长按动作")
                ActionDispatch.NOT_DISPATCHED -> NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍动作未派发，请重新观察屏幕")
                ActionDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
            }
        } else {
            val bounds = clippedNodeBounds(node, snapshot.displayId)
            if (bounds.isEmpty) {
                NodeActionResult.failure("INVALID_NODE_BOUNDS", "目标节点没有可长按区域")
            } else {
                val clampedMs = durationMs.coerceIn(300L, 3_000L)
                onDispatch?.invoke(bounds, clampedMs.toInt())
                gestureTapOnConnection(
                    bounds.centerX().toFloat(),
                    bounds.centerY().toFloat(),
                    durationMs = clampedMs,
                    displayId = snapshot.displayId,
                    connectionToken = snapshot.serviceToken,
                ).let { result ->
                    if (result.ok) result.copy(method = "GESTURE_LONG_PRESS") else result
                }
            }
        }
    }

    internal data class ScrollVisualHint(
        val startX: Int,
        val startY: Int,
        val endX: Int,
        val endY: Int,
        val durationMs: Int,
        val isNodeAction: Boolean,
    )

    internal fun scrollNode(
        snapshot: NodeSnapshot,
        index: Int,
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        onScrollDispatch: ((ScrollVisualHint) -> Unit)? = null,
    ): ScrollActionResult {
        val validation = runAccessibilityQuery {
            validateNode(snapshot, index, scope = NodeValidationScope.SCROLL_CONTAINER)
        }
            ?: return ScrollActionResult.failure(
                direction = direction,
                code = "SERVICE_TIMEOUT",
                message = "无障碍节点查询未完成",
                targetIndex = index,
            )
        val validationNode = when (validation) {
            is NodeValidation.Invalid -> return ScrollActionResult.failure(
                direction = direction,
                code = validation.result.code,
                message = validation.result.message,
                targetIndex = index,
            )
            is NodeValidation.Valid -> validation.indexedNode
        }
        val scrollable = validationNode.scrollTarget?.resolveFor(validationNode.node)
        if (validationNode.scrollTarget != null && scrollable == null) {
            return ScrollActionResult.failure(
                direction = direction,
                code = "STALE_ACTION_TARGET",
                message = "节点的滚动容器已经变化，请重新观察屏幕",
                targetIndex = index,
            )
        }
        scrollable ?: return ScrollActionResult.failure(
            direction = direction,
            code = "NOT_SCROLLABLE",
            message = "指定节点及其父节点不可滚动",
            targetIndex = index,
        )
        return executeScroll(
            scrollable,
            direction,
            targetIndex = index,
            amount = amount,
            displayId = snapshot.displayId,
            connectionToken = snapshot.serviceToken,
            onScrollDispatch = onScrollDispatch,
        )
    }

    internal fun scrollCurrent(
        direction: ScrollDirection,
        amount: ScrollAmount = ScrollAmount.PAGE,
        displayId: Int = android.view.Display.DEFAULT_DISPLAY,
        onScrollDispatch: ((ScrollVisualHint) -> Unit)? = null,
    ): ScrollActionResult {
        val connectionToken = serviceToken
        val target = runAccessibilityQuery {
            activeRootOnDisplay(displayId)?.let { root ->
                AccessibilityScrollHeuristics.findBestScrollableNode(
                    root = root,
                    direction = direction,
                    ensureActive = queryExecutor::ensureActive,
                    clippedBounds = { node -> clippedNodeBounds(node, displayId) },
                )
            }
        } ?: return ScrollActionResult.failure(
            direction = direction,
            code = "NO_ACTIVE_WINDOW",
            message = "当前活动窗口不可访问",
        )
        return executeScroll(
            target,
            direction,
            targetIndex = null,
            amount = amount,
            displayId = displayId,
            connectionToken = connectionToken,
            onScrollDispatch = onScrollDispatch,
        )
    }

    private fun executeScroll(
        target: AccessibilityNodeInfo,
        direction: ScrollDirection,
        targetIndex: Int?,
        amount: ScrollAmount,
        displayId: Int = activeDisplayId(),
        connectionToken: Long,
        onScrollDispatch: ((ScrollVisualHint) -> Unit)? = null,
    ): ScrollActionResult = scrollActionLock.withLock {
        if (instance !== this || connectionToken != serviceToken) {
            return ScrollActionResult.failure(direction, "SERVICE_RECONNECTED", "无障碍连接已变化，请重新观察屏幕")
        }
        val startedAt = SystemClock.elapsedRealtime()
        val refreshed = runAccessibilityQuery { target.refresh() } == true
        if (!refreshed || !target.isVisibleToUser || !target.isEnabled) {
            return ScrollActionResult.failure(
                direction = direction,
                code = "STALE_NODE",
                message = "滚动目标已经失效，请重新观察屏幕",
                targetIndex = targetIndex,
            )
        }
        if (target.exposesOnlyOppositeAxis(direction)) {
            return ScrollActionResult.failure(
                direction = direction,
                code = "AXIS_MISMATCH",
                message = "目标只支持另一滚动轴；为避免误触侧滑，本次未执行任何动作",
                targetIndex = targetIndex,
                elapsedMs = SystemClock.elapsedRealtime() - startedAt,
            )
        }
        val packageName = target.packageName?.toString().orEmpty()
        val windowId = target.windowId
        val beforeAnchors = AccessibilityScrollHeuristics.scrollContentAnchors(target, queryExecutor::ensureActive)
        val targetIdentity = ScrollTargetIdentity.from(target)
        val beforeSequence = currentScrollEventSequence()
        // 节点滚动动作固定翻约一屏；小幅滚动只能用手势控制位移。
        val method = if (amount == ScrollAmount.PAGE) AccessibilityScrollHeuristics.chooseScrollMethod(target, direction) else null
        var methodName = method?.name.orEmpty()
        return withScrollEventObservation(packageName, windowId) {
            val nodeDispatch = method?.let { selected ->
                performNodeAction(target, selected.actionId, selected.args, connectionToken)
            }
            if (nodeDispatch == ActionDispatch.NOT_DISPATCHED) {
                return ScrollActionResult.failure(direction, "SERVICE_TIMEOUT", "滚动动作未派发，请重新观察屏幕")
            }
            if (nodeDispatch == ActionDispatch.OUTCOME_UNKNOWN) {
                return ScrollActionResult.failure(
                    direction = direction,
                    code = "ACTION_OUTCOME_UNKNOWN",
                    message = "滚动动作可能已提交，但系统未在时限内返回结果；请先重新观察，避免重复滚动",
                    method = methodName,
                    targetIndex = targetIndex,
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }
            var accepted = nodeDispatch == ActionDispatch.ACCEPTED
            if (accepted && onScrollDispatch != null) {
                val bounds = clippedNodeBounds(target, displayId)
                direction.gestureWithin(bounds, ScrollAmount.PAGE)?.let { visualGesture ->
                    // 节点动作翻页采用容器居中略收拢的轨迹，既直观又不贴到屏幕上下边缘。
                    val startX = (visualGesture.start.x * 0.85f + visualGesture.end.x * 0.15f).toInt()
                    val startY = (visualGesture.start.y * 0.85f + visualGesture.end.y * 0.15f).toInt()
                    val endX = (visualGesture.start.x * 0.15f + visualGesture.end.x * 0.85f).toInt()
                    val endY = (visualGesture.start.y * 0.15f + visualGesture.end.y * 0.85f).toInt()
                    onScrollDispatch(
                        ScrollVisualHint(
                            startX = startX,
                            startY = startY,
                            endX = endX,
                            endY = endY,
                            durationMs = NODE_SCROLL_VISUAL_MS,
                            isNodeAction = true,
                        ),
                    )
                }
            }

            if (!accepted) {
                val boundaryBeforeGesture = runAccessibilityQuery {
                    target.refresh() && AccessibilityScrollHeuristics.isAtScrollBoundary(target, direction)
                } == true
                if (boundaryBeforeGesture) {
                    return ScrollActionResult.boundary(
                        direction = direction,
                        method = methodName,
                        targetIndex = targetIndex,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    )
                }
                val bounds = scrollSafeBounds(target, displayId)
                val gesture = direction.gestureWithin(bounds, amount)
                    ?: return ScrollActionResult.failure(
                        direction = direction,
                        code = "INVALID_NODE_BOUNDS",
                        message = "滚动目标没有足够的可用区域",
                        targetIndex = targetIndex,
                    )
                methodName = "GESTURE_SWIPE"
                onScrollDispatch?.invoke(
                    ScrollVisualHint(
                        startX = gesture.start.x,
                        startY = gesture.start.y,
                        endX = gesture.end.x,
                        endY = gesture.end.y,
                        durationMs = SCROLL_GESTURE_DURATION_MS.toInt(),
                        isNodeAction = false,
                    ),
                )
                val gestureResult = gestureSwipeOnConnection(
                    gesture.start.x.toFloat(),
                    gesture.start.y.toFloat(),
                    gesture.end.x.toFloat(),
                    gesture.end.y.toFloat(),
                    SCROLL_GESTURE_DURATION_MS,
                    displayId = displayId,
                    connectionToken = connectionToken,
                )
                if (!gestureResult.ok) {
                    return ScrollActionResult.failure(
                        direction = direction,
                        code = gestureResult.code,
                        message = gestureResult.message,
                        method = methodName,
                        targetIndex = targetIndex,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    )
                }
                accepted = true
            }
            if (!accepted) {
                val boundary = runAccessibilityQuery {
                    target.refresh() && AccessibilityScrollHeuristics.isAtScrollBoundary(target, direction)
                } == true
                if (boundary) {
                    return ScrollActionResult.boundary(
                        direction = direction,
                        method = methodName,
                        targetIndex = targetIndex,
                        elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                    )
                }
                return ScrollActionResult.failure(
                    direction = direction,
                    code = "ACTION_FAILED",
                    message = "系统拒绝滚动动作",
                    method = methodName,
                    targetIndex = targetIndex,
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }

            val signal = awaitScrollSignal(
                afterSequence = beforeSequence,
                packageName = packageName,
                windowId = windowId,
                targetIdentity = targetIdentity,
                timeoutMillis = SCROLL_VERIFY_TIMEOUT_MS,
                allowDescendantMatch = methodName == "GESTURE_SWIPE",
                axis = direction.axis,
            )
            val afterAnchors = runAccessibilityQuery {
                if (target.refresh()) AccessibilityScrollHeuristics.scrollContentAnchors(target, queryExecutor::ensureActive) else emptyList()
            }.orEmpty()
            val eventDelta = signal?.axisDelta(direction.axis)?.takeIf { delta -> delta != 0 }
            val anchorDelta = AccessibilityScrollHeuristics.inferScrollAnchorDelta(beforeAnchors, afterAnchors, direction)
            val (delta, movementSource) = ScrollEvidenceContract.resolveMovement(
                direction = direction,
                eventDelta = eventDelta,
                anchorDelta = anchorDelta,
            )
            val contentChanged = if (delta == null) {
                AccessibilityScrollHeuristics.hasSubstantialContentTurnover(beforeAnchors, afterAnchors)
            } else {
                false
            }
            val boundary = runAccessibilityQuery {
                target.refresh() && AccessibilityScrollHeuristics.isAtScrollBoundary(target, direction, signal)
            } == true
            val evidence = ScrollEvidenceContract.classify(
                direction = direction,
                delta = delta,
                movementSource = movementSource,
                atBoundary = boundary,
                contentChanged = contentChanged,
            )
            if (evidence == ScrollEvidence.DIRECTION_MISMATCH) {
                return ScrollActionResult.failure(
                    direction = direction,
                    code = "DIRECTION_MISMATCH",
                    message = "界面向请求方向的反方向移动",
                    method = methodName,
                    targetIndex = targetIndex,
                    deltaX = delta.takeIf { direction.axis == ScrollAxis.HORIZONTAL },
                    deltaY = delta.takeIf { direction.axis == ScrollAxis.VERTICAL },
                    elapsedMs = SystemClock.elapsedRealtime() - startedAt,
                )
            }
            val elapsedMs = SystemClock.elapsedRealtime() - startedAt
            if (
                evidence == ScrollEvidence.MOVED_BY_EVENT ||
                evidence == ScrollEvidence.MOVED_BY_ANCHOR_MOTION ||
                evidence == ScrollEvidence.MOVED_BY_CONTENT_CHANGE
            ) {
                return ScrollActionResult(
                    ok = true,
                    direction = direction,
                    moved = true,
                    atBoundary = boundary,
                    method = methodName,
                    deltaX = delta.takeIf { direction.axis == ScrollAxis.HORIZONTAL },
                    deltaY = delta.takeIf { direction.axis == ScrollAxis.VERTICAL },
                    verifiedBy = when (evidence) {
                        ScrollEvidence.MOVED_BY_EVENT -> "scroll_event"
                        ScrollEvidence.MOVED_BY_ANCHOR_MOTION -> "anchor_motion"
                        else -> "content_change"
                    },
                    elapsedMs = elapsedMs,
                    targetIndex = targetIndex,
                )
            }
            if (evidence == ScrollEvidence.AT_BOUNDARY) {
                return ScrollActionResult.boundary(
                    direction = direction,
                    method = methodName,
                    targetIndex = targetIndex,
                    elapsedMs = elapsedMs,
                )
            }
            return ScrollActionResult.failure(
                direction = direction,
                code = "ACTION_OUTCOME_UNKNOWN",
                message = "滚动动作已经发出，但无法确认内容位移；请先重新观察，禁止直接重试",
                method = methodName,
                targetIndex = targetIndex,
                deltaX = delta.takeIf { direction.axis == ScrollAxis.HORIZONTAL },
                deltaY = delta.takeIf { direction.axis == ScrollAxis.VERTICAL },
                elapsedMs = elapsedMs,
            )
        }
    }

    private inline fun <T> withScrollEventObservation(
        packageName: String,
        windowId: Int,
        block: () -> T,
    ): T {
        val observation = scrollEventObservationGate.begin(
            packageName = packageName,
            windowId = windowId,
            validForMillis = SCROLL_EVENT_OBSERVATION_TIMEOUT_MS,
        )
        return try {
            block()
        } finally {
            scrollEventObservationGate.end(observation)
        }
    }

    private sealed interface TextInsertionPreparation {
        data class Ready(
            val node: AccessibilityNodeInfo,
            val text: String,
            val cursor: Int,
            val connectionToken: Long,
        ) : TextInsertionPreparation
        data class Rejected(val result: NodeActionResult) : TextInsertionPreparation
    }

    private fun prepareTextInsertion(text: String, displayId: Int): TextInsertionPreparation {
        val connectionToken = serviceToken
        return runAccessibilityQuery {
            val node = findFocusedEditableNodeWithRetry(displayId)
                ?: return@runAccessibilityQuery TextInsertionPreparation.Rejected(
                    NodeActionResult.failure("NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点"),
                )
            if (node.isPassword) return@runAccessibilityQuery TextInsertionPreparation.Rejected(passwordRefusal())
            node.incrementalTextValidationError()?.let { error ->
                return@runAccessibilityQuery TextInsertionPreparation.Rejected(error)
            }
            val plan = TextEditPlanner.insertAtSelection(
                currentText = node.realText(),
                insertedText = text,
                selectionStart = node.textSelectionStart,
                selectionEnd = node.textSelectionEnd,
            ) ?: return@runAccessibilityQuery TextInsertionPreparation.Rejected(
                NodeActionResult.failure("TEXT_SELECTION_UNAVAILABLE", "当前输入框未提供可靠光标或选区；请用 replace_text 提供完整值"),
            )
            TextInsertionPreparation.Ready(node, plan.text, plan.cursor, connectionToken)
        } ?: TextInsertionPreparation.Rejected(
            NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍查询未完成，本次未修改文本"),
        )
    }

    fun inputTextFocused(
        text: String,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult = when (val preparation = prepareTextInsertion(text, displayId)) {
        is TextInsertionPreparation.Rejected -> preparation.result
        is TextInsertionPreparation.Ready ->
            setNodeText(preparation.node, preparation.text, preparation.cursor, preparation.connectionToken, displayId)
    }

    /**
     * 没有聚焦输入框时的写法：整屏只有一个可编辑节点就直接写进去，多个则要求调用方指定 index。
     *
     * 这条路存在的意义是**根本不去点输入框**——不请求焦点，App 就不会去叫软键盘，
     * 于是主屏不会被弹出用户的输入法，我们也不必为了一次输入去抢他的输入法座位。
     * 树取自 [captureNodeSnapshot]，它按 eta-vd 屏取，所以不可能误写到用户正在用的那块屏上。
     */
    fun inputTextUniqueEditable(
        text: String,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        val snapshot = captureNodeSnapshot(MAX_UNFOCUSED_NODES, displayId)
            ?: return NodeActionResult.failure("NO_OBSERVATION", "取不到当前屏的节点树")
        val editables = snapshot.nodes.filter { it.editable && it.enabled }
        val candidates = editables.filter { !it.password }
        val only = candidates.singleOrNull()
        if (only == null) {
            return if (candidates.isEmpty() && editables.isNotEmpty()) {
                passwordRefusal()
            } else {
                NodeActionResult.failure(
                    "AMBIGUOUS_EDITABLE_TARGET",
                    "屏上有 ${candidates.size} 个可编辑输入框且没有一个处于焦点，请改用 replace_text 指定 index",
                )
            }
        }
        return setTextNode(snapshot, only.index, text, displayId).let { result ->
            if (result.ok && result.verified == true) return@let result
            if (!result.ok && result.code != "ACTION_OUTCOME_UNKNOWN") return@let result
            // 没聚焦过的 Compose 输入框写完常会换一个新节点对象，setNodeText 手里那个句柄就 refresh 不动了，
            // 于是把"其实已经写进去"报成未确认。实测无障碍树在 34ms 左右才反映出来，
            // 所以按内容重取几次树；等不到才如实返回未确认，别把成功说成失败，也别把失败说成成功。
            repeat(UNFOCUSED_SETTLE_ROUNDS) {
                Thread.sleep(UNFOCUSED_SETTLE_INTERVAL_MS)
                val settled = runCatching { captureNodeSnapshot(MAX_UNFOCUSED_NODES, displayId) }.getOrNull()
                if (settled?.nodes?.any { it.editable && it.text == text } == true) {
                    return NodeActionResult.success(method = "ACTION_SET_TEXT", verified = true)
                }
            }
            result
        }
    }

    fun setTextNode(
        snapshot: NodeSnapshot?,
        index: Int?,
        text: String,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        if (index != null) {
            val requiredSnapshot = snapshot
                ?: return NodeActionResult.failure("NO_OBSERVATION", "指定 index 需要有效观察快照")
            return withValidatedNode(requiredSnapshot, index, scope = NodeValidationScope.EDITABLE_TARGET) { node ->
                if (!node.isEditable) {
                    NodeActionResult.failure("NOT_EDITABLE", "指定节点不可编辑")
                } else {
                    setNodeText(node, text, text.length, requiredSnapshot.serviceToken, requiredSnapshot.displayId)
                }
            }
        }
        val connectionToken = serviceToken
        val targetDisplayId = snapshot?.displayId ?: displayId
        val node = runAccessibilityQuery { findFocusedEditableNode(targetDisplayId) }
            ?: return NodeActionResult.failure("NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点")
        return setNodeText(node, text, text.length, connectionToken, targetDisplayId)
    }

    /** 优先直接按选区写入，只有目标拒绝 SET_TEXT 时才回退系统粘贴。 */
    fun pasteText(
        text: String,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        val preparation = prepareTextInsertion(text, displayId)
        if (preparation is TextInsertionPreparation.Rejected) return preparation.result
        preparation as TextInsertionPreparation.Ready
        val node = preparation.node
        val directResult = setNodeText(node, preparation.text, preparation.cursor, preparation.connectionToken, displayId)
        if (directResult.ok) return directResult.copy(method = "ACTION_SET_TEXT_PASTE")
        if (directResult.code != "ACTION_FAILED") return directResult
        val dispatched = when (val result = callOnMainSync(preparation.connectionToken) {
            pasteWithTemporaryClipboard(node, text)
        }) {
            is MainThreadCallResult.Completed -> result.value ?: NodeActionResult.outcomeUnknown()
            MainThreadCallResult.NOT_STARTED ->
                NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍动作未派发，请重新观察屏幕")
            MainThreadCallResult.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown().copy(clipboardWritten = true)
        }
        if (!dispatched.ok) return dispatched
        val verified = runAccessibilityQuery { node.refresh() && node.realText() == preparation.text } == true
        return if (verified) dispatched.copy(verified = true)
        else NodeActionResult.outcomeUnknown().copy(clipboardWritten = dispatched.clipboardWritten)
    }

    private fun pasteWithTemporaryClipboard(node: AccessibilityNodeInfo, text: String): NodeActionResult {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val originalClip = runCatching { clipboard.primaryClip }.getOrNull()
        val temporaryLabel = "$CLIP_LABEL:${CLIP_IDS.incrementAndGet()}"
        val temporaryClip = ClipData.newPlainText(temporaryLabel, text).apply {
            description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        val copied = runCatching { clipboard.setPrimaryClip(temporaryClip) }.isSuccess
        if (!copied) return NodeActionResult.failure("CLIPBOARD_WRITE_FAILED", "写入剪贴板失败")
        var restored = false
        val result = try {
            if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                NodeActionResult.success(method = "ACTION_PASTE")
            } else {
                NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝粘贴动作")
            }
        } catch (_: Throwable) {
            NodeActionResult.outcomeUnknown()
        } finally {
            // 调用方超时不代表 ACTION_PASTE 已返回；还原必须留在已启动动作内，避免目标读到旧剪贴板。
            restored = restoreClipboardIfStillOwned(clipboard, temporaryLabel, originalClip)
        }
        return (if (restored) result else NodeActionResult.outcomeUnknown()).copy(clipboardWritten = true)
    }

    private fun restoreClipboardIfStillOwned(
        clipboard: ClipboardManager,
        temporaryLabel: String,
        originalClip: ClipData?,
    ): Boolean {
        val currentClip = runCatching { clipboard.primaryClip }.getOrNull()
            ?: return false
        if (currentClip.description.label?.toString() != temporaryLabel) {
            // 用户或其他应用已经写入新内容，不能用旧快照覆盖它。
            return true
        }
        return runCatching {
            if (originalClip != null) {
                clipboard.setPrimaryClip(originalClip)
            } else {
                clipboard.clearPrimaryClip()
            }
        }.isSuccess
    }

    fun imeEnter(
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        val connectionToken = serviceToken
        val node = runAccessibilityQuery { findFocusedEditableNode(displayId) }
            ?: return NodeActionResult.failure("NO_FOCUSED_EDITABLE", "没有获得输入焦点的可编辑节点")
        return when (performNodeAction(node, AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id, connectionToken = connectionToken)) {
            ActionDispatch.ACCEPTED -> NodeActionResult.success(method = "ACTION_IME_ENTER")
            ActionDispatch.REJECTED -> NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝回车动作")
            ActionDispatch.NOT_DISPATCHED -> NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍动作未派发，请重新观察屏幕")
            ActionDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
        }
    }

    fun gestureTap(
        x: Float,
        y: Float,
        durationMs: Long = 50,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        AndroidAgentLogger.info(
            "Agent gesture action=tap display=$displayId point=${x.toInt()},${y.toInt()}",
        )
        return gestureTapOnConnection(x, y, durationMs, displayId, serviceToken)
    }

    private fun gestureTapOnConnection(
        x: Float,
        y: Float,
        durationMs: Long,
        displayId: Int,
        connectionToken: Long,
    ): NodeActionResult =
        dispatchGestureResult(
            Path().apply {
                moveTo(x, y)
                lineTo(x, y)
            },
            durationMs.coerceIn(1, 3_000),
            successMethod = "GESTURE_TAP",
            displayId = displayId,
            connectionToken = connectionToken,
        )

    /**
     * 用户在映射屏画面上点的那一下。
     *
     * 与 [gestureTap] 的区别只有一个但很要紧：**屏号是调用方给的，不是此刻算出来的**。
     * 代理的动作可以跟着"现在有没有代理屏"走，用户这一下不行——他点的时候如果那块屏刚好没了，
     * 按此刻重算就会退到 0 号屏，等于把用户没点过的东西点在主屏上。宁可派发失败。
     */
    fun mirrorTap(displayId: Int, x: Float, y: Float, durationMs: Long): NodeActionResult {
        AndroidAgentLogger.info(
            "Mirror touch action=tap display=$displayId point=${x.toInt()},${y.toInt()}",
        )
        return dispatchGestureResult(
            Path().apply {
                moveTo(x, y)
                lineTo(x, y)
            },
            durationMs.coerceIn(1, 3_000),
            successMethod = "MIRROR_TAP",
            displayId = displayId,
        )
    }

    /**
     * 映射屏上开始一次连续拖动：从这一下起到 [MirrorDragSession.end] 为止，手指挪到哪儿，
     * 这块屏上就跟着滑到哪儿。
     *
     * 无障碍手势一次只能交一条**已经画完**的路径，没有"边走边改"的接口。跟手只能靠接力：
     * 每一小段都带 `willContinue`，下一段用 [GestureDescription.StrokeDescription.continueStroke]
     * 接着上一段，系统把这一串拼成一次按下→移动→抬起，应用那边看到的是连续的 move 事件，
     * 而不是"抬手之后凭空划一下"。
     *
     * 返回 null 表示这条路在这台设备上不能用（Android 14 以下的无障碍手势不能指定屏号）——
     * 调用方必须把"没动"如实记下来，不许退回主屏去划。
     */
    fun beginMirrorDrag(displayId: Int, x: Float, y: Float): MirrorDragSession? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            displayId != Display.DEFAULT_DISPLAY
        ) {
            return null
        }
        AndroidAgentLogger.info("Mirror touch action=drag_start display=$displayId point=${x.toInt()},${y.toInt()}")
        return MirrorDragSession(displayId).also { it.start(x, y) }
    }

    /**
     * 一次连续拖动。
     *
     * 三条规矩：
     * 1. 整串手势只认创建时钉住的屏号，中途不重算——重算会把手指没碰过的屏当成目标。
     * 2. 只在自己的线程上按固定节拍派发：[move] 只写一个最新位置，界面掉一帧不会把这一串弄断，
     *    界面线程也不会为了派发手势卡一下。
     * 3. 节拍比段长留出一整段的余量（先排下一段、再由上一段播完），派发偶尔迟一下也不会断链；
     *    排队超过上限就这一拍不补，免得手指停了之后画面还在补旧路。
     *
     * 续段被系统拒收就停手并如实回报：那时这一串已经结束，再补一段就是**另一次按下**，
     * 应用会看到一次莫名其妙的松手再按下。
     */
    inner class MirrorDragSession internal constructor(val displayId: Int) {

        private val thread = HandlerThread("mirror-drag").apply {
            isDaemon = true
            start()
        }
        private val threadHandler = Handler(thread.looper)
        private val lock = Any()
        private var stroke: GestureDescription.StrokeDescription? = null
        @Volatile private var lastX = 0f
        @Volatile private var lastY = 0f
        private var pending: FloatArray? = null
        @Volatile private var closed = false
        @Volatile private var finished = false
        /** 已经排进系统的段播完的时刻。判断"排得太远"用，不拿来对齐墙钟。 */
        private var scheduledUntil = 0L
        private var segments = 0
        private var startedAt = 0L
        /** 最后一次真的收到手指位置。页面在拖动中途被销毁时，这个时间会一直不动。 */
        @Volatile private var lastMoveAt = 0L

        /** 收尾回执，在拖动线程上回调。ok=false 时 detail 说明断在哪一步。 */
        internal var onFinished: ((ok: Boolean, detail: String, segments: Int, durationMs: Long) -> Unit)? = null

        internal fun start(x: Float, y: Float) {
            threadHandler.post {
                lastX = x
                lastY = y
                startedAt = SystemClock.uptimeMillis()
                lastMoveAt = startedAt
                if (!dispatchSegment(x, y, DRAG_SEGMENT_MS, willContinue = true)) {
                    finish(false, "first_segment_rejected")
                    return@post
                }
                scheduledUntil = startedAt + DRAG_SEGMENT_MS
                // 立刻补下一段，让系统手里始终排着 1～2 段：续段必须在上一段播完**之前**送到，
                // 掐着节点送等于每次都压线，抖一下就把这一串断掉。
                threadHandler.post(tick)
            }
        }

        /** 手指挪到了这里（那块屏的真实像素）。只记最新一个点，不排积压。 */
        fun move(x: Float, y: Float) {
            synchronized(lock) {
                if (closed) return
                pending = floatArrayOf(x, y)
            }
            lastMoveAt = SystemClock.uptimeMillis()
        }

        /** 抬手：补最后一段并收尾。 */
        fun end() = close("end")

        /** 这一串被界面侧取消了（页面被切走、手指被系统收走）：同样补一个抬手，不把指针留在按下状态。 */
        fun cancel() = close("cancel")

        private fun close(reason: String) {
            val target = synchronized(lock) {
                if (closed) return
                closed = true
                val point = pending ?: floatArrayOf(lastX, lastY)
                pending = null
                point
            }
            threadHandler.removeCallbacks(tick)
            threadHandler.post {
                val ok = dispatchSegment(target[0], target[1], DRAG_FINAL_SEGMENT_MS, willContinue = false)
                finish(ok, if (ok) reason else "final_segment_rejected")
            }
        }

        private val tick = object : Runnable {
            override fun run() {
                if (closed) return
                // 兜底闸：界面侧没能来收尾（页面被销毁、进程里那条协程被取消而没回调 onDragCancel），
                // 这里的接力会一直续下去，等于把一根手指永远按在那块屏上。宁可松手，不能按死。
                if (SystemClock.uptimeMillis() - lastMoveAt > DRAG_IDLE_TIMEOUT_MS) {
                    close("idle_timeout")
                    return
                }
                if (scheduledUntil - SystemClock.uptimeMillis() > DRAG_MAX_QUEUE_MS) {
                    threadHandler.postDelayed(this, DRAG_TICK_MS)
                    return
                }
                val target = synchronized(lock) { pending.also { pending = null } }
                val ok = if (target != null) {
                    dispatchSegment(target[0], target[1], DRAG_SEGMENT_MS, willContinue = true)
                } else {
                    // 手指停住也得续着：链一断，应用那边就是一次抬手，再动就成了另一次按下。
                    dispatchSegment(lastX, lastY, DRAG_SEGMENT_MS, willContinue = true)
                }
                if (!ok) {
                    finish(false, "continuation_rejected")
                    return
                }
                if (closed) return
                scheduledUntil += DRAG_SEGMENT_MS
                threadHandler.postDelayed(this, DRAG_TICK_MS)
            }
        }

        private fun dispatchSegment(x: Float, y: Float, durationMs: Long, willContinue: Boolean): Boolean {
            val path = Path().apply {
                moveTo(lastX, lastY)
                lineTo(x, y)
            }
            val next = runCatching {
                stroke?.continueStroke(path, 0, durationMs, willContinue)
                    ?: GestureDescription.StrokeDescription(path, 0, durationMs, willContinue)
            }.getOrNull() ?: return false
            val gesture = runCatching {
                GestureDescription.Builder()
                    // 同上：不设屏号就落在 0 号屏，用户在自己手机上会看到手指没碰过的地方动了一下。
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            setDisplayId(displayId)
                        }
                    }
                    .addStroke(next)
                    .build()
            }.getOrNull() ?: return false
            val dispatched = try {
                dispatchGesture(gesture, null, null)
            } catch (_: Throwable) {
                false
            }
            if (dispatched) {
                stroke = next
                lastX = x
                lastY = y
                segments += 1
            }
            return dispatched
        }

        private fun finish(ok: Boolean, detail: String) {
            threadHandler.post {
                if (finished) return@post
                finished = true
                onFinished?.invoke(ok, detail, segments, SystemClock.uptimeMillis() - startedAt)
                onFinished = null
                thread.quitSafely()
            }
        }
    }

    fun gestureSwipe(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int = activeDisplayId(),
    ): NodeActionResult {
        AndroidAgentLogger.info(
            "Agent gesture action=swipe display=$displayId " +
                "from=${x1.toInt()},${y1.toInt()} to=${x2.toInt()},${y2.toInt()}",
        )
        return gestureSwipeOnConnection(x1, y1, x2, y2, durationMs, displayId, serviceToken)
    }

    private fun gestureSwipeOnConnection(
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        durationMs: Long,
        displayId: Int,
        connectionToken: Long,
    ): NodeActionResult =
        dispatchGestureResult(
            Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            },
            durationMs.coerceIn(100, 3_000),
            successMethod = "GESTURE_SWIPE",
            displayId = displayId,
            connectionToken = connectionToken,
        )

    fun globalActionResult(name: String): NodeActionResult {
        val action = when (name.uppercase()) {
            "BACK" -> GLOBAL_ACTION_BACK
            "HOME" -> GLOBAL_ACTION_HOME
            "RECENTS" -> GLOBAL_ACTION_RECENTS
            "NOTIFICATIONS" -> GLOBAL_ACTION_NOTIFICATIONS
            "QUICK_SETTINGS" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return NodeActionResult.failure("INVALID_ARGUMENT", "不支持的系统动作")
        }
        return runNodeActionOnMainSync {
            if (performGlobalAction(action)) {
                NodeActionResult.success(method = "GLOBAL_ACTION_${name.uppercase()}")
            } else {
                NodeActionResult.failure("ACTION_FAILED", "系统拒绝全局动作")
            }
        }
    }

    fun globalAction(name: String): Boolean = globalActionResult(name).ok

    fun copyToClipboard(text: String): NodeActionResult =
        runNodeActionOnMainSync {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
            NodeActionResult.success(method = "CLIPBOARD_SET")
        }

    fun readClipboard(): ClipboardReadResult = runOnMainSync {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = runCatching { clipboard.primaryClip }.getOrNull()
            ?: return@runOnMainSync ClipboardReadResult.failure()
        if (clip.itemCount <= 0) return@runOnMainSync ClipboardReadResult.failure()
        ClipboardReadResult(
            ok = true,
            text = clip.getItemAt(0).coerceToText(this)?.toString().orEmpty(),
        )
    } ?: ClipboardReadResult.failure(code = "SERVICE_TIMEOUT")

    fun statusJson(): JSONObject =
        JSONObject()
            .put("available", true)
            .put("package", currentPackageName().orEmpty())

    /**
     * 截取指定 displayId 的完整画面（用于虚拟屏的无障碍截图回退）。
     * 虚拟屏本身不挂载 Eta 系统浮层，无需逐窗口排除。
     */
    fun captureDisplayScreenshot(displayId: Int): ScreenshotCaptureResult {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return ScreenshotCaptureResult.unavailable()
        }
        val latch = CountDownLatch(1)
        val taken = arrayOfNulls<Bitmap>(1)
        val accepting = AtomicBoolean(true)
        var failureCode: Int? = null
        runCatching {
            takeScreenshot(displayId, screenshotExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    try {
                        val converted = convertToSoftwareBitmap(screenshot)
                        if (converted != null) {
                            var retained = false
                            synchronized(latch) {
                                if (accepting.get()) {
                                    taken[0] = converted
                                    retained = true
                                }
                            }
                            // 等待方两秒到点已经走人，这张迟到的整屏 ARGB_8888 没人接手：当场回收。
                            if (!retained && !converted.isRecycled) converted.recycle()
                        }
                    } finally {
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    failureCode = errorCode
                    latch.countDown()
                }
            })
        }.onFailure {
            failureCode = ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
            latch.countDown()
        }
        val completed = try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        // 等没等到都先把门锁上：之后才来的回执看见门是关的，自己把那张图回收掉。
        synchronized(latch) { accepting.set(false) }
        val captured = taken[0]
        return ScreenshotCaptureResult(
            bitmap = captured,
            complete = completed && captured != null,
            expectedWindows = 1,
            capturedWindows = if (captured != null) 1 else 0,
            missingWindowIds = if (captured != null) emptyList() else listOf(displayId),
            failureCodes = failureCode?.let { mapOf(displayId to it) }.orEmpty(),
            timedOut = !completed,
            criticalWindowMissing = captured == null,
        )
    }

    /**
     * 截取当前屏幕，排除 TYPE_ACCESSIBILITY_OVERLAY 浮层（glow/orb/bubble/resultCard/GestureIndicator）。
     */
    fun captureScreenshotExcludingOverlays(
        excludedPackages: Set<String> = emptySet(),
        onWindowsSubmitted: (() -> Unit)? = null,
    ): ScreenshotCaptureResult {
        val windowsSubmitted = AtomicBoolean(false)
        fun signalWindowsSubmitted() {
            if (windowsSubmitted.compareAndSet(false, true)) {
                runCatching { onWindowsSubmitted?.invoke() }
            }
        }
        // 旧系统没有逐窗口截图，不能用全屏截图绕过入口包与 Eta 浮层排除合同。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val startedAt = SystemClock.elapsedRealtime()
        // getWindows() 只报 0 号屏，代理在 eta-vd 屏上干活时窗口和尺寸都必须取自那块屏；
        // 取不到就是取不到，绝不回落到默认屏——那会把用户正在看的主屏当成代理的视野。
        val targetDisplay = AgentDisplayTarget.find(this)
        if (targetDisplay == null && VirtualScreenCoordinator.isFeatureEnabled()) {
            return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val allWindows = (if (targetDisplay == null) windows
            else AgentDisplayTarget.windowsOn(this, targetDisplay.displayId))
            ?: return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return ScreenshotCaptureResult.unavailable().also {
                allWindows.forEach { window -> runCatching { window.recycle() } }
                signalWindowsSubmitted()
            }
        val targetSize = targetDisplay?.let { AgentDisplayTarget.size(it) }
        val point = Point()
        if (targetSize == null) {
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(point)
        }
        val screenW = targetSize?.first ?: point.x
        val screenH = targetSize?.second ?: point.y
        if (screenW <= 0 || screenH <= 0) {
            allWindows.forEach { window -> runCatching { window.recycle() } }
            return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val screenBounds = Rect(0, 0, screenW, screenH)

        // 只过滤能确认属于 Eta 的无障碍 overlay；第三方 overlay 必须保留，
        // 否则截图与实际接收坐标手势的窗口会不一致。
        val windowPackages = allWindows.associate { window ->
            window.id to window.root?.packageName?.toString()
        }
        val windowDecisions = allWindows.associate { window ->
            window.id to ScreenshotWindowPolicy.decide(
                isAccessibilityOverlay =
                    window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                isApplicationWindow = window.type == AccessibilityWindowInfo.TYPE_APPLICATION,
                active = window.isActive,
                focused = window.isFocused,
                resolvedPackage = windowPackages[window.id],
                ownPackage = packageName,
                excludedPackages = excludedPackages,
            )
        }
        val unknownRelevantWindowIds = windowDecisions
            .filterValues { decision ->
                decision == ScreenshotWindowPolicy.Decision.BLOCK_UNKNOWN
            }
            .keys
            .toList()
        if (unknownRelevantWindowIds.isNotEmpty()) {
            val expectedWindows = allWindows.size
            allWindows.forEach { window -> runCatching { window.recycle() } }
            AndroidAgentLogger.warn(
                "Agent accessibility action=capture_screenshot outcome=failed " +
                    "reason=unknown_relevant_window_during_exclusion " +
                    "windows=${unknownRelevantWindowIds.size}"
            )
            return ScreenshotCaptureResult.blockedByUnknownWindow(
                expectedWindows = expectedWindows,
                windowIds = unknownRelevantWindowIds,
            ).also { signalWindowsSubmitted() }
        }
        val captureWindows = allWindows.mapNotNull { window ->
            if (windowDecisions[window.id] == ScreenshotWindowPolicy.Decision.EXCLUDE) {
                return@mapNotNull null
            }
            val bounds = Rect().also(window::getBoundsInScreen)
            if (
                bounds.width() <= 0 ||
                bounds.height() <= 0 ||
                !Rect.intersects(bounds, screenBounds)
            ) {
                return@mapNotNull null
            }
            ScreenshotWindow(
                id = window.id,
                layer = window.layer,
                type = window.type,
                bounds = bounds,
                active = window.isActive,
                focused = window.isFocused,
            )
        }.distinctBy { window -> window.id }.sortedBy { window -> window.layer }
        if (captureWindows.isEmpty()) {
            allWindows.forEach { window -> runCatching { window.recycle() } }
            return ScreenshotCaptureResult.unavailable().also { signalWindowsSubmitted() }
        }
        val topApplicationWindowId = captureWindows
            .filter { window -> window.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .maxByOrNull(ScreenshotWindow::layer)
            ?.id
            ?: captureWindows.maxByOrNull(ScreenshotWindow::layer)?.id
        val criticalWindowIds = captureWindows
            .asSequence()
            .filter { window ->
                window.id == topApplicationWindowId || window.active || window.focused
            }
            .map(ScreenshotWindow::id)
            .toSet()

        val latch = CountDownLatch(captureWindows.size)
        val screenshots = mutableMapOf<Int, Pair<Bitmap, Rect>>()
        val failures = mutableMapOf<Int, Int>()
        val lock = Any()
        val acceptingResults = AtomicBoolean(true)

        // 提交之前先把"这道门我要用一阵"记下来：映射屏取帧只等 1.2 秒，这一趟最长要等 2 秒，
        // 分不清就会被当成"无障碍这条路坏了"，然后去发 `screencap -d` 抢代理的连接。
        windowScreenshotBusyUntilMs = SystemClock.elapsedRealtime() + WINDOW_SCREENSHOT_BURST_MS

        for (window in captureWindows) {
            runCatching {
                takeScreenshotOfWindow(window.id, screenshotExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val sw = convertToSoftwareBitmap(screenshot)
                                ?: throw IllegalStateException("screenshot bitmap unavailable")
                            var retained = false
                            synchronized(lock) {
                                if (acceptingResults.get()) {
                                    screenshots[window.id] = sw to Rect(window.bounds)
                                    retained = true
                                }
                            }
                            if (!retained && !sw.isRecycled) sw.recycle()
                        } catch (_: Exception) {
                            synchronized(lock) {
                                if (acceptingResults.get()) {
                                    failures[window.id] = ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
                                }
                            }
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        synchronized(lock) {
                            if (acceptingResults.get()) failures[window.id] = errorCode
                        }
                        latch.countDown()
                    }
                })
            }.onFailure {
                synchronized(lock) {
                    if (acceptingResults.get()) {
                        failures[window.id] = ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
                    }
                }
                latch.countDown()
            }
        }
        // 窗口 ID 已固定并全部提交后即可显示 Eta；后续合并和编码不会再把入口浮层拍进去。
        signalWindowsSubmitted()
        val completed = try {
            latch.await(2, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        acceptingResults.set(false)
        val captured = synchronized(lock) {
            screenshots.toMap().also { screenshots.clear() }
        }
        val capturedIds = captured.keys
        val missingIds = captureWindows.map(ScreenshotWindow::id).filterNot(capturedIds::contains)
        val criticalWindowMissing = missingIds.any(criticalWindowIds::contains)
        val merged = if (captured.isEmpty() || criticalWindowMissing) {
            null
        } else {
            mergeScreenshots(captured, captureWindows, screenW, screenH)
        }
        val failureCodes = synchronized(lock) { failures.toMap() }
        val complete = completed && missingIds.isEmpty() && merged != null
        AndroidAgentLogger.debug {
            "Agent accessibility action=capture_screenshot outcome=merged " +
                "allWindows=${allWindows.size} validWindows=${captureWindows.size} " +
                "excludedPackages=${excludedPackages.size} " +
                "completed=$completed screenshots=${captured.size} " +
                "complete=$complete criticalMissing=$criticalWindowMissing " +
                "screen=${screenW}x${screenH} merged=${merged?.width}x${merged?.height} " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
        }
        captured.values.forEach { (bitmap, _) ->
            if (!bitmap.isRecycled) bitmap.recycle()
        }
        allWindows.forEach { window -> runCatching { window.recycle() } }
        return ScreenshotCaptureResult(
            bitmap = merged,
            complete = complete,
            expectedWindows = captureWindows.size,
            capturedWindows = captured.size,
            missingWindowIds = missingIds,
            failureCodes = failureCodes,
            timedOut = !completed,
            criticalWindowMissing = criticalWindowMissing,
        )
    }

    /**
     * 一帧的下场。[throttled] 单独分一类很要紧：系统给截图设了最小间隔，撞上限**不是这条路坏了**，
     * 而是"这一帧没有"。把它和真失败混在一起，观看页就会退回抓屏那条 adb 命令，等于我们自己的
     * 取帧节奏去抢代理的连接——那是最不该发生的换路。
     *
     * 等不到回执但门正被代理那头占着的那一种，也归进 [throttled]：同一个下场，同一个理由。
     */
    internal class DisplayFrame(val bitmap: Bitmap?, val throttled: Boolean)

    /**
     * 「看代理那块屏」的取帧入口：一次取整屏，走无障碍自己的截图通道。
     *
     * 为什么不走 adb 那条 `screencap -d`：一帧要 fork 一条命令，而代理的动作用的是同一条连接——
     * 用户看得越清楚，代理干活越慢。这一条不占 adb、不 fork，代价是系统对截图设了最小间隔，
     * 流畅度到不了应用原生跑在主屏上的程度，但代理一点都不挨打。
     *
     * 低版本、屏号不对、这一帧失败都返回空帧并照实写日志；调用方只在**真失败**时才退回抓屏那条老路。
     */
    internal fun captureDisplayFrame(displayId: Int): DisplayFrame {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return DisplayFrame(null, false)
        if (Looper.myLooper() == Looper.getMainLooper()) return DisplayFrame(null, false)
        val startedAt = SystemClock.elapsedRealtime()
        val latch = CountDownLatch(1)
        val taken = arrayOfNulls<Bitmap>(1)
        val accepting = AtomicBoolean(true)
        var throttled = false
        var error = ""
        runCatching {
            takeScreenshot(
                displayId,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val converted = convertToSoftwareBitmap(screenshot)
                            if (converted == null) error = "no_bitmap" else {
                                var retained = false
                                synchronized(latch) {
                                    if (accepting.get()) {
                                        taken[0] = converted
                                        retained = true
                                    }
                                }
                                // 我们这边已经超时走人了，回调才送来的这张图没人要：当场回收，
                                // 否则观看页每掉一帧就漏一张整屏 ARGB_8888。
                                if (!retained && !converted.isRecycled) converted.recycle()
                            }
                        } catch (_: Exception) {
                            error = "convert_failed"
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        throttled = errorCode == SCREENSHOT_ERROR_INTERVAL_TOO_SHORT
                        error = if (throttled) "throttled" else "rc=$errorCode"
                        latch.countDown()
                    }
                },
            )
        }.onFailure {
            error = it.javaClass.simpleName
            latch.countDown()
        }
        val completed = try {
            latch.await(DISPLAY_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) synchronized(latch) { accepting.set(false) }
        val bitmap = taken[0]
        // 超时有两种，必须分开才对得上"绝不抢代理的连接"那一条：
        // 门被代理那头合并截图占着的（一次 observe 连着发好几扇窗、最长等两秒，比这里的一秒二还长），
        // 这一次就是"没有帧"，和撞上限同一个下场；只有门空着还超时，才当这条路这一次没用、让调用方退回抓屏。
        val gateBusy = !completed && bitmap == null && windowScreenshotBurstActive
        if (!completed && error.isEmpty()) {
            error = if (gateBusy) "timeout_gate_busy" else "timeout"
        }
        AndroidAgentLogger.debug {
            "Agent accessibility action=display_frame display=$displayId completed=$completed " +
                "size=${bitmap?.let { "${it.width}x${it.height}" } ?: "-"} error=$error " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt}"
        }
        // 门被占着的不算"这条路坏了"：调用方（映射屏）据此降拍，一条 adb 都不发。
        return DisplayFrame(taken[0], throttled || gateBusy)
    }

    private fun convertToSoftwareBitmap(screenshot: ScreenshotResult): Bitmap? =
        screenshot.hardwareBuffer.use { hardwareBuffer ->
            val wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                ?: return@use null
            try {
                if (wrapped.config == Bitmap.Config.HARDWARE) {
                    wrapped.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    wrapped
                }
            } finally {
                if (wrapped.config == Bitmap.Config.HARDWARE && !wrapped.isRecycled) {
                    wrapped.recycle()
                }
            }
        }

    private fun mergeScreenshots(
        screenshots: Map<Int, Pair<Bitmap, Rect>>,
        sortedWindows: List<ScreenshotWindow>,
        screenWidth: Int,
        screenHeight: Int
    ): Bitmap? {
        var merged: Bitmap? = null
        return try {
            val output = Bitmap.createBitmap(screenWidth, screenHeight, Bitmap.Config.ARGB_8888)
            merged = output
            val canvas = Canvas(output)
            canvas.drawColor(Color.BLACK)
            val occlusionPaint = Paint().apply {
                color = Color.BLACK
                style = Paint.Style.FILL
            }
            for (window in sortedWindows) {
                val pair = screenshots[window.id]
                if (pair == null) {
                    // 上层窗口抓取失败时必须遮住其区域，不能向模型暴露实际已被遮挡的底层界面。
                    canvas.drawRect(RectF(window.bounds), occlusionPaint)
                } else {
                    val (bmp, bounds) = pair
                    if (bmp.isRecycled) continue
                    // 把窗口 bitmap 缩放到其 bounds 尺寸绘制，处理 takeScreenshotOfWindow
                    // 返回尺寸与 bounds 不一致（逻辑像素 vs 物理像素）的情况。
                    val src = Rect(0, 0, bmp.width, bmp.height)
                    canvas.drawBitmap(bmp, src, RectF(bounds), null)
                }
            }
            output
        } catch (_: Exception) {
            merged?.takeUnless(Bitmap::isRecycled)?.recycle()
            null
        }
    }

    /**
     * 输入框的真实内容。空框显示提示文字时 text 返回的是提示语，若当作已有内容，
     * 追加输入会把提示拼进结果，清空后读回校验也会误报失败。
     */
    private fun AccessibilityNodeInfo.realText(): String =
        if (isShowingHintText) "" else text?.toString().orEmpty()

    private fun setNodeText(
        node: AccessibilityNodeInfo,
        text: String,
        cursor: Int,
        connectionToken: Long,
        displayId: Int = android.view.Display.DEFAULT_DISPLAY,
    ): NodeActionResult {
        val setTextArgs = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        when (performNodeAction(node, AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs, connectionToken)) {
            ActionDispatch.REJECTED -> return NodeActionResult.failure("ACTION_FAILED", "输入节点拒绝文本修改动作")
            ActionDispatch.NOT_DISPATCHED -> return NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍动作未派发，请重新观察屏幕")
            ActionDispatch.OUTCOME_UNKNOWN -> {
                AndroidAgentLogger.debug {
                    "Agent accessibility action=set_text outcome=unknown stage=dispatch expected_len=${text.length}"
                }
                return NodeActionResult.outcomeUnknown()
            }
            ActionDispatch.ACCEPTED -> Unit
        }
        val safeCursor = cursor.coerceIn(0, text.length)
        val selectionArgs = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safeCursor)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safeCursor)
        }
        val verifiedNode = if (node.isPassword) {
            node.takeIf { runAccessibilityQuery { it.refresh() } == true }
        } else {
            verifyTextApplied(node, text, displayId) ?: run {
                val refreshed = runAccessibilityQuery { node.refresh() } == true
                AndroidAgentLogger.debug {
                    "Agent accessibility action=set_text outcome=unknown stage=verify " +
                        "refreshed=$refreshed showing_hint=${node.isShowingHintText} " +
                        "raw_len=${node.text?.length ?: 0} desc_len=${node.contentDescription?.length ?: 0} " +
                        "expected_len=${text.length}"
                }
                return NodeActionResult.outcomeUnknown()
            }
        }
        val selectionRestored = verifiedNode != null && performNodeAction(
            verifiedNode,
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            selectionArgs,
            connectionToken,
        ) == ActionDispatch.ACCEPTED
        return NodeActionResult.success(
            method = if (selectionRestored) {
                "ACTION_SET_TEXT_AND_SELECTION"
            } else {
                "ACTION_SET_TEXT"
            },
            verified = !node.isPassword,
        )
    }

    /**
     * 部分自定义搜索框收到 ACTION_SET_TEXT 后异步刷新无障碍缓存或重建输入节点；
     * 立即读回未命中时做短间隔退避重试，并允许回查当前聚焦的可编辑节点，避免误报 ACTION_OUTCOME_UNKNOWN。
     */
    private fun verifyTextApplied(
        originalNode: AccessibilityNodeInfo,
        expectedText: String,
        displayId: Int,
    ): AccessibilityNodeInfo? {
        fun probe(): AccessibilityNodeInfo? = runAccessibilityQuery {
            if (originalNode.refresh() && originalNode.matchesAppliedText(expectedText)) {
                return@runAccessibilityQuery originalNode
            }
            val focused = findFocusedEditableNode(displayId)
            if (focused != null && focused.matchesAppliedText(expectedText)) {
                return@runAccessibilityQuery focused
            }
            if (expectedText.isNotEmpty()) {
                findVisibleEditableMatchingText(displayId, expectedText)?.let {
                    return@runAccessibilityQuery it
                }
            }
            null
        }

        probe()?.let { return it }
        for (delayMs in TEXT_VERIFY_RETRY_DELAYS_MS) {
            if (Thread.currentThread().isInterrupted) return null
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            }
            probe()?.let { return it }
        }
        return null
    }

    private fun findVisibleEditableMatchingText(
        displayId: Int,
        expectedText: String,
    ): AccessibilityNodeInfo? {
        val windows = candidateWindowsOnDisplay(displayId)
        for (window in windows) {
            queryExecutor.ensureActive()
            val root = window.root ?: continue
            val matched = AccessibilityNodeTreeCollector.findNode(root, queryExecutor::ensureActive) { node ->
                node.isUsableInputTarget() && node.matchesAppliedText(expectedText)
            }
            if (matched != null) return matched
        }
        return null
    }

    private fun findFocusedEditableNode(
        displayId: Int = activeDisplayId(),
    ): AccessibilityNodeInfo? {
        val windows = candidateWindowsOnDisplay(displayId)
        for (window in windows) {
            queryExecutor.ensureActive()
            val root = window.root ?: continue
            val inputFocus = runCatching {
                root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            }.getOrNull()
            if (inputFocus?.isUsableInputTarget() == true) return inputFocus
            val focusedChild = AccessibilityNodeTreeCollector.findNode(root, queryExecutor::ensureActive) { node ->
                node.isFocused && node.isUsableInputTarget()
            }
            if (focusedChild != null) return focusedChild
        }
        return null
    }

    /**
     * 焦点查询按 120ms 间隔重试，因为点输入框之后焦点标记与节点树常常比点击动作晚几十到几百毫秒。
     * 总共约 720ms，仍在一次无障碍查询的 3s 时限内。
     */
    private fun findFocusedEditableNodeWithRetry(displayId: Int): AccessibilityNodeInfo? {
        repeat(INPUT_FOCUS_ATTEMPTS) { attempt ->
            queryExecutor.ensureActive()
            findFocusedEditableNode(displayId)?.let { return it }
            if (attempt < INPUT_FOCUS_ATTEMPTS - 1) Thread.sleep(INPUT_FOCUS_INTERVAL_MS)
        }
        return null
    }

    /**
     * 密码输入框不接受代理写入：写进去既无法回读校验，也把口令交给了模型。
     * 遇到它就停下交回用户，与付款、验证码同一类处理。
     */
    private fun passwordRefusal(): NodeActionResult = NodeActionResult.failure(
        "PASSWORD_FIELD_REFUSED",
        "密码输入框不接受代理写入；请把这一步交回用户",
    )

    private fun clippedNodeBounds(
        node: AccessibilityNodeInfo,
        displayId: Int = activeDisplayId(),
    ): Rect {
        val bounds = node.boundsInScreenRect()
        val size = displaySize(displayId)
        if (size != null) {
            if (!bounds.intersect(0, 0, size.first, size.second)) bounds.setEmpty()
        }
        return bounds
    }

    /**
     * 滚动手势避开屏幕左右系统侧滑返回热区与上下导航/状态栏热区，避免触发意外返回或回桌面。
     */
    private fun scrollSafeBounds(
        node: AccessibilityNodeInfo,
        displayId: Int = android.view.Display.DEFAULT_DISPLAY,
    ): Rect {
        val bounds = clippedNodeBounds(node, displayId)
        if (bounds.isEmpty) return bounds
        val size = displaySize(displayId) ?: return bounds
        val safeMarginX = minOf(72, (size.first * 0.06f).toInt())
        val safeMarginY = minOf(96, (size.second * 0.05f).toInt())
        val inset = Rect(
            maxOf(bounds.left, safeMarginX),
            maxOf(bounds.top, safeMarginY),
            minOf(bounds.right, size.first - safeMarginX),
            minOf(bounds.bottom, size.second - safeMarginY),
        )
        return if (inset.width() >= 40 && inset.height() >= 40) inset else bounds
    }

    private fun withValidatedNode(
        snapshot: NodeSnapshot,
        index: Int,
        scope: NodeValidationScope = NodeValidationScope.DEFAULT,
        block: (AccessibilityNodeInfo) -> NodeActionResult,
    ): NodeActionResult = withValidatedIndexedNode(snapshot, index, scope) { indexed ->
        block(indexed.node)
    }

    private fun withValidatedIndexedNode(
        snapshot: NodeSnapshot,
        index: Int,
        scope: NodeValidationScope = NodeValidationScope.DEFAULT,
        block: (IndexedNode) -> NodeActionResult,
    ): NodeActionResult {
        val validation = runAccessibilityQuery { validateNode(snapshot, index, scope) }
            ?: return NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍节点查询未完成")
        return when (validation) {
            is NodeValidation.Invalid -> validation.result
            is NodeValidation.Valid -> block(validation.indexedNode)
        }
    }

    private fun validateNode(
        snapshot: NodeSnapshot,
        index: Int,
        scope: NodeValidationScope = NodeValidationScope.DEFAULT,
    ): NodeValidation {
        if (snapshot.serviceToken != serviceToken) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("SERVICE_RECONNECTED", "无障碍服务已重连，请重新观察屏幕"),
            )
        }
        val indexed = snapshot.indexedNodes.firstOrNull { it.index == index }
            ?: return NodeValidation.Invalid(
                NodeActionResult.failure("INVALID_NODE_INDEX", "观察快照中不存在节点 index=$index"),
            )
        val activeRoot = activeRootOnDisplay(snapshot.displayId)
            ?: return NodeValidation.Invalid(
                NodeActionResult.failure("STALE_WINDOW", "当前活动窗口不可访问，请重新观察屏幕"),
            )
        val activePackage = activeRoot.packageName?.toString().orEmpty()
        if (activeRoot.windowId != snapshot.windowId || activePackage != snapshot.packageName) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("STALE_WINDOW", "活动窗口已经变化，请重新观察屏幕"),
            )
        }
        val node = indexed.node
        queryExecutor.ensureActive()
        if (!runCatching { node.refresh() }.getOrDefault(false)) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("STALE_NODE", "目标节点已经失效，请重新观察屏幕"),
            )
        }
        if (!indexed.identityMatches(node, queryExecutor::ensureActive)) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("IDENTITY_CHANGED", "目标节点内容或身份已经变化，请重新观察屏幕"),
            )
        }
        if (contentChanged && geometryBypass && !indexed.sameGeometry(node)) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("STALE_CONTENT", "窗口内容已经变化且目标已不在原处，请重新观察屏幕"),
            )
        }
        if (contentChanged && geometryBypass) {
            AndroidAgentLogger.info(
                "Agent node validation=relocated_by_geometry window=${snapshot.windowId} " +
                    "class=${indexed.className} bounds=${indexed.bounds}",
            )
        }
        if (!node.isVisibleToUser || !node.isEnabled) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("NODE_NOT_ACTIONABLE", "目标节点当前不可见或不可用"),
            )
        }
        // 动态页面（热搜/推荐流/点赞刷新/光标闪烁）会持续推进同窗口的 contentGeneration；
        // 当节点本身已通过 refresh、身份完全匹配且可见可用时，滚动容器、可编辑输入框、唯一强身份，
        // 或有语义且屏幕位置未发生漂移的静态控件可直接放行，避免截断快照下误报 STALE_CONTENT。
        val bypassContentGeneration = when (scope) {
            NodeValidationScope.DEFAULT -> indexed.isAnchoredInPlace(node)
            NodeValidationScope.SCROLL_CONTAINER -> indexed.scrollTarget != null
            NodeValidationScope.EDITABLE_TARGET -> indexed.editable
        }
        if (
            !bypassContentGeneration &&
            windowContentGeneration(snapshot.windowId) != snapshot.contentGeneration &&
            !snapshot.hasUnambiguousIdentity(indexed)
        ) {
            return NodeValidation.Invalid(
                NodeActionResult.failure("STALE_CONTENT", "窗口内容已经变化，请重新观察屏幕"),
            )
        }
        return NodeValidation.Valid(indexed)
    }

    /**
     * 把同一块屏上其余应用窗口的节点并进这份快照，index 接着主窗口往下排。
     *
     * 只并应用窗口与系统对话框（权限、浮窗）；输入法、无障碍浮层与 status/navigation bar 不并。
     * 节点总额度与遍历上限都由主窗口先占，剩余的才给这里，所以合并不会挤掉当前界面的可见内容。
     */
    private fun mergeOtherWindowNodes(
        displayId: Int,
        primaryWindowId: Int,
        out: MutableList<IndexedNode>,
        maxNodes: Int,
        traversal: NodeTraversalState,
    ) {
        val windows = runCatching { windowsForDisplay(displayId) }.getOrDefault(emptyList())
        for (window in windows.sortedByDescending { it.layer }) {
            queryExecutor.ensureActive()
            if (out.size >= maxNodes || traversal.visitedNodes >= traversal.maxVisitedNodes) return
            if (window.id == primaryWindowId) continue
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) {
                continue
            }
            val root = runCatching { window.root }.getOrNull() ?: continue
            val packageName = root.packageName?.toString().orEmpty()
            if (packageName.isBlank() || packageName == SYSTEM_UI_PACKAGE) continue
            AccessibilityNodeTreeCollector.collectNodes(
                node = root,
                out = out,
                maxNodes = maxNodes,
                depth = 0,
                traversal = traversal,
                ensureActive = queryExecutor::ensureActive,
            )
        }
    }

    private fun performNodeAction(
        node: AccessibilityNodeInfo,
        action: Int,
        args: Bundle? = null,
        connectionToken: Long = serviceToken,
    ): ActionDispatch =
        when (val result = callOnMainSync(connectionToken) {
            if (args == null) node.performAction(action) else node.performAction(action, args)
        }) {
            is MainThreadCallResult.Completed -> {
                if (result.value == true) ActionDispatch.ACCEPTED else ActionDispatch.REJECTED
            }
            MainThreadCallResult.NOT_STARTED -> ActionDispatch.NOT_DISPATCHED
            MainThreadCallResult.OUTCOME_UNKNOWN -> ActionDispatch.OUTCOME_UNKNOWN
        }

    private fun dispatchGestureResult(
        path: Path,
        durationMs: Long,
        successMethod: String,
        displayId: Int = activeDisplayId(),
        connectionToken: Long = serviceToken,
    ): NodeActionResult {
        if (instance !== this || connectionToken != serviceToken || Thread.currentThread().isInterrupted) {
            return NodeActionResult.failure("SERVICE_RECONNECTED", "无障碍连接已失效，手势未执行")
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return NodeActionResult.failure(
                "GESTURE_NOT_DISPATCHED",
                "不能在无障碍主线程同步等待手势",
            )
        }
        // Android 14 以下 `GestureDescription` 不能指定屏号，手势只会落在 0 号屏——
        // 代理屏上的坐标会被当成主屏坐标去点。报"未派发"让调用方退回带 `-d <屏号>` 的 adb input：
        // adb 断了就点不动，也比点到用户正在看的屏幕上强。
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            displayId != Display.DEFAULT_DISPLAY
        ) {
            return NodeActionResult.failure(
                "GESTURE_NOT_DISPATCHED",
                "Android 14 以下的无障碍手势无法指定屏幕，代理屏上的手势改由 adb input 执行",
            )
        }
        val latch = CountDownLatch(1)
        val gate = MainThreadCallGate()
        val outcome = java.util.concurrent.atomic.AtomicReference<GestureDispatch>()
        val posted = mainHandler.post {
            if (!gate.tryStart()) {
                latch.countDown()
                return@post
            }
            if (instance !== this || connectionToken != serviceToken) {
                outcome.set(GestureDispatch.NOT_DISPATCHED)
                gate.finish()
                latch.countDown()
                return@post
            }
            val gesture = runCatching {
                GestureDescription.Builder()
                    // 不设这一行，手势就落在 0 号屏——也就是用户正在看的那块，
                    // 代理屏上的坐标会被当成主屏坐标去点。默认值就是 DEFAULT_DISPLAY，
                    // 所以"手势返回 ok=true"从来不证明它点到了代理屏。
                    .apply {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            setDisplayId(displayId)
                        }
                    }
                    .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                    .build()
            }.getOrElse {
                outcome.set(GestureDispatch.NOT_DISPATCHED)
                gate.finish()
                latch.countDown()
                return@post
            }
            val dispatched = try {
                dispatchGesture(
                    gesture,
                    object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            outcome.set(GestureDispatch.COMPLETED)
                            gate.finish()
                            latch.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            outcome.set(GestureDispatch.CANCELLED)
                            gate.finish()
                            latch.countDown()
                        }
                    },
                    GESTURE_CALLBACK_HANDLER,
                )
            } catch (_: Throwable) {
                // Binder 事务可能已经送达；异常不能证明手势未执行，禁止 Root 重放。
                outcome.set(GestureDispatch.OUTCOME_UNKNOWN)
                gate.finish()
                latch.countDown()
                return@post
            }
            if (!dispatched) {
                outcome.set(GestureDispatch.NOT_DISPATCHED)
                gate.finish()
                latch.countDown()
            }
        }
        if (!posted) {
            return NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "无障碍主线程拒绝手势任务")
        }
        val finishedInTime = try {
            latch.await(durationMs + GESTURE_CALLBACK_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finishedInTime) {
            if (gate.cancelIfPending()) {
                return NodeActionResult.failure(
                    "GESTURE_NOT_DISPATCHED",
                    "无障碍主线程繁忙，手势已在执行前取消",
                )
            }
            return NodeActionResult.outcomeUnknown()
        }
        return when (outcome.get()) {
            GestureDispatch.COMPLETED -> NodeActionResult.success(successMethod)
            GestureDispatch.CANCELLED -> NodeActionResult.outcomeUnknown()
            GestureDispatch.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
            GestureDispatch.NOT_DISPATCHED,
            null -> NodeActionResult.failure("GESTURE_NOT_DISPATCHED", "系统拒绝手势任务")
        }
    }

    private fun runNodeActionOnMainSync(block: () -> NodeActionResult): NodeActionResult =
        when (val result = callOnMainSync(block = block)) {
            is MainThreadCallResult.Completed -> result.value
                ?: NodeActionResult.failure("ACTION_FAILED", "无障碍动作执行异常")
            MainThreadCallResult.NOT_STARTED ->
                NodeActionResult.failure("SERVICE_TIMEOUT", "无障碍服务主线程无响应，动作未执行")
            MainThreadCallResult.OUTCOME_UNKNOWN -> NodeActionResult.outcomeUnknown()
        }

    private fun <T> runOnMainSync(block: () -> T): T? =
        when (val result = callOnMainSync(block = block)) {
            is MainThreadCallResult.Completed -> result.value
            MainThreadCallResult.NOT_STARTED,
            MainThreadCallResult.OUTCOME_UNKNOWN -> null
        }

    private fun <T> callOnMainSync(
        connectionToken: Long = serviceToken,
        block: () -> T,
    ): MainThreadCallResult<T> {
        if (instance !== this || connectionToken != serviceToken || Thread.currentThread().isInterrupted) {
            return MainThreadCallResult.NOT_STARTED
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return try {
                MainThreadCallResult.Completed(block())
            } catch (_: Throwable) {
                // 框架调用抛错时无法证明副作用没有发生，禁止调用方回退重放。
                MainThreadCallResult.OUTCOME_UNKNOWN
            }
        }
        val latch = CountDownLatch(1)
        val gate = MainThreadCallGate()
        var value: T? = null
        var failed = false
        var invalidated = false
        val posted = mainHandler.post {
            if (gate.tryStart()) {
                try {
                    if (instance === this && connectionToken == serviceToken) value = block()
                    else invalidated = true
                } catch (_: Throwable) {
                    failed = true
                } finally {
                    gate.finish()
                }
            }
            latch.countDown()
        }
        if (!posted) return MainThreadCallResult.NOT_STARTED
        val completed = try {
            latch.await(MAIN_SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!completed) {
            if (gate.cancelIfPending()) return MainThreadCallResult.NOT_STARTED
            // 已开始的副作用不得由调用方回退重做；返回未知结果，让模型先重新观察。
            return MainThreadCallResult.OUTCOME_UNKNOWN
        }
        if (invalidated) return MainThreadCallResult.NOT_STARTED
        if (failed) return MainThreadCallResult.OUTCOME_UNKNOWN
        return MainThreadCallResult.Completed(value)
    }

    data class NodeActionResult(
        val ok: Boolean,
        val code: String = "",
        val message: String = "",
        val method: String = "",
        val clipboardWritten: Boolean = false,
        val verified: Boolean? = null,
    ) {
        companion object {
            fun success(method: String, verified: Boolean? = null): NodeActionResult =
                NodeActionResult(ok = true, method = method, verified = verified)

            fun failure(code: String, message: String): NodeActionResult =
                NodeActionResult(ok = false, code = code, message = message)

            /** 动作已被系统受理，但读不回效果：既不能说成功，也不能说失败。 */
            fun acceptedUnverified(method: String, code: String, message: String): NodeActionResult =
                NodeActionResult(
                    ok = true,
                    code = code,
                    message = message,
                    method = method,
                    verified = false,
                )

            fun outcomeUnknown(): NodeActionResult = failure(
                code = "ACTION_OUTCOME_UNKNOWN",
                message = "动作可能已执行，但系统未在时限内返回结果；请先重新观察，避免重复操作",
            )
        }
    }

    private enum class ActionDispatch {
        NOT_DISPATCHED,
        ACCEPTED,
        REJECTED,
        OUTCOME_UNKNOWN,
    }

    private enum class GestureDispatch {
        COMPLETED,
        CANCELLED,
        NOT_DISPATCHED,
        OUTCOME_UNKNOWN,
    }

    private sealed interface MainThreadCallResult<out T> {
        data class Completed<T>(val value: T?) : MainThreadCallResult<T>
        data object NOT_STARTED : MainThreadCallResult<Nothing>
        data object OUTCOME_UNKNOWN : MainThreadCallResult<Nothing>
    }

    data class ScreenshotCaptureResult(
        val bitmap: Bitmap?,
        val complete: Boolean,
        val expectedWindows: Int,
        val capturedWindows: Int,
        val missingWindowIds: List<Int>,
        val failureCodes: Map<Int, Int>,
        val timedOut: Boolean,
        val criticalWindowMissing: Boolean,
    ) {
        val partial: Boolean get() = bitmap != null && !complete

        companion object {
            fun unavailable(): ScreenshotCaptureResult = ScreenshotCaptureResult(
                bitmap = null,
                complete = false,
                expectedWindows = 0,
                capturedWindows = 0,
                missingWindowIds = emptyList(),
                failureCodes = emptyMap(),
                timedOut = false,
                criticalWindowMissing = false,
            )

            fun blockedByUnknownWindow(
                expectedWindows: Int,
                windowIds: List<Int>,
            ): ScreenshotCaptureResult = ScreenshotCaptureResult(
                bitmap = null,
                complete = false,
                expectedWindows = expectedWindows,
                capturedWindows = 0,
                missingWindowIds = windowIds,
                failureCodes = emptyMap(),
                timedOut = false,
                criticalWindowMissing = true,
            )
        }
    }

    data class ClipboardReadResult(
        val ok: Boolean,
        val text: String = "",
        val code: String = "",
    ) {
        companion object {
            fun failure(code: String = "CLIPBOARD_UNAVAILABLE_OR_EMPTY"): ClipboardReadResult =
                ClipboardReadResult(ok = false, code = code)
        }
    }

    internal data class ScrollActionResult(
        val ok: Boolean,
        val direction: ScrollDirection,
        val moved: Boolean,
        val atBoundary: Boolean?,
        val code: String = "",
        val message: String = "",
        val method: String = "",
        val deltaX: Int? = null,
        val deltaY: Int? = null,
        val verifiedBy: String = "",
        val elapsedMs: Long = 0L,
        val targetIndex: Int? = null,
    ) {
        companion object {
            fun boundary(
                direction: ScrollDirection,
                method: String,
                targetIndex: Int?,
                elapsedMs: Long,
            ): ScrollActionResult = ScrollActionResult(
                ok = true,
                direction = direction,
                moved = false,
                atBoundary = true,
                method = method,
                verifiedBy = "action_list",
                elapsedMs = elapsedMs,
                targetIndex = targetIndex,
            )

            fun failure(
                direction: ScrollDirection,
                code: String,
                message: String,
                method: String = "",
                targetIndex: Int? = null,
                deltaX: Int? = null,
                deltaY: Int? = null,
                elapsedMs: Long = 0L,
            ): ScrollActionResult = ScrollActionResult(
                ok = false,
                direction = direction,
                moved = false,
                atBoundary = null,
                code = code,
                message = message,
                method = method,
                targetIndex = targetIndex,
                deltaX = deltaX,
                deltaY = deltaY,
                elapsedMs = elapsedMs,
            )
        }
    }

    enum class NodeSnapshotStatus {
        AVAILABLE, EMPTY, NO_WINDOW, ROOT_UNAVAILABLE, TIMEOUT, BUSY, SERVICE_UNAVAILABLE, QUERY_FAILED,
    }

    data class ObservedWindow(
        val packageName: String?,
        val windowId: Int,
        val displayId: Int,
        val focused: Boolean,
        val active: Boolean,
    )

    data class NodeSnapshotObservation(
        val status: NodeSnapshotStatus,
        val snapshot: NodeSnapshot? = null,
        val window: ObservedWindow? = null,
    )

    class NodeSnapshot internal constructor(
        val id: String,
        internal val serviceToken: Long,
        val packageName: String,
        val windowId: Int,
        /** 快照取自哪块屏；节点动作必须回到同一块屏校验，不许借用默认屏的活动窗口。 */
        val displayId: Int,
        internal val contentGeneration: Long,
        val capturedAtElapsedMs: Long,
        val truncated: Boolean,
        internal val indexedNodes: List<IndexedNode>,
    ) {
        val nodes: List<UiNode> = indexedNodes.map(IndexedNode::toUiNode)

        internal fun hasUnambiguousIdentity(target: IndexedNode): Boolean {
            if (!target.hasStrongIdentity()) return false
            val hasUniqueId = target.uniqueId.isNotBlank()
            val matches = if (hasUniqueId) {
                indexedNodes.count { candidate -> candidate.uniqueId == target.uniqueId }
            } else {
                indexedNodes.count(target::sameSemanticIdentity)
            }
            return AccessibilityIdentityFreshnessPolicy.canBypassContentChange(
                hasUniqueId = hasUniqueId,
                snapshotTruncated = truncated,
                identityMatchCount = matches,
            )
        }

        internal fun canRelocateByGeometry(target: IndexedNode): Boolean {
            val hasStrongIdentity = target.hasStrongIdentity()
            val matches = if (hasStrongIdentity) {
                0
            } else {
                indexedNodes.count { candidate ->
                    candidate.windowId == target.windowId &&
                        candidate.packageName == target.packageName &&
                        candidate.className == target.className &&
                        candidate.bounds == target.bounds
                }
            }
            return AccessibilityGeometryFreshnessPolicy.canRelocateByGeometry(
                hasStrongIdentity = hasStrongIdentity,
                snapshotTruncated = truncated,
                geometryMatchCount = matches,
            )
        }
    }

    data class UiNode(
        val index: Int,
        val text: String,
        val desc: String,
        val className: String,
        val packageName: String,
        val viewId: String,
        val bounds: Rect,
        val clickable: Boolean,
        val longClickable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val editable: Boolean,
        val password: Boolean,
        val enabled: Boolean,
        /** 开关、勾选框等的状态；null 表示节点不可勾选。 */
        val checked: Boolean? = null,
        val selected: Boolean = false,
        /** 输入框提示语，只在内容为空时有意义，用于识别"这是哪个输入框"。 */
        val hint: String = "",
    )

    internal data class IndexedNode(
        val index: Int,
        val node: AccessibilityNodeInfo,
        val uniqueId: String,
        val windowId: Int,
        val text: String,
        val desc: String,
        val className: String,
        val packageName: String,
        val viewId: String,
        val bounds: Rect,
        val clickable: Boolean,
        val longClickable: Boolean,
        val scrollable: Boolean,
        val focused: Boolean,
        val editable: Boolean,
        val password: Boolean,
        val enabled: Boolean,
        val checked: Boolean?,
        val selected: Boolean,
        val hint: String,
        val clickTarget: NodeActionTarget?,
        val longClickTarget: NodeActionTarget?,
        val scrollTarget: NodeActionTarget?,
        val aggregatedText: Boolean = false,
    ) {
        fun hasStrongIdentity(): Boolean = identity().strong

        fun sameSemanticIdentity(other: IndexedNode): Boolean =
            windowId == other.windowId &&
                packageName == other.packageName &&
                className == other.className &&
                viewId == other.viewId &&
                text == other.text &&
                desc == other.desc

        fun identityMatches(refreshed: AccessibilityNodeInfo, ensureActive: () -> Unit = {}): Boolean {
            val refreshedIdentity = if (aggregatedText) {
                val atom = AccessibilityNodeTreeCollector.inspectAtomContainer(refreshed, ensureActive)
                val currentAggregated = (atom as? AccessibilityNodeTreeCollector.AtomInspection.Atomic)?.aggregatedText
                    ?: return false
                AccessibilityNodeIdentity(
                    uniqueId = refreshed.uniqueId.orEmpty(),
                    windowId = refreshed.windowId,
                    packageName = refreshed.packageName?.toString().orEmpty(),
                    className = refreshed.className?.toString().orEmpty(),
                    viewId = refreshed.viewIdResourceName.orEmpty(),
                    text = currentAggregated,
                    description = "",
                    password = refreshed.isPassword,
                )
            } else {
                refreshed.toIdentity()
            }
            return identity().matches(refreshedIdentity)
        }

        /** 几何身份：同窗口、同包、同类、同框且当前仍可见可用，才算还是观察时那个控件。 */
        fun sameGeometry(refreshed: AccessibilityNodeInfo): Boolean =
            windowId == refreshed.windowId &&
                packageName == refreshed.packageName?.toString().orEmpty() &&
                className == refreshed.className?.toString().orEmpty() &&
                bounds == Rect().also { refreshed.getBoundsInScreen(it) } &&
                refreshed.isVisibleToUser &&
                refreshed.isEnabled

        private fun identity(): AccessibilityNodeIdentity = AccessibilityNodeIdentity(
            uniqueId = uniqueId,
            windowId = windowId,
            packageName = packageName,
            className = className,
            viewId = viewId,
            text = text,
            description = desc,
            password = password,
        )

        fun isAnchoredInPlace(refreshed: AccessibilityNodeInfo): Boolean {
            val hasAnchorIdentity = hasStrongIdentity() || viewId.isNotBlank() || clickable
            if (!hasAnchorIdentity) return false
            val currentBounds = refreshed.boundsInScreenRect()
            if (currentBounds.isEmpty || bounds.isEmpty) return false
            val centerClose =
                kotlin.math.abs(currentBounds.centerX() - bounds.centerX()) <= MAX_STATIC_NODE_DRIFT_PX &&
                    kotlin.math.abs(currentBounds.centerY() - bounds.centerY()) <= MAX_STATIC_NODE_DRIFT_PX
            if (!centerClose) return false
            if (hasStrongIdentity()) return true
            return kotlin.math.abs(currentBounds.width() - bounds.width()) <= MAX_STATIC_ICON_SIZE_DRIFT_PX &&
                kotlin.math.abs(currentBounds.height() - bounds.height()) <= MAX_STATIC_ICON_SIZE_DRIFT_PX
        }

        private fun AccessibilityNodeInfo.toIdentity(): AccessibilityNodeIdentity =
            AccessibilityNodeIdentity(
                uniqueId = uniqueId.orEmpty(),
                windowId = windowId,
                packageName = packageName?.toString().orEmpty(),
                className = className?.toString().orEmpty(),
                viewId = viewIdResourceName.orEmpty(),
                text = (if (isShowingHintText) "" else text?.toString().orEmpty())
                    .take(AccessibilityNodeTreeCollector.MAX_NODE_TEXT_CHARS),
                description = contentDescription?.toString().orEmpty()
                    .take(AccessibilityNodeTreeCollector.MAX_NODE_DESC_CHARS),
                password = isPassword,
            )

        fun toUiNode(): UiNode =
            UiNode(
                index = index,
                text = text,
                desc = desc,
                className = className,
                packageName = packageName,
                viewId = viewId,
                bounds = bounds,
                clickable = clickable,
                longClickable = longClickable,
                scrollable = scrollable,
                focused = focused,
                editable = editable,
                password = password,
                enabled = enabled,
                checked = checked,
                selected = selected,
                hint = hint,
            )
    }

    internal data class NodeActionTarget(
        val node: AccessibilityNodeInfo,
        val identity: AccessibilityNodeIdentity,
    ) {
        fun resolveFor(descendant: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!runCatching { node.refresh() }.getOrDefault(false)) return null
            if (!node.isVisibleToUser || !node.isEnabled) return null
            val refreshedIdentity = AccessibilityNodeIdentity(
                uniqueId = node.uniqueId.orEmpty(),
                windowId = node.windowId,
                packageName = node.packageName?.toString().orEmpty(),
                className = node.className?.toString().orEmpty(),
                viewId = node.viewIdResourceName.orEmpty(),
                text = node.text?.toString().orEmpty().take(120),
                description = node.contentDescription?.toString().orEmpty().take(120),
                password = node.isPassword,
            )
            if (!identity.matches(refreshedIdentity)) return null
            var current: AccessibilityNodeInfo? = descendant
            var depth = 0
            while (current != null && depth <= MAX_UI_TREE_DEPTH) {
                if (current == node) return node
                current = current.parent
                depth++
            }
            return null
        }

        companion object {
            fun capture(node: AccessibilityNodeInfo): NodeActionTarget = NodeActionTarget(
                node = node,
                identity = AccessibilityNodeIdentity(
                    uniqueId = node.uniqueId.orEmpty(),
                    windowId = node.windowId,
                    packageName = node.packageName?.toString().orEmpty(),
                    className = node.className?.toString().orEmpty(),
                    viewId = node.viewIdResourceName.orEmpty(),
                    text = node.text?.toString().orEmpty().take(120),
                    description = node.contentDescription?.toString().orEmpty().take(120),
                    password = node.isPassword,
                ),
            )
        }
    }

    companion object {
        private const val CLIP_LABEL = "eta_agent"
        private const val WINDOW_POLL_FALLBACK_MS = 80L
        /** 静默等待：至少等这么久、看到变化后再静默这么久才提前返回。 */
        private const val SETTLE_MIN_WAIT_MS = 120L
        private const val SETTLE_QUIET_GAP_MS = 70L
        private const val SETTLE_POLL_MS = 10L
        /** 不聚焦直接填字时用来找输入框的节点上限，与 `input_text` 允许的长度无关。 */
        private const val MAX_UNFOCUSED_NODES = 120
        /** 写入后按内容复核的次数与间隔：只在系统回了"结果未知"时才付这几百毫秒。 */
        private const val UNFOCUSED_SETTLE_ROUNDS = 4
        private const val UNFOCUSED_SETTLE_INTERVAL_MS = 120L
        /** 刚点完输入框时焦点常常晚到；按 120ms 间隔最多等 6 次（约 720ms）。 */
        private const val INPUT_FOCUS_ATTEMPTS = 6
        private const val INPUT_FOCUS_INTERVAL_MS = 120L
        /** 状态栏、导航栏、通知栏都属于它：每屏都在，合并窗口树时跳过。 */
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val MAX_UI_TREE_DEPTH = 24
        private const val UI_TREE_VISIT_MULTIPLIER = 8
        private const val MIN_UI_TREE_VISITED_NODES = 128
        private const val MAX_UI_TREE_VISITED_NODES = 960
        private const val SCROLL_GESTURE_DURATION_MS = 300L
        private const val NODE_LONG_PRESS_VISUAL_MS = 240
        private const val NODE_SCROLL_VISUAL_MS = 340
        private const val SCROLL_VERIFY_TIMEOUT_MS = 520L
        private const val GESTURE_CALLBACK_GRACE_MS = 1_500L

        /**
         * 映射屏连续拖动的节拍。
         *
         * 8ms = 半格垂直同步。段长与节拍取一样长，靠"先排下一段、再由上一段播完"留出一整段余量：
         * 派发偶尔迟一下也不会把这一串断在半路。实测 1.5 秒拖动里第一下移动 28ms 就到应用手里
         * （16ms 那档是 47ms），4 秒长拖 441 段、224 个移动事件铺满 3985ms、没有一次超过 40ms 的断层。
         * 排队超过 48ms 就这一拍不补——那是系统在忙，继续补只会让手指停下之后画面还在补旧路。
         */
        private const val DRAG_TICK_MS = 8L
        private const val DRAG_SEGMENT_MS = 8L
        private const val DRAG_FINAL_SEGMENT_MS = 12L
        private const val DRAG_MAX_QUEUE_MS = 48L

        /**
         * 15 秒没收到新位置就当这次拖动已经没人管了，自己松手。
         *
         * 界面侧正常每帧都在喂位置；不喂只有两种可能——手指真的停着（可能，但十几秒不动一根手指
         * 已经不像在拖了），或者页面被销毁而那条协程没回调 onDragCancel（真会发生）。后者会让我们
         * 一直续着这一串，等于把一根手指永远按在那块屏上，所以宁可松手。
         */
        private const val DRAG_IDLE_TIMEOUT_MS = 15_000L
        private const val MAIN_SYNC_TIMEOUT_SECONDS = 3L
        private const val SCROLL_EVENT_OBSERVATION_TIMEOUT_MS =
            MAIN_SYNC_TIMEOUT_SECONDS * 1_000L +
                SCROLL_GESTURE_DURATION_MS +
                GESTURE_CALLBACK_GRACE_MS +
                SCROLL_VERIFY_TIMEOUT_MS
        private const val SCROLL_EVENT_QUEUE_CAPACITY = 1
        private const val MAX_SCROLL_SIGNALS = 64
        private const val MAX_STATIC_NODE_DRIFT_PX = 48
        private const val MAX_STATIC_ICON_SIZE_DRIFT_PX = 24
        private val TEXT_VERIFY_RETRY_DELAYS_MS = longArrayOf(30L, 60L, 100L, 150L)

        private val GESTURE_CALLBACK_THREAD = HandlerThread("agent-gesture-callback").apply {
            isDaemon = true
            start()
        }
        private val GESTURE_CALLBACK_HANDLER = Handler(GESTURE_CALLBACK_THREAD.looper)

        /**
         * 进程级 executor 不在 service 重连时 shutdownNow；否则已经由框架创建、
         * 尚在队列中的 ScreenshotResult 无法进入回调释放 HardwareBuffer。
         */
        private val SCREENSHOT_EXECUTOR: ExecutorService =
            Executors.newFixedThreadPool(2) { runnable ->
                Thread(runnable, "agent-screenshot-callback").apply { isDaemon = true }
            }

        /** 一帧取帧的等待上限：观看页连着跑，超时就当这一帧没有，不能把页面卡住。 */
        private const val DISPLAY_FRAME_TIMEOUT_MS = 1_200L

        /**
         * 合并截图占门的记时长：那条路自己的等待是 2 秒，这里多给 200ms 覆盖提交与合并的边角。
         *
         * 只用来把"观看页那 1.2 秒的超时"分成两种——门被代理占着的（这一帧没有，绝不许发 adb），
         * 和这条路自己没了的（照旧退回抓屏，观看页宁可慢不能一直瞎）。宁可多记一点：
         * 多让一帧只是画面慢一点，抢代理的连接才是这档要避免的事。
         */
        private const val WINDOW_SCREENSHOT_BURST_MS = 2_200L

        /**
         * 「截图间隔太短」的错误码。SDK 只把 `ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR` 公开成了名字，
         * 其余几个（含这个）在桩里是隐藏的，所以只能按框架值写死——AOSP 与 CTS 都用 3。
         * 认错了也不会瞎：日志把原始 `rc=` 一并留下，且非 3 一律按真失败退回抓屏。
         */
        private const val SCREENSHOT_ERROR_INTERVAL_TOO_SHORT = 3

        private val SERVICE_TOKENS = AtomicLong(0)
        private val SNAPSHOT_IDS = AtomicLong(0)
        private val CLIP_IDS = AtomicLong(0)

        @Volatile
        private var instance: AgentAccessibilityService? = null

        fun current(): AgentAccessibilityService? = instance

        fun isAvailable(): Boolean = instance != null
    }

    private enum class NodeValidationScope {
        DEFAULT,
        SCROLL_CONTAINER,
        EDITABLE_TARGET,
    }

    private sealed interface NodeValidation {
        data class Valid(val indexedNode: IndexedNode) : NodeValidation
        data class Invalid(val result: NodeActionResult) : NodeValidation
    }
}
