package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserDevtoolsPolicyTest {

    @Test
    fun `credentials are refused even when the page is logged in`() {
        listOf(
            "document.cookie",
            "localStorage.getItem('token')",
            "sessionStorage.clear()",
            "navigator.credentials.get({})",
            "document.querySelector('input[type=password]').value",
            "indexedDB.databases()",
            "caches.keys()",
        ).forEach { expression ->
            val reason = BrowserDevtoolsPolicy.expressionReason(expression)
            assertNotNull("凭据表达式必须被拒绝：$expression", reason)
            assertTrue(reason!!.contains("凭据"))
        }
    }

    @Test
    fun `plain dom reads stay available`() {
        listOf(
            "document.querySelector('h1').textContent",
            "document.title",
            "[...document.querySelectorAll('a')].map(a => a.href)",
            "({rows: Array.from(document.querySelectorAll('tr')).length})",
        ).forEach { expression ->
            assertNull("普通页面读取不该被挡：$expression", BrowserDevtoolsPolicy.expressionReason(expression))
        }
    }

    @Test
    fun `script network and nested dynamic code are refused with a route forward`() {
        val network = BrowserDevtoolsPolicy.expressionReason("fetch('/api/orders')")
        assertNotNull(network)
        assertTrue(network!!.contains("request"))

        assertNotNull(BrowserDevtoolsPolicy.expressionReason("new XMLHttpRequest()"))
        assertNotNull(BrowserDevtoolsPolicy.expressionReason("new WebSocket('wss://example.com')"))
        assertNotNull(BrowserDevtoolsPolicy.expressionReason("eval('1+1')"))
        assertNotNull(BrowserDevtoolsPolicy.expressionReason("Function('return 1')()"))
    }

    @Test
    fun `requests refuse secret fields in url body and content type`() {
        assertNull(BrowserDevtoolsPolicy.requestReason("GET", "https://example.com/orders", "", ""))

        listOf(
            Triple("GET", "https://example.com/a?token=abc", ""),
            Triple("POST", "https://example.com/login", "{\"password\":\"x\"}"),
            Triple("POST", "https://example.com/login", "{\"passwd\":\"x\"}"),
            Triple("POST", "https://example.com/a", "{\"api_key\":\"x\"}"),
            Triple("GET", "https://user:pass@example.com/a", ""),
            Triple("GET", "javascript:alert(1)", ""),
            Triple("GET", "file:///sdcard/secret", ""),
            Triple("TRACE", "https://example.com/a", ""),
        ).forEach { (method, url, body) ->
            assertNotNull("必须拒绝：$method $url $body", BrowserDevtoolsPolicy.requestReason(method, url, body, ""))
        }

        assertNotNull(
            BrowserDevtoolsPolicy.requestReason(
                "POST",
                "https://example.com/a",
                "{}",
                "application/json; password=1",
            ),
        )
    }

    @Test
    fun `downloads allow signed media links but not credentials or odd schemes`() {
        // 签名参数是内容地址的一部分：拦下来等于"看得见却下不了"。
        assertNull(
            BrowserDevtoolsPolicy.downloadReason(
                "https://cdn.example.com/song.mp3?token=abc&Expires=1700000000&Signature=xyz",
            ),
        )
        assertNull(BrowserDevtoolsPolicy.downloadReason("https://cdn.example.com/clip.mp4"))
        assertNull(BrowserDevtoolsPolicy.downloadReason("blob:https://cdn.example.com/uuid"))

        listOf(
            "ftp://example.com/a.mp3",
            "file:///sdcard/secret.mp3",
            "javascript:alert(1)",
            "https://user:pass@example.com/a.mp3",
            "https://example.com/a.mp3?sessionid=abc",
            "https://example.com/a.mp3?access_token=abc",
            "https://example.com/a.mp3?cookie=abc",
        ).forEach { url ->
            assertNotNull("必须拒绝：$url", BrowserDevtoolsPolicy.downloadReason(url))
        }
    }
}
