package io.github.mangi.eta.plugin

import io.github.mangi.eta.kernel.EtaSidecarManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * DSH Go 原生插件协议与侧车之间的通用桥。
 * 不识别具体插件名，只转发协议方法：contributions / view / invoke / hooks。
 */
object DshGoNativeBridge {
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
    ): JSONObject {
        val params = JSONObject()
            .put("pluginId", pluginId)
            .put("id", panelId)
            .put("scope", scope)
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

    private fun call(ownerId: String, method: String, params: JSONObject): String =
        EtaSidecarManager.call(ownerId, method, params.toString())

    private fun payload(raw: String): JSONObject {
        val root = JSONObject(raw.trim())
        return root.optJSONObject("result") ?: root
    }
}
