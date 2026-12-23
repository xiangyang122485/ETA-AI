package io.github.mangi.eta.config

/**
 * 用户点开的链接落在哪儿：Eta 自己的浏览器页面，还是系统浏览器。
 *
 * 只有网页协议才谈得上内置：`mailto:`、`weixin:` 这类必须由系统裁决，内置 WebView 打不开它们，
 * 硬塞进去只会得到一张错误页。
 */
internal enum class LinkBrowserTarget(
    val persistedValue: String,
) {
    BUILT_IN("built_in"),
    SYSTEM("system"),
    ;

    companion object {
        /**
         * 默认留在内置浏览器：那里和代理共用同一个会话页，用户点开之后代理还能接着读这一页；
         * 甩给系统浏览器就彻底脱管了。
         */
        val DEFAULT: LinkBrowserTarget = BUILT_IN

        fun resolve(persistedValue: String?): LinkBrowserTarget =
            entries.firstOrNull { it.persistedValue == persistedValue } ?: DEFAULT
    }
}

/** 链接该去内置页面还是外部 App。 */
internal enum class LinkRoute {
    BuiltIn,
    External,
}

/** 档位决定去向，网页协议是内置的门槛：深链即使在内置档位也必须交给系统。 */
internal fun LinkBrowserTarget.routeFor(url: String): LinkRoute =
    if (this == LinkBrowserTarget.BUILT_IN && url.isWebUrl()) LinkRoute.BuiltIn else LinkRoute.External

internal fun String.isWebUrl(): Boolean =
    startsWith("http://", ignoreCase = true) || startsWith("https://", ignoreCase = true)
