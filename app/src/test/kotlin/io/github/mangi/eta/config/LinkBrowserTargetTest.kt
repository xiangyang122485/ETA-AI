package io.github.mangi.eta.config

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 链接落点只有两档，但分错一次就是"用户点了没反应"或"页面被塞进打不开它的容器里"，
 * 所以协议这一关必须钉住：内置只在真的是网页时才成立。
 */
class LinkBrowserTargetTest {
    @Test
    fun `keeps web links inside Eta when built-in is chosen`() {
        assertEquals(LinkRoute.BuiltIn, LinkBrowserTarget.BUILT_IN.routeFor("https://example.com/a"))
        assertEquals(LinkRoute.BuiltIn, LinkBrowserTarget.BUILT_IN.routeFor("HTTP://example.com"))
    }

    @Test
    fun `sends everything out when the system browser is chosen`() {
        assertEquals(LinkRoute.External, LinkBrowserTarget.SYSTEM.routeFor("https://example.com"))
    }

    @Test
    fun `hands deep links to the system even on the built-in tier`() {
        // WebView 打不开 mailto: 与厂商深链，留在应用里只会得到一张错误页。
        assertEquals(LinkRoute.External, LinkBrowserTarget.BUILT_IN.routeFor("mailto:someone@example.com"))
        assertEquals(LinkRoute.External, LinkBrowserTarget.BUILT_IN.routeFor("weixin://dl/business"))
        assertEquals(LinkRoute.External, LinkBrowserTarget.BUILT_IN.routeFor("example.com/no-scheme"))
    }

    @Test
    fun `falls back to the default tier on unreadable persisted values`() {
        assertEquals(LinkBrowserTarget.DEFAULT, LinkBrowserTarget.resolve(null))
        assertEquals(LinkBrowserTarget.DEFAULT, LinkBrowserTarget.resolve(""))
        assertEquals(LinkBrowserTarget.DEFAULT, LinkBrowserTarget.resolve("chrome"))
        assertEquals(LinkBrowserTarget.SYSTEM, LinkBrowserTarget.resolve("system"))
        assertEquals(LinkBrowserTarget.BUILT_IN, LinkBrowserTarget.resolve("built_in"))
    }
}
