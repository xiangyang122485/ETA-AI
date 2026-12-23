package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserDevtoolsScriptsTest {

    @Test
    fun `body ring covers the default network listing`() {
        assertEquals(20, BrowserDevtoolsScripts.BODY_LIMIT)
        assertEquals(1_000_000, BrowserDevtoolsScripts.BODY_MAX_BYTES)
        assertTrue(BrowserDevtoolsScripts.install().contains("bodyLimit: 20"))
    }

    @Test
    fun `binary and oversized responses are skipped before decoding`() {
        val script = BrowserDevtoolsScripts.install()
        assertTrue(script.contains("function bodySkipReason(type, length)"))
        assertTrue(script.contains("size > dt.bodyMaxBytes"))
        assertTrue(script.contains("video|audio|image|font"))
        assertTrue(script.contains("octet-stream"))
        assertTrue(script.contains("entry.body_skipped = skip"))
        assertTrue(script.contains("entry.body_skipped = 'opaque'"))
        assertTrue(script.contains("return 'large'"))
        assertTrue(script.contains("return 'binary'"))
    }

    @Test
    fun `network listing exposes why a body was skipped`() {
        val script = BrowserDevtoolsScripts.networkEntries("", "", false, 0, 20, false)
        assertTrue(script.contains("body_skipped: entry.body_skipped || ''"))
    }

    @Test
    fun `list results report returned and total separately`() {
        val console = BrowserDevtoolsScripts.consoleEntries("all", 0, 20, false)
        assertTrue(console.contains("returned: picked.length"))
        assertTrue(console.contains("total: filtered.length"))
        assertFalse(console.contains("count: filtered.length"))

        val network = BrowserDevtoolsScripts.networkEntries("", "", false, 0, 20, false)
        assertTrue(network.contains("returned: picked.length"))
        assertTrue(network.contains("total: filtered.length"))
        assertFalse(network.contains("count: filtered.length"))

        val query = BrowserDevtoolsScripts.query("#x", 30)
        assertTrue(query.contains("returned: entries.length"))
        assertTrue(query.contains("total: nodes.length"))
        assertFalse(query.contains("count: nodes.length"))
    }

    @Test
    fun `install is idempotent so document start and page events can both run it`() {
        val script = BrowserDevtoolsScripts.install()
        assertTrue(script.contains("if (window.__etaDevtools && window.__etaDevtools.installed) return;"))
        assertTrue(script.contains("dt.installed = true;"))
    }

    @Test
    fun `install keeps the credential guard behind a runtime flag`() {
        val script = BrowserDevtoolsScripts.install()
        assertTrue(script.contains("window.__etaDevtoolsGuard"))
        assertTrue(script.contains("Document.prototype, 'cookie'"))
        assertTrue(script.contains("HTMLInputElement.prototype, 'value'"))
        assertTrue(script.contains("window.localStorage"))
        assertTrue(script.contains("Navigator.prototype, 'credentials'"))
        assertTrue(script.contains("FORBIDDEN: 凭据不能由代理读取"))
        assertTrue(script.contains("FORBIDDEN: 密码与凭据字段只能由用户填写"))
        // 钩子只在代理脚本/操作期间生效：普通页面自己的登录与存储读写不能因此坏掉。
        assertTrue(script.contains("if (window.__etaDevtoolsGuard) throw new Error('FORBIDDEN: 凭据不能由代理读取');"))
    }

    @Test
    fun `query marks sensitive fields and redacts their values`() {
        val script = BrowserDevtoolsScripts.query("#login input", 30)
        assertTrue(script.contains("sensitive(node)"))
        assertTrue(script.contains("[REDACTED]"))
        assertTrue(script.contains("sensitive: sensitive(node)"))
        // 事件属性不进结果：onclick 之类的字符串可能带页面内部逻辑，也不是结构信息。
        assertTrue(script.contains("/^on/i"))
    }

    @Test
    fun `act refuses to write credentials and still supports plain elements`() {
        val type = BrowserDevtoolsScripts.act("#pw", "type", "x", false)
        assertTrue(type.contains("FORBIDDEN: 密码、验证码与凭据字段只能由用户本人填写"))
        assertTrue(type.contains("requestSubmit"))
        assertTrue(type.contains("new Event('input'"))

        val click = BrowserDevtoolsScripts.act("#go", "click", "", false)
        assertTrue(click.contains("node.click()"))
        assertTrue(click.contains("synthetic: true"))
    }

    @Test
    fun `request refuses cross origin credentials`() {
        val script = BrowserDevtoolsScripts.requestStart(
            method = "POST",
            url = "https://api.example.com/orders",
            body = "{}",
            contentType = "application/json",
            credentials = "same-origin",
            token = "t1",
        )
        assertTrue(script.contains("FORBIDDEN: 跨域请求不能携带页面登录态"))
        assertTrue(script.contains("FORBIDDEN: 页面请求只支持 http 与 https"))
        assertTrue(script.contains("credentials: credentials"))
        assertFalse(script.contains("method: \"GET\""))
    }

    @Test
    fun `touch reports the element centre without touching the page`() {
        val script = BrowserDevtoolsScripts.touchPoint("#submit")
        assertTrue(script.contains("scrollIntoView"))
        assertTrue(script.contains("OUT_OF_VIEWPORT"))
        assertTrue(script.contains("device_pixel_ratio"))
        assertTrue(script.contains("trusted_touch: true"))
        // 只在敏感字段上跳过文本预览，不读取值；触摸由宿主注入，脚本里不派发点击。
        assertTrue(script.contains("sensitive(node)"))
        assertFalse(script.contains("node.click()"))
        assertFalse(script.contains(".dispatchEvent("))
    }

    @Test
    fun `install records blobs within budget and merges them into media`() {
        val script = BrowserDevtoolsScripts.install()
        assertTrue(script.contains("target.__etaBlobHooked"))
        assertTrue(script.contains("var nativeCreate = target.createObjectURL;"))
        assertTrue(script.contains("blobKeepTotalBytes"))
        assertTrue(script.contains("rememberMedia(url, blob.type, 'blob', { size: blob.size, blob: true });"))
        assertTrue(script.contains("function rememberMedia(rawUrl, type, source, extra)"))
        assertTrue(script.contains("item.segmented = true"))
        assertTrue(script.contains("blobExports: {}"))
    }

    @Test
    fun `media listing marks streams as not directly downloadable`() {
        val script = BrowserDevtoolsScripts.mediaEntries(30)
        assertTrue(script.contains("downloadable: kind === 'hls' || kind === 'dash' || !segmented"))
        assertTrue(script.contains("HLS 播放列表"))
        assertTrue(script.contains("DASH 清单"))
        assertTrue(script.contains("按顺序合并分片"))
        assertTrue(script.contains("limitText(redactUrl(item.url), 500)"))
        assertTrue(script.contains("returned: entries.length"))
        assertTrue(script.contains("performance.getEntriesByType('resource')"))
        assertTrue(script.contains("document.querySelectorAll('video,audio,source')"))
    }

    @Test
    fun `media resolve returns the real address only to the host`() {
        val resolve = BrowserDevtoolsScripts.mediaResolve(7)
        assertTrue(resolve.contains("dt.mediaById[7]"))
        assertTrue(resolve.contains("url: item.url"))
        assertTrue(resolve.contains("MEDIA_NOT_FOUND"))
    }

    @Test
    fun `blob export quotes its inputs and reports missing results`() {
        val start = BrowserDevtoolsScripts.blobExportStart(
            exportToken = "t-1",
            bridgeToken = "bridge",
            target = "blob:https://x/it's",
            fileName = "a\"b.mp3",
            mimeType = "audio/mpeg",
            chunkBytes = 131072,
        )
        assertTrue(start.contains("window.__etaBlobSink"))
        assertTrue(start.contains("sink.begin(bridgeToken"))
        assertTrue(start.contains("sink.append(bridgeToken"))
        assertTrue(start.contains("sink.finish(bridgeToken"))
        assertTrue(start.contains("sink.abort(bridgeToken"))
        assertTrue(start.contains("var step = Math.max(32768, Math.min(Number(chunkBytes) || 131072, 1048576));"))
        // 页面给的名字带双引号时必须转义，不能把脚本拼坏。
        assertTrue(start.contains("a\\\"b.mp3"))
        assertTrue(start.contains("return { started: true };"))

        val poll = BrowserDevtoolsScripts.blobExportPoll("t-1")
        assertTrue(poll.contains("EXPORT_NOT_FOUND"))
        assertTrue(poll.contains("done: !!box.done"))
    }

    @Test
    fun `eval raises then resets the credential guard`() {
        val start = BrowserDevtoolsScripts.evalStart("document.title", true, "t2")
        assertTrue(start.contains("window.__etaDevtoolsGuard = true"))
        assertTrue(start.contains("document.title"))

        val poll = BrowserDevtoolsScripts.evalPoll("t2")
        assertTrue(poll.contains("window.__etaDevtoolsGuard = false"))
    }
}
