package io.github.mangi.eta.ui.screens.mcp

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.mangi.eta.R

/**
 * 网页登录取 Cookie：给需要登录态的 stdio 连接器用。
 * 用户在页面里自己完成登录，点「完成」后把目标站点的 Cookie 原样带回表单，
 * 不碰账号密码，也不把凭据写进日志。
 */
class CookieLoginActivity : Activity() {

    companion object {
        const val EXTRA_URL = "cookie_login_url"
        const val EXTRA_TITLE = "cookie_login_title"
        const val EXTRA_COOKIE = "cookie_login_cookie"
    }

    private lateinit var webView: WebView
    private lateinit var targetUrl: String

    private val density get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        targetUrl = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (targetUrl.isBlank()) {
            finish()
            return
        }
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = WebViewClient()
            loadUrl(targetUrl)
        }
        setContentView(buildLayout(title))
    }

    private fun buildLayout(title: String): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }
        val titleView = TextView(this).apply {
            text = title.ifBlank { getString(R.string.mcp_cookie_login_title) }
            textSize = 17f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val cancel = Button(this).apply {
            text = getString(R.string.mcp_cookie_login_cancel)
            setOnClickListener {
                setResult(RESULT_CANCELED)
                finish()
            }
        }
        val done = Button(this).apply {
            text = getString(R.string.mcp_cookie_login_done)
            setOnClickListener { finishWithCookie() }
        }
        bar.addView(titleView)
        bar.addView(cancel)
        bar.addView(done)
        root.addView(bar)
        root.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        return root
    }

    private fun finishWithCookie() {
        val cookie = runCatching { CookieManager.getInstance().getCookie(targetUrl) }
            .getOrNull()
            .orEmpty()
        runCatching { CookieManager.getInstance().flush() }
        if (cookie.isBlank()) {
            Toast.makeText(this, R.string.mcp_cookie_login_empty, Toast.LENGTH_SHORT).show()
            return
        }
        setResult(
            RESULT_OK,
            Intent().putExtra(EXTRA_COOKIE, cookie),
        )
        finish()
    }

    @Deprecated("Activity 的返回键入口，保留以兼容旧导航")
    override fun onBackPressed() {
        if (webView.canGoBack()) {
            webView.goBack()
        } else {
            setResult(RESULT_CANCELED)
            finish()
        }
    }

    override fun onDestroy() {
        runCatching {
            webView.stopLoading()
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    private fun dp(value: Int): Int = (value * density).toInt()
}
