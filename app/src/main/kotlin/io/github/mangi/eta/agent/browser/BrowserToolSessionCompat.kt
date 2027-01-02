package io.github.mangi.eta.agent.browser

import android.content.Context
import org.json.JSONObject

/** 插件浏览器会话提供的宿主接口；保持与插件供应商扩展点兼容。 */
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
