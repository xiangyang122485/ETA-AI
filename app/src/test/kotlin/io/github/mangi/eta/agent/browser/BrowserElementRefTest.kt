package io.github.mangi.eta.agent.browser

import android.app.Application
import android.content.Context
import android.os.Looper
import android.webkit.ValueCallback
import android.webkit.WebView
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 元素句柄（ref）、页面指纹回声与网页错误码归因的守卫。
 *
 * 沙箱不执行网页 JS，所以这里钉的是我们这一侧的账：句柄发什么、解析成什么、什么时候作废，
 * 以及网页按 `CODE: 细节` 报的错有没有原样交给模型。JS 自己那半（真去核对指纹、真做命中测试）只能在装机时看。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserElementRefTest {
    private val keys = mutableListOf<String>()
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        keys.forEach(BrowserSessionRegistry::requestRemove)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun findElementsMintsHandlesAndKeepsTheFingerprintOutOfThePayload() {
        val (session, view) = page()
        view.reply(FIND, JSONObject().put("elements", elements()).put("stamp", stamp("https://page.example", 100)))

        val first = run(session, JSONObject().put("action", "find_elements"))
        val minted = first.getJSONArray("elements")
        assertEquals("e1", minted.getJSONObject(0).getString("ref"))
        assertEquals("e2", minted.getJSONObject(1).getString("ref"))
        assertEquals(2, first.getInt("refs_minted"))
        assertFalse("坐标指纹是内部账，不该占模型的字数", minted.getJSONObject(0).has("match_at"))
        assertFalse("页面指纹是我们收下的回声，不转给模型", first.has("stamp"))

        view.reply(FIND, JSONObject().put("elements", elements()).put("stamp", stamp("https://page.example", 100)))
        val again = run(session, JSONObject().put("action", "find_elements"))
        assertEquals("同一条选择器再读一次不该换编号", "e1", again.getJSONArray("elements").getJSONObject(0).getString("ref"))
    }

    @Test
    fun clickResolvesTheHandleToItsOriginalSelectorAndFingerprint() {
        val (session, view) = page()
        view.reply(FIND, JSONObject().put("elements", elements()).put("stamp", stamp("https://page.example", 100)))
        view.reply(CLICK, JSONObject().put("matched_element", JSONObject()))
        view.reply(STAMP, stamp("https://page.example", 150))
        run(session, JSONObject().put("action", "find_elements"))

        val payload = run(session, JSONObject().put("action", "click").put("ref", "e1"))
        assertTrue(payload.toString(), payload.getBoolean("ok"))
        assertEquals("ref", payload.getString("target_source"))
        val script = view.scriptMatching(CLICK).orEmpty()
        assertTrue(script, script.contains("resolveTarget(\"#login\", null, null, {"))
        assertTrue(script, script.contains("\"tag\":\"button\""))
        assertTrue(script, script.contains("\"at\":[10,20,30,40]"))
        assertTrue("默认不许把判定当成拦阻", script.contains("var strict = false;"))

        val change = payload.getJSONObject("page_change")
        assertFalse(change.getBoolean("navigated"))
        assertEquals(50, change.getInt("node_count_delta"))
        assertTrue(change.getBoolean("dom_changed"))
    }

    @Test
    fun clickWithoutAPriorReadReportsThatItHasNoBaseline() {
        val (session, view) = page()
        view.reply(CLICK, JSONObject().put("matched_element", JSONObject()))
        view.reply(STAMP, stamp("https://page.example", 150))

        val payload = run(session, JSONObject().put("action", "click").put("selector", "#login"))
        assertTrue(payload.toString(), payload.getBoolean("ok"))
        assertEquals("selector", payload.getString("target_source"))
        val change = payload.getJSONObject("page_change")
        assertTrue("没有基线时不许编一个变化出来", change.getBoolean("baseline_missing"))
        assertEquals(150, change.getInt("node_count"))
    }

    @Test
    fun anUnknownHandleIsRefusedBeforeThePageIsTouched() {
        val (session, view) = page()

        val payload = run(session, JSONObject().put("action", "click").put("ref", "e9"))

        assertFalse(payload.getBoolean("ok"))
        assertEquals("UNKNOWN_REF", payload.getString("code"))
        assertTrue(payload.getString("next_step"), payload.getString("next_step").contains("find_elements"))
        assertTrue("挡下来的那一步不许已经把事件派给页面", view.scripts.none { it.contains(CLICK) })
    }

    @Test
    fun aNavigationInvalidatesEveryHandleMintedOnThePreviousPage() {
        val (session, view) = page()
        view.reply(FIND, JSONObject().put("elements", elements()).put("stamp", stamp("https://page.example", 100)))
        run(session, JSONObject().put("action", "find_elements"))
        val client = browserClient(session)
        val navigating = FutureTask {
            session.execute(
                context,
                JSONObject().put("action", "navigate").put("url", "https://next.example"),
                "run-ref",
                "tool-ref",
            )
        }
        val worker = Thread(navigating).apply { start() }
        try {
            pumpUntil { session.snapshots.value.isLoading }
            client.onPageFinished(view, "https://next.example")
            pumpUntil { navigating.isDone }
            assertTrue(JSONObject(navigating.get().content).getBoolean("ok"))

            val payload = run(session, JSONObject().put("action", "click").put("ref", "e1"))
            assertFalse(payload.getBoolean("ok"))
            assertEquals("REF_EXPIRED_AFTER_NAVIGATION", payload.getString("code"))
            assertTrue(payload.getString("next_step"), payload.getString("next_step").contains("find_elements"))
            assertTrue("作废的句柄不该落进页面", view.scripts.none { it.contains(CLICK) })
        } finally {
            worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun pageReportedCodesReachTheModelWithTheirOwnIdentity() {
        val (session, view) = page()
        view.reply(FIND, JSONObject().put("elements", elements()).put("stamp", stamp("https://page.example", 100)))
        run(session, JSONObject().put("action", "find_elements"))

        view.replyFailure(CLICK, "STALE_REF")
        val stale = run(session, JSONObject().put("action", "click").put("ref", "e1"))
        assertEquals("STALE_REF", stale.getString("code"))
        assertTrue(stale.getString("next_step"), stale.getString("next_step").contains("find_elements"))

        view.replyFailure(CLICK, "TARGET_OCCLUDED: div.mask")
        val occluded = run(session, JSONObject().put("action", "click").put("ref", "e1"))
        assertEquals("TARGET_OCCLUDED", occluded.getString("code"))
        assertTrue(occluded.getString("message"), occluded.getString("message").contains("div.mask"))
        assertTrue(occluded.getString("next_step"), occluded.getString("next_step").contains("strict"))

        view.replyFailure(CLICK, "Failed to execute 'querySelectorAll' on 'Document': '#[' is not a valid selector.")
        val invalid = run(session, JSONObject().put("action", "click").put("selector", "#["))
        assertEquals("SCRIPT_FAILED", invalid.getString("code"))
        assertEquals("CSS selector 无效", invalid.getString("message"))
    }

    @Test
    fun theSecondPageContinuesTheNumberingAndCarriesItsOwnCursor() {
        val (session, view) = page()
        view.reply(
            FIND,
            JSONObject()
                .put("elements", elements())
                .put("matched_elements", 60)
                .put("next_element_offset", 2)
                .put("has_more_elements", true)
                .put("stamp", stamp("https://page.example", 100)),
        )
        val first = run(session, JSONObject().put("action", "find_elements"))
        assertEquals("e2", first.getJSONArray("elements").getJSONObject(1).getString("ref"))

        view.reply(
            FIND,
            JSONObject()
                .put("elements", moreElements())
                .put("element_offset", 2)
                .put("matched_elements", 60)
                .put("next_element_offset", 4)
                .put("has_more_elements", true)
                .put("stamp", stamp("https://page.example", 100)),
        )
        val second = run(session, JSONObject().put("action", "find_elements").put("offset", 2))

        assertTrue(second.toString(), second.getBoolean("ok"))
        assertTrue(view.scriptMatching(FIND).orEmpty(), view.scriptMatching(FIND)!!.contains("var start = 2;"))
        assertEquals("e3", second.getJSONArray("elements").getJSONObject(0).getString("ref"))
        assertEquals("e4", second.getJSONArray("elements").getJSONObject(1).getString("ref"))
        // 翻页账目要原样交给模型，不然它不知道后面还有 56 条。
        assertEquals(4, second.getInt("next_element_offset"))
        assertTrue(second.getBoolean("has_more_elements"))
        assertEquals(60, second.getInt("matched_elements"))
    }

    private fun elements(): JSONArray = JSONArray()
        .put(
            JSONObject()
                .put("selector", "#login")
                .put("tag", "button")
                .put("match_at", JSONArray(listOf(10, 20, 30, 40))),
        )
        .put(
            JSONObject()
                .put("selector", "#pw")
                .put("tag", "input")
                .put("match_at", JSONArray(listOf(1, 2, 3, 4))),
        )

    private fun moreElements(): JSONArray = JSONArray()
        .put(
            JSONObject()
                .put("selector", "#cart")
                .put("tag", "button")
                .put("match_at", JSONArray(listOf(5, 6, 7, 8))),
        )
        .put(
            JSONObject()
                .put("selector", "#buy")
                .put("tag", "a")
                .put("match_at", JSONArray(listOf(9, 10, 11, 12))),
        )

    private fun stamp(url: String, nodes: Int): JSONObject = JSONObject()
        .put("url", url)
        .put("title", "示例")
        .put("ready_state", "complete")
        .put("node_count", nodes)
        .put("scroll_y", 0)

    private fun page(): Pair<BrowserSession, ScriptWebView> {
        val key = UUID.randomUUID().toString().also(keys::add)
        val session = BrowserSessionRegistry.get(key)
        session.initialize(context)
        val view = ScriptWebView(context)
        AgentBrowserSession::class.java.getDeclaredField("webView").apply { isAccessible = true }.set(session, view)
        AgentBrowserSession::class.java.getDeclaredField("currentUrl").apply { isAccessible = true }
            .set(session, "https://page.example")
        publish(session)
        return session to view
    }

    private fun publish(session: BrowserSession) {
        AgentBrowserSession::class.java.getDeclaredMethod("publishSnapshotOnMain").apply {
            isAccessible = true
        }.invoke(session)
    }

    private fun browserClient(session: BrowserSession): android.webkit.WebViewClient {
        val clientType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserClient" }
        return clientType.getDeclaredConstructor(AgentBrowserSession::class.java).apply {
            isAccessible = true
        }.newInstance(session) as android.webkit.WebViewClient
    }

    private fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        assertTrue("异步浏览器操作未在期限内完成", condition())
    }

    /** Agent 侧动作不许在主线程跑：边喂主线程边收结果。 */
    private fun run(session: BrowserSession, args: JSONObject): JSONObject {
        val task = FutureTask { session.execute(context, args, "run-ref", "tool-ref") }
        Thread(task).apply { start() }
        pumpUntil { task.isDone }
        return JSONObject(task.get().content)
    }

    private class ScriptWebView(context: Context) : WebView(context) {
        val scripts = mutableListOf<String>()
        var loads = 0
        private val replies = LinkedHashMap<String, String>()

        fun reply(marker: String, value: JSONObject) {
            replies[marker] = JSONObject().put("ok", true).put("value", value).toString()
        }

        fun replyFailure(marker: String, error: String) {
            replies[marker] = JSONObject().put("ok", false).put("error", error).toString()
        }

        fun scriptMatching(marker: String): String? = scripts.lastOrNull { it.contains(marker) }

        override fun loadUrl(url: String) {
            loads += 1
        }

        override fun evaluateJavascript(script: String, callback: ValueCallback<String>?) {
            scripts.add(script)
            val raw = replies.entries.firstOrNull { script.contains(it.key) }?.value ?: EMPTY_OK
            callback?.onReceiveValue(raw)
        }
    }

    private companion object {
        private const val EMPTY_OK = """{"ok":true,"value":{}}"""
        private const val FIND = "element_count: elements.length"
        private const val CLICK = "'mousemove','mouseover','mousedown','mouseup'"
        private const val STAMP = "return pageStamp();"
    }
}
