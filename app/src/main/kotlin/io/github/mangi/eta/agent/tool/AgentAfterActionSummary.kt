package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.agent.device.RootShellDeviceController
import io.github.mangi.eta.agent.device.RootShellDeviceController.ElementObservation
import io.github.mangi.eta.agent.device.RootShellDeviceController.ElementSource
import io.github.mangi.eta.agent.device.RootShellDeviceController.Observation
import io.github.mangi.eta.agent.device.RootShellDeviceController.Observation as RootObservation
import io.github.mangi.eta.agent.device.RootShellDeviceController.UiNode
import io.github.mangi.eta.agent.device.ScreenObservationMetadata
import io.github.mangi.eta.agent.device.ShellDeviceController
import io.github.mangi.eta.agent.device.UiNodeModelJson
import org.json.JSONObject

/**
 * 动作后观察的模型投影：先给结论（界面是否变化、是否切换应用或窗口），再给新的节点列表。
 * 变化判定只比较节点的可见语义（文本、描述、类名、view_id、位置），不依赖时间戳或动画帧。
 *
 * 结论是三态而不是布尔：动作前后的快照可能来自不同的节点上限（观察 60、动作后 30），
 * 整表比较会把"截断"当成变化；反过来，输入框不向无障碍树暴露文本时，写入与没写在节点上
 * 长得一模一样。没把握时必须说 unknown，不能把不知道报成"没变"或"变了"——旧版两种误判
 * 都实际发生过：截断让每步都"变了"，计算器的隐藏文本框让每步都"没变"。
 */
internal object AgentAfterActionSummary {
    /** 看见了差异，或两张完整的树确实不一样。 */
    const val VERDICT_CHANGED = "changed"

    /** 两张完整的树逐节点相同，且不是可能藏在隐藏文本里的输入动作。 */
    const val VERDICT_SAME = "same"

    /** 截断了、没有基线、或输入框不暴露文本：不能据此判断成败。 */
    const val VERDICT_UNKNOWN = "unknown"

    /**
     * 带观察元数据的一版：节点树没取到或为空时按 `ui_tree_status` 如实报告，
     * 不拿"节点列表为空"冒充"界面没变"。
     */
    fun build(before: ElementObservation?, observation: Observation): JSONObject {
        val metadata = JSONObject(observation.content)
        val after = observation.elementObservation
        val nodes = after?.nodes.orEmpty()
        val status = metadata.optString("ui_tree_status").ifBlank {
            when {
                after == null -> "query_failed"
                nodes.isEmpty() -> "empty"
                else -> "available"
            }
        }
        val verdict = if (status == "available" && nodes.isNotEmpty() && after != null) {
            verdict(before, after, textWrite = false)
        } else {
            null
        }
        val hasFallbackImage = observation.image != null
        val note = if (hasFallbackImage) {
            metadata.optString("ui_tree_note").ifBlank {
                "节点树缺少有效文字语义，已自动附带当前截图兜底，可直接结合截图与 normalized（0–999）坐标继续操作"
            }
        } else if (changed == null) {
            metadata.optString("ui_tree_note").ifBlank {
                ScreenObservationMetadata.uiTreeNote(status, false)
            }
        }
        val projection = UiNodeModelJson.project(nodes.map { it.compactJson() })
        return JSONObject()
            .put("observation_id", after?.id ?: JSONObject.NULL)
            .put(
                "observation_source",
                after?.source?.wireName ?: metadata.opt("observation_source") ?: JSONObject.NULL,
            )
            .put(
                "package",
                after?.packageName ?: metadata.optJSONObject("focus")?.optString("package").orEmpty(),
            )
            .apply {
                if (verdict != null) {
                    put("change_verdict", verdict.kind)
                    put("screen_changed", verdict.kind == VERDICT_CHANGED)
                } else {
                    // 没有可用的树就没有结论：字段缺席表示"不知道"，避免被读成"没变化"。
                    put("change_verdict", VERDICT_UNKNOWN)
                    put("screen_changed", JSONObject.NULL)
                }
            }
            .put(
                "package_changed",
                if (after != null) before != null && before.packageName != after.packageName else JSONObject.NULL,
            )
            .put(
                "window_changed",
                if (after != null) before != null && before.windowId != after.windowId else JSONObject.NULL,
            )
            .put("ui_tree_status", status)
            .put("ui_tree_truncated", (after?.truncated ?: false) || projection.omitted)
            .put("ui_nodes", projection.nodes)
            .put("ui_summary", projection.summary)
            .put("note", note)
            .apply {
                metadata.optJSONObject("focus")?.let { put("focus", it) }
                metadata.optString("code").takeIf(String::isNotBlank)?.let { put("code", it) }
                observation.image?.let { image ->
                    put(
                        "screenshot",
                        JSONObject()
                            .put("attached", true)
                            .put("auto_fallback", true)
                            .put("mime_type", image.mimeType)
                            .put("bytes", image.bytes)
                            .put("width", image.width)
                            .put("height", image.height),
                    )
                }
            }
    }

    fun build(
        before: ElementObservation?,
        after: ElementObservation,
        includeNodes: Boolean = true,
        textWrite: Boolean = false,
        nodeLimit: Int = Int.MAX_VALUE,
    ): JSONObject {
        val verdict = verdict(before, after, textWrite)
        val projected = after.nodes.take(nodeLimit.coerceAtLeast(0))
        val projection = UiNodeModelJson.project(projected.map { it.compactJson() })
        val projectedTruncated = after.truncated || projected.size < after.nodes.size || projection.omitted
        return JSONObject()
            .put("observation_id", after.id)
            .put("package", after.packageName)
            .put("change_verdict", verdict.kind)
            .apply {
                // unknown 时不写 screen_changed：字段缺席表示"不知道"，避免被读成"没变化"。
                if (verdict.kind != VERDICT_UNKNOWN) {
                    put("screen_changed", verdict.kind == VERDICT_CHANGED)
                }
            }
            .put("package_changed", before != null && before.packageName != after.packageName)
            .put("window_changed", before != null && before.windowId != after.windowId)
            .put("ui_tree_truncated", projectedTruncated)
            .apply {
                if (includeNodes) {
                    put("ui_nodes", projection.nodes)
                }
            }
            .put("ui_summary", projection.summary)
            .put("note", note(verdict, includeNodes))
    }

    /**
     * 只给结论的一版，供 `do_steps` 在每一步之后判断"这一步到底动了界面没有"。
     *
     * 与 [build] 的差别是签名把 checked/selected/focused 也算进去：开关、单选框切换时文本与位置都不变，
     * 按可见语义比较会把一次成功的勾选判成"没生效"，从而让批次在正确的步骤上停下。
     */
    fun changeVerdict(
        before: ElementObservation?,
        after: ElementObservation?,
        textWrite: Boolean = false,
    ): String =
        if (before == null || after == null) VERDICT_UNKNOWN
        else verdict(before, after, textWrite, strict = true).kind

    private data class Verdict(
        val kind: String,
        val noBaseline: Boolean = false,
        val truncated: Boolean = false,
        val hiddenText: Boolean = false,
    )

    private fun verdict(
        before: ElementObservation?,
        after: ElementObservation,
        textWrite: Boolean,
        strict: Boolean = false,
    ): Verdict {
        if (before == null) return Verdict(VERDICT_UNKNOWN, noBaseline = true)
        val shared = minOf(before.nodes.size, after.nodes.size)
        if (signature(before.nodes.take(shared), strict) != signature(after.nodes.take(shared), strict)) {
            // 共同可见的前缀里就能看到差异，截断与否都不影响这个结论。
            return Verdict(VERDICT_CHANGED)
        }
        if (before.truncated || after.truncated) {
            return Verdict(VERDICT_UNKNOWN, truncated = true)
        }
        if (before.nodes.size != after.nodes.size) return Verdict(VERDICT_CHANGED)
        if (textWrite && after.nodes.any { it.isUnexposedTextTarget() }) {
            return Verdict(VERDICT_UNKNOWN, hiddenText = true)
        }
        return Verdict(VERDICT_SAME)
    }

    /** 输入后仍读不到文本的可编辑节点：计算器显示框这类控件在树里始终是空的。 */
    private fun UiNode.isUnexposedTextTarget(): Boolean =
        editable && enabled && !password && text.isBlank()

    private fun note(verdict: Verdict, includeNodes: Boolean): String = when {
        !includeNodes ->
            "本批还有后续动作，这里只报界面有没有变；完整节点随本批最后一条动作返回"
        verdict.kind == VERDICT_CHANGED ->
            "以上为动作后的新界面，可直接用该 observation_id 继续操作；需要更多节点或截图时再调用 observe_screen"
        verdict.kind == VERDICT_SAME ->
            "界面没有可见变化，动作可能未生效；请换目标或方式，不要原样重复"
        verdict.hiddenText ->
            "输入框没有在无障碍树中暴露文本，写入成功与失败在节点上看起来一样；这不等于失败。" +
                "请用截图确认，不要原样重放。"
        verdict.noBaseline ->
            "没有动作前的快照可比对，无法判断界面是否变化；下面是当前界面，请据此核对"
        else ->
            "节点数超出本次观察上限而截断，无法可靠判断界面是否变化；需要确认时请截图或提高 max_nodes 重新观察，" +
                "不要原样重放"
    }

    /**
     * 可见语义签名。[strict] 把勾选/选中/焦点也纳入比较：它们同样改变界面，只是不改变文字与位置。
     */
    private fun signature(nodes: List<UiNode>, strict: Boolean = false): List<String> =
        nodes.map {
            "${it.className}|${it.viewId}|${it.text}|${it.desc}|${it.bounds.toShortString()}" +
                if (strict) "|${it.checked}|${it.selected}|${it.focused}|${it.enabled}" else ""
        }

    /** 与识屏同一套投影：省略默认为空的字段，降低每步附带的 token 开销。 */
    // 本进程里两套设备控制器的观察结构逐字段一致：AgentLocalTools 走 Shell 版，GUI 交互走 Root 版。
    // 摘要逻辑只认一套，另一套在这里做一次投影，避免两份判定逻辑各写一遍而漂移。
    fun build(
        before: ShellDeviceController.ElementObservation?,
        observation: ShellDeviceController.Observation,
    ): JSONObject = build(before?.toRoot(), observation.toRoot())

    fun build(
        before: ShellDeviceController.ElementObservation?,
        after: ShellDeviceController.ElementObservation,
        includeNodes: Boolean = true,
        textWrite: Boolean = false,
        nodeLimit: Int = Int.MAX_VALUE,
    ): JSONObject = build(before?.toRoot(), after.toRoot(), includeNodes, textWrite, nodeLimit)

    fun changeVerdict(
        before: ShellDeviceController.ElementObservation?,
        after: ShellDeviceController.ElementObservation?,
        textWrite: Boolean = false,
    ): String = changeVerdict(before?.toRoot(), after?.toRoot(), textWrite)

    private fun ShellDeviceController.UiNode.toRoot(): UiNode = UiNode(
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

    private fun ShellDeviceController.ElementObservation.toRoot(): ElementObservation = ElementObservation(
        id = id,
        source = when (source) {
            ShellDeviceController.ElementSource.ACCESSIBILITY -> ElementSource.ACCESSIBILITY
            ShellDeviceController.ElementSource.UIAUTOMATOR -> ElementSource.UIAUTOMATOR
        },
        packageName = packageName,
        windowId = windowId,
        nodes = nodes.map { it.toRoot() },
        maxNodes = maxNodes,
        truncated = truncated,
        treeSignature = treeSignature,
        accessibilitySnapshot = accessibilitySnapshot,
    )

    private fun ShellDeviceController.Observation.toRoot(): RootObservation = RootObservation(
        content = content,
        image = image,
        elementObservation = elementObservation?.toRoot(),
        coordinateSpace = null,
    )

    private fun UiNode.compactJson(): JSONObject = UiNodeModelJson.build(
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
        includeBounds = false,
    )
}
