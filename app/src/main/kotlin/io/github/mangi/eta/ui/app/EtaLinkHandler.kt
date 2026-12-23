package io.github.mangi.eta.ui.app

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.ui.platform.UriHandler
import androidx.core.net.toUri
import io.github.mangi.eta.R
import io.github.mangi.eta.config.LinkBrowserTarget
import io.github.mangi.eta.config.LinkRoute
import io.github.mangi.eta.config.Prefs
import io.github.mangi.eta.config.routeFor

/**
 * 用户点开的链接去哪儿。
 *
 * 聊天正文里的链接、设置页"关于"里的网址都走这里，设置页那一档改的就是
 * [Prefs.linkBrowserTarget]。开内置浏览器需要在导航栈上加页面、还要把加载推到 IO 线程
 * （浏览器会话不许在主线程里跑），这两件事只有界面做得到，所以由 [openInAppBrowser] 注入。
 */
internal class EtaLinkHandler(
    private val context: Context,
    private val target: () -> LinkBrowserTarget,
    private val openInAppBrowser: (String) -> Unit,
) : UriHandler {

    override fun openUri(uri: String) {
        if (uri.isBlank()) return
        when (target().routeFor(uri)) {
            LinkRoute.BuiltIn -> openInAppBrowser(uri)
            LinkRoute.External -> openExternally(uri)
        }
    }

    private fun openExternally(uri: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri.toUri())) }
            .onFailure {
                Toast.makeText(
                    context,
                    context.getString(R.string.browser_no_external_app),
                    Toast.LENGTH_SHORT,
                ).show()
            }
    }
}
