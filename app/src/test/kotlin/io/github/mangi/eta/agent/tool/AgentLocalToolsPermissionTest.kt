package io.github.mangi.eta.agent.tool

import android.Manifest
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.location.Location
import android.location.LocationManager
import android.os.SystemClock
import io.github.mangi.eta.agent.browser.BrowserToolResult
import io.github.mangi.eta.agent.browser.BrowserToolSession
import io.github.mangi.eta.agent.device.ShellDeviceController
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.model.AgentScreenObservationContract
import io.github.mangi.eta.agent.runtime.AgentRunController
import io.github.mangi.eta.agent.runtime.AgentRunCancelledException
import io.github.mangi.eta.agent.runtime.GuiControlCoordinator
import io.github.mangi.eta.core.AgentLogger
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLocalToolsPermissionTest {
    @Test
    fun retiredRuntimeProbeIsRejectedBeforeArgumentsOrDispatchHooks() {
        val marker = "synthetic-probe-marker"
        AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            terminalToolsEnabled = { true },
            rootAvailable = { true },
            privilegedAvailable = { true },
            isToolEnabled = { true },
            beforeToolDispatch = { error("退役探针不得到达派发钩子") },
        ).use { tools ->
            listOf(
                JSONObject().put("source", "({run: function(){ return '$marker'; }})").toString(),
                "not-json:$marker",
            ).forEach { args ->
                val result = tools.execute(AgentModelClient.ToolCall("legacy-probe", "runtime_probe", args))
                val payload = JSONObject(result.content)
                assertFalse(payload.getBoolean("ok"))
                assertEquals("UNKNOWN_TOOL", payload.getString("code"))
                assertFalse(result.content.contains(marker))
                assertFalse(payload.has("result"))
                assertTrue(result.sensitive)
            }
        }
    }

    @Test
    fun browserToolsDispatchThroughTheInjectedSessionContract() {
        val actions = mutableListOf<String>()
        val session = object : BrowserToolSession {
            override val sessionKey = "conversation-browser"

            override fun execute(
                context: Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult {
                checkCancellation()
                actions += "use:${args.optString("action")}"
                return BrowserToolResult("""{"ok":true,"tool":"browser_use"}""")
            }

            override fun executeDevtools(
                context: Context,
                args: JSONObject,
                runId: String,
                toolCallId: String,
                checkCancellation: () -> Unit,
            ): BrowserToolResult {
                checkCancellation()
                actions += "devtools:${args.optString("action")}"
                return BrowserToolResult("""{"ok":true,"tool":"browser_devtools"}""")
            }

            override fun interruptAgentAction(runId: String?) = Unit
        }
        val tools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            browserRunId = "browser-test-run",
            browserToolsEnabled = { true },
            rootAvailable = { false },
            privilegedAvailable = { false },
            isToolEnabled = { true },
            browserSession = session,
        )

        try {
            val useResult = tools.execute(
                AgentModelClient.ToolCall("use", "browser_use", """{"action":"get_page_info"}"""),
            )
            val devtoolsResult = tools.execute(
                AgentModelClient.ToolCall("devtools", "browser_devtools", """{"action":"console"}"""),
            )
            assertTrue(JSONObject(useResult.content).getBoolean("ok"))
            assertTrue(JSONObject(devtoolsResult.content).getBoolean("ok"))
            assertEquals(listOf("use:get_page_info", "devtools:console"), actions)

            AgentLocalTools(
                context = RuntimeEnvironment.getApplication() as Context,
                logger = NoOpLogger,
                browserToolsEnabled = { false },
                rootAvailable = { false },
                privilegedAvailable = { false },
                isToolEnabled = { true },
                browserSession = session,
            ).use { disabledTools ->
                val blocked = disabledTools.execute(
                    AgentModelClient.ToolCall("blocked", "browser_use", """{"action":"get_page_info"}"""),
                )
                assertEquals("BROWSER_TOOLS_DISABLED", JSONObject(blocked.content).getString("code"))
                assertEquals(listOf("use:get_page_info", "devtools:console"), actions)
            }
        } finally {
            tools.close()
        }
    }

    @Test
    fun cancellationDuringObservationDoesNotPublishOrReturnALateSnapshot() {
        lateinit var instance: AgentLocalTools
        instance = tools(
            screenObservationProvider = {
                instance.close()
                observation("late", true)
            },
        )
        instance.use {
            assertThrows(AgentRunCancelledException::class.java) {
                it.execute(AgentModelClient.ToolCall("observe", "observe_screen", "{}"))
            }
        }
    }

    @Test
    fun lostVirtualDisplayDoesNotSilentlyObserveOrOperateTheMainDisplay() {
        tools(
            screenObservationProvider = { error("虚拟屏已失效，不应把观察路由到主屏") },
        ).use { tools ->
            AgentLocalTools::class.java.getDeclaredField("activeDisplayIdCache").apply {
                isAccessible = true
                setInt(tools, 11)
            }
            listOf(
                "observe_screen" to "{}",
                "press_key" to """{"button":"BACK"}""",
            ).forEach { (name, arguments) ->
                val result = JSONObject(tools.execute(AgentModelClient.ToolCall(name, name, arguments)).content)
                assertFalse(result.getBoolean("ok"))
                assertEquals("DISPLAY_UNAVAILABLE", result.getString("code"))
            }
        }
    }

    @Test
    fun releaseAndUserTakeoverInvalidateBothNodesAndRawScreenCoordinates() {
        val coordinator = GuiControlCoordinator()
        val control = coordinator.openRun("gui-test", AgentRunController())
        val tools = tools(
            guiControl = control,
            screenObservationProvider = { observation("observed", it.includeScreenshot) },
            beforeToolExecution = { name ->
                if (name in setOf("observe_screen", "release_gui")) ToolExecutionDecision.Allow
                else ToolExecutionDecision.Reject("ACTION_REACHED", "动作执行前测试边界")
            },
        )
        fun call(name: String, arguments: String = "{}") = JSONObject(
            tools.execute(AgentModelClient.ToolCall(name, name, arguments)).content,
        )
        tools.use {
            assertTrue(call("observe_screen").getBoolean("ok"))
            assertEquals("ACTION_REACHED", call("tap", """{"x":1,"y":1,"coordinate_space":"screen"}""").getString("code"))
            assertTrue(call("release_gui").getBoolean("ok"))
            assertEquals("NO_OBSERVATION", call("tap", """{"x":1,"y":1,"coordinate_space":"screen"}""").getString("code"))
            assertEquals("NO_OBSERVATION", call("tap_element", """{"index":0,"observation_id":"observed"}""").getString("code"))
            assertTrue(call("observe_screen").getBoolean("ok"))
            assertTrue(coordinator.pauseForUser("gui-test"))
            assertTrue(coordinator.resumeForUser())
            assertEquals("NO_OBSERVATION", call("type_text", """{"text":"旧页面不能输入"}""").getString("code"))
            assertTrue(call("observe_screen").getBoolean("ok"))
            assertEquals("ACTION_REACHED", call("type_text", """{"text":"新观察后到达动作边界"}""").getString("code"))
        }
    }

    @Test
    fun backgroundToolsDoNotAcquireAnotherRunsGuiControl() {
        val coordinator = GuiControlCoordinator()
        val owner = coordinator.openRun("owner", AgentRunController())
        owner.withAction { }
        val background = coordinator.openRun("background", AgentRunController())
        try {
            tools(guiControl = background).use { tools ->
                val result = tools.execute(AgentModelClient.ToolCall("terminal", "terminal", "{}"))
                assertEquals("TERMINAL_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
                assertEquals("owner", coordinator.state.value.ownerRunId)
            }
        } finally {
            owner.close()
        }
    }

    @Test
    fun revokedPrivilegedChannelRejectsStaleCallsBeforeAnyOperation() {
        val adb = AtomicBoolean(true)
        val tools = tools(
            privilegedAvailable = adb::get,
            terminalEnabled = { true },
            sensitiveReadEnabled = { true },
        )
        adb.set(false)
        // 目录已经按归属表裁掉了这些工具；旧会话仍请求时要在动手之前被拦下，理由码和目录、设置页是同一份事实。
        listOf(
            Triple("set_setting", "{}", "ADB_IDENTITY_REQUIRED"),
            Triple("get_logcat", "{}", "ADB_IDENTITY_REQUIRED"),
            Triple("press_key", """{"button":"PASTE"}""", "ADB_IDENTITY_REQUIRED"),
            // 本机根本没有这个来源：通道开没开都一样，说的是"这台机器做不到"而不是"你没给权限"。
            // 厂商数据源不再提前隐藏；adb 关掉时真正执行会回它自己的原因码（当前实现回 ROOT_REQUIRED）。
            Triple("search_bills", "{}", "ROOT_REQUIRED"),
        ).forEach { (name, args, code) ->
            val result = tools.execute(AgentModelClient.ToolCall("old-$name", name, args))
            assertEquals(name, code, JSONObject(result.content).getString("code"))
        }
        // press_key 本身在普通身份下也能用：闸门拦的只有 PASTE 那颗要通道的按键，别的按键照旧走到无障碍层。
        assertEquals("ACCESSIBILITY_UNAVAILABLE", JSONObject(
            tools.execute(AgentModelClient.ToolCall("old-press_key", "press_key", """{"button":"VOLUME_UP"}""")).content,
        ).getString("code"))
        tools.close()
    }

    @Test
    fun legacyRootIdentityIsRefusedAndPointsAtTheChannelThatActuallyExists() {
        // 本机没有 root 授权：模型或旧会话写出 identity=root 时不能只回一句
        // "Root 授权不可用"——那会被读成整机没有特权能力，然后放弃这一步。
        listOf(
            true to "本机没有 root 授权，本次未执行；需要特权操作请用 identity=adb，或先在「系统增强」里授予 root",
            false to "本机没有 root 授权，当前也没有可用的特权通道，本次未执行；请用 identity=user 或先在「系统增强」里授予 root",
        ).forEach { (adbAvailable, expectedMessage) ->
            val tools = tools(privilegedAvailable = { adbAvailable }, terminalEnabled = { true })
            listOf("terminal" to """{"command":"id","identity":"root"}""",
                "read_file" to """{"path":"/sdcard/x","identity":"root"}""").forEach { (name, args) ->
                val result = JSONObject(tools.execute(AgentModelClient.ToolCall("root-$name", name, args)).content)
                assertEquals(name, "ROOT_IDENTITY_CLOSED", result.getString("code"))
                assertEquals(name, expectedMessage, result.getString("message"))
            }
            tools.close()
        }
    }

    @Test
    fun personalContextRechecksSensitiveReadPermissionAndRedactsDeniedCalls() {
        val enabled = AtomicBoolean(true)
        val tools = tools(rootAvailable = { true }, sensitiveReadEnabled = enabled::get,
            beforeToolExecution = { error("已关闭个人信息读取时不能进入数据源执行阶段") })
        tools.use {
            enabled.set(false)
            val result = it.execute(AgentModelClient.ToolCall("personal", "search_bills", "{}"))
            assertEquals("DEVICE_SENSITIVE_READ_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
            assertTrue(result.sensitive)
        }
    }

    @Test
    fun currentContextKeepsTimeButWithholdsLocationWhenSensitiveReadsAreOff() {
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION,
        )
        Shadows.shadowOf(app.getSystemService(LocationManager::class.java)).apply {
            setLocationEnabled(true)
            setProviderEnabled(LocationManager.GPS_PROVIDER, true)
            setLastKnownLocation(
                LocationManager.GPS_PROVIDER,
                Location(LocationManager.GPS_PROVIDER).apply {
                    latitude = 31.230416
                    longitude = 121.473701
                    accuracy = 18.6f
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                },
            )
        }
        val enabled = AtomicBoolean(false)
        tools(sensitiveReadEnabled = enabled::get).use { tools ->
            fun call() = JSONObject(
                tools.execute(AgentModelClient.ToolCall("ctx", "get_current_context", "{}")).content,
            )

            val withheld = call()
            assertTrue(withheld.getString("datetime").isNotEmpty())
            // 开关关着时位置这一半必须扣下——之前这里直接透传经纬度，把「允许读取敏感设备信息」绕过去了。
            assertEquals(
                "sensitive_reads_disabled",
                withheld.getJSONObject("location").optString("status"),
            )
            assertFalse(withheld.getJSONObject("location").has("latitude"))
            assertFalse(withheld.getJSONObject("location").has("longitude"))
            // 同一个现场把开关打开就该读得到：证明上面是开关拦的，不是这台机器没位置。
            enabled.set(true)
            assertEquals(31.23042, call().getJSONObject("location").getDouble("latitude"), 0.0)
        }
    }

    @Test
    fun terminalPermissionIsRecheckedImmediatelyBeforeExecution() {
        val enabled = AtomicBoolean(true)
        val tools = tools(terminalEnabled = enabled::get)
        enabled.set(false)

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "terminal",
                argumentsJson = "{\"command\":\"id\"}",
            )
        )

        assertEquals("TERMINAL_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
        listOf("terminal_job", "terminal_daemon", "linux_environment", "read_file", "edit_file", "glob_files", "grep_files", "stat_file").forEach { name ->
            val fileResult = tools.execute(AgentModelClient.ToolCall("disabled-$name", name, "{}"))
            assertEquals(name, "TERMINAL_TOOLS_DISABLED", JSONObject(fileResult.content).getString("code"))
        }
        tools.close()
    }

    @Test
    fun clipboardReadIsRefusedWhenSensitiveReadsAreOff() {
        val enabled = AtomicBoolean(false)
        tools(privilegedAvailable = { false }, sensitiveReadEnabled = enabled::get).use { tools ->
            // 剪贴板正文和它的历史是同一类：历史被开关拦住时，当前这一条不能还开着。
            val result = tools.execute(AgentModelClient.ToolCall("clip", "get_clipboard", "{}"))
            assertEquals("DEVICE_SENSITIVE_READ_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
            assertTrue(result.sensitive)
        }
    }

    @Test
    fun clipboardReadFallsBackWhenThePrivilegedChannelIsDown() {
        tools(privilegedAvailable = { false }, sensitiveReadEnabled = { true }).use { tools ->
            val open = JSONObject(
                tools.execute(AgentModelClient.ToolCall("clip", "get_clipboard", "{}")).content,
            )
            // adb 不在时不许把"通道没起来"当成结论：那会让应用身份/无障碍那条兜底一次都不跑。
            assertFalse(
                "开关打开后应退回应用身份那条路，而不是直接结束于 $open",
                open.optString("code") == "ADB_IDENTITY_REQUIRED",
            )
            assertEquals("get_clipboard", open.optString("tool"))
        }
    }

    /** max_chars 与 offset 必须一路灌到真正出页的那次读取：原先 getClipboard() 根本不接 args，模型传什么都白传。 */
    @Test
    fun clipboardPageParametersReachTheReadThatProducesThePage() {
        val context = RuntimeEnvironment.getApplication() as Context
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("test", "0123456789abcdefghij"))
        tools(privilegedAvailable = { false }, sensitiveReadEnabled = { true }).use { tools ->
            fun call(arguments: JSONObject) = JSONObject(
                tools.execute(AgentModelClient.ToolCall("clip", "get_clipboard", arguments.toString())).content,
            )

            val first = call(JSONObject().put("max_chars", 10))
            assertEquals(first.toString(), "0123456789", first.getString("text"))
            assertEquals("整段长度不许跟着页宽缩水", 20, first.getInt("chars"))
            assertTrue(first.getBoolean("truncated"))
            assertEquals(10, first.getInt("next_offset"))

            val second = call(JSONObject().put("max_chars", 10).put("offset", first.getInt("next_offset")))
            assertEquals(second.toString(), "abcdefghij", second.getString("text"))
            assertEquals(20, second.getInt("chars"))
            assertFalse("翻到头就不许再留一个走不到的下一步", second.getBoolean("truncated"))
            assertFalse(second.has("next_offset"))
        }
    }

    @Test
    fun browserPermissionIsRecheckedImmediatelyBeforeExecution() {
        val enabled = AtomicBoolean(true)
        val tools = tools(browserEnabled = enabled::get)
        enabled.set(false)

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "browser_use",
                argumentsJson = "{\"action\":\"get_page_info\"}",
            )
        )

        assertEquals("BROWSER_TOOLS_DISABLED", JSONObject(result.content).getString("code"))
        listOf("web_search", "fetch_url").forEach { name ->
            val webResult = tools.execute(AgentModelClient.ToolCall("disabled-$name", name, "{}"))
            assertEquals(name, "BROWSER_TOOLS_DISABLED", JSONObject(webResult.content).getString("code"))
        }
        tools.close()
    }

    @Test
    fun memoryPermissionIsRecheckedImmediatelyBeforeExecution() {
        val enabled = AtomicBoolean(true)
        val tools = tools(memoryEnabled = enabled::get)
        enabled.set(false)

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-memory",
                name = "memory_get",
                argumentsJson = "{}",
            ),
        )

        assertEquals("MEMORY_DISABLED", JSONObject(result.content).getString("code"))
        assertEquals(true, result.sensitive)
        tools.close()
    }

    @Test
    fun roleplayCannotWriteRealMemoryEvenWithAStaleToolDeclaration() {
        val tools = tools(memoryEnabled = { true }, memoryWritable = false)
        try {
            val result = tools.execute(AgentModelClient.ToolCall("write", "memory_write", "{}"))
            assertEquals("REAL_MEMORY_READ_ONLY", JSONObject(result.content).getString("code"))
            assertTrue(result.sensitive)
        } finally {
            tools.close()
        }
    }

    @Test
    fun foregroundToolIsRejectedWhenEntrySurfaceIsNotReady() {
        val tools = tools(
            beforeToolExecution = {
                ToolExecutionDecision.Reject(
                    code = "ENTRY_SURFACE_NOT_READY",
                    message = "入口窗口尚未确认关闭",
                )
            },
        )

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "tap",
                argumentsJson = "{\"x\":100,\"y\":200,\"coordinate_space\":\"screen\"}",
            ),
        )

        assertEquals("ENTRY_SURFACE_NOT_READY", JSONObject(result.content).getString("code"))
        tools.close()
    }

    @Test
    fun foregroundToolPropagatesAccessibilityGateFailure() {
        val tools = tools(
            beforeToolExecution = {
                ToolExecutionDecision.Reject(
                    code = "ACCESSIBILITY_PROTECTION_UNAVAILABLE",
                    message = "无障碍保护后端不可用",
                )
            },
        )

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "scroll",
                argumentsJson = "{\"direction\":\"down\"}",
            ),
        )
        val json = JSONObject(result.content)

        assertEquals("ACCESSIBILITY_PROTECTION_UNAVAILABLE", json.getString("code"))
        assertEquals("无障碍保护后端不可用", json.getString("message"))
        tools.close()
    }

    @Test
    fun screenshotCoordinatesRequireACurrentScreenshotCoordinateSpace() {
        val tools = tools()

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "tap",
                argumentsJson = "{\"x\":100,\"y\":200,\"coordinate_space\":\"screenshot\"}",
            ),
        )

        assertEquals("INVALID_ARGUMENT", JSONObject(result.content).getString("code"))
        tools.close()
    }

    @Test
    fun missingActionArgumentsDoNotBecomeZeroCoordinatesOrEmptyText() {
        val tools = tools()
        try {
            listOf(
                "tap" to """{"coordinate_space":"screen","y":10}""",
                "swipe" to """{"coordinate_space":"screen","y1":10,"x2":20,"y2":20}""",
                "type_text" to "{}",
                "set_clipboard" to "{}",
            ).forEach { (name, arguments) ->
                val result = tools.execute(AgentModelClient.ToolCall("missing", name, arguments))
                assertEquals(name, "INVALID_ARGUMENT", JSONObject(result.content).getString("code"))
            }
        } finally { tools.close() }
    }

    @Test
    fun missingAndNonTextInputDoNotChangeClipboardOrReachDeviceActions() {
        val context = RuntimeEnvironment.getApplication() as Context
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("test", "existing text"))
        tools().use { tools ->
            listOf("type_text", "input_text", "replace_text", "set_clipboard", "paste_text", "wait_for_text").forEach { name ->
                listOf("{}", """{"text":null}""", """{"text":{"value":"replacement"}}""").forEach { args ->
                    val result = JSONObject(tools.execute(AgentModelClient.ToolCall("invalid-$name", name, args)).content)
                    assertEquals(result.toString(), "INVALID_ARGUMENT", result.getString("code"))
                    assertEquals("existing text", clipboard.primaryClip!!.getItemAt(0).text.toString())
                }
            }
            val cleared = JSONObject(tools.execute(AgentModelClient.ToolCall("clear", "set_clipboard", """{"text":""}""")).content)
            assertTrue(cleared.toString(), cleared.getBoolean("ok"))
            assertEquals("", clipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }

    @Test
    fun coordinateToolsRequireExplicitCoordinateSpace() {
        val tools = tools()
        listOf(
            "{\"x\":100,\"y\":200}",
            "{\"x\":100,\"y\":200,\"coordinate_space\":\"pixel\"}",
            "{\"x\":1000,\"y\":200,\"coordinate_space\":\"normalized\"}",
        ).forEach { arguments ->
            val result = tools.execute(AgentModelClient.ToolCall(id = "call-1", name = "tap", argumentsJson = arguments))
            assertEquals(arguments, "INVALID_ARGUMENT", JSONObject(result.content).getString("code"))
        }
        tools.close()
    }

    @Test
    fun typeTextRejectsInvalidModesBeforeTouchingTheScreen() {
        val tools = tools()
        listOf(
            "{\"text\":\"hi\",\"mode\":\"paste\"}",
            "{\"text\":\"\",\"mode\":\"append\"}",
            "{\"text\":\"hi\",\"mode\":\"append\",\"index\":1}",
        ).forEach { arguments ->
            val result = tools.execute(AgentModelClient.ToolCall(id = "call-1", name = "type_text", argumentsJson = arguments))
            assertEquals(arguments, "INVALID_ARGUMENT", JSONObject(result.content).getString("code"))
        }
        // 无障碍未连接时 replace 明确失败，不会退回到盲发按键。
        val replace = tools.execute(AgentModelClient.ToolCall(id = "call-2", name = "type_text", argumentsJson = "{\"text\":\"hi\"}"))
        assertEquals("ACCESSIBILITY_UNAVAILABLE", JSONObject(replace.content).getString("code"))
        tools.close()
    }

    @Test
    fun textInputWithoutAccessibilityDoesNotSendBlindShellKeys() {
        val tools = tools()

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-1",
                name = "input_text",
                argumentsJson = "{\"text\":\"hello\"}",
            ),
        )

        assertEquals("ACCESSIBILITY_UNAVAILABLE", JSONObject(result.content).getString("code"))
        tools.close()
    }

    @Test
    fun defaultScreenObservationReturnsTreeWithoutImage() {
        var received: AgentScreenObservationContract.Options? = null
        val tools = tools(
            screenObservationProvider = { options ->
                received = options
                observation(
                    observationId = "o-tree",
                    screenshotRequested = false,
                )
            },
        )

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "observe-tree",
                name = "observe_screen",
                argumentsJson = "{}",
            ),
        )
        val content = JSONObject(result.content)

        assertFalse(checkNotNull(received).includeScreenshot)
        assertTrue(checkNotNull(received).includeUiTree)
        assertEquals(60, checkNotNull(received).maxNodes)
        assertEquals("o-tree", content.getString("observation_id"))
        assertFalse(content.getJSONObject("screenshot").getBoolean("requested"))
        assertTrue(result.images.isEmpty())
        tools.close()
    }

    @Test
    fun explicitScreenshotRefreshesTreeAndReturnsImage() {
        var received: AgentScreenObservationContract.Options? = null
        val image = AgentModelClient.ModelImage(
            reference = "data:image/webp;base64,AA==",
            mimeType = "image/webp",
            bytes = 1,
            width = 1080,
            height = 2400,
            source = "screen",
        )
        val tools = tools(
            screenObservationProvider = { options ->
                received = options
                observation(
                    observationId = "o-image",
                    screenshotRequested = true,
                    image = image,
                )
            },
        )

        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "observe-image",
                name = "observe_screen",
                argumentsJson = """{"include_screenshot":true}""",
            ),
        )

        assertTrue(checkNotNull(received).includeScreenshot)
        assertTrue(checkNotNull(received).includeUiTree)
        assertEquals("o-image", JSONObject(result.content).getString("observation_id"))
        assertEquals(listOf(image), result.images)
        tools.close()
    }

    @Test
    fun waitPublishesAfterObservationWithGuiGenerationForImmediateFollowUp() {
        val coordinator = GuiControlCoordinator()
        val control = coordinator.openRun("gui-wait", AgentRunController())
        var received: AgentScreenObservationContract.Options? = null
        val tools = tools(
            guiControl = control,
            screenObservationProvider = { options ->
                received = options
                observation("o-after-wait", options.includeScreenshot)
            },
            beforeToolExecution = { name ->
                if (name == "wait") ToolExecutionDecision.Allow
                else ToolExecutionDecision.Reject("ACTION_REACHED", "动作执行前测试边界")
            },
        )
        tools.use {
            val waitResult = JSONObject(
                it.execute(AgentModelClient.ToolCall("wait-1", "wait", """{"duration_ms":100}""")).content,
            )
            assertTrue(waitResult.getBoolean("ok"))
            assertEquals("o-after-wait", waitResult.getJSONObject("after").getString("observation_id"))
            assertFalse(checkNotNull(received).includeScreenshot)
            assertEquals(AgentScreenObservationContract.DEFAULT_MAX_NODES, checkNotNull(received).maxNodes)
            val tapResult = JSONObject(
                it.execute(
                    AgentModelClient.ToolCall("tap-1", "tap", """{"x":10,"y":20,"coordinate_space":"screen"}"""),
                ).content,
            )
            assertEquals("ACTION_REACHED", tapResult.getString("code"))
        }
    }

    @Test
    fun afterActionWithAutoFallbackScreenshotPublishesCoordinateSpaceAndReturnsImage() {
        val coordinator = GuiControlCoordinator()
        val control = coordinator.openRun("gui-wechat-fallback", AgentRunController())
        val fallbackImage = AgentModelClient.ModelImage(
            reference = "data:image/jpeg;base64,AA==",
            mimeType = "image/jpeg",
            bytes = 2,
            width = 576,
            height = 1_280,
            source = "screen",
        )
        val tools = tools(
            guiControl = control,
            screenObservationProvider = {
                RootShellDeviceController.Observation(
                    content = JSONObject()
                        .put("ok", true)
                        .put("ui_tree_status", "empty")
                        .put("ui_tree_note", "节点树无有效元素，已自动附带当前截图兜底")
                        .toString(),
                    image = fallbackImage,
                    elementObservation = null,
                    coordinateSpace = RootShellDeviceController.CoordinateSpace(
                        screenWidth = 1_440,
                        screenHeight = 3_200,
                        screenshotWidth = 576,
                        screenshotHeight = 1_280,
                    ),
                )
            },
            beforeToolExecution = { name ->
                if (name == "wait") ToolExecutionDecision.Allow
                else ToolExecutionDecision.Reject("ACTION_REACHED", "动作执行前测试边界")
            },
        )
        tools.use {
            val waitResult = it.execute(AgentModelClient.ToolCall("wait-1", "wait", """{"duration_ms":100}"""))
            val json = JSONObject(waitResult.content)
            assertTrue(json.getBoolean("ok"))
            assertEquals(listOf(fallbackImage), waitResult.images)
            assertTrue(json.getJSONObject("after").getJSONObject("screenshot").getBoolean("attached"))

            // 空树自动兜底截图同步绑定了 guiGeneration，下一步可直接用坐标点击而无需再 observe_screen。
            val tapResult = JSONObject(
                it.execute(
                    AgentModelClient.ToolCall("tap-1", "tap", """{"x":639,"y":945,"coordinate_space":"normalized"}"""),
                ).content,
            )
            assertEquals("ACTION_REACHED", tapResult.getString("code"))
        }
    }

    @Test
    fun disabledIndividualToolReturnsToolDisabledErrorCode() {
        val tools = AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            browserRunId = "test-run",
            rootAvailable = { true },
            deviceSensitiveReadToolsEnabled = { true },
            isToolEnabled = { it != "read_sms_code" },
        )
        val result = tools.execute(
            AgentModelClient.ToolCall(
                id = "call-disabled",
                name = "read_sms_code",
                argumentsJson = "{}",
            ),
        )
        val json = JSONObject(result.content)
        assertFalse(json.getBoolean("ok"))
        assertEquals("TOOL_DISABLED", json.getString("code"))
        assertTrue(result.sensitive)
        tools.close()
    }

    private fun tools(
        terminalEnabled: () -> Boolean = { false },
        browserEnabled: () -> Boolean = { false },
        memoryEnabled: () -> Boolean = { false },
        memoryWritable: Boolean = true,
        rootAvailable: () -> Boolean = { false },
        privilegedAvailable: () -> Boolean = { false },
        sensitiveReadEnabled: () -> Boolean = { false },
        screenObservationProvider: (
            (AgentScreenObservationContract.Options) -> ShellDeviceController.Observation
        )? = null,
        beforeToolExecution: (String) -> ToolExecutionDecision = {
            ToolExecutionDecision.Allow
        },
        guiControl: GuiControlCoordinator.RunControl? = null,
    ): AgentLocalTools =
        AgentLocalTools(
            context = RuntimeEnvironment.getApplication() as Context,
            logger = NoOpLogger,
            browserRunId = "test-run",
            terminalToolsEnabled = terminalEnabled,
            browserToolsEnabled = browserEnabled,
            memoryToolsEnabled = memoryEnabled,
            memoryWritable = memoryWritable,
            rootAvailable = rootAvailable,
            privilegedAvailable = privilegedAvailable,
            deviceSensitiveReadToolsEnabled = sensitiveReadEnabled,
            screenObservationProvider = screenObservationProvider,
            beforeToolExecution = beforeToolExecution,
            guiControl = guiControl,
        )

    private fun observation(
        observationId: String,
        screenshotRequested: Boolean,
        image: AgentModelClient.ModelImage? = null,
    ): ShellDeviceController.Observation {
        val elementObservation = ShellDeviceController.ElementObservation(
            id = observationId,
            source = ShellDeviceController.ElementSource.ACCESSIBILITY,
            packageName = "example.app",
            windowId = 1,
            nodes = emptyList(),
            maxNodes = 60,
            truncated = false,
        )
        val content = JSONObject()
            .put("ok", true)
            .put("tool", "observe_screen")
            .put("observation_id", observationId)
            .put(
                "screenshot",
                JSONObject()
                    .put("requested", screenshotRequested)
                    .put("attached", image != null),
            )
            .toString()
        return ShellDeviceController.Observation(
            content = content,
            image = image,
            elementObservation = elementObservation,
            coordinateSpace = image?.let {
                ShellDeviceController.CoordinateSpace(
                    screenWidth = 1080,
                    screenHeight = 2400,
                    screenshotWidth = checkNotNull(it.width),
                    screenshotHeight = checkNotNull(it.height),
                )
            },
        )
    }

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }
}
