package io.github.mangi.eta.ui.screens.plugins

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.plugin.DshGoNativeBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * DSH Web 客户端插件的通用微容器。
 *
 * 只在用户主动打开时创建 WebView；内置 Preact 兼容层与 __ModuleLoader__ 宿主，
 * 加载插件 package.json 的 `exports["./client"]` 产物并把 ctx.slots 贡献渲染为列表。
 * 不常驻、不联网拉 React、不修改插件源码。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun DshGoClientPluginView(
    ownerId: String,
    pluginId: String,
    modifier: Modifier = Modifier,
    onOpenPanel: (pluginId: String, panelId: String) -> Unit = { _, _ -> },
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var spec by remember(ownerId, pluginId) { mutableStateOf<JSONObject?>(null) }
    var error by remember(ownerId, pluginId) { mutableStateOf<String?>(null) }
    var loading by remember(ownerId, pluginId) { mutableStateOf(true) }
    var notice by remember(ownerId, pluginId) { mutableStateOf<String?>(null) }

    LaunchedEffect(ownerId, pluginId) {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching { DshGoNativeBridge.client(ownerId, pluginId) }
        }
        loading = false
        result.onSuccess { spec = it; error = null }.onFailure { error = it.message ?: it.javaClass.simpleName }
    }

    Box(modifier = modifier.fillMaxWidth().height(460.dp)) {
        val current = spec
        when {
            loading -> Text("正在载入 DSH 客户端插件…", modifier = Modifier.padding(16.dp), style = MiuixTheme.textStyles.body1)
            error != null -> Text("读取客户端入口失败：$error", modifier = Modifier.padding(16.dp), style = MiuixTheme.textStyles.body1)
            current == null || !current.optBoolean("hasClient", false) -> {
                val reason = current?.optString("reason").orEmpty()
                Text(
                    "这个插件没有声明 DSH Web 客户端入口（exports[\"./client\"]）。" +
                        if (reason.isNotBlank()) "（$reason）" else " 请使用原生协议面板或其他贡献。",
                    modifier = Modifier.padding(16.dp),
                    style = MiuixTheme.textStyles.body1,
                )
            }
            else -> AndroidView(
                modifier = Modifier.fillMaxWidth().height(460.dp),
                factory = { viewContext ->
                    WebView(viewContext).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.javaScriptCanOpenWindowsAutomatically = false
                        settings.mediaPlaybackRequiresUserGesture = false
                        setBackgroundColor(android.graphics.Color.TRANSPARENT)
                        addJavascriptInterface(
                            DshGoClientHostBridge(
                                context = context.applicationContext,
                                ownerId = ownerId,
                                pluginId = pluginId,
                                onToast = { message -> Handler(Looper.getMainLooper()).post { notice = message } },
                                onOpenPanel = { panelId -> Handler(Looper.getMainLooper()).post { onOpenPanel(pluginId, panelId) } },
                            ),
                            "EtaDshHost",
                        )
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                                // 插件界面默认不接管网络导航；避免任意网页在微容器内打开。
                                return true
                            }
                        }
                        val html = runCatching {
                            viewContext.assets.open("dshgo/client_host.html").bufferedReader().use { it.readText() }
                        }.getOrDefault("<html><body>DSH 客户端宿主资源缺失</body></html>")
                        loadDataWithBaseURL("https://eta.local/", html, "text/html", "utf-8", null)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                            override fun onPageFinished(view: WebView?, url: String?) {
                                val payload = JSONObject(current.toString())
                                payload.put("pluginId", current.optString("pluginId").ifBlank { pluginId })
                                payload.put("sessionId", "")
                                view?.evaluateJavascript("window.__EtaLoadPlugin(" + JSONObject.quote(payload.toString()) + ")", null)
                            }
                        }
                    }
                },
            )
        }
        notice?.let { tip ->
            Text(
                tip,
                modifier = Modifier.align(androidx.compose.ui.Alignment.BottomCenter).padding(12.dp),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

private class DshGoClientHostBridge(
    private val context: Context,
    private val ownerId: String,
    private val pluginId: String,
    private val onToast: (String) -> Unit,
    private val onOpenPanel: (String) -> Unit,
) {
    @JavascriptInterface
    fun toast(message: String?) {
        if (!message.isNullOrBlank()) onToast(message.take(160))
    }

    @JavascriptInterface
    fun call(method: String?, payloadJson: String?): String {
        return try {
            val payload = runCatching { JSONObject(payloadJson ?: "{}") }.getOrDefault(JSONObject())
            val result = when (method) {
                "invoke" -> invoke(payload)
                "data" -> {
                    val id = payload.optString("id")
                    val surface = payload.optString("surface").ifBlank { "panel" }
                    val scope = payload.optJSONObject("scope") ?: JSONObject()
                    JSONObject().put("ok", true).put("data", DshGoNativeBridge.data(ownerId, pluginId, id, scope, surface))
                }
                "contributions" -> JSONObject().put("ok", true).put("data", DshGoNativeBridge.contributions(ownerId))
                "remote" -> JSONObject().put("ok", false).put("error", "DSH Remote 通道未在此客户端容器中启用")
                else -> JSONObject().put("ok", false).put("error", "unknown host method")
            }
            result.toString()
        } catch (failure: Throwable) {
            JSONObject().put("ok", false).put("error", failure.message ?: failure.javaClass.simpleName).toString()
        }
    }

    private fun invoke(payload: JSONObject): JSONObject {
        val id = payload.optString("id")
        if (id.isBlank()) return JSONObject().put("ok", false).put("error", "id is required")
        val effects = DshGoNativeBridge.invokeAwaitPending(
            ownerId = ownerId,
            pluginId = pluginId,
            contributionId = id,
            action = payload.optString("action").takeIf { it.isNotBlank() },
            value = payload.optJSONObject("value"),
            surface = payload.optString("surface").ifBlank { "client" },
            scope = payload.optJSONObject("scope") ?: JSONObject(),
            draft = payload.optString("draft").takeIf { it.isNotEmpty() },
            clipboard = payload.optString("clipboard").takeIf { it.isNotEmpty() },
            message = payload.optString("message").takeIf { it.isNotEmpty() },
        )
        executeEffects(effects)
        return JSONObject().put("ok", true).put("effects", effects)
    }

    private fun executeEffects(effects: JSONArray) {
        for (index in 0 until effects.length()) {
            val effect = effects.optJSONObject(index) ?: continue
            when (effect.optString("type")) {
                "toast" -> onToast(effect.optString("text"))
                "copy", "insert" -> {
                    val text = effect.optString("text")
                    if (text.isNotEmpty()) {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("Eta 插件", text))
                        onToast("已复制到剪贴板")
                    }
                }
                "open" -> {
                    val page = effect.optString("page")
                    if (page.startsWith("panel:")) onOpenPanel(page.removePrefix("panel:"))
                }
            }
        }
    }
}
