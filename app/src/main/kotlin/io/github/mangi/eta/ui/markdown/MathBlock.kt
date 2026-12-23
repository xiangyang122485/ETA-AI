package io.github.mangi.eta.ui.markdown

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.ByteArrayInputStream

/**
 * 块级数学公式：用打包在 assets/katex 里的 KaTeX 离线渲染，不联网。
 *
 * 高度按 WebView 正文高度自适应：KaTeX 字体异步加载，字体现成后重新布局会再次上报高度，
 * 避免固定高度把公式裁掉。WebView 随组合释放销毁，不在长聊天里累积原生资源。
 */
@Composable
internal fun MathBlockView(tex: String, modifier: Modifier = Modifier) {
    val textColor = "#%06X".format(MiuixTheme.colorScheme.onSurface.toArgb() and 0xFFFFFF)
    val context = LocalContext.current
    val density = LocalDensity.current
    key(context, tex, textColor) {
        var contentHeightPx by remember { mutableIntStateOf(with(density) { 48.dp.roundToPx() }) }
        AndroidView(
            factory = { viewContext ->
                MathWebView(viewContext) { contentHeightPx = it }.apply {
                    loadDataWithBaseURL(ASSET_BASE, katexHtml(tex, textColor), "text/html", "UTF-8", null)
                }
            },
            onRelease = MathWebView::release,
            modifier = modifier
                .fillMaxWidth()
                .height(with(density) { contentHeightPx.toDp() }.coerceIn(40.dp, 900.dp)),
        )
    }
}

private const val ASSET_BASE = "file:///android_asset/katex/"

internal class MathWebView(
    context: Context,
    private val onContentHeightChanged: (Int) -> Unit,
) : WebView(context) {
    private var released = false
    private var reportedHeight = 0
    private var heightReportPending = false
    private val contentHeightPx: Int
        get() = (contentHeight * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private val reportHeight = Runnable {
        heightReportPending = false
        if (!released) {
            val next = contentHeightPx
            if (next != reportedHeight) {
                reportedHeight = next
                onContentHeightChanged(next)
            }
        }
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.apply {
            // KaTeX 是 JS 渲染器，必须开脚本；其余按离线只读视图收紧。
            javaScriptEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            allowFileAccess = true
            allowContentAccess = false
            domStorageEnabled = false
            cacheMode = WebSettings.LOAD_NO_CACHE
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
        }
        setDownloadListener { _, _, _, _, _ -> }
        webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                // 只放行打包资产与 data:，其余（含任何 http/https 与其它 file 路径）一律空响应。
                val allowed = url.scheme.equals("data", ignoreCase = true) ||
                    (url.scheme.equals("file", ignoreCase = true) && url.path?.startsWith("/android_asset/katex/") == true)
                return if (allowed) null else WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 正文高度布局后才能确定；只在实际改变时异步通知 Compose，避免绘制时写状态。
        if (!released && !heightReportPending && contentHeightPx != reportedHeight) {
            heightReportPending = true
            post(reportHeight)
        }
    }

    fun release() {
        if (released) return
        released = true
        removeCallbacks(reportHeight)
        stopLoading()
        webViewClient = WebViewClient()
        removeAllViews()
        destroy()
    }
}

private fun katexHtml(tex: String, textColor: String): String {
    val quoted = JSONObject.quote(tex)
    return """
<!doctype html>
<html><head>
<meta name="viewport" content="width=device-width, initial-scale=1">
<link rel="stylesheet" href="katex.min.css">
<style>
html, body { margin:0; padding:0; background:transparent; }
body { color:$textColor; font-size:16px; }
.katex-display { margin: 4px 0; }
</style>
</head><body>
<div id="m"></div>
<script src="katex.min.js"></script>
<script>
try {
  katex.render($quoted, document.getElementById('m'), { displayMode: true, throwOnError: false });
} catch (e) {
  document.getElementById('m').textContent = $quoted;
}
</script>
</body></html>
""".trimIndent()
}