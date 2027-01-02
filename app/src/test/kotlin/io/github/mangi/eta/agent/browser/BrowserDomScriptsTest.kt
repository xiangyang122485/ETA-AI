package io.github.mangi.eta.agent.browser

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

class BrowserDomScriptsTest {
    @Test
    fun `readable extraction is bounded and preserves absolute urls`() {
        val body = BrowserDomScripts.readable(offset = 0, maxChars = 8_000)
        val script = BrowserDomScripts.wrap(body)

        assertTrue(script.contains("!visible(node)"))
        assertTrue(script.contains("remainingNodes: 8000"))
        assertTrue(script.contains("deadline: Date.now() + 750"))
        assertTrue(script.contains("return boundedString(parsed.href"))
        assertFalse(script.contains("parsed.protocol !== 'https:'"))
        // 正文只从文本节点取（innerText/textContent 会把隐藏文字一起端给模型）；
        // 这里只扫提取体本身，公共助手里读 textContent 是给人家用的，不算违规。
        assertFalse(body.contains("innerText"))
        assertFalse(body.contains("textContent"))
        assertTrue(body.contains("cleanBlock(state.parts.join(''), MAX_DOCUMENT_CHARS)"))
        assertTrue(script.contains("cleanInline(node.nodeValue, 2000)"))
        // 正文读取也带一次页面指纹，代理才答得出"读完这段之后页面还是不是那个页面"。
        assertTrue(script.contains("stamp: pageStamp()"))
    }

    @Test
    fun `a default click reports what is in the way without refusing to click`() {
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.click(selector = "#submit", x = null, y = null, expect = null, strict = false)
        )

        assertTrue(script.contains("var target = resolveTarget(\"#submit\", null, null, null);"))
        assertTrue(script.contains("var strict = false;"))
        assertTrue(script.contains("document.querySelector(selector);"))
        // 拦不拦由 strict 决定：默认这条 throw 走不到。
        assertTrue(script.contains("if (strict && gate) throw new Error(gate.code"))
        assertTrue(script.contains("strict: strict === true"))
        assertTrue(script.contains("actionability: note"))
        assertTrue(script.contains("target.click();"))
        assertFalse(script.contains("requireHitTarget"))
        assertFalse(script.contains("force"))
    }

    @Test
    fun `only an explicit strict click can stop the action`() {
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.click(selector = null, x = 40, y = 90, expect = null, strict = true)
        )

        assertTrue(script.contains("var strict = true;"))
        assertTrue(script.contains("resolveTarget(null, 40, 90, null)"))
        assertTrue(script.contains("var hit = document.elementFromPoint(cx, cy);"))
        assertTrue(script.contains("{ code: 'TARGET_OCCLUDED', detail: compactLabel(hit) }"))
    }

    @Test
    fun `a handle fingerprint travels into the page and a mismatch is typed as stale`() {
        val expect = JSONObject()
            .put("tag", "button")
            .put("at", org.json.JSONArray().put(10).put(20).put(30).put(40))
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.click(selector = "#login", x = null, y = null, expect = expect, strict = false)
        )

        // 指纹原样进了页面脚本（键序不保证，所以分开钉）。
        assertTrue(script.contains("var target = resolveTarget(\"#login\", null, null, {"))
        assertTrue(script.contains("\"tag\":\"button\""))
        assertTrue(script.contains("\"at\":[10,20,30,40]"))
        assertTrue(script.contains("if (matches.length !== 1) throw new Error('STALE_REF');"))
        assertTrue(script.contains("!fingerprintMatches(target, expect)"))
        assertTrue(script.contains("delta > REF_BOUND_TOLERANCE"))
        // 坐标要贴着文档而不是视口，否则滚动一下就误判成"换了一个人"。
        assertTrue(script.contains("rect.left + (window.scrollX || 0)"))
        assertTrue(script.contains("if (want.length !== 4) return false;"))
    }

    @Test
    fun `element listings hand back the fingerprint the handle will be checked against`() {
        val script = BrowserDomScripts.wrap(BrowserDomScripts.findElements(selector = "button", offset = 16))

        assertTrue(script.contains("describe(matches[index], deadline, true)"))
        assertTrue(script.contains("result.match_at = documentBounds(element)"))
        assertTrue(script.contains("matched_elements: matches.length"))
        assertTrue(script.contains("visible_elements: shown"))
        assertTrue(script.contains("stamp: pageStamp()"))
    }

    @Test
    fun `an element listing pages from the cursor instead of throwing the tail away`() {
        val body = BrowserDomScripts.findElements(selector = "button", offset = 32)

        assertTrue(body.contains("var start = 32;"))
        assertTrue(body.contains("index = start; index < matches.length && index < start + 200 && elements.length < 16"))
        assertTrue(body.contains("element_offset: start"))
        // 游标的房子规矩（#177）：没有下一页就不发这个键，而不是发 null。
        // 发 null 时模型要自己分辨 null 和缺键，末页与"读不到"就混成一种。
        assertTrue(body.contains("...(hasMore ? { next_element_offset: consumed } : {}),"))
        assertFalse(body.contains("next_element_offset: hasMore ? consumed : null"))
        assertTrue(body.contains("has_more_elements: hasMore"))
        // 一次最多 16 条，但剩下的位置要报回去；旧实现从 0 重扫、把 3000 当上限，翻页等于没做。
        assertFalse(body.contains("index = 0;"))
        assertFalse(body.contains("index < 3000"))
    }

    @Test
    fun `a cursor past the end yields an empty page rather than an error`() {
        val body = BrowserDomScripts.findElements(selector = "a", offset = 9_000)

        assertTrue(body.contains("if (start > matches.length) start = matches.length;"))
        assertTrue(body.contains("var consumed = start + scanned;"))
        assertTrue(body.contains("var hasMore = consumed < matches.length;"))
    }

    @Test
    fun `a select is chosen by option text and a miss names the options`() {
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.type(
                selector = "#city", x = null, y = null, expect = null,
                text = "杭州", submit = false, strict = false,
            )
        )

        assertTrue(script.contains("var chosen = chooseOption(target, value);"))
        assertTrue(script.contains("throw new Error('OPTION_NOT_FOUND: ' + optionLabels(target));"))
        assertTrue(script.contains("selected_option: cleanInline(chosen.textContent, 120)"))
        // 选项文案对不上时要把可选值报回去，代理才有下一步可走。
        assertTrue(script.contains("if (options.length > parts.length) parts.push('…');"))
        assertFalse(script.contains("target.selectOptions"))
    }

    @Test
    fun `a typed field echoes its own state and never the secret it holds`() {
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.type(
                selector = "#pwd", x = null, y = null, expect = null,
                text = "hunter2", submit = true, strict = false,
            )
        )

        assertTrue(script.contains("value_after: stateValue(target)"))
        assertTrue(script.contains("value: stateValue(element)"))
        assertTrue(script.contains("if (tag === 'input' && (type === 'password' || type === 'file'))"))
        assertTrue(script.contains("return secret.length ? 'set:' + secret.length : '';"))
        assertFalse(script.contains("value: element.value"))
        // 提交走表单自己的 requestSubmit，不再造一遍第二份提交代码。
        assertTrue(script.contains("if (true) submitFrom(target);"))
        assertTrue(script.contains("if (form && form.requestSubmit) form.requestSubmit();"))
    }

    @Test
    fun `scrolling reports whether the page could go any further`() {
        val script = BrowserDomScripts.wrap(BrowserDomScripts.scroll(selector = null, direction = "down", amount = 600))

        assertTrue(script.contains("scrolled: Math.abs(after - before) > 0"))
        assertTrue(script.contains("reached_top: after <= 0"))
        assertTrue(script.contains("reached_bottom: Math.round(after + window.innerHeight) >= pageContentHeight()"))
    }

    @Test
    fun `waiting has three states and attached does not require visibility`() {
        val script = BrowserDomScripts.wrap(BrowserDomScripts.selectorState("#toast", "attached"))

        assertTrue(script.contains("var ready = \"attached\";"))
        assertTrue(script.contains("ready === 'attached' ? matches.length > 0"))
        assertTrue(script.contains("ready === 'enabled' ? (!!target && enabled(target)) : !!target"))
        assertTrue(script.contains("matched_elements: matches.length"))
    }

    @Test
    fun `the page fingerprint is a standalone question with a bounded node count`() {
        val script = BrowserDomScripts.wrap(BrowserDomScripts.pageStamp())

        assertTrue(script.contains("return pageStamp();"))
        assertTrue(script.contains("function pageStamp()"))
        assertTrue(script.contains("Math.min(Number(all && all.length) || 0, MAX_STAMP_NODES)"))
        assertTrue(script.contains("ready_state: cleanInline(document.readyState, 20)"))
    }

    @Test
    fun `page info reports frames and visible password fields`() {
        val body = BrowserDomScripts.pageInfo()

        assertTrue(body.contains("password_fields: visiblePasswords"))
        assertTrue(body.contains("document.querySelectorAll('input[type=\"password\"]')"))
        assertTrue(body.contains("frameNodes = document.querySelectorAll('iframe, frame')"))
        assertTrue(body.contains("try { readable = !!frameNode.contentDocument; }"))
        assertTrue(body.contains("same_origin_readable: readable"))
        assertTrue(body.contains("frames.length < 16"))
        assertTrue(body.contains("frames_truncated: frameNodes.length > frames.length"))
        // 框架位置用视口坐标，和 coordinate_x、coordinate_y 同一把尺子。
        assertTrue(body.contains("x: Math.round(frameRect.left)"))
        assertTrue(body.contains("y: Math.round(frameRect.top)"))
        assertTrue(body.contains("visible: visible(frameNode)"))
    }

    @Test
    fun `blank link rewrite walks up to the anchor and only takes over web urls`() {
        val script = BrowserDomScripts.keepBlankLinksInPlace()

        assertTrue(script.contains("window.__etaBlankPatch"))
        assertTrue(script.contains("window.__etaOpenPatch"))
        assertTrue(script.contains("instanceof HTMLAnchorElement"))
        assertTrue(script.contains("node.target = '_self'"))
        assertTrue(script.contains("HTMLFormElement"))
        assertTrue(script.contains("/^https?:/i.test(url)"))
        // 非 http(s) 的 window.open 必须保持"弹窗被拦"原样，不能伪造窗口对象。
        assertTrue(script.contains("return null;"))
        assertFalse(script.contains("window.open(url,"))
    }

    @Test
    fun `scroll script uses instant behavior and reports boundary metrics`() {
        val script = BrowserDomScripts.wrap(
            BrowserDomScripts.scroll(selector = null, direction = "down", amount = 600)
        )

        assertTrue(script.contains("behavior: 'instant'"))
        assertTrue(script.contains("findPrimaryInnerScroller"))
        assertTrue(script.contains("max_scroll"))
        assertTrue(script.contains("at_bottom"))
        assertTrue(script.contains("moved"))
    }
}
