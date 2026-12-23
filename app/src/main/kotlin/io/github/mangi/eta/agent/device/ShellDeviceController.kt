package io.github.mangi.eta.agent.device

import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.accessibility.AgentDisplayTarget
import io.github.mangi.eta.agent.media.AgentImageCodec
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.phone.ClipboardReadOperations
import io.github.mangi.eta.agent.phone.ClipboardReadOutcome
import io.github.mangi.eta.agent.virtualdisplay.CanvasRoutingPolicy
import io.github.mangi.eta.core.AgentLogger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Display
import java.io.StringReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

internal class ShellDeviceController(
    private val logger: AgentLogger,
    private val screenshotExcludedPackages: () -> Set<String> = { emptySet() },
    private val shellBackend: () -> ShellDeviceBackend = ShellDeviceBackends.provider(logger),
    private val context: Context? = null,
) {
    /** displayId → SurfaceFlinger 稳定 id；建屏方换屏会换 id，所以按 displayId 分桶缓存。 */
    private val stableScreenshotDisplayId = ConcurrentHashMap<Int, String>()

    /** 命令本身之外还要带回它用的缓存桶：命令失败时按这个桶把稳定 id 踢掉（见 [shellScreenshotCommand]）。 */
    private data class ScreenshotCommand(val command: String, val cacheKey: Int?)

    data class Observation(
        val content: String,
        val image: AgentModelClient.ModelImage?,
        val elementObservation: ElementObservation?,
        val coordinateSpace: CoordinateSpace?,
        val treeMillis: Long = 0L,
        val screenshotMillis: Long = 0L,
    )

    data class ElementObservation(
        val id: String,
        val source: ElementSource,
        val packageName: String,
        val windowId: Int?,
        val nodes: List<UiNode>,
        val maxNodes: Int,
        val truncated: Boolean,
        val treeSignature: String = "",
        internal val accessibilitySnapshot: AgentAccessibilityService.NodeSnapshot? = null,
    )

    enum class ElementSource(val wireName: String) {
        ACCESSIBILITY("accessibility"),
        UIAUTOMATOR("uiautomator"),
    }

    data class CoordinateSpace(
        val screenWidth: Int,
        val screenHeight: Int,
        val screenshotWidth: Int,
        val screenshotHeight: Int
    ) {
        fun fromScreenshot(x: Int, y: Int): ScreenPoint {
            require(x in 0 until screenshotWidth && y in 0 until screenshotHeight) {
                "截图坐标超出范围：($x,$y) not in ${screenshotWidth}x$screenshotHeight"
            }
            return ScreenPoint(
                x = (x.toFloat() * screenWidth / screenshotWidth).toInt(),
                y = (y.toFloat() * screenHeight / screenshotHeight).toInt()
            )
        }

        fun summary(): String =
            "screen=${screenWidth}x$screenHeight,screenshot=${screenshotWidth}x$screenshotHeight"
    }

    data class ScreenPoint(val x: Int, val y: Int)

    fun screenDimensions(): Pair<Int, Int> = screenSize()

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
        val checked: Boolean? = null,
        val selected: Boolean = false,
        val hint: String = "",
    ) {
        val centerX: Int get() = bounds.centerX()
        val centerY: Int get() = bounds.centerY()
    }

    fun observe(includeScreenshot: Boolean, includeUiTree: Boolean, maxNodes: Int): Observation {
        val accessibility = AgentAccessibilityService.current()
        if (accessibility == null && !shellAvailable()) {
            return Observation(accessibilityUnavailable(), null, null, null)
        }
        val nodeLimit = maxNodes.coerceIn(1, 120)
        val display = screenSize()
        val focus = accessibility
            ?.currentPackageName()
            ?.takeIf { it.isNotBlank() }
            ?.let { packageName ->
                JSONObject()
                    .put("package", packageName)
                    .put("component", packageName)
                    .put("source", "accessibility")
            }
            ?: focusedWindow()
        val treeStartedAt = SystemClock.elapsedRealtime()
        var treeFailure: String? = null
        val elementObservation = if (includeUiTree) {
            val accessibilitySnapshot = accessibility?.let { captureSnapshotWithRetry(it, nodeLimit) }
            if (accessibilitySnapshot != null) {
                ElementObservation(
                    id = accessibilitySnapshot.id,
                    source = ElementSource.ACCESSIBILITY,
                    packageName = accessibilitySnapshot.packageName,
                    windowId = accessibilitySnapshot.windowId,
                    nodes = accessibilitySnapshot.nodes.map { it.toUiNode() },
                    maxNodes = nodeLimit,
                    truncated = accessibilitySnapshot.truncated,
                    accessibilitySnapshot = accessibilitySnapshot,
                )
            } else if (shellAvailable() && activeAgentDisplayId() == null) {
                val read = dumpUiTree(nodeLimit)
                treeFailure = read.failure
                read.nodes.takeIf { read.failure == null }?.let { rootNodes ->
                    ElementObservation(
                        id = "u${ROOT_OBSERVATION_IDS.incrementAndGet()}",
                        source = ElementSource.UIAUTOMATOR,
                        packageName = rootNodes.firstOrNull()?.packageName.orEmpty(),
                        windowId = null,
                        nodes = rootNodes,
                        maxNodes = nodeLimit,
                        truncated = rootNodes.size >= nodeLimit,
                        treeSignature = uiTreeSignature(rootNodes),
                    )
                }
            } else {
                null
            }
        } else {
            null
        }
        val treeMillis = if (includeUiTree) SystemClock.elapsedRealtime() - treeStartedAt else 0L
        val treeNote = when {
            !includeUiTree || elementObservation != null -> null
            activeAgentDisplayId() != null ->
                "代理屏当前没有可访问的窗口；uiautomator 无法按屏号取树，已拒绝用主屏的树顶替。请先在该屏打开应用，或用截图定位"
            treeFailure != null -> treeFailure
            else -> null
        }
        val nodes = elementObservation?.nodes.orEmpty()
        val screenshotStartedAt = SystemClock.elapsedRealtime()
        val capture = if (includeScreenshot) captureScreenshot() else ScreenCapture.notRequested()
        val screenshotMillis =
            if (includeScreenshot) SystemClock.elapsedRealtime() - screenshotStartedAt else 0L
        val image = capture.image
        val coordinateSpace = if (image?.width != null && image.height != null) {
            CoordinateSpace(
                screenWidth = display.first,
                screenHeight = display.second,
                screenshotWidth = image.width,
                screenshotHeight = image.height
            )
        } else {
            null
        }
        val agentDisplay = activeAgentDisplayId()
        val nodeProjection = UiNodeModelJson.project(nodes.map { it.modelJson() })
        val json = JSONObject()
            .put("ok", true)
            .put("tool", "observe_screen")
            .put("canvas", canvasLabel(agentDisplay))
            .put("display_id", agentDisplay ?: Display.DEFAULT_DISPLAY)
            .put("screen", JSONObject().put("width", display.first).put("height", display.second))
            .put(
                "accessibility",
                JSONObject()
                    .put("available", accessibility != null)
                    .put("package", accessibility?.currentPackageName().orEmpty())
                    .put(
                        "note",
                        if (accessibility != null) {
                            "节点来自无障碍服务，支持 tap_element、type_text、scroll_element 等稳定节点动作"
                        } else if (shellAvailable()) {
                            "无障碍服务未启用，节点来自 uiautomator；坐标与输入动作由 ${shell().label} 执行身份完成"
                        } else {
                            "无障碍服务未启用，且没有可用的 Root/adb 执行身份，只能返回无坐标动作支持的节点"
                        },
                    )
            )
            .put(
                "coordinate_contract",
                if (coordinateSpace == null) {
                    JSONObject()
                        .put("note", "坐标工具必须显式填写 coordinate_space：ui_nodes 的 center/bounds 用 screen；本次未附图")
                } else {
                    JSONObject()
                        .put("recommended_coordinate_space", "normalized")
                        .put(
                            "screenshot",
                            JSONObject()
                                .put("width", coordinateSpace.screenshotWidth)
                                .put("height", coordinateSpace.screenshotHeight)
                        )
                        .put(
                            "screen",
                            JSONObject()
                                .put("width", coordinateSpace.screenWidth)
                                .put("height", coordinateSpace.screenHeight)
                        )
                        .put(
                            "scale_to_screen",
                            JSONObject()
                                .put("x", coordinateSpace.screenWidth.toDouble() / coordinateSpace.screenshotWidth)
                                .put("y", coordinateSpace.screenHeight.toDouble() / coordinateSpace.screenshotHeight)
                        )
                        .put(
                            "note",
                            "看截图定位用 normalized（0–999，相对整屏），不受模型侧图片缩放影响；ui_nodes 的 center/bounds 用 screen",
                        )
                }
            )
            .put("focus", focus)
            .put("observation_id", elementObservation?.id ?: JSONObject.NULL)
            .put("observation_source", elementObservation?.source?.wireName ?: JSONObject.NULL)
            .put("window_id", elementObservation?.windowId ?: JSONObject.NULL)
            .put("node_limit", elementObservation?.maxNodes ?: 0)
            .put("ui_tree_truncated", (elementObservation?.truncated ?: false) || nodeProjection.omitted)
            .put("ui_nodes", nodeProjection.nodes)
            .put("ui_summary", nodeProjection.summary)
            .apply { treeNote?.let { put("tree_note", it) } }
            .put(
                "screenshot",
                if (image == null) {
                    capture.toJson().put("attached", false)
                } else {
                    capture.toJson()
                        .put("attached", true)
                        .put("mime_type", image.mimeType)
                        .put("bytes", image.bytes)
                        .put("width", image.width)
                        .put("height", image.height)
                }
            )
        return Observation(
            content = json.toString(),
            image = image,
            elementObservation = elementObservation,
            coordinateSpace = coordinateSpace,
            treeMillis = treeMillis,
            screenshotMillis = screenshotMillis,
        )
    }

    /**
     * 换屏或弹窗那一瞬根节点会短暂为 null；立刻退到 uiautomator 整屏 dump 要两三秒。
     * 先按几十毫秒的间隔重试，真拿不到再兜底。
     */
    private fun captureSnapshotWithRetry(
        accessibility: AgentAccessibilityService,
        nodeLimit: Int,
    ): AgentAccessibilityService.NodeSnapshot? {
        var snapshot = accessibility.captureNodeSnapshot(nodeLimit)
        if (snapshot != null) return snapshot
        val startedAt = SystemClock.elapsedRealtime()
        var attempt = 1
        while (attempt < OBSERVE_TREE_ATTEMPTS) {
            Thread.sleep(OBSERVE_TREE_RETRY_INTERVAL_MS * attempt)
            attempt++
            snapshot = accessibility.captureNodeSnapshot(nodeLimit)
            if (snapshot != null) {
                logger.info(
                    "Agent device action=observe_tree_retry attempts=$attempt " +
                        "waited_ms=${SystemClock.elapsedRealtime() - startedAt}",
                )
                return snapshot
            }
        }
        logger.warn(
            "Agent device action=observe_tree outcome=unavailable attempts=$attempt " +
                "waited_ms=${SystemClock.elapsedRealtime() - startedAt}",
        )
        return null
    }

    fun tap(x: Int, y: Int): String {
        if (AgentAccessibilityService.current() == null && !shellAvailable()) return accessibilityUnavailable()
        validatePoint(x, y)
        AgentAccessibilityService.current()?.let { service ->
            val result = service.gestureTap(x.toFloat(), y.toFloat())
            if (result.ok) {
                waitForUiSettle("tap")
                return nodeActionJson("tap", result)
            }
            if (!GestureFallbackPolicy.mayFallbackToRoot(result.code)) {
                return nodeActionJson("tap", result)
            }
            if (!shellAvailable()) return nodeActionJson("tap", result)
        }
        return inputCommand("input tap $x $y", "tap")
    }

    fun longPress(x: Int, y: Int, durationMs: Int): String {
        if (AgentAccessibilityService.current() == null && !shellAvailable()) return accessibilityUnavailable()
        validatePoint(x, y)
        val duration = durationMs.coerceIn(300, 3_000)
        AgentAccessibilityService.current()?.let { service ->
            val result = service.gestureTap(x.toFloat(), y.toFloat(), duration.toLong())
            if (result.ok) {
                waitForUiSettle("long_press")
                return nodeActionJson("long_press", result.copy(method = "GESTURE_LONG_PRESS"))
            }
            if (!GestureFallbackPolicy.mayFallbackToRoot(result.code)) {
                return nodeActionJson("long_press", result)
            }
            if (!shellAvailable()) return nodeActionJson("long_press", result)
        }
        return inputCommand("input swipe $x $y $x $y $duration", "long_press")
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        if (AgentAccessibilityService.current() == null && !shellAvailable()) return accessibilityUnavailable()
        validatePoint(x1, y1)
        validatePoint(x2, y2)
        val duration = durationMs.coerceIn(100, 2_000)
        AgentAccessibilityService.current()?.let { service ->
            val result = service.gestureSwipe(
                x1.toFloat(),
                y1.toFloat(),
                x2.toFloat(),
                y2.toFloat(),
                duration.toLong(),
            )
            if (result.ok) {
                waitForUiSettle("swipe")
                return nodeActionJson("swipe", result)
            }
            if (!GestureFallbackPolicy.mayFallbackToRoot(result.code)) {
                return nodeActionJson("swipe", result)
            }
            if (!shellAvailable()) return nodeActionJson("swipe", result)
        }
        return inputCommand("input swipe $x1 $y1 $x2 $y2 $duration", "swipe")
    }

    fun scroll(
        direction: String,
        amount: String = "",
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        val parsed = ScrollDirection.parse(direction)
            ?: return scrollErrorJson(
                "scroll",
                null,
                "INVALID_ARGUMENT",
                "direction 仅支持 up/down/left/right",
            )
        val parsedAmount = ScrollAmount.parse(amount)
            ?: return scrollErrorJson("scroll", parsed, "INVALID_ARGUMENT", "amount 仅支持 small/page")
        AgentAccessibilityService.current()?.let { service ->
            return scrollActionJson("scroll", service.scrollCurrent(parsed, parsedAmount, displayId))
        }
        if (!shellAvailable()) return accessibilityUnavailable()
        val beforeNodes = dumpUiNodes(120)
        val targetBounds = beforeNodes
            .asSequence()
            .filter(UiNode::scrollable)
            .maxByOrNull { node -> node.bounds.width().toLong() * node.bounds.height().toLong() }
            ?.bounds
            ?: screenContentBounds()
        return shellScroll(
            tool = "scroll",
            direction = parsed,
            bounds = targetBounds,
            beforeNodes = beforeNodes,
            maxNodes = 120,
            targetIndex = null,
            amount = parsedAmount,
        )
    }

    fun inputText(text: String): String {
        if (text.isEmpty()) return errorJson("INVALID_ARGUMENT", "text 不能为空")
        if (text.length > MAX_INPUT_TEXT_CHARS) {
            return errorJson("TEXT_TOO_LONG", "input_text 最多支持 $MAX_INPUT_TEXT_CHARS 个字符")
        }
        AgentAccessibilityService.current()?.let { service ->
            val focused = service.inputTextFocused(text)
            if (focused.ok) {
                waitForUiSettle("input_text")
                return nodeActionJson("input_text", focused)
            }
            if (focused.code != "NO_FOCUSED_EDITABLE") return nodeActionJson("input_text", focused)
            // 没有聚焦的输入框时，与其点一下把键盘叫出来（然后被迫去抢用户的输入法座位），
            // 不如直接写给屏上唯一的那个可编辑节点：不请求焦点就不会有软键盘。
            val unfocused = service.inputTextUniqueEditable(text)
            if (unfocused.ok) waitForUiSettle("input_text")
            return nodeActionJson("input_text", unfocused)
        }
        return errorJson(
            "ACCESSIBILITY_UNAVAILABLE",
            "input_text 需要无障碍服务确认真实输入焦点；本次未发送任何按键",
        )
    }

    fun replaceText(
        text: String,
        index: Int?,
        observation: ElementObservation?,
    ): String {
        if (text.length > MAX_REPLACE_TEXT_CHARS) {
            return errorJson("TEXT_TOO_LONG", "replace_text 最多支持 $MAX_REPLACE_TEXT_CHARS 个字符")
        }
        AgentAccessibilityService.current()?.let { service ->
            val snapshot = observation?.accessibilitySnapshot
            val result = service.setTextNode(snapshot, index, text)
            if (result.ok) {
                waitForUiSettle("replace_text")
                return nodeActionJson("replace_text", result)
            }
            return nodeActionJson("replace_text", result)
        }
        return errorJson("ACCESSIBILITY_UNAVAILABLE", "replace_text 需要先启用 Eta Agent 无障碍服务")
    }

    fun clearText(index: Int?, observation: ElementObservation?): String =
        replaceText("", index, observation).let { result ->
            val json = JSONObject(result)
            json.put("tool", "clear_text").toString()
        }

    fun tapElement(observation: ElementObservation, index: Int): String {
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = AgentAccessibilityService.current()
                ?: return errorJson("ACCESSIBILITY_UNAVAILABLE", "无障碍服务已断开，请重新观察屏幕")
            val result = service.clickNode(snapshot, index)
            if (result.ok) {
                waitForUiSettle("tap")
                return nodeActionJson("tap_element", result)
            }
            return nodeActionJson("tap_element", result)
        }
        if (!shellAvailable()) return shellRequired()
        val resolved = resolveUiAutomatorNode(observation, index)
            ?: return errorJson("STALE_NODE", "无法在当前界面唯一确认目标节点，请重新观察屏幕")
        val node = resolved.node
        return tap(node.centerX, node.centerY).rewriteTool("tap_element")
    }

    fun longPressElement(
        observation: ElementObservation,
        index: Int,
        durationMs: Int,
    ): String {
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = AgentAccessibilityService.current()
                ?: return errorJson("ACCESSIBILITY_UNAVAILABLE", "无障碍服务已断开，请重新观察屏幕")
            val result = service.longClickNode(snapshot, index, durationMs.toLong())
            if (result.ok) {
                waitForUiSettle("long_press")
                return nodeActionJson("long_press_element", result)
            }
            return nodeActionJson("long_press_element", result)
        }
        if (!shellAvailable()) return shellRequired()
        val resolved = resolveUiAutomatorNode(observation, index)
            ?: return errorJson("STALE_NODE", "无法在当前界面唯一确认目标节点，请重新观察屏幕")
        val node = resolved.node
        return longPress(node.centerX, node.centerY, durationMs).rewriteTool("long_press_element")
    }

    fun scrollElement(
        observation: ElementObservation,
        index: Int,
        direction: String,
        amount: String = "",
    ): String {
        val parsed = ScrollDirection.parse(direction)
            ?: return scrollErrorJson(
                "scroll_element",
                null,
                "INVALID_ARGUMENT",
                "direction 仅支持 up/down/left/right",
            )
        val parsedAmount = ScrollAmount.parse(amount)
            ?: return scrollErrorJson("scroll_element", parsed, "INVALID_ARGUMENT", "amount 仅支持 small/page")
        val snapshot = observation.accessibilitySnapshot
        if (snapshot != null) {
            val service = AgentAccessibilityService.current()
                ?: return scrollErrorJson(
                    "scroll_element",
                    parsed,
                    "ACCESSIBILITY_UNAVAILABLE",
                    "无障碍服务已断开，请重新观察屏幕",
                )
            return scrollActionJson(
                tool = "scroll_element",
                result = service.scrollNode(snapshot, index, parsed, parsedAmount),
            )
        }
        if (!shellAvailable()) return shellRequired()
        val resolved = resolveUiAutomatorNode(observation, index)
            ?: return scrollErrorJson(
                "scroll_element",
                parsed,
                "STALE_NODE",
                "无法在当前界面唯一确认滚动目标，请重新观察屏幕",
            )
        val node = resolved.node
        if (!node.scrollable) {
            return scrollErrorJson(
                "scroll_element",
                parsed,
                "NOT_SCROLLABLE",
                "指定节点不可滚动",
            )
        }
        return shellScroll(
            tool = "scroll_element",
            direction = parsed,
            bounds = node.bounds,
            beforeNodes = resolved.currentNodes,
            maxNodes = observation.maxNodes,
            targetIndex = index,
            amount = parsedAmount,
        )
    }

    fun pressKey(
        button: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        val normalized = button.uppercase()
        if (normalized == "PASTE" && !shellAvailable()) return shellRequired()
        val isVirtual = CanvasRoutingPolicy.isVirtualDisplay(displayId)
        AgentAccessibilityService.current()?.let { service ->
            when (normalized) {
                "BACK", "HOME", "RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS" -> {
                    // 虚拟屏上不许走无障碍全局动作：performGlobalAction 不分屏，作用在系统焦点窗口，
                    // 也就是用户正在看的主屏（返回/回主页会直接落到主屏）。这类键只能走下面带 -d 的 input。
                    if (!isVirtual) {
                        val actionResult = service.globalActionResult(normalized)
                        if (actionResult.ok) {
                            waitForUiSettle("press_key")
                            return okJson("press_key", "accessibility").let {
                                JSONObject(it).put("button", normalized).toString()
                            }
                        }
                        if (actionResult.code == "ACTION_OUTCOME_UNKNOWN") {
                            return nodeActionJson("press_key", actionResult).let {
                                JSONObject(it).put("button", normalized).toString()
                            }
                        }
                        if (!shellAvailable()) return nodeActionJson("press_key", actionResult)
                    }
                }
                "ENTER" -> {
                    val result = service.imeEnter(displayId = displayId)
                    if (result.ok) {
                        waitForUiSettle("press_key")
                        return nodeActionJson("press_key", result).let {
                            JSONObject(it).put("button", normalized).toString()
                        }
                    }
                    return nodeActionJson("press_key", result).let {
                        JSONObject(it).put("button", normalized).toString()
                    }
                }
            }
        }
        if (!shellAvailable()) return accessibilityUnavailable()
        val keyCode = when (normalized) {
            "BACK" -> 4
            "HOME" -> 3
            "ENTER" -> 66
            "RECENTS" -> 187
            "PASTE" -> 279
            "NOTIFICATIONS" -> return inputCommand(
                "cmd statusbar expand-notifications",
                "press_key",
            ).let { JSONObject(it).put("button", normalized).toString() }
            "QUICK_SETTINGS" -> return inputCommand(
                "cmd statusbar expand-settings",
                "press_key",
            ).let { JSONObject(it).put("button", normalized).toString() }
            else -> return errorJson("INVALID_ARGUMENT", "button 仅支持 BACK/HOME/ENTER/RECENTS/PASTE/NOTIFICATIONS/QUICK_SETTINGS")
        }
        return inputCommand("input keyevent $keyCode", "press_key", displayId)
    }

    fun waitMs(durationMs: Int): String {
        val duration = durationMs.coerceIn(100, 30_000)
        Thread.sleep(duration.toLong())
        return JSONObject()
            .put("ok", true)
            .put("tool", "wait")
            .put("duration_ms", duration)
            .toString()
    }

    fun waitForText(text: String, timeoutMs: Int, includeDesc: Boolean, matchMode: String): String {
        val needle = text.trim()
        if (needle.isBlank()) return errorJson("INVALID_ARGUMENT", "text 不能为空")
        val timeout = timeoutMs.coerceIn(500, 180_000)
        val deadline = System.currentTimeMillis() + timeout
        var attempts = 0
        var lastReadFailure: String? = null
        while (System.currentTimeMillis() <= deadline) {
            attempts++
            val service = AgentAccessibilityService.current()
            if (service == null && !shellAvailable()) return accessibilityUnavailable()
            val nodes = service
                ?.queryNodes(120)
                ?.map { it.toUiNode() }
                ?.takeIf { it.isNotEmpty() }
                ?: run {
                    val read = if (shellAvailable()) {
                        dumpUiTree(120)
                    } else {
                        UiTreeRead(emptyList(), ScreenReadNotes.TREE_BACKEND_MISSING)
                    }
                    lastReadFailure = read.failure
                    read.nodes
                }
            val match = nodes.firstOrNull { node ->
                val haystacks = if (includeDesc) listOf(node.text, node.desc) else listOf(node.text)
                haystacks.any { value -> matches(value, needle, matchMode) }
            }
            if (match != null) {
                val matchedNode = match.modelJson()
                matchedNode.remove("index")
                matchedNode.put("actionable", false)
                return JSONObject()
                    .put("ok", true)
                    .put("tool", "wait_for_text")
                    .put("attempts", attempts)
                    .put("matched_node", matchedNode)
                    .put("note", "等待查询不会发布元素快照；如需节点动作，请重新调用 observe_screen")
                    .toString()
            }
            Thread.sleep(350)
        }
        return JSONObject()
            .put("ok", false)
            .put("tool", "wait_for_text")
            .put("code", "TIMEOUT")
            .put("message", "等待文本超时：$needle")
            .put("attempts", attempts)
            .apply { lastReadFailure?.let { put("last_tree_read_error", it) } }
            .toString()
    }

    fun waitForPackage(packageName: String, timeoutMs: Int): String {
        val target = packageName.trim()
        if (target.isBlank()) return errorJson("INVALID_ARGUMENT", "package_name 不能为空")
        val timeout = timeoutMs.coerceIn(500, 180_000)
        val deadline = System.currentTimeMillis() + timeout
        var attempts = 0
        var lastPackage = ""
        var lastFocusNote: String? = null
        while (System.currentTimeMillis() <= deadline) {
            attempts++
            val service = AgentAccessibilityService.current()
            if (service == null && !shellAvailable()) return accessibilityUnavailable()
            lastPackage = service?.currentPackageName().orEmpty()
            if (lastPackage == target) {
                return JSONObject()
                    .put("ok", true)
                    .put("tool", "wait_for_package")
                    .put("package_name", target)
                    .put("attempts", attempts)
                    .toString()
            }
            val focus = focusedWindow()
            lastFocusNote = focus.optString("note").takeIf { it.isNotBlank() }
            if (focus.optString("package") == target) {
                return JSONObject()
                    .put("ok", true)
                    .put("tool", "wait_for_package")
                    .put("package_name", target)
                    .put("attempts", attempts)
                    .put("focus", focus)
                    .toString()
            }
            Thread.sleep(350)
        }
        return JSONObject()
            .put("ok", false)
            .put("tool", "wait_for_package")
            .put("code", "TIMEOUT")
            .put("message", "等待应用前台超时：$target")
            .put("last_package", lastPackage)
            .put("attempts", attempts)
            .apply { lastFocusNote?.let { put("last_focus_read_error", it) } }
            .toString()
    }

    fun clipboardSet(context: Context, text: String): String {
        if (text.length > MAX_CLIPBOARD_TEXT_CHARS) {
            return errorJson("TEXT_TOO_LONG", "剪贴板文本最多支持 $MAX_CLIPBOARD_TEXT_CHARS 个字符")
        }
        val serviceResult = AgentAccessibilityService.current()?.copyToClipboard(text)
        val ok = serviceResult?.ok ?: runCatching {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("eta_agent", text))
            true
        }.getOrDefault(false)
        val json = JSONObject()
            .put("ok", ok)
            .put("tool", "set_clipboard")
            .put("chars", text.length)
        if (!ok) {
            json
                .put("code", serviceResult?.code?.ifBlank { null } ?: "CLIPBOARD_WRITE_FAILED")
                .put(
                    "message",
                    serviceResult?.message?.ifBlank { null } ?: "写入系统剪贴板失败",
                )
        }
        return json.toString()
    }

    fun clipboardGet(
        context: Context,
        maxChars: Int = ClipboardReadOperations.DEFAULT_LIMIT,
        offset: Int = 0,
    ): String {
        val serviceResult = AgentAccessibilityService.current()?.readClipboard()
        val result = serviceResult ?: run {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = runCatching { clipboard.primaryClip }.getOrNull()
            if (clip == null || clip.itemCount <= 0) {
                AgentAccessibilityService.ClipboardReadResult.failure()
            } else {
                AgentAccessibilityService.ClipboardReadResult(
                    ok = true,
                    text = clip.getItemAt(0).coerceToText(context)?.toString().orEmpty(),
                )
            }
        }
        val json = ClipboardReadOutcome.page(
            JSONObject()
                .put("ok", result.ok)
                .put("tool", "get_clipboard"),
            text = result.text,
            limit = maxChars,
            offset = offset,
        )
        if (!result.ok) {
            json
                .put("code", result.code)
                .put("message", "剪贴板为空，或当前应用无权读取剪贴板")
        }
        return json.toString()
    }

    fun pasteText(text: String): String {
        if (text.length > MAX_CLIPBOARD_TEXT_CHARS) {
            return errorJson("TEXT_TOO_LONG", "paste_text 最多支持 $MAX_CLIPBOARD_TEXT_CHARS 个字符")
        }
        AgentAccessibilityService.current()?.let { service ->
            val result = service.pasteText(text)
            if (result.ok) {
                waitForUiSettle("input_text")
                return nodeActionJson("paste_text", result)
            }
            return nodeActionJson("paste_text", result)
        }
        return errorJson(
            "ACCESSIBILITY_UNAVAILABLE",
            "paste_text 需要无障碍服务确认真实输入焦点；本次未修改剪贴板",
        )
    }

    fun openSystemPanel(panel: String): String {
        val normalized = panel.lowercase()
        val accessibilityAction = when (normalized) {
            "notifications", "notification" -> "NOTIFICATIONS"
            "quick_settings", "quicksettings", "settings" -> "QUICK_SETTINGS"
            else -> return errorJson("INVALID_ARGUMENT", "panel 仅支持 notifications/quick_settings")
        }
        AgentAccessibilityService.current()?.let { service ->
            val actionResult = service.globalActionResult(accessibilityAction)
            if (actionResult.ok) {
                waitForUiSettle("press_key")
                return okJson("open_system_panel", "accessibility").let {
                    JSONObject(it).put("panel", normalized).toString()
                }
            }
            if (actionResult.code == "ACTION_OUTCOME_UNKNOWN") {
                return nodeActionJson("open_system_panel", actionResult).let {
                    JSONObject(it).put("panel", normalized).toString()
                }
            }
            if (!shellAvailable()) return nodeActionJson("open_system_panel", actionResult)
        }
        if (!shellAvailable()) return accessibilityUnavailable()
        val command = when (accessibilityAction) {
            "NOTIFICATIONS" -> "cmd statusbar expand-notifications"
            else -> "cmd statusbar expand-settings"
        }
        return inputCommand(command, "open_system_panel")
    }

    private fun captureScreenshot(): ScreenCapture {
        val excludedPackages = screenshotExcludedPackages()
        // Android 14 起优先逐窗口截图，排除 Eta 浮层；旧系统只保留满足排除合同的 Root 回退。
        val service = AgentAccessibilityService.current()
        val windowScreenshotSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        if (service != null && windowScreenshotSupported) {
            val captureStartedAt = SystemClock.elapsedRealtime()
            val result = runCatching {
                service.captureScreenshotExcludingOverlays(excludedPackages)
            }.getOrNull()
            val bitmap = result?.bitmap
            if (bitmap != null) {
                val capturedAt = SystemClock.elapsedRealtime()
                val image = try {
                    runCatching {
                        AgentImageCodec.fromScreenBitmap(bitmap, source = "screen")
                    }.onFailure { throwable ->
                        logger.warn(
                            "Agent device action=encode_screenshot outcome=failed " +
                                "source=accessibility type=${throwable.javaClass.simpleName}"
                        )
                    }.getOrNull()
                } finally {
                    bitmap.recycle()
                }
                if (image != null) {
                    logger.debug {
                        "Agent device action=capture_screenshot outcome=completed source=accessibility " +
                            "capture_ms=${capturedAt - captureStartedAt} " +
                            "encode_ms=${SystemClock.elapsedRealtime() - capturedAt} " +
                            "image=${image.width}x${image.height} bytes=${image.bytes}"
                    }
                }
                if (image != null && image.bytes > 0) {
                    return ScreenCapture(
                        image = image,
                        source = "accessibility",
                        complete = result.complete,
                        partial = result.partial,
                        expectedWindows = result.expectedWindows,
                        capturedWindows = result.capturedWindows,
                        missingWindowIds = result.missingWindowIds,
                        failureCodes = result.failureCodes,
                        timedOut = result.timedOut,
                        criticalWindowMissing = result.criticalWindowMissing,
                    )
                }
            }
            if (result?.criticalWindowMissing == true) {
                logger.warn(
                    "Agent device action=capture_screenshot outcome=failed " +
                        "reason=critical_window_missing failures=${result.failureCodes.size}"
                )
                return ScreenCapture(
                    image = null,
                    source = "accessibility",
                    complete = false,
                    partial = false,
                    expectedWindows = result.expectedWindows,
                    capturedWindows = result.capturedWindows,
                    missingWindowIds = result.missingWindowIds,
                    failureCodes = result.failureCodes,
                    timedOut = result.timedOut,
                    criticalWindowMissing = true,
                )
            }
        }
        if (
            !shellAvailable() ||
            !ScreenshotOutcomePolicy.mayFallbackToRoot(
                excludedPackagesPresent = excludedPackages.isNotEmpty(),
                criticalWindowMissing = false,
            )
        ) {
            val code = if (!windowScreenshotSupported) {
                "WINDOW_SCREENSHOT_UNSUPPORTED"
            } else {
                "SCREENSHOT_UNAVAILABLE"
            }
            logger.debug {
                "Agent device action=capture_screenshot outcome=unavailable " +
                    "code=$code excludedPackages=${excludedPackages.size}"
            }
            return ScreenCapture.failed(source = "accessibility", code = code)
        }
        val executor = shell().label
        logger.debug {
            "Agent device action=capture_screenshot outcome=fallback source=$executor"
        }
        // 无需排除入口窗口时才回退 shell screencap；否则宁可返回无图，也不把错误浮窗交给模型。
        val command = shellScreenshotCommand()
        if (command == null) {
            logger.warn(
                "Agent device action=capture_screenshot outcome=unavailable " +
                    "code=SCREENSHOT_DISPLAY_UNRESOLVED",
            )
            return ScreenCapture.failed(
                source = "accessibility",
                code = "SCREENSHOT_DISPLAY_UNRESOLVED",
            )
        }
        val result = shellBytes(command.command, timeoutSeconds = 8)
        if (result.exitCode != 0 || result.output.isEmpty()) {
            // 缓存按 DisplayManager 的屏号，重建的新屏可能复用同一个号，那份稳定 id 指的是已经不存在的旧屏：
            // 号留在缓存里，回退截图就一直失败到进程结束。失败一次就踢掉，下一次重新解析。
            val evicted = command.cacheKey?.let(stableScreenshotDisplayId::remove) != null
            logger.warn(
                "Agent device action=capture_screenshot outcome=failed source=$executor " +
                    "exitCode=${result.exitCode} outputBytes=${result.output.size} " +
                    "errorChars=${result.stderr.length} stableIdEvicted=$evicted"
            )
            return ScreenCapture.failed(source = executor)
        }
        val encodeStartedAt = SystemClock.elapsedRealtime()
        val image = runCatching {
            AgentImageCodec.fromScreenBytes(result.output, source = "screen")
        }.onFailure { throwable ->
            logger.warn(
                "Agent device action=encode_screenshot outcome=failed source=$executor " +
                    "type=${throwable.javaClass.simpleName}"
            )
        }.getOrNull() ?: return ScreenCapture.failed(source = executor)
        logger.debug {
            "Agent device action=capture_screenshot outcome=completed source=$executor " +
                "encode_ms=${SystemClock.elapsedRealtime() - encodeStartedAt} " +
                "image=${image.width}x${image.height} bytes=${image.bytes}"
        }
        return ScreenCapture(
            image = image,
            source = executor,
            complete = true,
            partial = false,
            expectedWindows = 1,
            capturedWindows = 1,
        )
    }

    private fun dumpUiNodes(maxNodes: Int): List<UiNode> = dumpUiTree(maxNodes).nodes

    private fun dumpUiTree(maxNodes: Int): UiTreeRead {
        if (!shellAvailable()) return UiTreeRead(emptyList(), ScreenReadNotes.TREE_BACKEND_MISSING)
        // uiautomator 不支持指定屏号，只会读主屏。代理屏还挂着的时候读到的就是用户那块屏，
        // 把它的树当成代理屏的树交给模型，比干脆没有树更危险（10-26 实测：模型因此对着 Eta 自己的界面点）。
        if (activeAgentDisplayId() != null) {
            logger.warn("Agent device action=dump_ui outcome=skipped reason=agent_display_requires_accessibility")
            return UiTreeRead(emptyList(), ScreenReadNotes.TREE_AGENT_DISPLAY)
        }
        val result = shellText(
            "uiautomator dump --compressed /data/local/tmp/eta_window.xml >/dev/null && " +
                "cat /data/local/tmp/eta_window.xml && rm -f /data/local/tmp/eta_window.xml",
            timeoutSeconds = 10
        )
        if (result.exitCode != 0 || result.output.isBlank()) {
            logger.warn(
                "Agent device action=dump_ui outcome=failed source=${shell().label} " +
                    "exitCode=${result.exitCode} outputChars=${result.output.length}"
            )
            return UiTreeRead(emptyList(), ScreenReadNotes.treeDumpFailed(result.exitCode, result.output.length))
        }
        return UiTreeRead(parseUiNodes(result.output, maxNodes), null)
    }

    /** 节点与「这次到底读到没读到」一起返回：调用方要用后者决定给模型的解释。 */
    private class UiTreeRead(val nodes: List<UiNode>, val failure: String?)

    private fun parseUiNodes(xml: String, maxNodes: Int): List<UiNode> {
        val nodes = mutableListOf<UiNode>()
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(StringReader(xml))
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT && nodes.size < maxNodes) {
            if (event == XmlPullParser.START_TAG && parser.name == "node") {
                val visible = parser.attr("visible-to-user") != "false"
                val bounds = parser.attr("bounds").toRectOrNull()
                if (visible && bounds != null && bounds.width() > 2 && bounds.height() > 2) {
                    val text = parser.attr("text").take(120)
                    val desc = parser.attr("content-desc").take(120)
                    val clickable = parser.attr("clickable").toBoolean()
                    val scrollable = parser.attr("scrollable").toBoolean()
                    val focused = parser.attr("focused").toBoolean()
                    val enabled = parser.attr("enabled") != "false"
                    if (text.isNotBlank() || desc.isNotBlank() || clickable || scrollable || focused) {
                        nodes += UiNode(
                            index = nodes.size,
                            text = text,
                            desc = desc,
                            className = parser.attr("class"),
                            packageName = parser.attr("package"),
                            viewId = parser.attr("resource-id"),
                            bounds = bounds,
                            clickable = clickable,
                            longClickable = parser.attr("long-clickable").toBoolean(),
                            scrollable = scrollable,
                            focused = focused,
                            editable = parser.attr("class").contains("EditText", ignoreCase = true),
                            password = parser.attr("password").toBoolean(),
                            enabled = enabled,
                            checked = parser.attr("checked").toBoolean()
                                .takeIf { parser.attr("checkable").toBoolean() },
                            selected = parser.attr("selected").toBoolean(),
                        )
                    }
                }
            }
            event = parser.next()
        }
        return nodes
    }

    private fun focusedWindow(): JSONObject {
        if (!shellAvailable()) return FocusWindowRead.channelUnavailable()
        val result = shellText("dumpsys window", timeoutSeconds = 8)
        val source = shell().label
        if (result.exitCode != 0 || result.output.isBlank()) {
            logger.warn(
                "Agent device action=focused_window outcome=failed source=$source " +
                    "exitCode=${result.exitCode} outputChars=${result.output.length}"
            )
            return FocusWindowRead.commandFailed(source, result.exitCode, result.output.length)
        }
        val focused = FocusedWindowParser.parse(result.output)
            ?: return FocusWindowRead.noFocusedWindowLine(source)
        return FocusWindowRead.focused(source, focused.rawLine, focused.component, focused.packageName)
    }

    private fun screenSize(): Pair<Int, Int> {
        AgentAccessibilityService.current()?.displaySize()?.let { return it }
        // 无障碍没绑时也要报代理屏自己的尺寸：`wm size` 只有 0 号屏，两屏尺寸不同就会把坐标算歪。
        context?.let { AgentDisplayTarget.find(it) }
            ?.let { AgentDisplayTarget.size(it) }
            ?.let { return it }
        if (!shellAvailable()) throw DeviceControlUnavailableException()
        val result = shellText("wm size", timeoutSeconds = 5)
        return AndroidDisplaySizeParser.parse(result.output)
            ?: error("无法读取屏幕尺寸：${result.output.take(160)}")
    }

    private fun screenContentBounds(): Rect {
        val (width, height) = screenSize()
        return Rect(
            0,
            (height * 0.1f).toInt(),
            width,
            (height * 0.9f).toInt(),
        )
    }

    private fun shellScroll(
        tool: String,
        direction: ScrollDirection,
        bounds: Rect,
        beforeNodes: List<UiNode>,
        maxNodes: Int,
        targetIndex: Int?,
        amount: ScrollAmount = ScrollAmount.PAGE,
    ): String {
        val startedAt = SystemClock.elapsedRealtime()
        val gesture = direction.gestureWithin(bounds, amount)
            ?: return scrollErrorJson(
                tool,
                direction,
                "INVALID_NODE_BOUNDS",
                "滚动区域过小或不在屏幕内",
            )
        val result = shellText(
            scopedInput(
                "input swipe ${gesture.start.x} ${gesture.start.y} " +
                    "${gesture.end.x} ${gesture.end.y} 300",
            ),
            timeoutSeconds = 8,
        )
        if (result.unavailable) return shellRequired()
        val commandOutcome = ShellActionOutcomePolicy.classify(result.exitCode)
        if (commandOutcome == ShellActionOutcomePolicy.Outcome.FAILED) {
            return scrollErrorJson(
                tool,
                direction,
                "COMMAND_FAILED",
                result.output.ifBlank { "exit=${result.exitCode}" },
            )
        }
        if (commandOutcome == ShellActionOutcomePolicy.Outcome.SUCCEEDED) {
            Thread.sleep(450L)
        }
        val afterNodes = dumpUiNodes(maxNodes)
        val inferredDelta = inferRootScrollDelta(beforeNodes, afterNodes, bounds, direction)
        val evidence = ScrollEvidenceContract.classify(
            direction = direction,
            delta = inferredDelta,
            movementSource = inferredDelta?.let { ScrollMovementSource.ANCHOR_MOTION },
            atBoundary = false,
        )
        val moved = evidence == ScrollEvidence.MOVED_BY_ANCHOR_MOTION
        val json = JSONObject()
            .put("ok", moved)
            .put("tool", tool)
            .put("direction", direction.name.lowercase())
            .put("moved", moved)
            .put("at_boundary", JSONObject.NULL)
            .put("executor", shell().label)
            .put("method", "INPUT_SWIPE")
            .put("verified_by", if (moved) "ui_node_motion" else "none")
            .put("elapsed_ms", SystemClock.elapsedRealtime() - startedAt)
        inferredDelta?.let { delta ->
            if (direction.axis == ScrollAxis.VERTICAL) {
                json.put("delta_y", delta)
            } else {
                json.put("delta_x", delta)
            }
        }
        if (targetIndex != null) json.put("target_index", targetIndex)
        if (!moved) {
            if (commandOutcome == ShellActionOutcomePolicy.Outcome.TIMED_OUT) {
                json
                    .put("code", "ACTION_OUTCOME_UNKNOWN")
                    .put(
                        "message",
                        "滚动命令执行超时，动作可能已经执行但位移无法确认；请先重新观察",
                    )
            } else if (evidence == ScrollEvidence.DIRECTION_MISMATCH) {
                json
                    .put("code", "DIRECTION_MISMATCH")
                    .put("message", "界面向请求方向的反方向移动")
            } else {
                json
                    .put("code", "ACTION_OUTCOME_UNKNOWN")
                    .put(
                        "message",
                        "滚动手势已发出，但无法确认方向或位移；请先重新观察，禁止直接重试",
                    )
            }
        }
        return json.toString()
    }

    private fun resolveUiAutomatorNode(
        observation: ElementObservation,
        index: Int,
    ): ResolvedUiAutomatorNode? {
        if (observation.source != ElementSource.UIAUTOMATOR) return null
        val original = observation.nodes.firstOrNull { node -> node.index == index } ?: return null
        val currentNodes = dumpUiNodes(observation.maxNodes)
        if (uiTreeSignature(currentNodes) != observation.treeSignature) return null
        val current = currentNodes.firstOrNull { node -> node.index == index } ?: return null
        val matched = current.takeIf { candidate ->
            candidate.packageName == original.packageName &&
                candidate.className == original.className &&
                candidate.viewId == original.viewId &&
                candidate.text == original.text &&
                candidate.desc == original.desc &&
                candidate.bounds == original.bounds &&
                candidate.clickable == original.clickable &&
                candidate.longClickable == original.longClickable &&
                candidate.scrollable == original.scrollable &&
                candidate.editable == original.editable &&
                candidate.password == original.password &&
                candidate.enabled == original.enabled
        }
        return matched?.let { node -> ResolvedUiAutomatorNode(node, currentNodes) }
    }

    /**
     * Root 滚动只能用滚动前后都唯一存在的稳定节点证明方向；任意树变化不足以证明滚动。
     * 屏幕内容向上移动代表滚动位置向下，因此最后要反转节点位移符号。
     */
    private fun inferRootScrollDelta(
        beforeNodes: List<UiNode>,
        afterNodes: List<UiNode>,
        region: Rect,
        direction: ScrollDirection,
    ): Int? {
        if (beforeNodes.isEmpty() || afterNodes.isEmpty()) return null

        fun UiNode.motionKey(): String? {
            if (viewId.isBlank() && text.isBlank() && desc.isBlank()) return null
            return "$packageName|$className|$viewId|$text|$desc"
        }

        fun uniqueNodes(nodes: List<UiNode>): Map<String, UiNode> = nodes
            .asSequence()
            .filter { node -> Rect.intersects(node.bounds, region) }
            .mapNotNull { node -> node.motionKey()?.let { key -> key to node } }
            .groupBy({ pair -> pair.first }, { pair -> pair.second })
            .mapNotNull { (key, matches) ->
                matches.singleOrNull()?.let { node -> key to node }
            }
            .toMap()

        val before = uniqueNodes(beforeNodes)
        val after = uniqueNodes(afterNodes)
        val contentDeltas = before.mapNotNull { (key, oldNode) ->
            val newNode = after[key] ?: return@mapNotNull null
            val oldAxis = if (direction.axis == ScrollAxis.VERTICAL) oldNode.centerY else oldNode.centerX
            val newAxis = if (direction.axis == ScrollAxis.VERTICAL) newNode.centerY else newNode.centerX
            newAxis - oldAxis
        }
        return RootScrollMotionContract.inferScrollDelta(contentDeltas)
    }

    private fun uiTreeSignature(nodes: List<UiNode>, region: Rect? = null): String =
        nodes.asSequence()
            .filter { node -> region == null || Rect.intersects(node.bounds, region) }
            .joinToString(separator = "\u001f") { node ->
            "${node.packageName}|${node.className}|${node.viewId}|${node.text}|" +
                "${node.desc}|${node.bounds.toShortString()}"
        }

    /**
     * 代理屏（eta-vd*）存在时，坐标动作必须显式带 -d：不带屏参数的 input 永远落在 0 号屏，
     * 而这条兜底路径正是节点动作失败时唯一的操作手段——不带上就等于拿用户正在看的主屏当靶子。
     * 认不出代理屏（没装无障碍、或那块屏不存在）时保持原样，行为与今天一致。
     */
    private fun agentDisplayId(): Int? {
        val context = context ?: return null
        val displayId = AgentDisplayTarget.find(context)?.displayId ?: return null
        return displayId.takeIf { it != Display.DEFAULT_DISPLAY }
    }

    /** 只看代理屏在不在，不触发闲置续期：用来判断「这次回退会不会读到主屏」。 */
    private fun activeAgentDisplayId(): Int? {
        val context = context ?: return null
        return AgentDisplayTarget.peek(context)
            ?.displayId
            ?.takeIf { it != Display.DEFAULT_DISPLAY }
    }

    /**
     * 这一轮读/写的到底是哪块屏，用上游画布那套词说，两边不许各造一份对照表：
     * 代理屏活着就是 `virtual`，否则就是物理主屏 `main`。
     */
    internal fun canvasLabel(displayId: Int?): String =
        if (CanvasRoutingPolicy.isVirtualDisplay(displayId ?: Display.DEFAULT_DISPLAY)) {
            CanvasRoutingPolicy.CanvasTarget.VIRTUAL_DISPLAY.wireName
        } else {
            CanvasRoutingPolicy.CanvasTarget.MAIN_DISPLAY.wireName
        }

    /**
     * 这一轮界面动作会落到代理屏还是物理主屏。判据和 tap 用的那条完全同源
     * （[activeAgentDisplayId]），调用方不许另立一套"我觉得在哪块屏"。
     */
    fun agentDisplayLive(): Boolean = activeAgentDisplayId() != null

    /**
     * 等代理屏真的出现在系统里，最多 [timeoutMs]；返回屏号，等不到返回 null。
     *
     * 建屏要一瞬间，而代理的第一步动作可能比它更早。等不到的时候调用方必须报错，
     * **绝不能退到 `startActivity`**：App 落在主屏上，代理看不见它，接下来的点击全打在空屏上
     * （10-26 实测：launch_app 落到主屏，代理此后一直在空的 157 号屏上点，用户看着毫无反应）。
     */
    fun awaitAgentDisplayId(timeoutMs: Long): Int? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            agentDisplayId()?.let { return it }
            if (SystemClock.elapsedRealtime() >= deadline) return null
            Thread.sleep(AGENT_DISPLAY_POLL_MS)
        }
    }

    private fun scopedInput(command: String): String = scopedInput(command, agentDisplayId())

    internal fun scopedInput(command: String, displayId: Int?): String {
        if (!command.startsWith("input ")) return command
        val target = displayId?.takeIf { it != Display.DEFAULT_DISPLAY } ?: return command
        return "input -d $target ${command.removePrefix("input ")}"
    }

    /** 代理屏活着时把 App 开到那块屏上的三种结果。`NoAgentDisplay` 是"按老路走"的信号。 */
    sealed class TargetedLaunch {
        data object NoAgentDisplay : TargetedLaunch()
        data class Started(val displayId: Int, val identity: String, val output: String) : TargetedLaunch()
        data class Failed(val code: String, val message: String) : TargetedLaunch()
    }

    /** 只拼命令不执行：没有代理屏（或屏号就是主屏）时，要和今天的 `am start` 一字不差。 */
    internal fun startOnDisplay(component: String, displayId: Int?): String {
        val target = displayId?.takeIf { it != Display.DEFAULT_DISPLAY } ?: return "am start -n $component"
        return "am start --display $target -n ${DeviceToolContract.quote(component)}"
    }

    /**
     * 按 URI 打开的那条命令。必须带 `-d <uri>`：只按解析出来的组件名开会把链接本身丢掉，
     * 结果是"浏览器开了，但没开在那个网址上"。URI 是模型给的，照组件名一样单引号包住。
     */
    internal fun startViewOnDisplay(uri: String, displayId: Int?): String {
        val data = DeviceToolContract.quote(uri)
        val target = displayId?.takeIf { it != Display.DEFAULT_DISPLAY }
            ?: return "am start -a android.intent.action.VIEW -d $data"
        return "am start --display $target -a android.intent.action.VIEW -d $data"
    }

    /**
     * 代理屏（eta-vd*）活着时，把 App 开到那块屏上。
     *
     * 为什么不能再走 `context.startActivity`：无障碍侧取树明确不许从代理屏回落到主屏
     * （`AgentDisplayTarget.rootIn` 宁可返回 null），App 落在 0 号屏就等于代理睁开眼看见一片空白，
     * 而用户那边平白多出一个前台应用。走 shell 身份还顺带做到了一件公开 API 做不到的事：
     * 实测 `am start --display N -n <cmp>` 连"这个 App 正在主屏前台"都能把整个任务搬过去
     * （同一个 pid，主屏焦点回到它后面的那个应用）。
     *
     * 没有代理屏时返回 [TargetedLaunch.NoAgentDisplay]，调用方照旧 `startActivity`——虚拟屏是实验
     * 开关，关着的时候行为必须和今天逐字一致。有屏却没有 shell 身份时**不回落**：那时把 App 开在
     * 主屏上，代理看不见它、用户却看得见，比直接报错更糟。
     */
    fun launchOnAgentDisplay(component: String): TargetedLaunch {
        val displayId = agentDisplayId() ?: return TargetedLaunch.NoAgentDisplay
        if (component.isBlank()) {
            return TargetedLaunch.Failed("LAUNCH_COMPONENT_MISSING", "这个 App 没有可启动的组件名，开不到代理屏上")
        }
        return deliverOnAgentDisplay(startOnDisplay(component, displayId), displayId)
    }

    /**
     * `open_uri` 那条路也要落代理屏。今天它走的是 `context.startActivity`，那是公开 API，
     * 只能开到 0 号屏：代理看不见自己刚打开的页面、用户得替它腾地方，屏里那套按 App 静音也管不到它。
     * 没有代理屏时照旧返回 [TargetedLaunch.NoAgentDisplay]，调用方维持现有行为。
     */
    fun launchViewOnAgentDisplay(uri: String): TargetedLaunch {
        val displayId = agentDisplayId() ?: return TargetedLaunch.NoAgentDisplay
        return deliverOnAgentDisplay(startViewOnDisplay(uri, displayId), displayId)
    }

    /** 两条开法共用的执行与判读：命令已经拼好，这里只管发出去、照实归类回执。 */
    private fun deliverOnAgentDisplay(command: String, displayId: Int): TargetedLaunch {
        val backend = shell()
        if (!backend.isAvailable()) {
            return TargetedLaunch.Failed(
                backend.unavailableCode,
                "代理虚拟屏正在使用中，在该屏上启动应用需要 shell 身份：${backend.unavailableMessage}",
            )
        }
        val outcome = backend.run(
            command,
            LAUNCH_TIMEOUT_SECONDS,
            MAX_SHELL_TEXT_BYTES,
        )
        val text = outcome.outputText()
        if (outcome.unavailable) {
            return TargetedLaunch.Failed(backend.unavailableCode, "启动应用过程中 shell 身份连接中断：${text.take(160)}")
        }
        return when (ShellActionOutcomePolicy.classify(outcome.exitCode)) {
            ShellActionOutcomePolicy.Outcome.SUCCEEDED -> TargetedLaunch.Started(displayId, backend.label, text)
            // 屏号写错/那块屏已经没了，ATMS 给的是 SecurityException（实测 exit=255）；组件不存在是 exit=1。
            // 两种都把系统原话带回去，模型才分得清"屏没了"和"这个 App 打不开"。
            ShellActionOutcomePolicy.Outcome.FAILED ->
                TargetedLaunch.Failed("DISPLAY_LAUNCH_REFUSED", "在 ${displayId} 号屏启动应用被系统拒绝：${text.take(200)}")
            ShellActionOutcomePolicy.Outcome.TIMED_OUT ->
                TargetedLaunch.Failed(
                    "DISPLAY_LAUNCH_TIMEOUT",
                    "等待 ${LAUNCH_TIMEOUT_SECONDS}s 未收到开屏回执，应用可能已在 ${displayId} 号屏启动；先观察一次界面状态再决定下一步",
                )
        }
    }

    /**
     * 回退截图也必须拍代理屏：不带 -d 的 `screencap` 拍的是 0 号屏，等于把用户正在看的画面
     * 当成代理的视野交给模型。`screencap -d` 要的是 SurfaceFlinger 的稳定 id（不是 DisplayManager
     * 的小 id），只能按屏名去 `dumpsys SurfaceFlinger --display-id` 里解析，解析不到就返回 null
     * 让调用方给无图，不猜。
     */
    private fun shellScreenshotCommand(): ScreenshotCommand? {
        val context = context ?: return ScreenshotCommand("screencap -p", null)
        val display = AgentDisplayTarget.find(context) ?: return ScreenshotCommand("screencap -p", null)
        if (display.displayId == Display.DEFAULT_DISPLAY) return ScreenshotCommand("screencap -p", null)
        stableScreenshotDisplayId[display.displayId]?.let {
            return ScreenshotCommand("screencap -d $it -p", display.displayId)
        }
        val name = AgentDisplayTarget.displayName(display) ?: return null
        val dump = shellText("dumpsys SurfaceFlinger --display-id", timeoutSeconds = 5)
        if (dump.unavailable || dump.exitCode != 0) return null
        val stableId = dump.output.lineSequence()
            .filter { it.contains("displayName=\"$name\"") }
            .mapNotNull { DISPLAY_ID_IN_LINE.find(it)?.groupValues?.get(1) }
            .firstOrNull() ?: return null
        stableScreenshotDisplayId[display.displayId] = stableId
        return ScreenshotCommand("screencap -d $stableId -p", display.displayId)
    }

    private fun inputCommand(
        command: String,
        tool: String,
        displayId: Int = Display.DEFAULT_DISPLAY,
    ): String {
        if (!shellAvailable()) return shellRequired()
        // 显式屏号优先；没给时退回代理屏（老行为），主屏仍是主屏。
        val target = displayId.takeIf { it != Display.DEFAULT_DISPLAY } ?: agentDisplayId()
        val scoped = scopedInput(command, target)
        logger.info("Agent shell input tool=$tool command=$scoped")
        val result = shellText(scoped, timeoutSeconds = 8)
        if (result.unavailable) return shellRequired()
        return when (ShellActionOutcomePolicy.classify(result.exitCode)) {
            ShellActionOutcomePolicy.Outcome.SUCCEEDED -> {
                waitForUiSettle(tool)
                JSONObject()
                    .put("ok", true)
                    .put("tool", tool)
                    .toString()
            }
            ShellActionOutcomePolicy.Outcome.TIMED_OUT -> errorJson(
                "ACTION_OUTCOME_UNKNOWN",
                "动作命令执行超时，动作可能已经执行；请先重新观察，避免重复操作",
            )
            ShellActionOutcomePolicy.Outcome.FAILED ->
                errorJson("COMMAND_FAILED", result.output.ifBlank { "exit=${result.exitCode}" })
        }
    }

    private fun waitForUiSettle(tool: String) {
        val delayMs = when (tool) {
            "tap", "long_press", "press_key" -> 350L
            "swipe" -> 650L
            "input_text" -> 500L
            else -> 250L
        }
        val startedAt = SystemClock.elapsedRealtime()
        val service = AgentAccessibilityService.current()
        val windowId = service?.activeWindowIdForSettle() ?: -1
        val sawChange = if (service != null && windowId >= 0) {
            service.awaitContentQuiet(windowId, delayMs)
        } else {
            Thread.sleep(delayMs)
            false
        }
        logger.info(
            "Agent device action=settle tool=$tool window=$windowId max_ms=$delayMs " +
                "elapsed_ms=${SystemClock.elapsedRealtime() - startedAt} saw_change=$sawChange",
        )
    }

    private fun validatePoint(x: Int, y: Int) {
        val (width, height) = screenSize()
        require(x in 0 until width && y in 0 until height) {
            "坐标超出屏幕范围：($x,$y) not in ${width}x$height"
        }
    }

    private fun UiNode.modelJson(includeBounds: Boolean = true): JSONObject =
        UiNodeModelJson.build(
            index = index,
            text = text,
            desc = desc,
            className = className,
            viewId = viewId,
            bounds = bounds,
            centerX = centerX,
            centerY = centerY,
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
            includeBounds = includeBounds,
        )

    private fun XmlPullParser.attr(name: String): String =
        getAttributeValue(null, name).orEmpty()

    private fun String.toRectOrNull(): Rect? {
        val match = Regex("""\[(\-?\d+),(\-?\d+)]\[(\-?\d+),(\-?\d+)]""").find(this) ?: return null
        return Rect(
            match.groupValues[1].toInt(),
            match.groupValues[2].toInt(),
            match.groupValues[3].toInt(),
            match.groupValues[4].toInt()
        )
    }

    /**
     * 本轮动作实际使用的执行身份。每次现取：Root 会被撤销，无线 adb 会掉线，
     * 缓存成字段就会出现"上一轮还能跑"的假象。
     */
    private fun shell(): ShellDeviceBackend = shellBackend()

    private fun shellAvailable(): Boolean = shell().isAvailable()

    private fun shellText(command: String, timeoutSeconds: Long): ShellTextResult {
        val outcome = shell().run(command, timeoutSeconds, MAX_SHELL_TEXT_BYTES)
        return ShellTextResult(outcome.exitCode, outcome.outputText(), outcome.unavailable)
    }

    private fun shellBytes(command: String, timeoutSeconds: Long): ShellBytesResult {
        val outcome = shell().run(command, timeoutSeconds, MAX_SHELL_IMAGE_BYTES)
        return ShellBytesResult(outcome.exitCode, outcome.stdout, outcome.stderr, outcome.unavailable)
    }

    /** 后端不可用时唯一的出口：错误码和说法都由这一轮真正试过的身份给出。 */
    private fun shellRequired(): String {
        val backend = shell()
        return errorJson(backend.unavailableCode, backend.unavailableMessage)
    }

    private fun errorJson(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message.take(240))
            .toString()

    private fun accessibilityUnavailable(): String = errorJson(
        "ACCESSIBILITY_UNAVAILABLE",
        "Eta 无障碍服务未连接；请开启服务后重新观察屏幕",
    )

    private fun scrollErrorJson(
        tool: String,
        direction: ScrollDirection?,
        code: String,
        message: String,
    ): String = JSONObject()
        .put("ok", false)
        .put("tool", tool)
        .put("direction", direction?.name?.lowercase() ?: JSONObject.NULL)
        .put("moved", false)
        .put("at_boundary", JSONObject.NULL)
        .put("code", code)
        .put("message", message.take(240))
        .toString()

    private fun nodeActionJson(
        tool: String,
        result: AgentAccessibilityService.NodeActionResult,
    ): String {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("tool", tool)
            .put("executor", "accessibility")
        if (result.method.isNotBlank()) json.put("method", result.method)
        if (result.clipboardWritten) json.put("clipboard_written", true)
        result.verified?.let { verified ->
            json.put("verified", verified)
            // 已受理但读不回：ok=true 只代表动作被接收，状态必须写明白，别让模型当成已确认成功。
            if (result.ok && !verified) json.put("status", "unconfirmed")
        }
        if (result.code.isNotBlank()) json.put("code", result.code)
        if (result.message.isNotBlank()) json.put("message", result.message.take(240))
        return json.toString()
    }

    private fun scrollActionJson(
        tool: String,
        result: AgentAccessibilityService.ScrollActionResult,
    ): String {
        val json = JSONObject()
            .put("ok", result.ok)
            .put("tool", tool)
            .put("direction", result.direction.name.lowercase())
            .put("moved", result.moved)
            .put("at_boundary", result.atBoundary ?: JSONObject.NULL)
            .put("executor", "accessibility")
            .put("method", result.method)
            .put("verified_by", result.verifiedBy)
            .put("elapsed_ms", result.elapsedMs)
        result.deltaX?.let { json.put("delta_x", it) }
        result.deltaY?.let { json.put("delta_y", it) }
        result.targetIndex?.let { json.put("target_index", it) }
        if (!result.ok) {
            json
                .put("code", result.code)
                .put("message", result.message.take(240))
        }
        return json.toString()
    }

    private fun String.rewriteTool(tool: String): String =
        runCatching { JSONObject(this).put("tool", tool).toString() }.getOrDefault(this)

    private fun okJson(tool: String, executor: String): String =
        JSONObject()
            .put("ok", true)
            .put("tool", tool)
            .put("executor", executor)
            .toString()

    private fun matches(value: String, needle: String, matchMode: String): Boolean =
        when (matchMode.lowercase()) {
            "exact" -> value == needle
            "prefix" -> value.startsWith(needle)
            "regex" -> runCatching { Regex(needle).containsMatchIn(value) }.getOrDefault(false)
            else -> value.contains(needle, ignoreCase = true)
        }

    private fun AgentAccessibilityService.UiNode.toUiNode(): UiNode =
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

    private data class ShellTextResult(
        val exitCode: Int,
        val output: String,
        val unavailable: Boolean = false,
    )

    private data class ShellBytesResult(
        val exitCode: Int,
        val output: ByteArray,
        val stderr: String,
        val unavailable: Boolean = false,
    )

    private data class ResolvedUiAutomatorNode(
        val node: UiNode,
        val currentNodes: List<UiNode>,
    )

    private data class ScreenCapture(
        val image: AgentModelClient.ModelImage?,
        val source: String,
        val complete: Boolean,
        val partial: Boolean,
        val expectedWindows: Int,
        val capturedWindows: Int,
        val missingWindowIds: List<Int> = emptyList(),
        val failureCodes: Map<Int, Int> = emptyMap(),
        val timedOut: Boolean = false,
        val criticalWindowMissing: Boolean = false,
        val requested: Boolean = true,
        val code: String? = null,
    ) {
        fun toJson(): JSONObject {
            val failures = JSONArray()
            failureCodes.forEach { (windowId, errorCode) ->
                failures.put(
                    JSONObject()
                        .put("window_id", windowId)
                        .put("error_code", errorCode),
                )
            }
            return JSONObject()
                .put("requested", requested)
                .put("source", source)
                .put(
                    "quality",
                    ScreenshotOutcomePolicy.classify(
                        requested = requested,
                        hasImage = image != null,
                        complete = complete,
                    ).wireName,
                )
                .put("complete", complete)
                .put("partial", partial)
                .put("expected_windows", expectedWindows)
                .put("captured_windows", capturedWindows)
                .put("missing_window_ids", JSONArray(missingWindowIds))
                .put("failures", failures)
                .put("timed_out", timedOut)
                .put("critical_window_missing", criticalWindowMissing)
                .also { result -> code?.let { result.put("code", it) } }
        }

        companion object {
            fun notRequested(): ScreenCapture = ScreenCapture(
                image = null,
                source = "none",
                complete = false,
                partial = false,
                expectedWindows = 0,
                capturedWindows = 0,
                requested = false,
            )

            fun failed(source: String, code: String? = null): ScreenCapture = ScreenCapture(
                image = null,
                source = source,
                complete = false,
                partial = false,
                expectedWindows = 0,
                capturedWindows = 0,
                code = code,
            )
        }
    }

    companion object {
        private const val MAX_INPUT_TEXT_CHARS = 1_000
        private const val MAX_REPLACE_TEXT_CHARS = 4_000
        private const val MAX_CLIPBOARD_TEXT_CHARS = 20_000

        /** 节点树与 dumpsys 文本的上限；uiautomator 的整屏 XML 实测在几十 KB 量级。 */
        private const val MAX_SHELL_TEXT_BYTES = 2 * 1024 * 1024

        /** 1080x2400 的 PNG 实测约 330 KB，留 4 MB 给更高分辨率与无损图。 */
        private const val MAX_SHELL_IMAGE_BYTES = 4 * 1024 * 1024

        /** `am start` 的回执本身是即时的，留 10 秒是给冷启动；再长就该由模型自己观察屏幕。 */
        private const val LAUNCH_TIMEOUT_SECONDS = 10L

        /** 等代理屏出现的轮询节拍：建屏本身约一秒，250ms 的粒度足够快，又不至于空转。 */
        private const val AGENT_DISPLAY_POLL_MS = 250L

        /** 取树瞬时失败的补偿：最多试 3 次，间隔 40/80ms，避免直接掉进秒级的 shell dump。 */
        private const val OBSERVE_TREE_ATTEMPTS = 3
        private const val OBSERVE_TREE_RETRY_INTERVAL_MS = 40L
        private val ROOT_OBSERVATION_IDS = AtomicLong(0)
        private val DISPLAY_ID_IN_LINE = Regex("""Display (\d+)""")
    }
}