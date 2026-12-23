package io.github.mangi.eta.agent.qq

import io.github.mangi.eta.data.model.QqBotMode
import io.github.mangi.eta.data.model.QqBotSettings
import io.github.mangi.eta.data.repository.QqBotRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal data class QqBotEvent(
    val kind: String,
    val sender: String,
    val content: String,
    val at: Long,
    /** 群 OpenID、用户 OpenID 或频道 ID；官方文档要求发送时使用这些 ID。 */
    val target: String = "",
)

/**
 * QQ 开放平台 WebSocket 网关。
 *
 * 只做官方协议的最小闭环：连接 → Hello(10) → Identify(2) → 心跳(1) → 事件(0)。
 * 收到的群 @、私聊与频道 @ 消息留在内存里，设置页和 Agent 都能读到；
 * 断线不自动无限重连，避免在令牌失效时刷屏，状态栏会直接显示断开原因。
 */
internal object QqBotGateway {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _state = MutableStateFlow("未连接")
    val state: StateFlow<String> = _state

    private val _events = MutableStateFlow<List<QqBotEvent>>(emptyList())
    val events: StateFlow<List<QqBotEvent>> = _events

    private var socket: WebSocket? = null
    private var heartbeat: Job? = null
    private var sequence: Int? = null

    fun startIfEnabled() {
        scope.launch {
            val settings = runCatching { QqBotRepository.settings() }.getOrNull() ?: return@launch
            if (settings.enabled && settings.mode == QqBotMode.OFFICIAL) {
                start(settings)
            }
        }
    }

    fun restart() {
        stop()
        startIfEnabled()
    }

    fun stop() {
        heartbeat?.cancel()
        heartbeat = null
        socket?.close(1000, "Eta stopped")
        socket = null
        _state.value = "未连接"
    }

    private suspend fun start(settings: QqBotSettings) {
        val token = runCatching { QqBotRepository.officialAccessToken() }.getOrElse { error ->
            _state.value = "令牌获取失败：${error.message ?: error.javaClass.simpleName}"
            return
        }
        _state.value = "连接中…"
        val request = Request.Builder()
            .url("wss://api.sgroup.qq.com/websocket")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                _state.value = "已连接，等待 Hello"
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JSONObject(text) }.getOrNull() ?: return
                sequence = json.optInt("s", sequence ?: 0)
                when (json.optInt("op", -1)) {
                    10 -> {
                        val interval = json.optJSONObject("d")?.optLong("heartbeat_interval", 30_000L)
                            ?: 30_000L
                        sendIdentify(webSocket, token)
                        startHeartbeat(webSocket, interval)
                    }
                    0 -> {
                        val event = json.optString("t")
                        val d = json.optJSONObject("d") ?: JSONObject()
                        if (event == "READY") _state.value = "已连接"
                        handleDispatch(event, d)
                    }
                    7 -> {
                        _state.value = "服务端要求重连"
                        webSocket.close(1000, "reconnect")
                    }
                    9 -> {
                        _state.value = "会话失效，请重新检查凭据"
                        webSocket.close(1000, "invalid session")
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                _state.value = "连接失败：${t.message ?: t.javaClass.simpleName}"
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                heartbeat?.cancel()
                heartbeat = null
                if (_state.value == "已连接") _state.value = "连接已关闭"
            }
        })
    }

    private fun sendIdentify(webSocket: WebSocket, token: String) {
        val payload = JSONObject()
            .put("op", 2)
            .put(
                "d",
                JSONObject()
                    .put("token", "QQBot $token")
                    // 群与私聊事件（GROUP_AND_C2C_EVENT）。
                    .put("intents", 1 shl 25)
                    .put(
                        "properties",
                        JSONObject()
                            .put("\$os", "android")
                            .put("\$browser", "eta")
                            .put("\$device", "eta"),
                    ),
            )
        webSocket.send(payload.toString())
    }

    private fun startHeartbeat(webSocket: WebSocket, intervalMs: Long) {
        heartbeat?.cancel()
        heartbeat = scope.launch {
            while (true) {
                delay(intervalMs.coerceAtLeast(5_000L))
                val payload = JSONObject().put("op", 1).put("d", sequence ?: JSONObject.NULL)
                if (!webSocket.send(payload.toString())) break
            }
        }
    }

    private fun handleDispatch(event: String, data: JSONObject) {
        val content = data.optString("content").trim()
        if (content.isBlank()) return
        val author = data.optJSONObject("author")
        val target = when (event) {
            "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" -> data.optString("group_openid")
            "C2C_MESSAGE_CREATE" -> author?.optString("user_openid").orEmpty()
            "AT_MESSAGE_CREATE" -> data.optString("channel_id")
            else -> return
        }
        val sender = when (event) {
            "GROUP_AT_MESSAGE_CREATE", "GROUP_MESSAGE_CREATE" ->
                author?.optString("username").orEmpty().ifBlank { author?.optString("member_openid").orEmpty() }
            "C2C_MESSAGE_CREATE" ->
                author?.optString("username").orEmpty().ifBlank { author?.optString("user_openid").orEmpty() }
            "AT_MESSAGE_CREATE" -> author?.optString("username").orEmpty()
            else -> ""
        }
        val entry = QqBotEvent(
            kind = event,
            sender = sender.ifBlank { target },
            content = content.take(500),
            at = System.currentTimeMillis(),
            target = target,
        )
        _events.value = (listOf(entry) + _events.value).take(50)
    }
}
