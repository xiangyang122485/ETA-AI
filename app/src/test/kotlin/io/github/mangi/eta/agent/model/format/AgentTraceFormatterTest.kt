package io.github.mangi.eta.agent.model.format

import io.github.mangi.eta.agent.mcp.McpToolLabels
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import io.github.mangi.eta.agent.model.provider.AgentModelClient

class AgentTraceFormatterTest {
    private val formatter = AgentTraceFormatter()

    @Test
    fun currentContextIsPresentedAsTimeAndLocationWithoutRequiringAnOkField() {
        assertEquals("读取时间与位置", formatter.summarizeArguments(
            AgentModelClient.ToolCall("context", "get_current_context", "{}"),
        ))
        assertEquals("2026-10-28 12:30 +08:00 · 系统定位已关闭", formatter.summarizeResult(
            "get_current_context",
            AgentModelClient.ToolResult("""{"datetime":"2026-10-28T12:30:00+08:00","location":{"status":"location_disabled"}}"""),
        ))
    }

    @Test
    fun terminalLifecyclesHaveDistinctLabelsAndKeepCommandRedaction() {
        listOf(
            "terminal" to """{"command":"echo secret-marker"}""",
            "terminal_job" to """{"action":"start","command":"echo secret-marker"}""",
            "terminal_daemon" to """{"action":"start","command":"echo secret-marker"}""",
        ).forEach { (name, args) ->
            val call = AgentModelClient.ToolCall("task", name, args)
            val summary = formatter.summarizeArguments(call)
            assertFalse(summary.contains("secret-marker"))
            val label = when (name) { "terminal_job" -> "异步命令"; "terminal_daemon" -> "后台服务"; else -> "终端" }
            assertTrue(summary, summary.contains(label))
            assertEquals("echo secret-marker", formatter.displayCommand(call))
        }
        val result = formatter.summarizeResult("terminal_job", AgentModelClient.ToolResult(
            """{"ok":true,"tool":"terminal_job","action":"read","stdout":"done","exit_code":0}"""))
        assertTrue(result, result.contains("done"))
    }

    @Test
    fun publicWebArgumentsExposeOnlyActionAndHost() {
        val search = formatter.summarizeArguments(AgentModelClient.ToolCall(
            "search", "web_search", """{"query":"private-query","max_results":3}""",
        ))
        assertEquals("搜索网页", search)
        val fetch = formatter.summarizeArguments(AgentModelClient.ToolCall(
            "fetch", "fetch_url", """{"url":"https://alice:password@example.com/private-path?token=secret-query#private-fragment"}""",
        ))
        assertEquals("读取网页 · example.com", fetch)
        val next = formatter.summarizeArguments(AgentModelClient.ToolCall(
            "next", "fetch_url", """{"document_id":"private-document-id","offset_chars":12000}""",
        ))
        assertEquals("继续读取网页", next)
    }

    @Test
    fun publicWebResultsNeverEchoQueryTitlesBodyOrCompleteUrl() {
        val search = formatter.summarizeResult("web_search", AgentModelClient.ToolResult(
            """{"ok":true,"query":"private-query","results":[{"title":"private-title","url":"https://example.com/private-path","snippet":"private-body"}]}""",
        ))
        assertEquals("找到 1 条搜索结果", search)
        val fetch = formatter.summarizeResult("fetch_url", AgentModelClient.ToolResult(
            """{"ok":true,"final_url":"https://alice:password@example.com/private-path?token=secret-query","title":"private-title","text":"private-body","has_more":true}""",
        ))
        assertEquals("已读前 12 字", fetch)
        listOf("private-query", "private-title", "private-body", "private-path", "password", "secret-query").forEach {
            assertFalse(search.contains(it))
            assertFalse(fetch.contains(it))
        }
    }

    @Test
    fun publicWebFailureSummaryDoesNotEchoServerMessages() {
        listOf("web_search", "fetch_url").forEach { name ->
            val failure = formatter.summarizeResult(name, AgentModelClient.ToolResult(
                """{"ok":false,"code":"HTTP_ERROR","message":"private-query https://alice:password@example.com/private-path?token=secret-query"}""",
            ))
            assertTrue(failure.contains("code=HTTP_ERROR"))
            assertFalse(failure.contains("private"))
            assertFalse(failure.contains("password"))
            assertFalse(failure.contains("secret-query"))
        }
    }

    @Test
    fun sensitiveToolArgumentsAreSummarizedWithoutRawValues() {
        val cases = listOf(
            RedactionCase(
                toolName = "terminal",
                argumentsJson =
                    """{"action":"open_and_exec","identity":"root","command":"echo bearer-secret"}""",
                expectedParts = listOf("终端", "单次执行", "Android", "root"),
                sensitiveParts = listOf("echo bearer-secret", "bearer-secret"),
            ),
            RedactionCase(
                toolName = "run_command",
                argumentsJson = """{"command":"cat /data/local/tmp/private-token"}""",
                expectedParts = listOf("执行命令", "Android"),
                sensitiveParts = listOf("cat ", "/data/local/tmp/private-token", "private-token"),
            ),
            RedactionCase(
                toolName = "write_file",
                argumentsJson =
                    """{"path":"/data/local/tmp/secret.txt","content":"api-key-value"}""",
                expectedParts = listOf("写入文件", "字符"),
                sensitiveParts = listOf("/data/local/tmp/secret.txt", "api-key-value"),
            ),
            RedactionCase(
                toolName = "input_text",
                argumentsJson = """{"text":"one-time-password-123456"}""",
                expectedParts = listOf("输入文本", "字符"),
                sensitiveParts = listOf("one-time-password-123456", "123456"),
            ),
            RedactionCase(
                toolName = "read_file",
                argumentsJson = """{"path":"/data/user/0/example/private.xml"}""",
                expectedParts = listOf("读取文件"),
                sensitiveParts = listOf("/data/user/0/example/private.xml", "private.xml"),
            ),
            RedactionCase(
                toolName = "list_directory",
                argumentsJson = """{"path":"/storage/emulated/0/Private"}""",
                expectedParts = listOf("列出目录"),
                sensitiveParts = listOf("/storage/emulated/0/Private"),
            ),
            RedactionCase(
                toolName = "memory_get",
                argumentsJson = """{"query":"private relationship"}""",
                expectedParts = listOf("检索记忆"),
                sensitiveParts = listOf("private relationship"),
            ),
            RedactionCase(
                toolName = "memory_write",
                argumentsJson = """{"mode":"append","revision":"secret-revision","content":"private memory"}""",
                expectedParts = listOf("追加记忆"),
                sensitiveParts = listOf("secret-revision", "private memory"),
            ),
        )

        cases.forEach { case ->
            val summary = formatter.summarizeArguments(
                AgentModelClient.ToolCall(
                    id = "call-test",
                    name = case.toolName,
                    argumentsJson = case.argumentsJson,
                )
            )

            case.expectedParts.forEach { expected ->
                assertTrue(
                    "${case.toolName} summary must contain '$expected': $summary",
                    summary.contains(expected),
                )
            }
            case.sensitiveParts.forEach { sensitive ->
                assertFalse(
                    "${case.toolName} summary leaked '$sensitive': $summary",
                    summary.contains(sensitive),
                )
            }
        }
    }

    @Test
    fun stateChangeWithoutReadbackIsShownAsUnconfirmed() {
        val result = AgentModelClient.ToolResult(
            content = """{"ok":false,"status":"unconfirmed","verified":false,"code":"STATE_CHANGE_UNCONFIRMED"}""",
        )
        assertEquals("操作已提交，效果未确认", formatter.summarizeResult("set_device_state", result))
        assertFalse(formatter.isSuccessResult(result))
    }

    @Test
    fun deviceStateResultShowsObservedChangesWithoutInventingPreviousState() {
        listOf(
            """{"target":"auto_rotate","before":false,"after":true}""" to "自动旋转：关闭 → 开启",
            """{"target":"auto_brightness","before":true,"after":false}""" to "自动亮度：开启 → 关闭",
            """{"target":"wifi","before":true,"after":true}""" to "Wi-Fi：保持开启",
            """{"target":"auto_rotate","before":false,"after":false}""" to "自动旋转：保持关闭",
            """{"target":"auto_rotate","before":null,"after":true}""" to "自动旋转：已开启",
        ).forEach { (observed, expectedSummary) ->
            val result = JSONObject(observed).put("ok", true).put("verified", true)
            assertEquals(expectedSummary, formatter.summarizeResult("set_device_state", AgentModelClient.ToolResult(result.toString())))
        }
    }

    @Test
    fun deviceStateResultRequiresVerifiedBooleanReadback() {
        listOf(
            """{"ok":true,"verified":true,"target":"auto_rotate","expected":true}""" to "完成",
            """{"ok":true,"verified":true,"target":"auto_rotate","after":"false"}""" to "完成",
            """{"ok":true,"verified":true,"target":"private-target","after":true}""" to "完成",
            """{"ok":true,"verified":false,"target":"auto_rotate","before":false,"after":true}""" to "已执行，效果未确认",
            """{"ok":false,"status":"unconfirmed","verified":false,"target":"auto_rotate","before":false,"after":false,"expected":true}""" to "操作已提交，效果未确认",
            """{"ok":false,"code":"ROOT_REQUIRED","target":"auto_rotate","before":false,"after":true}""" to "失败 · code=ROOT_REQUIRED",
        ).forEach { (content, expectedSummary) ->
            assertEquals(expectedSummary, formatter.summarizeResult("set_device_state", AgentModelClient.ToolResult(content)))
        }
    }

    @Test
    fun skillResultsShowReturnedCountsAndWhenInstalledSkillsBecomeAvailable() {
        val listed = AgentModelClient.ToolResult(
            """{"ok":true,"count":99,"items":[{"name":"private-name","installed":true},{"path":"private-path","installed":false}]}""",
        )
        assertEquals("找到 2 个技能 · 1 个已安装", formatter.summarizeResult("skills_inspect_github", listed))
        val installed = AgentModelClient.ToolResult(
            """{"ok":true,"installed":[{"name":"private-name"}],"available":"next_turn","message":"private-message"}""",
        )
        assertEquals("已安装 1 个技能 · 下一轮可用", formatter.summarizeResult("skills_install_from_github", installed))
    }

    @Test
    fun genericQueryResultsShowPageSizeWithoutExposingRecords() {
        val result = AgentModelClient.ToolResult(
            """{"ok":true,"count":99,"items":[{"content":"private-record"},{"value":"private-value"}],"has_more":true,"partial":true}""",
            sensitive = true,
        )
        assertEquals("找到 2 条短信 · 还有更多 · 采集范围有限", formatter.summarizeResult("search_messages", result))

        val generic = AgentModelClient.ToolResult(
            """{"ok":true,"items":[{"content":"one"},{"content":"two"}],"has_more":true,"partial":true}""",
        )
        assertEquals("找到 2 条结果 · 还有更多 · 采集范围有限", formatter.summarizeResult("custom_search", generic))
    }

    @Test
    fun specializedResultsKeepFailureAndSubmissionSemantics() {
        assertEquals("自动息屏：30 秒 → 2 分钟", formatter.summarizeResult("set_screen_timeout", AgentModelClient.ToolResult(
            """{"ok":true,"verified":true,"before":30000,"after":120000}""",
        )))
        assertEquals("已提交计时请求 · 5 分钟", formatter.summarizeResult("set_timer", AgentModelClient.ToolResult(
            """{"ok":true,"status":"dispatched","verified":false,"duration_seconds":300}""",
        )))
        assertEquals("已追加 512 字节", formatter.summarizeResult("write_file", AgentModelClient.ToolResult(
            """{"ok":true,"mode":"append","bytes_written":512}""",
        )))
        assertEquals("失败 · code=FILE_INPUT_FAILED", formatter.summarizeResult("write_file", AgentModelClient.ToolResult(
            """{"ok":false,"code":"FILE_INPUT_FAILED","mode":"append","bytes_written":512}""",
        )))
    }

    @Test
    fun fridaReceiptsWithoutOkFlagAreNotReportedAsFailures() {
        // prepare/start/stop 的回执不带 ok 字段：缺省必须按成功算，否则每条成功都写成「失败」。
        val prepared = formatter.summarizeResult("frida_instrument", AgentModelClient.ToolResult(
            """{"id":"1c2672bd","target_package":"com.example.app.eta.frida.probe1","state":"prepared"}""",
        ))
        assertEquals("注入包已生成 · com.example.app.eta.frida.probe1", prepared)
        val running = formatter.summarizeResult("frida_instrument", AgentModelClient.ToolResult(
            """{"id":"1c2672bd","target_package":"com.example.app.eta.frida.probe1","state":"running"}""",
        ))
        assertEquals("已连接 · com.example.app.eta.frida.probe1", running)
        assertEquals("失败 · 安装注入包失败 · code=INSTALL_FAILED", formatter.summarizeResult("frida_instrument", AgentModelClient.ToolResult(
            """{"ok":false,"code":"INSTALL_FAILED","message":"安装注入包失败"}""",
        )))
    }

    @Test
    fun terminalCommandsAreExposedOnlyThroughDisplayField() {
        val terminal = AgentModelClient.ToolCall(
            id = "terminal-call",
            name = "terminal",
            argumentsJson =
                """{"action":"open_and_exec","environment":"linux","command":"git status --short"}""",
        )
        val runCommand = AgentModelClient.ToolCall(
            id = "run-command-call",
            name = "run_command",
            argumentsJson = """{"command":"pm list packages | head"}""",
        )

        assertEquals("git status --short", formatter.displayCommand(terminal))
        assertEquals("pm list packages | head", formatter.displayCommand(runCommand))
        assertEquals("终端 · 单次执行 · Linux", formatter.summarizeArguments(terminal))
        assertFalse(formatter.summarizeArguments(terminal).contains("git status"))
        assertNull(
            formatter.displayCommand(
                AgentModelClient.ToolCall("observe", "observe_screen", "{}")
            )
        )
        assertNull(
            formatter.displayCommand(
                AgentModelClient.ToolCall(
                    "oversized",
                    "run_command",
                    """{"command":"${"x".repeat(4_001)}"}""",
                )
            )
        )
    }

    @Test
    fun terminalSummaryPreservesExplicitEnvironmentNames() {
        listOf("android" to "Android", "alpine" to "Alpine", "debian" to "Debian")
            .forEach { (environment, label) ->
                val summary = formatter.summarizeArguments(
                    AgentModelClient.ToolCall(
                        id = "terminal-environment",
                        name = "terminal",
                        argumentsJson =
                            """{"action":"open_and_exec","environment":"$environment"}""",
                    ),
                )

                assertEquals("终端 · 单次执行 · $label", summary)
            }
    }

    @Test
    fun displayedTerminalCommandsRedactCommonCredentialForms() {
        val command = """export API_KEY='sk-secret'; curl -H 'Authorization: Bearer token-value' --password hunter2 https://example.com?access_token=query-secret"""
        val displayed = formatter.displayCommand(
            AgentModelClient.ToolCall(
                id = "secret-command",
                name = "run_command",
                argumentsJson = JSONObject().put("command", command).toString(),
            )
        )!!

        assertTrue(displayed.contains("API_KEY=<已隐藏>"))
        assertTrue(displayed.contains("Authorization: <已隐藏>"))
        assertTrue(displayed.contains("--password <已隐藏>"))
        assertTrue(displayed.contains("access_token=<已隐藏>"))
        assertFalse(displayed.contains("sk-secret"))
        assertFalse(displayed.contains("token-value"))
        assertFalse(displayed.contains("hunter2"))
        assertFalse(displayed.contains("query-secret"))
    }

    @Test
    fun malformedSensitiveArgumentsUseSafeFallback() {
        val summary = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "call-test",
                name = "terminal",
                argumentsJson = "{secret-command",
            )
        )

        assertTrue(summary.contains("终端"))
        assertFalse(summary.contains("secret-command"))
        assertNull(
            formatter.displayCommand(
                AgentModelClient.ToolCall("call-test", "terminal", "{secret-command")
            )
        )
    }

    @Test
    fun screenObservationSummaryUsesTreeFirstDefaults() {
        val defaultSummary = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "observe-default",
                name = "observe_screen",
                argumentsJson = "{}",
            ),
        )
        val screenshotSummary = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "observe-image",
                name = "observe_screen",
                argumentsJson = """{"include_screenshot":true}""",
            ),
        )

        assertTrue(defaultSummary.contains("观察屏幕"))
        assertTrue(defaultSummary.contains("含界面树"))
        assertFalse(defaultSummary.contains("含截图"))
        assertTrue(screenshotSummary.contains("含截图"))
        assertTrue(screenshotSummary.contains("含界面树"))
    }

    @Test
    fun browserResultSummaryIsHumanReadable() {
        val success = formatter.summarizeResult(
            "browser_use",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"action":"navigate","page":{"url":"https://example.com/path?token=secret-query","title":"Example Domain"}}""",
            ),
        )

        assertTrue(success.contains("已打开"))
        assertTrue(success.contains("example.com"))
        assertTrue(success.contains("《Example Domain》"))
        assertFalse(success.contains("ok="))
        assertFalse(success.contains("token=secret-query"))

        val failure = formatter.summarizeResult(
            "browser_use",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"code":"USER_CONTROL_ACTIVE","action":"click"}""",
            ),
        )

        assertTrue(failure.startsWith("失败"))
        assertTrue(failure.contains("code=USER_CONTROL_ACTIVE"))

        val readable = formatter.summarizeResult(
            "browser_use",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"action":"get_readable","text_chars":23000,"truncated":true,"page":{"url":"https://example.com"}}""",
            ),
        )

        assertTrue(readable.contains("已提取正文"))
        assertTrue(readable.contains("约 2.3 万字"))
        assertTrue(readable.contains("已截断"))
    }

    @Test
    fun browserDevtoolsSummaryShowsReturnedOverTotal() {
        val paged = formatter.summarizeResult(
            "browser_devtools",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"action":"network","returned":20,"total":27,"more":true}""",
            ),
        )
        assertTrue(paged.contains("20/27 条"))

        val complete = formatter.summarizeResult(
            "browser_devtools",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"action":"query","returned":3,"total":3,"more":false}""",
            ),
        )
        assertTrue(complete.contains("3 个"))
        assertFalse(complete.contains("3/3"))
    }

    @Test
    fun resultSuccessComesFromOkFlagNotSummaryText() {
        val ok = AgentModelClient.ToolResult(content = """{"ok":true}""")
        val failed = AgentModelClient.ToolResult(content = """{"ok":false,"code":"X"}""")
        val noFlag = AgentModelClient.ToolResult(content = """{"data":1}""")
        val malformed = AgentModelClient.ToolResult(content = "{broken")

        assertTrue(formatter.isSuccessResult(ok))
        assertFalse(formatter.isSuccessResult(failed))
        assertTrue(formatter.isSuccessResult(noFlag))
        assertTrue(formatter.isSuccessResult(malformed))
        assertEquals("已点击", formatter.summarizeResult("tap", ok))
        assertEquals("失败 · code=X", formatter.summarizeResult("tap", failed))
    }

    @Test
    fun memoryResultSummaryPresentsNaturalStatusWithoutByteOrLineCounts() {
        val summary = formatter.summarizeResult(
            "memory_get",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"bytes":321,"line_count":9,"content":"private memory"}""",
                sensitive = true,
            ),
        )

        assertEquals("已读取记忆", summary)
        assertFalse(summary.contains("9 行"))
        assertFalse(summary.contains("321 字节"))
        assertFalse(summary.contains("private memory"))

        val querySummary = formatter.summarizeResult(
            "memory_get",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"matched_lines":3,"line_count":200,"bytes":8000}""",
            ),
        )
        assertEquals("找到 3 条相关记忆", querySummary)
        assertFalse(querySummary.contains("200"))
        assertFalse(querySummary.contains("8000"))
    }

    @Test
    fun searchQueryIsShownInSummary() {
        val searchApps = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "search-apps",
                name = "search_apps",
                argumentsJson = """{"query":"抖音"}""",
            ),
        )
        assertEquals("搜索应用 · 抖音", searchApps)

        val searchFiles = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "search-files",
                name = "search_files",
                argumentsJson = """{"query":"周报"}""",
            ),
        )
        assertEquals("搜索文件 · 周报", searchFiles)

        // 关键词单行化并截断，避免撑爆折叠行标题
        val longQuery = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "search-long",
                name = "search_apps",
                argumentsJson = """{"query":"${"很长的关键词".repeat(10)}\n第二行"}""",
            ),
        )
        assertFalse(longQuery.contains("\n"))
        assertTrue(longQuery.length <= "搜索应用 · ".length + 30 + 3)

        // 非搜索类设备工具不追加 query
        val deviceStatus = formatter.summarizeArguments(
            AgentModelClient.ToolCall(
                id = "device-status",
                name = "device_status",
                argumentsJson = """{"query":"不应出现"}""",
            ),
        )
        assertEquals("查看设备状态", deviceStatus)
    }

    @Test
    fun searchAppsResultListsAppNames() {
        val summary = formatter.summarizeResult(
            "search_apps",
            AgentModelClient.ToolResult(
                content = """
                    {"ok":true,"tool":"search_apps","query":"抖音","apps":[
                      {"app_name":"抖音","package_name":"com.ss.android.ugc.aweme","is_system_app":false},
                      {"app_name":"抖音极速版","package_name":"com.ss.android.ugc.aweme.lite","is_system_app":false},
                      {"app_name":"抖音商城","package_name":"com.ss.android.ugc.livelite","is_system_app":false},
                      {"app_name":"抖音火山版","package_name":"com.ss.android.ugc.live","is_system_app":false}
                    ]}
                """.trimIndent(),
            ),
        )

        assertTrue(summary.contains("已找到 4 个应用"))
        assertTrue(summary.contains("抖音、抖音极速版、抖音商城"))
        assertTrue(summary.contains("等"))
        assertFalse(summary.contains("com.ss.android"))

        val empty = formatter.summarizeResult(
            "search_apps",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"search_apps","query":"不存在的应用","apps":[]}""",
            ),
        )
        assertEquals("未找到匹配应用", empty)
    }

    @Test
    fun launchAppResultShowsAppName() {
        val summary = formatter.summarizeResult(
            "launch_app",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"launch_app","app_name":"抖音","package_name":"com.ss.android.ugc.aweme"}""",
            ),
        )

        assertEquals("已打开 · 抖音", summary)
    }

    @Test
    fun unconfirmedLaunchDoesNotClaimTheAppHasOpened() {
        val summary = formatter.summarizeResult(
            "launch_app",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"app_name":"示例应用","canvas":"virtual","launch_status":"unconfirmed"}""",
            ),
        )

        assertEquals("已请求打开，待确认 · 示例应用 · 虚拟屏", summary)
    }

    @Test
    fun terminalResultShowsExitCodeAndOutputPreview() {
        val success = formatter.summarizeResult(
            "run_command",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"run_command","exit_code":0,"stdout":"hello\nworld","stderr":"","timed_out":false}""",
            ),
        )
        assertTrue(success.startsWith("执行完成"))
        assertTrue(success.contains("hello\nworld"))

        val failure = formatter.summarizeResult(
            "terminal",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"tool":"terminal","action":"exec","exit_code":1,"stdout":"","stderr":"Permission denied"}""",
            ),
        )
        assertTrue(failure.startsWith("失败 · 退出码 1"))
        assertTrue(failure.contains("Permission denied"))

        val timedOut = formatter.summarizeResult(
            "run_command",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"tool":"run_command","exit_code":-2,"timed_out":true,"stdout":""}""",
            ),
        )
        assertEquals("失败 · 执行超时", timedOut)

        // 协议错误仍保留 code= 标记
        val coded = formatter.summarizeResult(
            "terminal",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"code":"JOB_NOT_FOUND"}""",
            ),
        )
        assertEquals("失败 · code=JOB_NOT_FOUND", coded)

        // 带中文原因的错误：原因面向用户，code= 留给日志提取
        val codedWithMessage = formatter.summarizeResult(
            "terminal",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"code":"TERMINAL_TOOLS_DISABLED","message":"请先启用终端/文件工具"}""",
            ),
        )
        assertEquals("失败 · 请先启用终端/文件工具 · code=TERMINAL_TOOLS_DISABLED", codedWithMessage)

        // 无输出的会话动作
        val closed = formatter.summarizeResult(
            "terminal",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"terminal","action":"close","closed_session":true}""",
            ),
        )
        assertEquals("终端 · 关闭终端", closed)

        val multiLineOutput = (1..12).joinToString("\n") { "line-$it" }
        val multiLinePreview = formatter.summarizeResult(
            "terminal",
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("tool", "terminal")
                    .put("exit_code", 0)
                    .put("stdout", multiLineOutput)
                    .toString(),
            ),
        )
        assertTrue(multiLinePreview.contains("line-10"))
        assertFalse(multiLinePreview.contains("line-11"))
        assertTrue(multiLinePreview.endsWith("\n…"))
    }

    @Test
    fun failureSummaryShowsHumanReasonAndKeepsCodeMarker() {
        val summary = formatter.summarizeResult(
            "wait_for_text",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"code":"TIMEOUT","message":"等待文本超时：抖音"}""",
            ),
        )
        assertEquals("失败 · 等待文本超时：抖音 · code=TIMEOUT", summary)

        val codeOnly = formatter.summarizeResult(
            "tap_element",
            AgentModelClient.ToolResult(
                content = """{"ok":false,"code":"INVALID_NODE_INDEX"}""",
            ),
        )
        assertEquals("失败 · code=INVALID_NODE_INDEX", codeOnly)
    }

    @Test
    fun terminalResultPreviewIsBounded() {
        val longOutput = (1..15).joinToString("\n") { "line-$it-${"x".repeat(100)}" }
        val summary = formatter.summarizeResult(
            "run_command",
            AgentModelClient.ToolResult(
                content = JSONObject()
                    .put("ok", true)
                    .put("tool", "run_command")
                    .put("exit_code", 0)
                    .put("stdout", longOutput)
                    .put("stdout_truncated", true)
                    .toString(),
            ),
        )

        val previewLines = summary.lines()
        // 状态行 + 最多 10 行预览 + 省略标记（与 ToolActivityDetail 的 MAX_RESULT_LINES = 12 对齐）
        assertTrue(previewLines.size <= 12)
        assertTrue(summary.endsWith("…"))
        assertTrue(summary.length < longOutput.length)
    }

    @Test
    fun evolutionRecordReadsAndRevokesReportCountsAndTargetsWithoutContent() {
        assertEquals(
            "3 条教训 · 2 版自附加规则 · 1 个技能草稿",
            formatter.summarizeResult(
                "evolution_status",
                AgentModelClient.ToolResult(
                    """{"ok":true,"lessons":{"total":3},"self_rules":{"total":2},"skill_drafts":{"total":1}}""",
                ),
            ),
        )
        assertEquals(
            "已撤销 · lesson · l1",
            formatter.summarizeResult(
                "evolution_delete",
                AgentModelClient.ToolResult("""{"ok":true,"changed":true,"target":"lesson","id":"l1"}"""),
            ),
        )
        assertEquals(
            "无需改动 · skill_draft · d1",
            formatter.summarizeResult(
                "evolution_delete",
                AgentModelClient.ToolResult("""{"ok":true,"changed":false,"target":"skill_draft","id":"d1"}"""),
            ),
        )
    }

    @Test
    fun documentWriteAndEditArgumentsReportCountsNotBodyText() {
        val write = formatter.summarizeArguments(AgentModelClient.ToolCall(
            "write", "write_document",
            """{"path":"/sdcard/Download/私有目录.docx","format":"docx","title":"title-marker","blocks":[{"text":"body-marker"}]}""",
        ))
        assertEquals("生成 docx 文档 · 正文 1 段", write)
        listOf("title-marker", "body-marker", "私有目录").forEach { marker ->
            assertFalse(write, write.contains(marker))
        }

        val edit = formatter.summarizeArguments(AgentModelClient.ToolCall(
            "edit", "edit_document",
            """{"path":"/sdcard/Download/私有目录.docx","dry_run":true,""" +
                """"edits":[{"old_text":"old-marker","new_text":"new-marker"},{"old_text":"另一句正文","new_text":""}]}""",
        ))
        assertEquals("改文档 · 2 条替换 · 未落盘", edit)
        listOf("old-marker", "new-marker", "另一句正文", "私有目录").forEach { marker ->
            assertFalse(edit, edit.contains(marker))
        }

        assertEquals("改文档 · 1 条替换", formatter.summarizeArguments(AgentModelClient.ToolCall(
            "edit", "edit_document", """{"edits":[{"old_text":"甲","new_text":"乙"}]}""",
        )))
        assertEquals("改文档", formatter.summarizeArguments(AgentModelClient.ToolCall("edit", "edit_document", "参数不是 JSON")))
    }

    @Test
    fun screenResultsNameTheDisplayTheyLandedOn() {
        val onVirtual = formatter.summarizeResult(
            "tap",
            AgentModelClient.ToolResult(
                """{"ok":true,"tool":"tap","executor":"accessibility",""" +
                    """"execution_scope":{"display_id":124,"identity":"adb"}}"""
            ),
        )
        assertEquals("已点击 · 124 号屏", onVirtual)

        // 主屏不标屏号：每行都写"0 号屏"就没人会读它，而"没有屏号"本身就是答案。
        assertFalse(
            formatter
                .summarizeResult(
                    "tap",
                    AgentModelClient.ToolResult(
                        """{"ok":true,"tool":"tap","execution_scope":{"display_id":0,"identity":"none"}}"""
                    ),
                )
                .contains("号屏"),
        )

        // 失败行按 ` · code=` 折叠，屏号缀在后面会被界面吃掉，所以刻意不加。
        assertFalse(
            formatter
                .summarizeResult(
                    "launch_app",
                    AgentModelClient.ToolResult(
                        """{"ok":false,"code":"DISPLAY_UNAVAILABLE",""" +
                            """"execution_scope":{"display_id":124}}"""
                    ),
                )
                .contains("号屏"),
        )
    }

    @Test
    fun archiveMemorySummariesReportCountsWithoutBodyText() {
        assertEquals(
            "已检索档案记忆 · 3 条 · 命中 5 条 · 档案 9 条",
            formatter.summarizeResult(
                "memory_recall",
                AgentModelClient.ToolResult(
                    """{"ok":true,"count":3,"matched_total":5,"archive_entries":9,""" +
                        """"items":[{"text":"private body"}]}""",
                ),
            ).also { assertFalse(it, it.contains("private body")) },
        )
        assertEquals(
            "已存入档案记忆 · 1 条 · 档案 10 条",
            formatter.summarizeResult(
                "memory_remember",
                AgentModelClient.ToolResult("""{"ok":true,"count":1,"archive_entries":10}"""),
            ),
        )
        assertEquals(
            "已删除档案记忆 · 1 条",
            formatter.summarizeResult(
                "memory_forget",
                AgentModelClient.ToolResult("""{"ok":true,"count":1}"""),
            ),
        )
    }

    @Test
    fun paginatedListResultsSayHowManyRowsAndCanContinue() {
        // 便签/闹钟/日程/短信这几条读类工具都用 `items`+`count` 这套形状，
        // 折叠行必须说清回来了几条，否则搜到 0 条和搜到 30 条长得一模一样。
        val three = formatter.summarizeResult(
            "search_notes",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"search_notes","backend":"notes_cli",""" +
                    """"items":[{"id":"a"},{"id":"b"},{"id":"c"}],"count":3,"has_more":true}""",
            ),
        )
        assertTrue(three, three.contains("3 条"))
        assertTrue(three, three.contains("还有更多"))
        assertFalse(three, three.contains("\"id\""))

        val none = formatter.summarizeResult(
            "search_notes",
            AgentModelClient.ToolResult(content = """{"ok":true,"items":[],"count":0,"has_more":false}"""),
        )
        assertEquals("未找到相关便签", none)
    }

    @Test
    fun dedicatedSummariesDoNotHideThatMorePagesExist() {
        fun result(content: String) = AgentModelClient.ToolResult(content = content)

        val apps = formatter.summarizeResult(
            "search_apps",
            result("""{"ok":true,"apps":[{"app_name":"抖音"}],"count":1,"total":40,"has_more":true,"next_offset":1}"""),
        )
        assertTrue(apps, apps.contains("已找到 1 个应用") && apps.contains("可继续读取"))

        // 上游起记忆摘要只报自然结论，不再报行数/字节数，但续读标记仍要保住。
        val memory = formatter.summarizeResult(
            "memory_get",
            result("""{"ok":true,"bytes":321,"line_count":9,"has_more":true,"content":"private memory"}"""),
        )
        assertFalse("记忆正文不能进摘要", memory.contains("private memory"))
        assertFalse("行数不再上报", memory.contains("9 行"))
        assertTrue(memory, memory.contains("可继续读取"))

        val note = formatter.summarizeResult(
            "read_note",
            result("""{"ok":true,"note":{"id":"n1","content_truncated":true,"content_next_offset":24000}}"""),
        )
        assertTrue(note, note.contains("已读取便签") && note.contains("可继续读取"))

        val resource = formatter.summarizeResult(
            "skills_read_resource",
            result("""{"ok":true,"body":"x","bodyTruncated":true,"bodyNextOffset":8000}"""),
        )
        assertTrue(resource, resource.contains("可继续读取"))

        val alarms = formatter.summarizeResult(
            "list_alarms",
            result("""{"ok":true,"items":[{"hour":7}],"has_more":true}"""),
        )
        assertEquals("找到 1 个闹钟 · 还有更多", alarms)
    }

    @Test
    fun calendarClippedFieldsAndDescriptionPagesShowUpOnTheFoldedRow() {
        fun result(content: String) = AgentModelClient.ToolResult(content = content)

        val search = formatter.summarizeResult(
            "search_calendar_events",
            result(
                """{"ok":true,"tool":"search_calendar_events","items":[{"event_id":"7"}],""" +
                    """"count":1,"has_more":false,"truncated":true,"truncated_fields":["description"]}""",
            ),
        )
        assertEquals("找到 1 个日程 · 部分字段已截断", search)

        val paged = formatter.summarizeResult(
            "search_calendar_events",
            result(
                """{"ok":true,"items":[{"event_id":"7"}],"count":1,"has_more":true,"next_offset":1,""" +
                    """"truncated":true,"truncated_fields":["description"]}""",
            ),
        )
        assertEquals("找到 1 个日程 · 还有更多 · 部分字段已截断", paged)

        val read = formatter.summarizeResult(
            "read_calendar_event",
            result(
                """{"ok":true,"tool":"read_calendar_event",""" +
                    """"event":{"event_id":"7","description_truncated":true,"description_next_offset":8000}}""",
            ),
        )
        assertTrue(read, read.contains("已读取日程") && read.contains("可继续读取"))
    }

    /** 便签把正文和被截的列都写在 `note` 那一层；摘要不钻进去就永远不报这一句。 */
    @Test
    fun clippedFieldsNestedUnderTheNoteObjectStillMarkTheFoldedRow() {
        val read = formatter.summarizeResult(
            "create_note",
            AgentModelClient.ToolResult(
                content = """{"ok":true,"tool":"create_note","note_id":"n1",""" +
                    """"note":{"note_id":"n1","content":"开头","truncated_fields":["content"]}}""",
            ),
        )
        assertTrue("$read 要报出被截的列", read.contains("部分字段已截断"))
    }

    @Test
    fun fieldOnlyTruncationDoesNotPretendThereIsAnotherPage() {
        fun result(content: String) = AgentModelClient.ToolResult(content = content, sensitive = true)

        // 只截了列、没有游标：这里写"可继续读取"等于让模型去找一条不存在的下一页。
        val clipped = formatter.summarizeResult(
            "search_messages",
            result("""{"ok":true,"items":[{"body":"x"}],"count":1,"has_more":false,"truncated":true,"truncated_fields":["body"]}"""),
        )
        assertEquals("找到 1 条短信 · 部分字段已截断", clipped)
        assertFalse(clipped, clipped.contains("可继续读取"))

        val withCursor = formatter.summarizeResult(
            "search_messages",
            result(
                """{"ok":true,"items":[{"body":"x"}],"count":1,"has_more":false,""" +
                    """"truncated":true,"truncated_fields":["body"],"next_offset":1}""",
            ),
        )
        assertEquals("找到 1 条短信 · 可继续读取 · 部分字段已截断", withCursor)
    }

    @Test
    fun personalOrdersSummaryNamesBothSourcesAndTheirContinuation() {
        fun result(content: String) =
            AgentModelClient.ToolResult(content = content, sensitive = true)

        val partial = formatter.summarizeResult(
            "search_personal_orders",
            result(
                """{"ok":true,"tool":"search_personal_orders",""" +
                    """"system_memory":{"ok":true,"items":[{},{}],"has_more":false},""" +
                    """"notification_history":{"ok":true,"items":[{}],"has_more":true,"next_offset":3,"scan_limited":true}}""",
            ),
        )
        assertEquals("系统记忆 2 条 · 通知 1 条 · 可继续读取 · 采集范围有限", partial)

        val memoryOff = formatter.summarizeResult(
            "search_personal_orders",
            result(
                """{"ok":true,"system_memory":{"ok":false,"code":"ADB_IDENTITY_REQUIRED"},""" +
                    """"notification_history":{"ok":true,"items":[{},{},{}],"has_more":false}}""",
            ),
        )
        assertEquals("通知 3 条", memoryOff)

        val bothOff = formatter.summarizeResult(
            "search_personal_orders",
            result("""{"ok":false,"code":"ADB_IDENTITY_REQUIRED"}"""),
        )
        assertEquals("失败时不报条数，只留错误码", "失败 · code=ADB_IDENTITY_REQUIRED", bothOff)
    }

    @Test
    fun unknownToolsLeaveTheTitleToTheCallerInsteadOfAPlaceholder() {
        assertEquals(
            "",
            formatter.summarizeArguments(AgentModelClient.ToolCall("id", "unheard_of_tool", "{}")),
        )
    }

    @Test
    fun cloudDriveRowsNameTheDriveAndWhatChanged() {
        assertEquals(
            "列出云盘目录 · 115",
            formatter.summarizeArguments(
                AgentModelClient.ToolCall("id", "cloud_drive_list", """{"provider":"115"}"""),
            ),
        )
        assertEquals(
            "添加云盘离线任务 · 2 条链接 · 123",
            formatter.summarizeArguments(
                AgentModelClient.ToolCall(
                    "id",
                    "cloud_drive_offline_add",
                    """{"provider":"123","urls":["https://a.example/1","https://a.example/2"]}""",
                ),
            ),
        )
        assertEquals(
            "115 · 2 项 · 还有下一页",
            formatter.summarizeResult(
                "cloud_drive_list",
                AgentModelClient.ToolResult(
                    """{"ok":true,"provider":"115","dir_id":"0","count":2,"entries":[{},{}],"next_cursor":"2"}""",
                ),
            ),
        )
        assertEquals(
            "115 · 已提交 1 条 · 失败 1 条",
            formatter.summarizeResult(
                "cloud_drive_offline_add",
                AgentModelClient.ToolResult(
                    """{"ok":true,"provider":"115","results":[{"ok":true},{"ok":false}]}""",
                ),
            ),
        )
        assertEquals(
            "123 · 42% · downloading",
            formatter.summarizeResult(
                "cloud_drive_offline_list",
                AgentModelClient.ToolResult(
                    """{"ok":true,"provider":"123","task_id":"9","progress":42,"status":"downloading"}""",
                ),
            ),
        )
    }

    @Test
    fun mcpToolsCarryReadableLabelsAndCountOnlyResults() {
        McpToolLabels.remember(
            "mcp_github_search_issues_ab12cd34",
            "GitHub",
            io.github.mangi.eta.data.model.McpToolDefinition(
                name = "search_issues",
                inputSchemaJson = "{}",
            ),
        )
        assertEquals(
            "GitHub · search_issues",
            formatter.summarizeArguments(
                AgentModelClient.ToolCall("id", "mcp_github_search_issues_ab12cd34", "{}"),
            ),
        )
        assertEquals(
            "返回 2 段内容 · 1 张图片 · 略过 1 项 · 内容已截断",
            formatter.summarizeResult(
                "mcp_github_search_issues_ab12cd34",
                AgentModelClient.ToolResult(
                    content = """{"ok":true,"server":"GitHub","tool":"search_issues",""" +
                        """"content":["a","b"],"omitted_items":1,"truncated":true}""",
                    images = listOf(
                        AgentModelClient.ModelImage(
                            reference = "data:image/png;base64,AA==",
                            mimeType = "image/png",
                            bytes = 1,
                        ),
                    ),
                    sensitive = true,
                ),
            ),
        )
    }

    private data class RedactionCase(
        val toolName: String,
        val argumentsJson: String,
        val expectedParts: List<String>,
        val sensitiveParts: List<String>,
    )
}
