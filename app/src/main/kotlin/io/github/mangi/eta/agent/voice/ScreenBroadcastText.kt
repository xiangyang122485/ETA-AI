package io.github.mangi.eta.agent.voice

import android.view.accessibility.AccessibilityNodeInfo
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService

/**
 * 朗读当前屏幕：走已连接的无障碍服务读活动窗口节点文字。
 * 无障碍未连接或窗口读不到时返回 null，由调用方提示，不静默退化。
 */
internal object ScreenBroadcastText {
    private const val MAX_LENGTH = 8_000
    private const val MAX_NODES = 2_000

    fun read(): String? {
        val service = AgentAccessibilityService.current() ?: return null
        val root = runCatching { service.rootInActiveWindow }.getOrNull() ?: return null
        val text = StringBuilder()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty() && text.length < MAX_LENGTH && visited < MAX_NODES) {
            val node = pending.removeLast()
            visited++
            runCatching {
                for (value in listOfNotNull(node.text?.toString(), node.contentDescription?.toString())) {
                    val piece = value.trim()
                    if (piece.isEmpty() || text.endsWith(piece)) continue
                    if (text.isNotEmpty()) text.append('，')
                    text.append(piece)
                }
                for (index in 0 until node.childCount) {
                    node.getChild(index)?.let(pending::addLast)
                }
            }
        }
        return text.toString().take(MAX_LENGTH).trim().takeIf { it.isNotEmpty() }
    }
}
