package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaSidecarManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * DSH Go 原生插件协议与侧车之间的通用桥。
 * 不识别具体插件名，只转发协议方法：contributions / view / invoke / hooks。
 */
object DshGoNativeBridge {
    private val NATIVE_SURFACES = org.json.JSONArray()
        .put("composer.actions")
        .put("message.actions")
        .put("composer.strip")
        .put("panels")
        .put("composer.tools")
        .put("session.actions")
        .put("turn.note")

    private val NATIVE_COMPONENTS = org.json.JSONArray()
        .put("stack").put("row").put("text").put("metric").put("chart").put("compare").put("steps")
        .put("callout").put("options").put("confirm").put("list").put("keyValue").put("progress")
        .put("table").put("actions").put("image").put("textField").put("number").put("stepper")
        .put("toggle").put("slider").put("select").put("segmented").put("chips").put("date")
        .put("time").put("rating").put("form").put("tabs").put("collapsible").put("accordion")
        .put("carousel").put("timeline").put("grid").put("badge").put("tag").put("avatar")
        .put("codeBlock").put("divider").put("spacer").put("emptyState").put("gallery")
    fun contributions(ownerId: String, locale: String = "zh-CN"): JSONObject {
        val params = JSONObject().put("locale", locale)
        return payload(call(ownerId, "dshgo.contributions", params))
    }

    fun view(
        ownerId: String,
        pluginId: String,
        panelId: String,
        scope: JSONObject = JSONObject(),
        locale: String = "zh-CN",
    ): JSONObject {
        val params = JSONObject()
            .put("pluginId", pluginId)
            .put("id", panelId)
            .put("scope", scope)
            .put("locale", locale)
            .put("v", 2)
            .put("surfaces", NATIVE_SURFACES)
            .put("components", NATIVE_COMPONENTS)
        return payload(call(ownerId, "dshgo.view", params))
    }

    fun invoke(
        ownerId: String,
        pluginId: String,
        contributionId: String,
        action: String? = null,
        value: JSONObject? = null,
        surface: String = "panel",
        scope: JSONObject = JSONObject(),
        draft: String? = null,
        clipboard: String? = null,
        message: String? = null,
        locale: String = "zh-CN",
    ): JSONArray {
        val params = JSONObject()
            .put("pluginId", pluginId)
            .put("id", contributionId)
            .put("surface", surface)
            .put("scope", scope)
            .put("locale", locale)
        if (!action.isNullOrBlank()) params.put("action", action)
        if (value != null) params.put("value", value)
        if (draft != null) params.put("draft", draft)
        if (clipboard != null) params.put("clipboard", clipboard)
        if (message != null) params.put("message", message)
        val result = payload(call(ownerId, "dshgo.invoke", params))
        return result.optJSONArray("effects") ?: JSONArray()
    }

    /**
     * 调用插件动作并等待 v1.1 延后结果（dshgo.pending）结算。
     * 阻塞在调用线程上，调用方应放在 Dispatchers.IO；默认最多等待 30 秒。
     */
    fun invokeAwaitPending(
        ownerId: String,
        pluginId: String,
        contributionId: String,
        action: String? = null,
        value: JSONObject? = null,
        surface: String = "panel",
        scope: JSONObject = JSONObject(),
        draft: String? = null,
        clipboard: String? = null,
        message: String? = null,
        locale: String = "zh-CN",
        onPendingLabel: ((String) -> Unit)? = null,
    ): JSONArray {
        val params = JSONObject()
            .put("pluginId", pluginId)
            .put("id", contributionId)
            .put("surface", surface)
            .put("scope", scope)
            .put("locale", locale)
        if (!action.isNullOrBlank()) params.put("action", action)
        if (value != null) params.put("value", value)
        if (draft != null) params.put("draft", draft)
        if (clipboard != null) params.put("clipboard", clipboard)
        if (message != null) params.put("message", message)
        val result = payload(call(ownerId, "dshgo.invoke", params))
        val pending = result.optJSONObject("pending")
        if (pending == null) return result.optJSONArray("effects") ?: JSONArray()
        val pendingId = pending.optString("id")
        if (pendingId.isBlank()) return result.optJSONArray("effects") ?: JSONArray()
        val label = pending.optString("label")
        if (label.isNotBlank()) onPendingLabel?.invoke(label)
        val timeoutMs = pending.optLong("timeoutMs", 30_000L).coerceIn(1_000L, 30_000L)
        val deadline = System.currentTimeMillis() + timeoutMs + 1_500L
        while (System.currentTimeMillis() < deadline) {
            try { Thread.sleep(280L) } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("已取消等待插件结果")
            }
            val state = pending(ownerId, pluginId, pendingId)
            if (state.optBoolean("done", false)) {
                val effects = state.optJSONArray("effects")
                if (effects != null) return effects
                val reason = state.optString("reason")
                throw IllegalStateException(
                    when (reason) {
                        "timeout" -> "插件处理超时"
                        "error" -> "插件处理失败"
                        else -> "插件未返回结果"
                    }
                )
            }
        }
        throw IllegalStateException("插件处理超时")
    }

    fun hook(
        ownerId: String,
        action: String,
        text: String? = null,
        event: String? = null,
        scope: JSONObject = JSONObject(),
    ): JSONObject {
        val params = JSONObject().put("action", action).put("scope", scope)
        if (text != null) params.put("text", text)
        if (event != null) params.put("event", event)
        return payload(call(ownerId, "dshgo.hooks", params))
    }

    fun data(
        ownerId: String,
        pluginId: String,
        panelId: String,
        scope: JSONObject = JSONObject(),
        surface: String = "panel",
    ): JSONObject {
        val params = JSONObject()
            .put("pluginId", pluginId)
            .put("id", panelId)
            .put("scope", scope)
            .put("surface", surface)
        return payload(call(ownerId, "dshgo.data", params))
    }

    fun pending(
        ownerId: String,
        pluginId: String,
        pendingId: String,
    ): JSONObject {
        val params = JSONObject().put("pluginId", pluginId).put("pending", pendingId)
        return payload(call(ownerId, "dshgo.pending", params))
    }

    fun client(ownerId: String, pluginId: String): JSONObject =
        payload(call(ownerId, "dshgo.client", JSONObject().put("pluginId", pluginId)))

    fun mcpServers(ownerId: String): JSONObject =
        payload(call(ownerId, "dshgo.mcpServers", JSONObject()))

    fun media(
        ownerId: String,
        pluginId: String,
        mediaId: String,
        scope: JSONObject = JSONObject(),
        key: String? = null,
    ): JSONObject {
        val params = JSONObject().put("pluginId", pluginId).put("id", mediaId).put("scope", scope)
        if (!key.isNullOrBlank()) params.put("key", key)
        return payload(call(ownerId, "dshgo.media", params))
    }

    private fun call(ownerId: String, method: String, params: JSONObject): String =
        EtaSidecarManager.call(ownerId, method, params.toString())

    private fun payload(raw: String): JSONObject {
        val root = JSONObject(raw.trim())
        return root.optJSONObject("result") ?: root
    }
}
