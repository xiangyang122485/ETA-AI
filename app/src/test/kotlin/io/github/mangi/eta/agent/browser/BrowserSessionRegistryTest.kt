package io.github.mangi.eta.agent.browser

import android.app.Application
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.FrameLayout
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.plugin.BrowserSessionProviderContribution
import io.github.mangi.eta.plugin.EtaPlugin
import io.github.mangi.eta.plugin.ExtensionPoints
import io.github.mangi.eta.plugin.MemoryPluginStateStore
import io.github.mangi.eta.plugin.PluginCapability
import io.github.mangi.eta.plugin.PluginContext
import io.github.mangi.eta.plugin.PluginHost
import io.github.mangi.eta.plugin.PluginManifest
import io.github.mangi.eta.plugin.PluginRuntime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class BrowserSessionRegistryTest {
    private val keys = mutableListOf<String>()
    private val context get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        keys.forEach(BrowserSessionRegistry::requestRemove)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun conversationsOwnIndependentPagesAndCancellation() {
        val firstKey = newKey()
        val first = BrowserSessionRegistry.get(firstKey)
        val second = BrowserSessionRegistry.get(newKey())
        seedPage(first, "https://first.example")
        seedPage(second, "https://second.example")
        assertSame(first, BrowserSessionRegistry.get(firstKey))
        assertNotSame(first, second)
        assertEquals("https://first.example", first.snapshots.value.url)
        assertEquals("https://second.example", second.snapshots.value.url)
        setField(first, "activeAgentRunId", "run-a")
        setField(second, "activeAgentRunId", "run-b")

        first.interruptAgentAction("run-b")
        assertFalse(interrupted(first))
        first.interruptAgentAction("run-a")
        assertTrue(interrupted(first))
        assertFalse(interrupted(second))
    }

    @Test
    fun memoryPressureKeepsRunningAndAttachedPages() {
        val activeKey = newKey()
        val active = BrowserSessionRegistry.get(activeKey)
        val idle = BrowserSessionRegistry.get(newKey())
        val visible = BrowserSessionRegistry.get(newKey())
        seedPage(active, "https://active.example")
        seedPage(idle, "https://idle.example")
        seedPage(visible, "https://visible.example")
        val container = FrameLayout(context)
        visible.attachTo(container, context)
        val lease = BrowserSessionRegistry.acquireRun(activeKey, "run-a")
        try {
            BrowserSessionRegistry.releaseIdlePages()
            assertEquals("https://active.example", active.snapshots.value.url)
            assertEquals("https://visible.example", visible.snapshots.value.url)
            assertEquals("", idle.snapshots.value.url)
        } finally {
            lease.close()
            visible.detachFrom(container)
        }
        assertEquals("https://active.example", active.snapshots.value.url)
        BrowserSessionRegistry.releaseIdlePages()
        assertEquals("", active.snapshots.value.url)
    }

    @Test
    fun deletionWaitsForTheRunAndAttachedPageToRelease() {
        val key = newKey()
        val session = BrowserSessionRegistry.get(key)
        val container = FrameLayout(context)
        session.attachTo(container, context)
        val lease = BrowserSessionRegistry.acquireRun(key, "run-a")
        BrowserSessionRegistry.requestRemove(key)
        assertSame(session, BrowserSessionRegistry.get(key))
        lease.close()
        lease.close()
        assertSame(session, BrowserSessionRegistry.get(key))
        session.detachFrom(container)
        assertNotSame(session, BrowserSessionRegistry.get(key))
    }

    @Test
    fun attachingAnOffscreenPageRestoresWindowRenderingWithoutReplacingThePage() {
        val session = BrowserSessionRegistry.get(newKey())
        val webView = seedPage(session, "https://example.test")
        webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        val container = FrameLayout(context)
        try {
            session.attachTo(container, context)
            assertSame(webView, container.getChildAt(0))
            assertEquals(View.LAYER_TYPE_NONE, webView.layerType)
            assertEquals(0, webView.loads)
            session.detachFrom(container)
            session.attachTo(container, context)
            assertSame(webView, container.getChildAt(0))
            assertEquals(View.LAYER_TYPE_NONE, webView.layerType)
            assertEquals(0, webView.loads)
        } finally {
            session.detachFrom(container)
        }
    }

    @Test
    fun releasingOldWindowDoesNotDetachTheReopenedBrowser() {
        val session = BrowserSessionRegistry.get(newKey())
        val webView = seedPage(session, "https://example.test")
        val oldWindow = FrameLayout(context)
        val newWindow = FrameLayout(context)
        try {
            session.attachTo(oldWindow, context)
            session.attachTo(newWindow, context)
            session.detachFrom(oldWindow)
            assertSame(newWindow, webView.parent)
            assertEquals(0, oldWindow.childCount)
            // 点开浏览器只是"看"：页面挂在屏上，但不等于把驾驶权从 Agent 手里拿走。
            assertTrue(session.snapshots.value.isUserViewing)
            assertFalse(session.snapshots.value.isUserControlling)
            assertEquals(0, webView.loads)
        } finally {
            session.detachFrom(newWindow)
        }
        assertFalse(session.snapshots.value.isUserViewing)
        assertFalse(session.snapshots.value.isUserControlling)
        assertNull(webView.parent)
    }

    @Test
    fun openingTheBrowserLeavesTheAgentsInFlightPageLoadAlone() {
        val session = BrowserSessionRegistry.get(newKey())
        val view = seedPage(session, "https://original.example")
        val client = browserClient(session)
        val navigating = FutureTask {
            session.execute(
                context,
                JSONObject().put("action", "navigate").put("url", "https://agent.example"),
                "run-a",
                "tool-a",
            )
        }
        val worker = Thread(navigating).apply { start() }
        val window = FrameLayout(context)
        try {
            pumpUntil { session.snapshots.value.isLoading }
            session.attachTo(window, context)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(interrupted(session))
            assertFalse(navigating.isDone)
            assertTrue(session.snapshots.value.isLoading)
            assertTrue(session.snapshots.value.isAgentActing)
            assertTrue(session.snapshots.value.isUserViewing)
            assertFalse(session.snapshots.value.isUserControlling)

            client.onPageFinished(view, "https://agent.example")
            pumpUntil { navigating.isDone }
            val payload = JSONObject(navigating.get().content)
            assertTrue("Agent 这一步被用户点开浏览器打断了", payload.getBoolean("ok"))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("https://agent.example", session.snapshots.value.url)
            assertFalse(session.snapshots.value.isAgentActing)
        } finally {
            session.detachFrom(window)
            worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun userPageActionsShareThePageWithoutCancellingOrBlockingTheAgent() {
        val session = BrowserSessionRegistry.get(newKey())
        val view = seedPage(session, "https://original.example")
        val operationLock = AgentBrowserSession::class.java.getDeclaredField("operationLock").apply {
            isAccessible = true
        }.get(session) as ReentrantLock
        val userAction = FutureTask { session.goBackFromUser() }
        val worker = Thread(userAction).apply { start() }
        val window = FrameLayout(context)
        session.attachTo(window, context)
        try {
            // 用户这一步排在代理的锁后面，但排队的整个过程都不许把代理那一步作废。
            operationLock.lock()
            try {
                Thread.sleep(300L)
                assertFalse("用户动作还在排队就先动了代理那一步", interrupted(session))
            } finally {
                operationLock.unlock()
            }
            pumpUntil { userAction.isDone }
            assertFalse(interrupted(session))
            assertEquals(0, view.loads)
            // 用户点链接、走地址栏只是共用页面，不抢驾驶权，也不挡代理下一步。
            assertFalse(session.snapshots.value.isUserControlling)

            val envelope = agentEnvelope(session, "go_back")
            assertNotEquals("USER_CONTROL_ACTIVE", envelope.optString("code"))
            assertEquals(0, view.loads)
        } finally {
            session.detachFrom(window)
            worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun browsingTheAttachedPageKeepsTheAgentInControl() {
        val session = BrowserSessionRegistry.get(newKey())
        seedPage(session, "https://original.example")
        val window = FrameLayout(context)
        try {
            session.attachTo(window, context)
            pumpUntil { session.snapshots.value.isUserViewing }
            assertFalse(session.snapshots.value.isUserControlling)
            // 打开浏览器、滚页面都只是看同一个页面：代理照常执行、照常读。
            assertNotEquals("USER_CONTROL_ACTIVE", agentEnvelope(session, "go_back").optString("code"))
            assertFalse(session.snapshots.value.isUserControlling)
        } finally {
            session.detachFrom(window)
        }
        assertFalse(session.snapshots.value.isUserViewing)
    }

    @Test
    fun stoppingFromTheBrowserPageIsTheOnlyThingThatCancelsTheAgentsStep() {
        val session = BrowserSessionRegistry.get(newKey())
        val view = seedPage(session, "https://original.example")
        val navigating = FutureTask {
            session.execute(
                context,
                JSONObject().put("action", "navigate").put("url", "https://agent.example"),
                "run-d",
                "tool-d",
            )
        }
        val worker = Thread(navigating).apply { start() }
        val window = FrameLayout(context)
        session.attachTo(window, context)
        try {
            pumpUntil { session.snapshots.value.isLoading }
            session.takeOverFromUser()
            pumpUntil { navigating.isDone }
            val payload = JSONObject(navigating.get().content)
            assertFalse(payload.getBoolean("ok"))
            assertEquals("CANCELLED", payload.getString("code"))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(session.snapshots.value.isUserControlling)
            assertFalse(session.snapshots.value.isAgentActing)
            assertFalse(session.snapshots.value.isLoading)
            // 只有明确接管才把代理挡在下一步之外；点「交还 Agent」之后门必须开回来。
            assertEquals("USER_CONTROL_ACTIVE", agentEnvelope(session, "go_back").optString("code"))
            session.releaseUserControl()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotEquals("USER_CONTROL_ACTIVE", agentEnvelope(session, "go_back").optString("code"))
        } finally {
            session.detachFrom(window)
            worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun resettingOnePageKeepsOtherPagesCookiesAndSharedCache() {
        val first = BrowserSessionRegistry.get(newKey())
        val second = BrowserSessionRegistry.get(newKey())
        val firstView = seedPage(first, "https://first.example")
        seedPage(second, "https://second.example")
        CookieManager.getInstance().setCookie("https://shared.example", "session=kept")

        first.resetFromUser()

        assertEquals("", first.snapshots.value.url)
        assertEquals("https://second.example", second.snapshots.value.url)
        assertEquals("session=kept", CookieManager.getInstance().getCookie("https://shared.example"))
        assertFalse(firstView.cacheCleared)
    }

    @Test
    fun lateCallbacksFromAnOldPageCannotReplaceTheNewPage() {
        val session = BrowserSessionRegistry.get(newKey())
        val oldView = seedPage(session, "https://old.example")
        val clientType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserClient" }
        val client = clientType.getDeclaredConstructor(AgentBrowserSession::class.java).apply {
            isAccessible = true
        }.newInstance(session) as android.webkit.WebViewClient
        session.resetFromUser()
        seedPage(session, "https://new.example")

        client.onPageFinished(oldView, "https://old.example/late")

        assertEquals("https://new.example", session.snapshots.value.url)
    }

    @Test
    fun progressCallbacksCannotFinishOrRestartMainPageLoading() {
        val session = BrowserSessionRegistry.get(newKey())
        val view = seedPage(session, "https://example.test")
        val clientType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserClient" }
        val client = clientType.getDeclaredConstructor(AgentBrowserSession::class.java).apply {
            isAccessible = true
        }.newInstance(session) as android.webkit.WebViewClient
        val chromeType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserChrome" }
        val chrome = chromeType.getDeclaredConstructor(AgentBrowserSession::class.java).apply {
            isAccessible = true
        }.newInstance(session) as android.webkit.WebChromeClient

        client.onPageStarted(view, "https://example.test", null)
        for (progress in listOf(10, 100, 40)) {
            chrome.onProgressChanged(view, progress)
            assertTrue(session.snapshots.value.isLoading)
            assertEquals(progress, session.snapshots.value.progress)
        }
        client.onPageFinished(view, "https://example.test")
        for (progress in listOf(80, 100, 20)) {
            chrome.onProgressChanged(view, progress)
            assertFalse(session.snapshots.value.isLoading)
        }
        client.onPageStarted(view, "https://example.test/next", null)
        assertTrue(session.snapshots.value.isLoading)
    }

    @Test
    fun cancellingAnAgentWaitingForThePageLockDoesNotExecuteItsAction() {
        val session = BrowserSessionRegistry.get(newKey())
        val view = seedPage(session, "https://original.example")
        val operationLock = AgentBrowserSession::class.java.getDeclaredField("operationLock").apply {
            isAccessible = true
        }.get(session) as ReentrantLock
        val cancellation = AtomicBoolean(false)
        val waiting = CountDownLatch(1)
        val task = FutureTask {
            session.execute(context, JSONObject().put("action", "navigate").put("url", "https://late.example"),
                "run-cancelled", "tool-cancelled", checkCancellation = {
                    waiting.countDown()
                    if (cancellation.get()) throw AgentRunCancelledException()
                })
        }
        val worker = Thread(task)
        operationLock.lock()
        try {
            worker.start()
            assertTrue(waiting.await(1L, TimeUnit.SECONDS))
            cancellation.set(true)
            try {
                task.get(2L, TimeUnit.SECONDS)
                throw AssertionError("已取消的等待者执行了浏览器动作")
            } catch (failure: ExecutionException) {
                assertTrue(failure.cause is AgentRunCancelledException)
            }
            assertEquals(0, view.loads)
            assertEquals("https://original.example", session.snapshots.value.url)
        } finally {
            operationLock.unlock()
            worker.interrupt()
            worker.join(1_000L)
        }
    }

    @Test
    fun globalClearingInterruptsNavigationAndResetsEveryPageAndCookie() {
        val first = BrowserSessionRegistry.get(newKey())
        val second = BrowserSessionRegistry.get(newKey())
        seedPage(first, "https://first.example")
        seedPage(second, "https://second.example")
        CookieManager.getInstance().setCookie("https://shared.example", "session=removed")
        val navigation = FutureTask {
            first.execute(context, JSONObject().put("action", "navigate").put("url", "https://loading.example"),
                "run-a", "tool-a")
        }
        val navigationThread = Thread(navigation).apply { start() }
        val clearing = FutureTask { BrowserSessionRegistry.clearSharedBrowsingData(context) }
        val clearingThread = Thread(clearing)
        try {
            pumpUntil { first.snapshots.value.isLoading }
            clearingThread.start()
            pumpUntil { clearing.isDone && navigation.isDone }
            clearing.get(1L, TimeUnit.SECONDS)
            assertEquals("CANCELLED", JSONObject(navigation.get().content).getString("code"))
            assertEquals("", first.snapshots.value.url)
            assertEquals("", second.snapshots.value.url)
            assertNull(CookieManager.getInstance().getCookie("https://shared.example"))
        } finally {
            navigationThread.interrupt()
            clearingThread.interrupt()
            navigationThread.join(1_000L)
            clearingThread.join(1_000L)
        }
    }

    @Test
    fun pluginProviderIsAcquiredAndExecutesThroughTheRealHost() {
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val providerCalls = java.util.concurrent.atomic.AtomicInteger()
        val provider = testProvider(
            onExecute = { providerCalls.incrementAndGet(); BrowserToolResult("provider result") },
        )
        val host = browserProviderHost(provider)
        val hostSession = testHostBrowserSession(hostCalls)

        val lease = BrowserSessionAccess.acquire(hostSession, "run-provider-success", host)
        try {
            assertEquals("provider result", lease.execute(context, JSONObject(), "run-provider-success", "tool").content)
            assertEquals(1, providerCalls.get())
            assertEquals(0, hostCalls.get())
        } finally {
            (lease as AutoCloseable).close()
        }
    }

    @Test
    fun providerCannotChangeHostSessionIdentity() {
        val hostSession = testHostBrowserSession(java.util.concurrent.atomic.AtomicInteger())
        val host = browserProviderHost(BrowserSessionProvider { _ ->
            object : BrowserProviderSession {
                override val sessionKey = "browser:other-session"
                override fun execute(
                    context: android.content.Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ) = BrowserToolResult("provider result")
                override fun executeDevtools(
                    context: android.content.Context,
                    args: JSONObject,
                    runId: String,
                    toolCallId: String,
                    checkCancellation: () -> Unit,
                ) = BrowserToolResult("provider result")
                override fun interruptAgentAction(runId: String?) = Unit
                override fun close() = Unit
            }
        })

        BrowserSessionAccess.acquire(hostSession, "run-provider-session-key", host).use { lease ->
            assertEquals(hostSession.sessionKey, lease.sessionKey)
        }
    }

    @Test
    fun providerAcquisitionFailureFallsBackToTheHostSession() {
        val runId = "run-provider-acquire-failure"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(BrowserSessionProvider {
            entered.countDown()
            check(release.await(5L, TimeUnit.SECONDS))
            throw IllegalStateException("acquire failed")
        })
        val hostSession = testHostBrowserSession(hostCalls)
        withBlockedBrowserCall(entered, release, {
            BrowserSessionAccess.acquire(hostSession, runId, host).use { lease ->
                lease.execute(context, JSONObject().put("action", "click"), runId, "tool").content
            }
        }) { task ->
            assertEquals(0, hostCalls.get())
            release.countDown()
            assertEquals("host result", task.get(5L, TimeUnit.SECONDS))
            assertEquals(1, hostCalls.get())
            assertNull(host.activationGeneration("browser.provider"))
        }
    }

    @Test
    fun revokedDuringAcquisitionClosesLateSessionAndUsesHost() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeCalls = java.util.concurrent.atomic.AtomicInteger()
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val provider = testProvider(
            onExecute = { error("Late provider session must not execute") },
            onClose = { closeCalls.incrementAndGet() },
        )
        val host = browserProviderHost(BrowserSessionProvider { session ->
            entered.countDown()
            check(release.await(5L, TimeUnit.SECONDS))
            provider.createSession(session)
        })
        withBlockedBrowserCall(entered, release, {
            BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "opening", host).use { lease ->
                lease.execute(context, JSONObject().put("action", "click"), "opening", "tool").content
            }
        }) { task ->
            host.revokeCapabilities("browser.provider", setOf(PluginCapability.AGENT_TOOLS))
            release.countDown()
            assertEquals("host result", task.get(5L, TimeUnit.SECONDS))
        }
        assertEquals(1, closeCalls.get())
        assertEquals(1, hostCalls.get())
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun readOnlyProviderFailureReplaysOriginalCallOnHostWhileGenerationRemainsActive() {
        val runId = "run-provider-read-failure"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val closeCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(testProvider(
            onExecute = {
                entered.countDown()
                check(release.await(5L, TimeUnit.SECONDS))
                throw IllegalStateException("call failed")
            },
            onClose = { closeCalls.incrementAndGet() },
        ), maxCrashes = 2)
        val hostSession = testHostBrowserSession(hostCalls) { args, actualRun, toolCallId ->
            assertEquals("get_page_info", args.getString("action"))
            assertEquals(runId, actualRun)
            assertEquals("tool", toolCallId)
        }
        BrowserSessionAccess.acquire(hostSession, runId, host).use { lease ->
            withBlockedBrowserCall(entered, release, {
                lease.execute(context, JSONObject().put("action", "get_page_info"), runId, "tool").content
            }) { task ->
                assertEquals(0, hostCalls.get())
                release.countDown()
                assertEquals("host result", task.get(5L, TimeUnit.SECONDS))
                assertEquals(1, hostCalls.get())
                assertEquals(1, closeCalls.get())
                assertNotNull(host.activationGeneration("browser.provider"))
            }
        }
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun providerReadRetryRejectsHostResultWhenLeaseIsRevokedDuringRetry() {
        val runId = "run-provider-revoked-host-retry"
        val providerEntered = CountDownLatch(1)
        val providerRelease = CountDownLatch(1)
        val hostEntered = CountDownLatch(1)
        val hostRelease = CountDownLatch(1)
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(testProvider(onExecute = {
            providerEntered.countDown()
            check(providerRelease.await(5L, TimeUnit.SECONDS))
            error("provider read failed")
        }), maxCrashes = 2)
        val hostSession = object : BrowserToolSession {
            override val sessionKey = "browser:provider-test"
            override fun execute(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult {
                hostCalls.incrementAndGet()
                hostEntered.countDown()
                check(hostRelease.await(5L, TimeUnit.SECONDS))
                return BrowserToolResult("late host result")
            }
            override fun executeDevtools(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ) = error("unexpected devtools fallback")
            override fun interruptAgentAction(runId: String?) = Unit
        }
        val lease = BrowserSessionAccess.acquire(hostSession, runId, host)
        val result = AtomicReference<BrowserToolResult?>()
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                result.set(lease.execute(context, JSONObject().put("action", "get_page_info"), runId, "tool"))
            } catch (error: Throwable) {
                failure.set(error)
            }
        }
        worker.start()
        try {
            assertTrue(providerEntered.await(5L, TimeUnit.SECONDS))
            providerRelease.countDown()
            assertTrue(hostEntered.await(5L, TimeUnit.SECONDS))
            host.revokeCapabilities("browser.provider", setOf(PluginCapability.AGENT_TOOLS))
            hostRelease.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(5L))
            assertFalse("host fallback did not finish", worker.isAlive)
            assertNull(result.get())
            assertTrue(failure.get() is AgentRunCancelledException)
            assertEquals(1, hostCalls.get())
            assertEquals(1, host.status().single().crashCount)
        } finally {
            providerRelease.countDown()
            hostRelease.countDown()
            lease.close()
            worker.join(TimeUnit.SECONDS.toMillis(5L))
        }
    }

    @Test
    fun mutatingProviderFailureIsNotReplayedButNextCallUsesHost() {
        val runId = "run-provider-write-failure"
        val cases = listOf(
            false to JSONObject().put("action", "click"),
            false to JSONObject().put("action", "clear"),
            true to JSONObject().put("action", "console").put("clear", true),
            true to JSONObject().put("action", "eval"),
            false to JSONObject().put("action", "unknown_action"),
        )
        for ((devtools, args) in cases) {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val hostCalls = java.util.concurrent.atomic.AtomicInteger()
            val providerCalls = java.util.concurrent.atomic.AtomicInteger()
            val closeCalls = java.util.concurrent.atomic.AtomicInteger()
            val host = browserProviderHost(testProvider(
                onExecute = {
                    providerCalls.incrementAndGet()
                    entered.countDown()
                    check(release.await(5L, TimeUnit.SECONDS))
                    throw IllegalStateException("action may already have completed")
                },
                onClose = { closeCalls.incrementAndGet() },
            ), maxCrashes = 2)
            BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), runId, host).use { lease ->
                withBlockedBrowserCall(entered, release, {
                    if (devtools) lease.executeDevtools(context, args, runId, "first")
                    else lease.execute(context, args, runId, "first")
                }) { task ->
                    release.countDown()
                    val result = JSONObject(task.get(5L, TimeUnit.SECONDS).content)
                    assertFalse(result.getBoolean("ok"))
                    assertEquals("BROWSER_PROVIDER_FAILED", result.getString("code"))
                    assertEquals(1, providerCalls.get())
                    assertEquals(1, closeCalls.get())
                    assertEquals("failed ${args.getString("action")} must not be replayed", 0, hostCalls.get())
                    assertEquals("host devtools result", lease.executeDevtools(
                        context, JSONObject().put("action", "dom"), runId, "next",
                    ).content)
                    assertEquals(1, providerCalls.get())
                    assertEquals(1, hostCalls.get())
                }
            }
        }
    }

    @Test
    fun cancelledProviderAcquisitionDoesNotFallBackOrCountAsCrash() {
        val host = browserProviderHost(BrowserSessionProvider { throw AgentRunCancelledException() })
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()

        val failure = runCatching {
            BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "cancelled", host).use { lease ->
                lease.execute(context, JSONObject().put("action", "get_page_info"), "cancelled", "tool")
            }
        }.exceptionOrNull()

        assertTrue(failure is AgentRunCancelledException)
        assertEquals(0, hostCalls.get())
        assertEquals(0, host.status().single().crashCount)
    }

    @Test
    fun interruptedProviderDoesNotFallBackOrCountAsCrash() {
        for (interruptOnOpen in listOf(true, false)) {
            val hostCalls = java.util.concurrent.atomic.AtomicInteger()
            val closeCalls = java.util.concurrent.atomic.AtomicInteger()
            val host = browserProviderHost(BrowserSessionProvider { session ->
                if (interruptOnOpen) throw InterruptedException("opening interrupted")
                testProvider(
                    onExecute = { throw InterruptedException("call interrupted") },
                    onClose = { closeCalls.incrementAndGet() },
                ).createSession(session)
            })
            val task = FutureTask {
                val failure = runCatching {
                    BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "interrupted", host).use { lease ->
                        lease.execute(context, JSONObject().put("action", "get_page_info"), "interrupted", "tool")
                    }
                }.exceptionOrNull()
                assertTrue(failure is AgentRunCancelledException)
                assertTrue(Thread.currentThread().isInterrupted)
            }
            Thread(task).start()
            task.get(5L, TimeUnit.SECONDS)
            assertEquals(0, hostCalls.get())
            assertEquals(0, host.status().single().crashCount)
            assertEquals(if (interruptOnOpen) 0 else 1, closeCalls.get())
        }
    }

    @Test
    fun cancelledProviderCallDoesNotFallBackOrCountAsCrash() {
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val closeCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(testProvider(
            onExecute = { throw java.util.concurrent.CancellationException("cancelled") },
            onClose = { closeCalls.incrementAndGet() },
        ))
        val failure = runCatching {
            BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "cancelled-call", host).use { lease ->
                lease.execute(context, JSONObject().put("action", "get_page_info"), "cancelled-call", "tool")
            }
        }.exceptionOrNull()

        assertTrue(failure is java.util.concurrent.CancellationException)
        assertEquals(0, hostCalls.get())
        assertEquals(0, host.status().single().crashCount)
        assertEquals(1, closeCalls.get())
    }

    @Test
    fun thresholdFailureIsRecordedWithoutRunningSafeHostRetryOnRevokedLease() {
        val host = browserProviderHost(testProvider(onExecute = { error("provider failed") }))
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "threshold", host).use { lease ->
            val failure = runCatching {
                lease.execute(context, JSONObject().put("action", "get_page_info"), "threshold", "tool")
            }.exceptionOrNull()
            assertTrue(failure is AgentRunCancelledException)
        }
        assertEquals(0, hostCalls.get())
        assertEquals(1, host.status().single().crashCount)
        assertNull(host.activationGeneration("browser.provider"))
    }

    @Test
    fun providerFailureIsRecordedBeforeSafeHostRetryAlsoFails() {
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(testProvider(onExecute = { error("provider failed") }), maxCrashes = 2)
        val hostSession = object : BrowserToolSession {
            override val sessionKey = "browser:provider-test"
            override fun execute(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult {
                hostCalls.incrementAndGet()
                assertEquals(1, host.status().single().crashCount)
                error("host fallback failed")
            }
            override fun executeDevtools(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult = error("unexpected devtools fallback")
            override fun interruptAgentAction(runId: String?) = Unit
        }

        BrowserSessionAccess.acquire(hostSession, "run-provider-fallback-failure", host).use { lease ->
            try {
                lease.execute(
                    context,
                    JSONObject().put("action", "get_page_info"),
                    "run-provider-fallback-failure",
                    "tool",
                )
                throw AssertionError("host fallback failure should propagate")
            } catch (failure: IllegalStateException) {
                assertEquals("host fallback failed", failure.message)
            }
        }
        assertEquals(1, hostCalls.get())
        assertEquals("provider failure must still be recorded", 1, host.status().single().crashCount)
    }

    @Test
    fun readOnlyDevtoolsFailureReplaysThroughHostDevtools() {
        val runId = "run-provider-devtools-failure"
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val host = browserProviderHost(testProvider(onExecute = { error("devtools failed") }), maxCrashes = 2)
        BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), runId, host).use { lease ->
            val args = JSONObject().put("action", " console ").put("clear", false)
            assertEquals("host devtools result", lease.executeDevtools(context, args, runId, "read").content)
            assertEquals(1, hostCalls.get())
        }
    }

    @Test
    fun applicationErrorResultDoesNotTriggerHostFallback() {
        val runId = "run-provider-tool-error"
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val expected = BrowserToolResult("""{"ok":false,"code":"INVALID_ARGUMENT"}""")
        val host = browserProviderHost(testProvider(onExecute = { expected }))
        BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), runId, host).use { lease ->
            assertSame(expected, lease.execute(context, JSONObject().put("action", "get_text"), runId, "tool"))
            assertEquals(0, hostCalls.get())
        }
    }

    @Test
    fun invalidatedProviderWrappersNeverSwitchToTheHostSession() {
        val invalidations: List<Pair<String, (PluginHost, String) -> Unit>> = listOf(
            "disable" to { host, owner -> host.disable(owner) },
            "safe-mode" to { host, _ -> host.setSafeMode(true) },
            "revoke" to { host, owner -> host.revokeCapabilities(owner, setOf(PluginCapability.AGENT_TOOLS)) },
        )
        invalidations.forEach { (name, invalidate) ->
            val hostCalls = java.util.concurrent.atomic.AtomicInteger()
            val providerCalls = java.util.concurrent.atomic.AtomicInteger()
            val closeCalls = java.util.concurrent.atomic.AtomicInteger()
            val host = browserProviderHost(testProvider(
                onExecute = { providerCalls.incrementAndGet(); BrowserToolResult("provider result") },
                onClose = { closeCalls.incrementAndGet() },
            ))
            val hostSession = testHostBrowserSession(hostCalls)
            val wrapper = BrowserSessionAccess.acquire(hostSession, "run-provider-$name", host)
            assertEquals("provider result", wrapper.execute(context, JSONObject(), "run-provider-$name", "first").content)

            invalidate(host, "browser.provider")
            assertEquals(1, closeCalls.get())
            try {
                wrapper.execute(context, JSONObject(), "run-provider-$name", "stale")
                throw AssertionError("invalidated wrapper executed")
            } catch (_: AgentRunCancelledException) {
                Unit
            }
            assertEquals(0, hostCalls.get())
            assertEquals(1, providerCalls.get())

            val fresh = BrowserSessionAccess.acquire(hostSession, "run-provider-fresh-$name", host)
            try {
                assertEquals("host result", fresh.execute(context, JSONObject(), "run-provider-fresh-$name", "fresh").content)
                assertEquals(1, hostCalls.get())
            } finally {
                (fresh as AutoCloseable).close()
            }
        }
    }

    @Test
    fun disableAndReenableCannotLeakOldProviderResultOrFallbackToHost() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldCloseCalls = java.util.concurrent.atomic.AtomicInteger()
        val hostCalls = java.util.concurrent.atomic.AtomicInteger()
        val provider = object : BrowserSessionProvider {
            override fun createSession(hostSession: BrowserToolSession): BrowserProviderSession =
                object : BrowserProviderSession {
                    override val sessionKey = hostSession.sessionKey
                    override fun execute(
                        context: android.content.Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ): BrowserToolResult {
                        entered.countDown()
                        check(release.await(5L, TimeUnit.SECONDS))
                        throw IllegalStateException("old generation failed")
                    }
                    override fun executeDevtools(
                        context: android.content.Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ) = execute(context, args, runId, toolCallId, checkCancellation)
                    override fun interruptAgentAction(runId: String?) = Unit
                    override fun close() { oldCloseCalls.incrementAndGet() }
                }
        }
        val host = browserProviderHost(provider, maxCrashes = 2)
        val oldLease = BrowserSessionAccess.acquire(testHostBrowserSession(hostCalls), "run-old-generation", host)
        val failure = AtomicReference<Throwable?>()
        val worker = Thread {
            runCatching {
                oldLease.execute(
                    context,
                    JSONObject().put("action", "get_page_info"),
                    "run-old-generation",
                    "tool",
                )
            }.onFailure(failure::set)
        }
        worker.start()
        assertTrue("old provider call did not start", entered.await(5L, TimeUnit.SECONDS))

        host.disable("browser.provider")
        host.enable("browser.provider", manual = true)
        release.countDown()
        worker.join(TimeUnit.SECONDS.toMillis(5L))

        assertFalse("old provider call did not finish", worker.isAlive)
        assertTrue("old generation result must be rejected", failure.get() is AgentRunCancelledException)
        assertEquals(0, hostCalls.get())
        assertEquals(1, oldCloseCalls.get())
        oldLease.close()
    }

    @Test
    fun pluginDisableClosesProviderSessionAndRejectsLateResult() {
        val host = PluginHost(MemoryPluginStateStore(), setOf(PluginCapability.AGENT_TOOLS))
        val owner = "browser.provider"
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closeCount = java.util.concurrent.atomic.AtomicInteger()
        val provider = object : BrowserSessionProvider {
            override fun createSession(hostSession: BrowserToolSession): BrowserProviderSession =
                object : BrowserProviderSession {
                    override val sessionKey = hostSession.sessionKey

                    override fun execute(
                        context: android.content.Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ): BrowserToolResult {
                        entered.countDown()
                        check(release.await(5L, TimeUnit.SECONDS))
                        return BrowserToolResult("late provider result")
                    }

                    override fun executeDevtools(
                        context: android.content.Context,
                        args: JSONObject,
                        runId: String,
                        toolCallId: String,
                        checkCancellation: () -> Unit,
                    ): BrowserToolResult = execute(context, args, runId, toolCallId, checkCancellation)

                    override fun interruptAgentAction(runId: String?) = Unit
                    override fun close() {
                        closeCount.incrementAndGet()
                        release.countDown()
                    }
                }
        }
        host.register(
            PluginManifest(
                id = owner,
                name = "Browser provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.AGENT_TOOLS),
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.BROWSER_SESSION_PROVIDERS,
                        BrowserSessionProviderContribution("browser.fixture", provider),
                    )
                }
            },
        )
        host.startAll()
        val lease = BrowserSessionAccess.acquire(
            object : BrowserToolSession {
                override val sessionKey = "browser:plugin-test"
                override fun execute(context: android.content.Context, args: JSONObject, runId: String,
                    toolCallId: String, checkCancellation: () -> Unit) = BrowserToolResult("host result")
                override fun executeDevtools(context: android.content.Context, args: JSONObject, runId: String,
                    toolCallId: String, checkCancellation: () -> Unit) = BrowserToolResult("host devtools result")
                override fun interruptAgentAction(runId: String?) = Unit
            },
            "run-provider-disable",
            host,
        )
        var failure: Throwable? = null
        val worker = Thread {
            failure = runCatching {
                lease.execute(context, JSONObject(), "run-provider-disable", "tool-provider")
            }.exceptionOrNull()
        }
        worker.start()
        assertTrue("provider call did not start", entered.await(5L, TimeUnit.SECONDS))

        host.disable(owner)
        assertEquals("disable must close the registered provider session", 1, closeCount.get())
        worker.join(TimeUnit.SECONDS.toMillis(5L))

        assertFalse("provider close must release the blocked call", worker.isAlive)
        assertTrue("late provider result must be rejected", failure is AgentRunCancelledException)
        assertEquals("provider session must close exactly once", 1, closeCount.get())
    }

    private fun browserProviderHost(
        provider: BrowserSessionProvider,
        maxCrashes: Int = 1,
    ): PluginHost {
        val host = PluginHost(
            MemoryPluginStateStore(),
            setOf(PluginCapability.AGENT_TOOLS),
            requireExplicitCapabilityGrants = true,
        )
        host.register(
            PluginManifest(
                id = "browser.provider",
                name = "Browser provider",
                version = "1.0.0",
                runtime = PluginRuntime.BUILTIN,
                defaultEnabled = true,
                capabilities = setOf(PluginCapability.AGENT_TOOLS),
                maxCrashes = maxCrashes,
            ),
            object : EtaPlugin {
                override fun enable(context: PluginContext) {
                    context.contribute(
                        ExtensionPoints.BROWSER_SESSION_PROVIDERS,
                        BrowserSessionProviderContribution("browser.fixture", provider),
                    )
                }
            },
        )
        host.grantCapabilities("browser.provider", setOf(PluginCapability.AGENT_TOOLS))
        host.startAll()
        return host
    }

    private fun testProvider(
        onExecute: () -> BrowserToolResult,
        onClose: () -> Unit = {},
    ): BrowserSessionProvider = BrowserSessionProvider { hostSession ->
        object : BrowserProviderSession {
            override val sessionKey = hostSession.sessionKey
            override fun execute(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult = onExecute()
            override fun executeDevtools(
                context: android.content.Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult = onExecute()
            override fun interruptAgentAction(runId: String?) = Unit
            override fun close() = onClose()
        }
    }

    private fun testHostBrowserSession(
        hostCalls: java.util.concurrent.atomic.AtomicInteger,
        assertCall: (JSONObject, String, String) -> Unit = { _, _, _ -> },
    ): BrowserToolSession = object : BrowserToolSession {
        override val sessionKey = "browser:provider-test"
        override fun execute(
            context: android.content.Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult {
            hostCalls.incrementAndGet()
            assertCall(args, runId, toolCallId)
            return BrowserToolResult("host result")
        }
        override fun executeDevtools(
            context: android.content.Context,
            args: JSONObject,
            runId: String,
            toolCallId: String,
            checkCancellation: () -> Unit,
        ): BrowserToolResult {
            hostCalls.incrementAndGet()
            assertCall(args, runId, toolCallId)
            return BrowserToolResult("host devtools result")
        }
        override fun interruptAgentAction(runId: String?) = Unit
    }

    private fun <T> withBlockedBrowserCall(
        entered: CountDownLatch,
        release: CountDownLatch,
        call: () -> T,
        verify: (FutureTask<T>) -> Unit,
    ) {
        val task = FutureTask(call)
        val worker = Thread(task).apply { start() }
        try {
            assertTrue("provider operation did not start", entered.await(5L, TimeUnit.SECONDS))
            verify(task)
        } finally {
            release.countDown()
            worker.join(TimeUnit.SECONDS.toMillis(5L))
            assertFalse("provider operation did not finish", worker.isAlive)
        }
    }

    private fun pumpUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5L)
        }
        assertTrue("异步浏览器操作未在期限内完成", condition())
    }

    private fun newKey(): String = UUID.randomUUID().toString().also(keys::add)

    private fun seedPage(session: BrowserSession, url: String): RecordingWebView {
        session.initialize(context)
        val view = RecordingWebView()
        setField(session, "webView", view)
        setField(session, "currentUrl", url)
        AgentBrowserSession::class.java.getDeclaredMethod("publishSnapshotOnMain").apply {
            isAccessible = true
        }.invoke(session)
        return view
    }

    private fun setField(session: BrowserSession, name: String, value: Any) {
        AgentBrowserSession::class.java.getDeclaredField(name).apply { isAccessible = true }.set(session, value)
    }

    private fun browserClient(session: BrowserSession): android.webkit.WebViewClient {
        val clientType = AgentBrowserSession::class.java.declaredClasses.single { it.simpleName == "BrowserClient" }
        return clientType.getDeclaredConstructor(AgentBrowserSession::class.java).apply {
            isAccessible = true
        }.newInstance(session) as android.webkit.WebViewClient
    }

    /** Agent 侧的动作必须在非主线程跑（主线程调用会被直接挡回），所以这里边喂主线程边收结果。 */
    private fun agentEnvelope(session: BrowserSession, action: String): JSONObject {
        val task = FutureTask {
            session.execute(context, JSONObject().put("action", action), "run-gate", "tool-gate")
        }
        Thread(task).apply { start() }
        pumpUntil { task.isDone }
        return JSONObject(task.get().content)
    }

    private fun interrupted(session: BrowserSession): Boolean =
        (AgentBrowserSession::class.java.getDeclaredField("interrupted").apply {
            isAccessible = true
        }.get(session) as AtomicBoolean).get()

    private inner class RecordingWebView : WebView(this@BrowserSessionRegistryTest.context) {
        var cacheCleared = false
        var loads = 0
        override fun clearCache(includeDiskFiles: Boolean) { cacheCleared = true }
        override fun loadUrl(url: String) { loads += 1 }
    }
}
