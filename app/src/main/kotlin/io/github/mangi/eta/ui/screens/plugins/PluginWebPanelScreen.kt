package io.github.mangi.eta.ui.screens.plugins

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import io.github.mangi.eta.plugin.UiPageContribution
import io.github.mangi.eta.ui.components.ScaffoldPage
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 插件自带 Web UI：使用包内声明的单个 HTML，在隔离 WebView 中渲染。
 * 仅允许本地内容与内联脚本/样式，不接管外部导航，也不注入宿主页面权限。
 */
@SuppressLint("SetJavaScriptEnabled")
@androidx.compose.runtime.Composable
internal fun PluginWebPanelScreen(
    page: UiPageContribution,
    onBack: () -> Unit,
) {
    val html = page.webHtml.orEmpty()
    val context = androidx.compose.ui.platform.LocalContext.current
    ScaffoldPage(title = page.title, onBack = onBack) {
        item(key = "plugin_web_panel") {
            if (html.isBlank()) {
                Text(
                    text = "这个插件没有提供可显示的 Web 界面。",
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    style = MiuixTheme.textStyles.body1,
                )
            } else {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().fillParentMaxHeight().padding(top = 4.dp),
                    factory = { viewContext ->
                        WebView(viewContext).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.javaScriptCanOpenWindowsAutomatically = false
                            settings.setSupportMultipleWindows(false)
                            settings.loadWithOverviewMode = true
                            settings.useWideViewPort = true
                            setBackgroundColor(android.graphics.Color.TRANSPARENT)
                            addJavascriptInterface(object {
                                @JavascriptInterface
                                fun close() {
                                    Handler(Looper.getMainLooper()).post(onBack)
                                }
                            }, "EtaPanel")
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean = true
                            }
                            loadDataWithBaseURL("https://eta.local/", html, "text/html", "utf-8", null)
                        }
                    },
                )
            }
        }
    }
}
