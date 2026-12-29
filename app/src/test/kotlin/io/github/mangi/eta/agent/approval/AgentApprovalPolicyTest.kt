package io.github.mangi.eta.agent.approval

import io.github.mangi.eta.R
import io.github.mangi.eta.config.AgentApprovalMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentApprovalPolicyTest {

    @Test
    fun `full access asks for nothing`() {
        listOf(
            AgentApprovalCategory.COMMAND,
            AgentApprovalCategory.FILE_WRITE,
            AgentApprovalCategory.PERSONAL_DATA,
            AgentApprovalCategory.SYSTEM_SETTING,
        ).forEach { category ->
            assertFalse(
                "完全访问这一档必须和引入审批之前完全一致",
                AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, category, "rm -rf /"),
            )
        }
    }

    @Test
    fun `screen work is never a capability to approve`() {
        listOf("tap", "long_press", "swipe", "type_text", "observe_screen", "launch_app").forEach { tool ->
            assertNull("屏幕动作与拉起应用不该停在弹窗前：$tool", AgentApprovalPolicy.categoryOf(tool))
        }
    }

    @Test
    fun `ask every covers every device capability`() {
        listOf(
            "terminal",
            "read_file",
            "write_file",
            "fetch_url",
            "web_search",
            "open_uri",
            "set_setting",
            "search_contacts",
            "get_clipboard",
            "mcp_notion_query",
        ).forEach { tool ->
            val category = AgentApprovalPolicy.categoryOf(tool)
            assertTrue("$tool 应该归入某一类能力", category != null)
            assertTrue(
                AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, category, "ls"),
            )
        }
        assertFalse(AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, null, null))
    }

    @Test
    fun `auto asks only on the risk line`() {
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("read_file")),
        )
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("web_search")),
        )
        // 屏幕动作（null）与只读命令在自动档一路放行——他把这两类点名为"没什么风险"。
        assertFalse(AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, null, "ls -la"))
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.COMMAND, "dumpsys display"),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.COMMAND, "rm -rf /sdcard/a"),
        )
        // 他 2026-10-27 00:40 放宽的那两格：把内容交给别的 App（开链接、分享）与访问网址都不再打断自动档。
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("open_uri")),
        )
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("fetch_url")),
        )
        // 他 2026-10-27 追加：终端里的 curl/wget 跟着访问网址一起放开；剪贴板也放开，但「每次询问」照问。
        assertFalse(
            "curl 在自动档不再打断",
            AgentApprovalPolicy.requiresApproval(
                AgentApprovalMode.AUTO,
                AgentApprovalCategory.COMMAND,
                "curl -o /sdcard/x http://example.com",
            ),
        )
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("get_clipboard")),
        )
        assertEquals(
            AgentApprovalCategory.CLIPBOARD_READ,
            AgentApprovalPolicy.categoryOf("get_clipboard"),
        )
        assertTrue(
            "「每次询问」这一档剪贴板仍然要问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.CLIPBOARD_READ),
        )
        // 他 2026-11-09 放宽写文件：自动档不再为写入或修改文件弹窗，四类写工具一起放行。
        listOf(
            "write_file",
            "edit_file",
            "write_document",
            "edit_document",
        ).forEach { tool ->
            assertFalse(
                "$tool 在自动审批下不该再问",
                AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf(tool)),
            )
            assertEquals(AgentApprovalCategory.FILE_WRITE, AgentApprovalPolicy.categoryOf(tool))
            assertTrue(
                "$tool 归入 FILE_WRITE，「每次询问」这一档照问",
                AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.FILE_WRITE),
            )
        }
        listOf(
            "set_setting",
            "search_contacts",
        ).forEach { tool ->
            assertTrue(
                "$tool 在自动审批下应该问",
                AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf(tool)),
            )
        }
    }

    @Test
    fun `auto separates harmless listing from mutating commands`() {
        listOf(
            "ls -la", "df -h", "dumpsys display | head -3", "cat /proc/self/status",
            // 他 2026-10-27：往网上抓东西（含 curl/wget）在自动档放开。
            "curl -s https://example.com", "curl -o /sdcard/x http://example.com", "wget https://example.com/a",
            // 与自动档放行写文件、放行屏幕操作一致：工作区文件操作用 shell 做也不再误拦。
            "mkdir -p /sdcard/a/b", "touch /sdcard/a.txt", "rmdir /sdcard/empty",
            "echo hi > /sdcard/a.txt", "sed -i 's/a/b/' /sdcard/a.txt",
            "chmod +x /sdcard/scripts/run.sh", "am start -n com.example/.MainActivity",
            "input tap 500 900", "input keyevent 3",
            // 只在命令位判定：参数、注释文案里的危险词不算命令。
            "git commit -m \"fix kill switch\"", "ls | grep kill", "echo rm -rf /",
        ).forEach { command ->
            assertFalse("日常操作和参数文案不该打断用户：$command", AgentApprovalPolicy.isRiskyCommand(command))
        }
        listOf(
            "rm -rf /sdcard/tmp",
            "am force-stop io.github.mangi.eta.dev",
            "settings put secure enabled_accessibility_services x",
            "pm clear com.tencent.mm",
            "content insert --uri content://sms",
            "kill -9 1234",
            "chmod 644 /system/build.prop",
            "sh -c 'rm -rf /sdcard/tmp'",
            "bash -lc \"settings put secure x y\"",
            "ls && rm -rf /sdcard/tmp",
            "$(rm -rf /sdcard/tmp)",
        ).forEach { command ->
            assertTrue("有副作用的命令应该问：$command", AgentApprovalPolicy.isRiskyCommand(command))
        }
    }

    @Test
    fun `cross display moves are risky`() {
        listOf(
            "input -d 0 tap 500 900",
            "am start --display 0 -n com.xxx/.MainActivity",
            // 搬任务真正用的是这条，里面没有 --display，早先漏了它就等于漏掉了最大的一扇门。
            "am display move-stack 1234 0 true",
            "am display move-stack 1234 189 true",
        ).forEach { command ->
            assertTrue("$command 是跨屏动作", AgentApprovalPolicy.isCrossDisplayMove(command))
            assertTrue("$command 应该有风险", AgentApprovalPolicy.isRiskyCommand(command))
        }
        assertFalse(AgentApprovalPolicy.isCrossDisplayMove("dumpsys display"))
    }

    @Test
    fun `only landings on the main screen belong to the return switch`() {
        listOf(
            "am display move-stack 1234 0 true",
            "am start --display 0 -n com.xxx/.MainActivity",
            "input -d 0 swipe 100 200 300 400",
        ).forEach { command ->
            assertTrue("$command 落在主屏", AgentApprovalPolicy.movesToMainScreen(command))
        }
        listOf(
            "am display move-stack 1234 189 true",
            "am start --display 189 -n com.xxx/.MainActivity",
            "input -d 189 tap 500 900",
            "dumpsys SurfaceFlinger --display-id",
        ).forEach { command ->
            assertFalse("$command 落点不是主屏", AgentApprovalPolicy.movesToMainScreen(command))
        }
    }

    @Test
    fun `the model risk channel is not a gated capability`() {
        // request_approval 自己就是"问"这个动作，不能再被门拦一次，否则拒绝会变成套娃。
        assertNull(AgentApprovalPolicy.categoryOf("request_approval"))
    }

    @Test
    fun `the main screen return tool is its own capability`() {
        // 正规的回主屏工具：三个档位都按各自语义走，弹窗摘要用代理写下的那句 reason。
        assertEquals(
            AgentApprovalCategory.MAIN_SCREEN_RETURN,
            AgentApprovalPolicy.categoryOf("return_to_main_screen"),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.MAIN_SCREEN_RETURN),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.MAIN_SCREEN_RETURN),
        )
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.MAIN_SCREEN_RETURN),
        )
        assertEquals(
            "需要你输入支付密码",
            AgentApprovalPreview.of("return_to_main_screen", """{"reason":"需要你输入支付密码"}"""),
        )
    }

    @Test
    fun `outgoing messages always ask outside full access`() {
        assertEquals(AgentApprovalCategory.OUTGOING_MESSAGE, AgentApprovalPolicy.categoryOf("send_sms"))
        assertTrue(AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.OUTGOING_MESSAGE))
        assertTrue(AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.OUTGOING_MESSAGE))
        assertFalse(AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.OUTGOING_MESSAGE))
        // 弹窗只留尾号和字数，号码与正文都不出现。
        assertEquals("发给 尾号5678，4 字", AgentApprovalPreview.of("send_sms", """{"to":"+86 138-0000-5678","text":"测试短信"}"""))
        // 换网属于改设备状态：自动档也要问。
        assertEquals(AgentApprovalCategory.SYSTEM_SETTING, AgentApprovalPolicy.categoryOf("connect_wifi"))
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("forget_wifi")),
        )
        // 扫描只读，但会看到附近网络名，按个人信息处理。
        assertEquals(AgentApprovalCategory.PERSONAL_DATA, AgentApprovalPolicy.categoryOf("scan_wifi"))
    }

    @Test
    fun `mcp tools follow the server's read only annotation`() {
        val readOnly = McpToolApprovalInfo(
            serverName = "文档检索",
            toolName = "search",
            toolTitle = "检索条目",
            readOnlyHint = true,
        )
        assertEquals(AgentApprovalCategory.MCP_READ, AgentApprovalPolicy.categoryOf("mcp_docs_search_1a2b", readOnly))
        assertFalse(
            "服务器明确声明只读，自动档不该打断",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.MCP_READ),
        )
        assertTrue(
            "「每次询问」这一档照问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.MCP_READ),
        )
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.MCP_READ),
        )

        // 没声明就不能假设只读：内置 JADX 的工具注解全是 null，按写操作处理。
        val undeclared = McpToolApprovalInfo(serverName = "JADX 反编译", toolName = "load_apk")
        assertEquals(
            AgentApprovalCategory.MCP_WRITE,
            AgentApprovalPolicy.categoryOf("mcp_builtinjd_load_apk_9f8e", undeclared),
        )
        assertTrue(
            "没声明只读的 MCP 工具在自动档也要问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.MCP_WRITE),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.MCP_WRITE),
        )
        assertFalse(
            "完全访问档照旧一次都不问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.MCP_WRITE),
        )

        assertEquals(
            AgentApprovalCategory.MCP_WRITE,
            AgentApprovalPolicy.categoryOf("mcp_docs_write_1a2b", readOnly.copy(readOnlyHint = false)),
        )

        // 卡片先报归属，再列参数名；参数值可能混着路径与凭据，不进来。
        assertEquals(
            "服务器「文档检索」 · 工具「检索条目」 · 参数 query、limit",
            AgentApprovalPreview.ofMcp(readOnly, """{"query":"secret","limit":5}"""),
        )
        assertEquals(
            "服务器「JADX 反编译」 · 工具「load_apk」",
            AgentApprovalPreview.ofMcp(undeclared, "{}"),
        )
        assertEquals(R.string.agent_approval_category_mcp_read, AgentApprovalCategory.MCP_READ.titleRes())
        assertEquals(R.string.agent_approval_category_mcp_write, AgentApprovalCategory.MCP_WRITE.titleRes())
    }

    @Test
    fun `unknown persisted value falls back to auto`() {
        assertEquals(AgentApprovalMode.AUTO, AgentApprovalMode.resolve("nonsense"))
        assertEquals(AgentApprovalMode.AUTO, AgentApprovalMode.resolve(null))
        assertEquals(AgentApprovalMode.FULL_ACCESS, AgentApprovalMode.resolve("full_access"))
        assertEquals(AgentApprovalMode.ASK_EVERY, AgentApprovalMode.resolve("ask_every"))
    }

    @Test
    fun `preview shows the object not the secrets`() {
        assertEquals(
            "rm -rf /sdcard/tmp",
            AgentApprovalPreview.of("terminal", """{"command":"rm -rf /sdcard/tmp","identity":"adb"}"""),
        )
        assertEquals("/sdcard/a.txt", AgentApprovalPreview.of("read_file", """{"path":"/sdcard/a.txt"}"""))
        assertEquals("example.com", AgentApprovalPreview.of("fetch_url", """{"url":"https://example.com/p?token=1"}"""))
        assertEquals("weixin", AgentApprovalPreview.of("open_uri", """{"uri":"weixin://dl/business"}"""))
        assertEquals("", AgentApprovalPreview.of("tap", """{"x":1,"y":2}"""))
        assertEquals("", AgentApprovalPreview.of("terminal", "not json"))
    }

    /**
     * 便签、短信、日历、热点这类按敏感能力分档的工具没有逐条写预览：落到兜底时必须说清
     * 「这一步在干什么」，而不是把 `enabled=true` 这种模型参数原样抄给用户看。
     */
    @Test
    fun `gated tools are described by their human action instead of raw arguments`() {
        assertEquals(
            AgentApprovalCategory.PERSONAL_DATA,
            AgentApprovalPolicy.categoryOf("recent_app_activity"),
        )
        assertEquals(
            "内部参数对判断没帮助时只报动作名",
            "查看应用活动",
            AgentApprovalPreview.of("recent_app_activity", """{"paging":true,"offset":0,"limit":20}"""),
        )
        assertEquals(
            "查询词要带上，用户才知道它要查什么",
            "查询便签 · 日记",
            AgentApprovalPreview.of("search_notes", """{"query":"日记","limit":10}"""),
        )
        assertEquals(
            "读取验证码没有可核对的对象",
            "读取短信验证码",
            AgentApprovalPreview.of("read_sms_code", """{"max_age_minutes":10}"""),
        )

        val note = AgentApprovalPreview.of("create_note", """{"title":"买菜","content":"今晚七点"}""")
        assertEquals("创建便签 · 买菜", note)

        // 开关值直接翻成开/关；密码值不出现。
        assertEquals(
            "设置个人热点 · 开启",
            AgentApprovalPreview.of("set_hotspot", """{"password":"abc","enabled":true}"""),
        )
        assertEquals(
            "设置手电筒 · 关闭",
            AgentApprovalPreview.of("set_flashlight", """{"on":false}"""),
        )
        assertEquals(
            "批量创建日程",
            AgentApprovalPreview.of("create_calendar_events", """{"events":[{"title":"x"}]}"""),
        )
    }

    /** 连动作名都查不到的工具才退回原始参数摘要；那一条也不能静默截断。 */
    @Test
    fun `a generic argument summary cut by the budget says how much is missing`() {
        val long = "笔".repeat(200)
        val preview = AgentApprovalPreview.of("search_notes", """{"query":${JSONObject.quote(long)}}""")
        assertTrue("动作名与查询词都要在：$preview", preview.startsWith("查询便签 · "))
        assertTrue("截断处要报出原文总字数：$preview", preview.contains("共 ${"查询便签 · ".length + long.length} 字"))
    }

    /**
     * 显示预算之外的尾部必须点名。弹窗与通知栏出口读的是同一个 `detail`，这一行是他点「允许」之前
     * 唯一能看到内容的地方：命令超过 160 字时静默掐掉尾部，等于让他批一条他没读完的命令。
     */
    @Test
    fun `a preview cut by the display budget says how much is missing`() {
        val long = "setprop ro.x.ok ; " + "echo ".repeat(40) + "tail_marker"
        val preview = AgentApprovalPreview.of("terminal", """{"command":${JSONObject.quote(long)}}""")
        assertEquals(
            "截断处要报出显示了前多少字、原文一共多少字",
            long.take(160) + "…（此处显示前 160 字，共 ${long.length} 字）",
            preview,
        )
        assertTrue("未显示的那一段字数要对得上", preview.contains("共 ${long.length} 字"))
        assertEquals("不到预算的命令原样给出，不加标记", long.take(80), AgentApprovalPreview.of("terminal", """{"command":${JSONObject.quote(long.take(80))}}"""))
    }

    /**
     * 交接那张卡的两个词是他 2026-10-27 上午定的：「继续」与「结束」，不是审批那对「允许」「拒绝」。
     * 「结束」按**完成**递信号，所以它不该沿用拒绝的文案——写成拒绝，模型会以为自己被挡住了。
     */
    @Test
    fun `handover card says continue or finish`() {
        assertEquals(R.string.agent_approval_continue, AgentApprovalCategory.HANDOVER_RESUME.affirmedLabelRes())
        assertEquals(R.string.agent_approval_finish, AgentApprovalCategory.HANDOVER_RESUME.deniedLabelRes())
        assertEquals(R.string.agent_approval_allow, AgentApprovalCategory.COMMAND.affirmedLabelRes())
        assertEquals(R.string.agent_approval_deny, AgentApprovalCategory.COMMAND.deniedLabelRes())
        assertEquals(
            "交接那张卡只由交接状态产生，工具名推不出它",
            AgentApprovalCategory.MAIN_SCREEN_RETURN,
            AgentApprovalPolicy.categoryOf("return_to_main_screen"),
        )
    }

    @Test
    fun `revoking an evolution record asks before the model can touch it`() {
        // 撤销是模型对自己的长期积累动手：读盘那一步不设门，动手那一步必须在用户点头之后。
        assertNull("查询不该停在弹窗前", AgentApprovalPolicy.categoryOf("evolution_status"))
        assertEquals(AgentApprovalCategory.EVOLUTION_WRITE, AgentApprovalPolicy.categoryOf("evolution_delete"))
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.EVOLUTION_WRITE),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.EVOLUTION_WRITE),
        )
        assertFalse(
            "完全访问档照旧一次都不问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.EVOLUTION_WRITE),
        )
        // 弹窗要点出撤的是哪一条，不能只留一个看不懂的 id。
        assertEquals(
            "lesson · l_1",
            AgentApprovalPreview.of("evolution_delete", """{"target":"lesson","id":"l_1"}"""),
        )
        assertEquals(R.string.agent_approval_category_evolution_write, AgentApprovalCategory.EVOLUTION_WRITE.titleRes())
    }

    /**
     * 动态注入的后果落在另一个应用的进程里：安装克隆包、停旧进程、改写运行时状态，这些收不回来，
     * 所以自动档也问。只读观察按读文件对待，自动档不打断，但「每次询问」照问。
     */
    @Test
    fun `frida read only follows file reads and instrumentation always asks`() {
        assertEquals(AgentApprovalCategory.FILE_READ, AgentApprovalPolicy.categoryOf("frida"))
        assertFalse(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalPolicy.categoryOf("frida")),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalPolicy.categoryOf("frida")),
        )

        assertEquals(
            AgentApprovalCategory.DYNAMIC_INSTRUMENT,
            AgentApprovalPolicy.categoryOf("frida_instrument"),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.DYNAMIC_INSTRUMENT),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.ASK_EVERY, AgentApprovalCategory.DYNAMIC_INSTRUMENT),
        )
        assertFalse(
            "完全访问档照旧一次都不问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.DYNAMIC_INSTRUMENT),
        )

        assertEquals(
            R.string.agent_approval_category_dynamic_instrument,
            AgentApprovalCategory.DYNAMIC_INSTRUMENT.titleRes(),
        )
        // 弹窗要说清是装包、启动还是改写进程，只报包名看不出这一步在干什么。
        assertEquals(
            "prepare · com.example.app",
            AgentApprovalPreview.of("frida_instrument", """{"action":"prepare","package":"com.example.app"}"""),
        )
        assertEquals(
            "call · 3f2a · writeStatic",
            AgentApprovalPreview.of(
                "frida_instrument",
                """{"action":"call","id":"3f2a","method":"writeStatic","params":{}}""",
            ),
        )
    }

    @Test
    fun `browser devtools separates read inspect script and request`() {
        // 只读调试跟着搜索/浏览走：自动档不打断，「每次询问」照问。
        assertEquals(AgentApprovalCategory.SEARCH, AgentApprovalPolicy.categoryOf("browser_devtools", browserAction = "console"))
        assertFalse(
            AgentApprovalPolicy.requiresApproval(
                AgentApprovalMode.AUTO,
                AgentApprovalPolicy.categoryOf("browser_devtools", browserAction = "console"),
            ),
        )
        assertTrue(
            AgentApprovalPolicy.requiresApproval(
                AgentApprovalMode.ASK_EVERY,
                AgentApprovalPolicy.categoryOf("browser_devtools", browserAction = "query"),
            ),
        )

        assertEquals(
            AgentApprovalCategory.BROWSER_SCRIPT,
            AgentApprovalPolicy.categoryOf("browser_devtools", browserAction = "eval"),
        )
        assertTrue(
            "页面登录态里跑脚本，自动档也必须问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.BROWSER_SCRIPT),
        )

        assertEquals(
            AgentApprovalCategory.BROWSER_REQUEST,
            AgentApprovalPolicy.categoryOf("browser_devtools", browserAction = "request"),
        )
        assertTrue(
            "用页面登录态发请求，自动档也必须问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.AUTO, AgentApprovalCategory.BROWSER_REQUEST),
        )
        assertFalse(
            "完全访问档仍然一次都不问",
            AgentApprovalPolicy.requiresApproval(AgentApprovalMode.FULL_ACCESS, AgentApprovalCategory.BROWSER_REQUEST),
        )
    }

    @Test
    fun `request preview keeps the body out of the card`() {
        val preview = AgentApprovalPreview.of(
            "browser_devtools",
            """{"action":"request","method":"post","url":"https://user:hidden@example.com/api?token=x","body":"secret=1"}""",
        )
        assertTrue(preview.startsWith("POST"))
        assertTrue(preview.contains("example.com"))
        assertTrue(preview.contains("字正文"))
        assertFalse("正文与凭据都不进弹窗", preview.contains("secret"))
        assertFalse(preview.contains("token"))
    }

    @Test
    fun `user assistance is a handover not an approval category`() {
        // 工具自己把页面交给用户，不走通用审批门；把工具名漏进 categoryOf 会让它被当成普通动作放行或拒绝。
        assertNull(AgentApprovalPolicy.categoryOf("request_user_assistance"))
        assertEquals(
            R.string.agent_approval_go_assist,
            AgentApprovalCategory.USER_ASSISTANCE.affirmedLabelRes(),
        )
        assertEquals(
            R.string.agent_approval_category_user_assistance,
            AgentApprovalCategory.USER_ASSISTANCE.titleRes(),
        )
    }
}
