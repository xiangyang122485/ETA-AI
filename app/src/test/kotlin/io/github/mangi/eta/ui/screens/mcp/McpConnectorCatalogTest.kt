package io.github.mangi.eta.ui.screens.mcp

import io.github.mangi.eta.agent.mcp.McpCommandLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpConnectorCatalogTest {

    @Test
    fun emailPresetFillsAddressAndSecretWithoutLeakingOtherKeys() {
        val qq = McpConnectorCatalog.byId("qq_mail")!!
        val env = withEmailCredentials(qq.environmentTemplate, "a@qq.com", "code123")
        assertTrue(env.contains("IMAP_USER=a@qq.com"))
        assertTrue(env.contains("IMAP_PASSWORD=code123"))
        assertTrue(env.contains("SMTP_USER=a@qq.com"))
        assertTrue(env.contains("SMTP_PASSWORD=code123"))
        assertTrue(env.contains("SMTP_HOST=smtp.qq.com"))
        assertTrue(env.contains("IMAP_HOST=imap.qq.com"))
    }

    @Test
    fun emailEntriesCarryProviderPresetsAndAuthCodeLink() {
        val emails = McpConnectorCatalog.ALL.filter { it.category == McpConnectorCategory.EMAIL }
        assertTrue("邮箱分类应一家一条", emails.size >= 20)
        emails.forEach { entry ->
            assertEquals(entry.id, McpConnectorAuth.COMMAND, entry.auth)
            assertTrue("${entry.id} 缺 IMAP 预设", entry.environmentTemplate.contains("IMAP_HOST="))
            assertTrue("${entry.id} 缺 SMTP 预设", entry.environmentTemplate.contains("SMTP_HOST="))
            assertTrue("${entry.id} 缺设置入口", entry.tokenUrl.startsWith("https://"))
            assertTrue("${entry.id} 缺登录方式", entry.emailLoginMethods.isNotEmpty())
        }
        assertTrue(emails.any { it.domestic })
        assertTrue(emails.any { !it.domestic })
    }

    @Test
    fun emailLoginMethodsFollowProviderReality() {
        val qq = requireNotNull(McpConnectorCatalog.byId("qq_mail"))
        assertEquals(listOf(EmailLoginMethod.AUTH_CODE), qq.emailLoginMethods)

        // 企业邮密码与授权码取决于管理员，两种都给；密码更简单，排前面。
        listOf("netease_qiye", "tencent_exmail", "aliyun_exmail").forEach { id ->
            assertEquals(
                listOf(EmailLoginMethod.PASSWORD, EmailLoginMethod.AUTH_CODE),
                requireNotNull(McpConnectorCatalog.byId(id)).emailLoginMethods,
            )
        }

        // Gmail 仍可用应用专用密码，浏览器登录排在后面；微软只认浏览器登录，不再摆密码框。
        assertEquals(
            listOf(EmailLoginMethod.APP_PASSWORD, EmailLoginMethod.BROWSER),
            requireNotNull(McpConnectorCatalog.byId("gmail")).emailLoginMethods,
        )
        assertEquals(
            listOf(EmailLoginMethod.BROWSER),
            requireNotNull(McpConnectorCatalog.byId("outlook_mail")).emailLoginMethods,
        )

        // 每种方式都要有可显示的标签与说明，避免点开是空白。
        EmailLoginMethod.entries.forEach { method ->
            assertTrue("$method 缺标签", method.labelRes != 0)
            assertTrue("$method 缺说明", McpConnectorCatalog.loginMethodIntro(method) != 0)
        }
        assertEquals(null, McpConnectorCatalog.loginMethodAction(EmailLoginMethod.BROWSER))
        assertEquals(
            io.github.mangi.eta.R.string.mcp_email_get_app_password,
            McpConnectorCatalog.loginMethodAction(EmailLoginMethod.APP_PASSWORD),
        )
    }

    @Test
    fun idsAreUniqueAndDescribed() {
        val ids = McpConnectorCatalog.ALL.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        McpConnectorCatalog.ALL.forEach { entry ->
            assertTrue("${entry.id} 缺少描述", entry.descriptionRes != 0)
            assertTrue("${entry.id} 缺少名称", entry.name.isNotBlank() || entry.nameRes != null)
            assertTrue("${entry.id} 缺少字标", entry.monogram.isNotBlank())
        }
    }

    @Test
    fun oauthEntriesPointAtHttpsEndpoints() {
        val oauth = McpConnectorCatalog.ALL.filter { it.auth == McpConnectorAuth.OAUTH }
        // 38 → 35：stripe/plaid/square 已下架。官方开户清单实测不含中国大陆
        // （Stripe 有 HK/MO/TW 无 CN；Plaid 仅美英欧；Square 仅澳加法爱日西英美）。
        // 35 → 46：第十批 10 条官方托管 OAUTH ＋ ticktick 从社区 uvx 升级为官方托管。
        // 46 → 42（2026-11-21 实测）：asana v1 已在 11-17 永久下线且 v2 不支持动态注册；
        // figma 的动态注册按 client_name 白名单放行（403）；pagerduty 不提供注册端点；
        // 墨刀未公布资源元数据。四条改走本地 stdio / 个人令牌。
        // 48 → 50：12 月新增阿里云 MaxCompute 与腾讯 CloudBase；受限支付平台由专门用例排除。
        assertEquals(50, oauth.count { it.id !in setOf("stripe", "plaid", "square") })
        oauth.forEach { entry ->
            assertTrue("${entry.id} 需要 https 端点", entry.endpoint.startsWith("https://"))
            assertTrue("${entry.id} 不该带命令", entry.command.isBlank())
            // 少数服务允许浏览器登录失败后改用令牌，要求它们指向真实模板。
            entry.headersTemplateId?.let { templateId ->
                assertNotEquals(
                    "${entry.id} 的回退模板不存在",
                    McpConnectorTemplates.CUSTOM_ID,
                    McpConnectorTemplates.byId(templateId).id,
                )
            }
        }
        assertTrue(
            "腾讯文档与飞书应保留令牌回退",
            oauth.count { it.headersTemplateId != null } >= 2,
        )
        oauth.forEach { entry ->
            assertTrue("${entry.id} 的回调路径要以 / 开头", entry.oauthCallbackPath.startsWith('/'))
        }
        // 飞书动态注册只接受 /callback，/auth/callback 会回 400 invalid_redirect_uri。
        assertEquals("/callback", requireNotNull(McpConnectorCatalog.byId("feishu")).oauthCallbackPath)
    }

    @Test
    fun tokenEntryTemplatesFillHeaders() {
        // HEADERS 档现在只剩"浏览器登录失败后改用令牌"的回退模板。
        val fallbackEntries = McpConnectorCatalog.ALL.filter {
            it.auth == McpConnectorAuth.OAUTH && it.headersTemplateId != null
        }
        assertTrue(fallbackEntries.size >= 2)
        fallbackEntries.forEach { entry ->
            val template = McpConnectorTemplates.byId(entry.headersTemplateId)
            assertNotEquals("${entry.id} 找不到请求头模板", McpConnectorTemplates.CUSTOM_ID, template.id)
            assertTrue("${entry.id} 模板没有预填请求头", template.headersText.isNotBlank())
        }
    }

    @Test
    fun bearerEntriesPointAtHttpsEndpointsAndWhereToGetTokens() {
        val bearer = McpConnectorCatalog.ALL.filter { it.auth == McpConnectorAuth.BEARER }
        assertTrue(bearer.isNotEmpty())
        bearer.forEach { entry ->
            assertTrue("${entry.id} 需要 https 端点", entry.endpoint.startsWith("https://"))
            assertTrue("${entry.id} 需要说明令牌从哪来", entry.hintRes != null)
            assertTrue("${entry.id} 需要直达取令牌的页面", entry.tokenUrl.startsWith("https://"))
        }
        // GitHub 不提供 DCR，浏览器登录注定失败，只能走令牌。
        val github = requireNotNull(McpConnectorCatalog.byId("github"))
        assertEquals(McpConnectorAuth.BEARER, github.auth)
        assertTrue(github.tokenUrl.contains("github.com"))
    }

    @Test
    fun localEntriesCarryCommandsAndHints() {
        val local = McpConnectorCatalog.ALL.filter { it.auth == McpConnectorAuth.COMMAND }
        assertTrue(local.isNotEmpty())
        local.forEach { entry ->
            assertTrue("${entry.id} 缺少启动命令", entry.command.isNotBlank())
            assertTrue("${entry.id} 缺少依赖提示", entry.hintRes != null)
        }
        // 不钉死仓库路径：/sdcard 不是仓库，实测一跑就报错；14 个工具都把 repo_path 列为必填。
        assertEquals("uvx mcp-server-git", requireNotNull(McpConnectorCatalog.byId("git")).command)
    }

    @Test
    fun urlKeyEntryNeedsHint() {
        McpConnectorCatalog.ALL.filter { it.auth == McpConnectorAuth.URL_KEY }.forEach { entry ->
            assertTrue("${entry.id} 需要 https 端点", entry.endpoint.startsWith("https://"))
            assertTrue("${entry.id} 需要说明 key 放在哪里", entry.hintRes != null)
        }
    }

    @Test
    fun wecomIsRunnableWithoutTenantUrl() {
        val wecom = requireNotNull(McpConnectorCatalog.byId("wecom"))
        assertEquals(McpConnectorAuth.COMMAND, wecom.auth)
        assertTrue(wecom.command.contains("wecom-bot-mcp-server"))
        // 提示让用户填 Webhook，表单里就必须有这一行，不能只让用户自己发明键名。
        assertEquals("WECOM_WEBHOOK_URL=", wecom.environmentTemplate)
        assertTrue(wecom.hintRes != null)
    }

    @Test
    fun localCommandConnectorsExposeEveryTokenTheyMention() {
        // 提示里点名要填的变量，必须在模板里预置；否则用户看不到输入位置。
        val feishu = requireNotNull(McpConnectorCatalog.byId("feishu_local"))
        assertEquals("npx -y @larksuiteoapi/lark-mcp mcp", feishu.command)
        assertTrue(feishu.environmentTemplate.contains("APP_ID="))
        assertTrue(feishu.environmentTemplate.contains("APP_SECRET="))

        val rtc = requireNotNull(McpConnectorCatalog.byId("tencent_rtc"))
        assertTrue(rtc.environmentTemplate.isBlank())
        assertTrue(rtc.optionalEnvironmentTemplate.contains("SDKAPPID="))
        assertTrue(rtc.optionalEnvironmentTemplate.contains("SECRETKEY="))

        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("bilibili"))
                .optionalEnvironmentTemplate.contains("BILIBILI_COOKIE="),
        )
        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("juejin"))
                .optionalEnvironmentTemplate.contains("JUEJIN_COOKIE="),
        )
    }

    @Test
    fun remoteEntriesPointAtAUsableLocalAlternative() {
        val feishu = requireNotNull(McpConnectorCatalog.byId("feishu"))
        assertEquals("feishu_local", feishu.localAlternativeId)
        // 失败弹窗直接按 id 打开本机版表单，目标不存在就等于给了一个死按钮。
        assertNotNull(McpConnectorCatalog.byId(requireNotNull(feishu.localAlternativeId)))
        McpConnectorCatalog.ALL.mapNotNull { it.localAlternativeId }.forEach { id ->
            assertNotNull("$id 不存在", McpConnectorCatalog.byId(id))
        }
    }

    @Test
    fun connectedMatchesEndpointIgnoringTrailingSlash() {
        val endpoints = McpConnectorCatalog.normalizedEndpoints(
            listOf(" https://mcp.notion.com/mcp/ ", "", "https://mcp.slack.com/mcp"),
        )
        assertEquals(setOf("https://mcp.notion.com/mcp", "https://mcp.slack.com/mcp"), endpoints)
        val notion = requireNotNull(McpConnectorCatalog.byId("notion"))
        assertTrue(McpConnectorCatalog.isConnected(notion, endpoints))
        val slack = requireNotNull(McpConnectorCatalog.byId("slack"))
        assertTrue(McpConnectorCatalog.isConnected(slack, endpoints))
        val figma = requireNotNull(McpConnectorCatalog.byId("figma"))
        assertFalse(McpConnectorCatalog.isConnected(figma, endpoints))
        // 本地命令没有端点，不该被误判成已连接。
        assertFalse(McpConnectorCatalog.isConnected(requireNotNull(McpConnectorCatalog.byId("time")), endpoints))
    }

    @Test
    fun domesticExpansionKeepsVerifiedShapes() {
        val tencentLbs = requireNotNull(McpConnectorCatalog.byId("tencent_lbs"))
        assertEquals(McpConnectorAuth.PUBLIC, tencentLbs.auth)
        assertTrue(tencentLbs.endpoint.startsWith("https://"))

        val baidu = requireNotNull(McpConnectorCatalog.byId("baidu_map"))
        assertEquals(McpConnectorAuth.URL_KEY, baidu.auth)
        assertEquals("ak", baidu.keyParam)

        val tianyancha = requireNotNull(McpConnectorCatalog.byId("tianyancha"))
        assertTrue(
            McpConnectorTemplates.byId(tianyancha.headersTemplateId)
                .headersText.startsWith("Authorization: "),
        )
        val juhe = requireNotNull(McpConnectorCatalog.byId("juhe"))
        assertTrue(
            McpConnectorTemplates.byId(juhe.headersTemplateId)
                .headersText.startsWith("Authorization: Bearer "),
        )

        listOf("feishu_local", "yuque", "ima", "qweather", "gitee", "minimax", "github_local")
            .forEach { id ->
                val entry = requireNotNull(McpConnectorCatalog.byId(id))
                assertEquals(id, McpConnectorAuth.COMMAND, entry.auth)
                assertTrue("$id 缺少启动命令", entry.command.isNotBlank())
                assertTrue("$id 缺少依赖提示", entry.hintRes != null)
                assertTrue("$id 需要凭据入口", entry.tokenUrl.startsWith("https://"))
            }
    }

    @Test
    fun domesticEntriesKeepFunctionalCategories() {
        val domestic = McpConnectorCatalog.ALL.filter { it.domestic }
        assertTrue("国内条目应成规模", domestic.size >= 15)
        // 「办公与文档」不能只剩 Notion：飞书、语雀、IMA、腾讯文档都该在里面。
        val office = domestic.filter { it.category == McpConnectorCategory.OFFICE }.map { it.id }
        assertTrue(office.containsAll(listOf("tencent_docs", "feishu", "feishu_local", "yuque", "ima")))
        val data = domestic.filter { it.category == McpConnectorCategory.DATA }.map { it.id }
        assertTrue(
            data.containsAll(
                listOf("amap", "tencent_lbs", "baidu_map", "tianyancha", "juhe", "qweather"),
            ),
        )
        assertTrue(
            domestic.filter { it.category == McpConnectorCategory.DEV }.map { it.id }
                .containsAll(listOf("gitee", "minimax")),
        )
    }

    @Test
    fun expandedDomesticCommandsStayRunnable() {
        listOf("dingtalk", "alipay", "cloudbase", "tencent_rtc", "edgeone_pages", "antv_chart", "ticket12306")
            .forEach { id ->
                val entry = requireNotNull(McpConnectorCatalog.byId(id))
                assertEquals(id, McpConnectorAuth.COMMAND, entry.auth)
                assertTrue("$id 缺少启动命令", entry.command.isNotBlank())
                assertTrue("$id 应归入国内服务", entry.domestic)
                assertTrue("$id 缺少依赖提示", entry.hintRes != null)
            }
        // 包名写死，避免以后被改成不存在的发布名。
        assertEquals("npx -y dingtalk-mcp@latest", requireNotNull(McpConnectorCatalog.byId("dingtalk")).command)
        assertTrue(requireNotNull(McpConnectorCatalog.byId("cloudbase")).command.contains("@cloudbase/cloudbase-mcp"))
        assertTrue(requireNotNull(McpConnectorCatalog.byId("alipay")).command.contains("@alipay/mcp-server-alipay"))
        assertTrue(requireNotNull(McpConnectorCatalog.byId("tencent_rtc")).command.contains("@tencentcloud/sdk-mcp"))
    }

    @Test
    fun seventhBatchKeepsVerifiedShapes() {
        listOf(
            "bocha", "aliyun_ops", "qiniu", "huawei_ecs", "huawei_obs", "huawei_projectman",
            "chuanglan", "metaso", "zoomeye", "akshare", "starrocks", "yunxin", "kuaidi100",
            "tushare", "tapd", "zhihu", "wecom_api", "chelaile", "howtocook", "siyuan",
            "qingflow", "coding", "vika", "zentao", "jihulab", "weibo", "siliconflow",
        ).forEach { id ->
            val entry = requireNotNull(McpConnectorCatalog.byId(id))
            assertTrue("$id 应归入国内服务", entry.domestic)
            assertTrue("$id 缺少依赖提示", entry.hintRes != null)
        }
        assertEquals(McpConnectorAuth.BEARER, requireNotNull(McpConnectorCatalog.byId("bocha")).auth)
        // 编程与代码平台之外的国外服务不进这一批。
        listOf("context7", "bitbucket", "mongodb").forEach { id ->
            assertFalse("$id 不该标成国内", requireNotNull(McpConnectorCatalog.byId(id)).domestic)
        }
        // 包名写死，避免以后被改成不存在的发布名。
        assertEquals("npx -y zhihu-mcp-proxy", requireNotNull(McpConnectorCatalog.byId("zhihu")).command)
        assertTrue(requireNotNull(McpConnectorCatalog.byId("jihulab")).command.contains("@zereight/mcp-gitlab"))
        assertTrue(requireNotNull(McpConnectorCatalog.byId("huawei_ecs")).command.contains("mcp-server-ecs"))
        // 全量工具注册实测 150 秒无响应，命令必须保留白名单。
        assertTrue(requireNotNull(McpConnectorCatalog.byId("aliyun_ops")).command.contains("--visible-tools"))
    }

    @Test
    fun environmentTemplatesAreFillableSkeletons() {
        McpConnectorCatalog.ALL.forEach { entry ->
            val template = entry.environmentTemplate
            if (template.isBlank()) return@forEach
            assertEquals("${entry.id} 只有 stdio 档才该预填环境变量", McpConnectorAuth.COMMAND, entry.auth)
            template.lineSequence().filter { it.isNotBlank() }.forEach { line ->
                val separator = line.indexOf('=')
                assertTrue("${entry.id} 的环境变量行缺少等号：$line", separator > 0)
                val key = line.substring(0, separator)
                assertTrue("${entry.id} 的环境变量名不合法：$key", McpCommandLine.validEnvironmentName(key))
            }
            // 骨架本身要能被现有解析器接受：空值表示等用户填。
            McpCommandLine.parseEnvironment(template)
        }
        listOf(
            "yuque", "ima", "qweather", "gitee", "minimax", "github_local", "dingtalk", "alipay",
            "edgeone_pages", "aliyun_ops", "qiniu", "huawei_ecs", "huawei_obs", "huawei_projectman",
            "chuanglan", "zoomeye", "starrocks", "kuaidi100", "tushare", "tapd", "zhihu",
            "wecom_api", "siyuan", "qingflow", "coding", "vika", "zentao", "jihulab", "weibo",
            "siliconflow", "bitbucket", "fofa", "threatbook", "tuya", "flomo", "weread",
            "sonarqube", "mastergo",
            // 第十批 stdio：metaso/ticktick 已升级托管档，不再有 env 骨架。
            "apifox", "cos", "cls", "mineru", "iwencai", "shimo", "getnote", "wenyan",
            "pushplus", "textin", "variflight", "modelscope", "wolai", "caiyun", "notify",
            "niutrans", "vidu", "volc_ecs", "gitcode",
        ).forEach { id ->
            assertTrue("$id 缺少环境变量骨架", requireNotNull(McpConnectorCatalog.byId(id)).environmentTemplate.isNotBlank())
        }
        // 华为三档必须显式切到 stdio：包内默认配置起的是 HTTP 服务。
        listOf("huawei_ecs", "huawei_obs", "huawei_projectman").forEach { id ->
            assertTrue(
                "$id 必须预填 MCP_SERVER_MODE=stdio",
                requireNotNull(McpConnectorCatalog.byId(id)).environmentTemplate.contains("MCP_SERVER_MODE=stdio"),
            )
        }
    }

    @Test
    fun giteeUpgradeAndOfflineAdditionsKeepVerifiedShapes() {
        // 旧包 gitee-mcp-server 实测 20 工具 / 20.5s；mcp-gitee 273 工具 / 3.9s。
        val gitee = requireNotNull(McpConnectorCatalog.byId("gitee"))
        assertEquals("npx -y mcp-gitee", gitee.command)
        assertEquals("GITEE_ACCESS_TOKEN=", gitee.environmentTemplate)
        assertTrue(gitee.tokenUrl.startsWith("https://"))

        val fofa = requireNotNull(McpConnectorCatalog.byId("fofa"))
        assertEquals(McpConnectorAuth.COMMAND, fofa.auth)
        assertTrue(fofa.domestic)
        assertEquals("npx -y fofa-mcp", fofa.command)
        assertTrue(fofa.environmentTemplate.contains("FOFA_API_KEY="))
        assertTrue(fofa.tokenUrl.startsWith("https://"))

        // 离线档零凭证零出网：不该有取令牌入口，也不算国内服务。
        val lunar = requireNotNull(McpConnectorCatalog.byId("lunar"))
        assertEquals(McpConnectorCategory.LOCAL, lunar.category)
        assertEquals("npx -y lunar-mcp", lunar.command)
        assertTrue(lunar.environmentTemplate.isBlank())
        assertFalse(lunar.domestic)
    }

    @Test
    fun eighthBatchKeepsVerifiedShapes() {
        // 实测握手：threatbook 7 工具/7.6s、tuya 10/15.4s、flomo 1/8.5s、
        // sonarqube 7/11.1s、mastergo 14/18.9s、weread 7/3.0s、jsdesign 49/9.7s。
        // ticktick 第十批升级为官方托管 OAUTH，不再走社区 uvx。
        listOf("threatbook", "tuya", "flomo", "weread", "mastergo", "jsdesign")
            .forEach { id ->
                val entry = requireNotNull(McpConnectorCatalog.byId(id))
                assertTrue("$id 应归入国内服务", entry.domestic)
                assertEquals(id, McpConnectorAuth.COMMAND, entry.auth)
                assertTrue("$id 缺少依赖提示", entry.hintRes != null)
            }
        // 代码平台允许国外：SonarQube 指向自建实例，不算国内服务。
        val sonarqube = requireNotNull(McpConnectorCatalog.byId("sonarqube"))
        assertFalse(sonarqube.domestic)
        assertEquals(McpConnectorCategory.DEV, sonarqube.category)

        // mcp SDK 2.x 断裂：微步包未钉版本，必须显式压回 1.x。
        assertEquals(
            "uvx --with \"mcp<2\" mcp-server-threatbook",
            requireNotNull(McpConnectorCatalog.byId("threatbook")).command,
        )
        // 涂鸦包默认接入点是欧洲区，不预填就打错区域。
        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("tuya")).environmentTemplate
                .contains("TUYA_API_ENDPOINT=https://openapi.tuyacn.com"),
        )
        // 滴答清单升级官方托管：mcp.dida365.com 实测支持动态注册＋PKCE，
        // 不再需要社区包的 TICKTICK_REGION 环境变量。
        val ticktick = requireNotNull(McpConnectorCatalog.byId("ticktick"))
        assertEquals(McpConnectorAuth.OAUTH, ticktick.auth)
        assertEquals("https://mcp.dida365.com", ticktick.endpoint)
        assertTrue(ticktick.environmentTemplate.isBlank())
        // MasterGo 包内默认 API_BASE_URL 是 http://localhost:3000，必须预填官方域名。
        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("mastergo")).environmentTemplate
                .contains("API_BASE_URL=https://mastergo.com"),
        )
        // 即时设计只在本机桥接，零凭证零出网。
        val jsdesign = requireNotNull(McpConnectorCatalog.byId("jsdesign"))
        assertTrue(jsdesign.environmentTemplate.isBlank())
        assertEquals(McpConnectorCategory.DESIGN, jsdesign.category)

        // TAPD 换官方包：47 工具/2.4s。base_url 为空时 _make_request 回读 env 会递归，必须预填；
        // 令牌档在启动时就调 get_user_info，令牌无效直接崩，所以只留 API 账号档。
        val tapd = requireNotNull(McpConnectorCatalog.byId("tapd"))
        assertEquals("uvx mcp-server-tapd", tapd.command)
        assertTrue(tapd.environmentTemplate.contains("TAPD_API_BASE_URL=https://api.tapd.cn"))
        assertTrue(tapd.environmentTemplate.contains("TAPD_API_USER="))
        assertFalse(tapd.environmentTemplate.contains("TAPD_ACCESS_TOKEN"))
    }

    @Test
    fun tenthBatchKeepsVerifiedShapes() {
        // 最后一轮纯国内扩容：30 托管＋22 stdio，全部本机握手或端点探针实测。
        val hosted = listOf(
            "weiyun", "flowus", "modao", "pixso", "h3yun", "jiandaoyun", "qcc", "yuandian",
            "jwb", "kling", "tencent_meeting", "luckin", "mcd", "zhipu_search", "zhipu_reader",
            "zhipu_zread", "baidu_aisearch", "xuangubao", "lava", "patsnap", "baizhi", "yunxiao",
            "didi", "wenjuan", "tuniu", "wps365", "feishu_project", "tencent_websearch",
            "lexiang", "aihot",
        )
        val stdio = listOf(
            "apifox", "cos", "cls", "mineru", "bilibili", "juejin", "xueqiu", "iwencai",
            "shimo", "getnote", "wenyan", "pushplus", "textin", "variflight", "modelscope",
            "wolai", "caiyun", "notify", "niutrans", "vidu", "volc_ecs", "gitcode",
        )
        (hosted + stdio).forEach { id ->
            val entry = requireNotNull(McpConnectorCatalog.byId(id))
            assertTrue("$id 应归入国内服务", entry.domestic)
            assertTrue("$id 缺少依赖提示", entry.hintRes != null)
        }
        stdio.forEach { id ->
            val entry = requireNotNull(McpConnectorCatalog.byId(id))
            assertEquals(id, McpConnectorAuth.COMMAND, entry.auth)
            assertTrue("$id 缺少启动命令", entry.command.isNotBlank())
        }
        assertTrue("国内条目应成规模", McpConnectorCatalog.ALL.count { it.domestic } >= 100)

        // 三处升级：官方档替换社区档。
        val metaso = requireNotNull(McpConnectorCatalog.byId("metaso"))
        assertEquals(McpConnectorAuth.BEARER, metaso.auth)
        assertEquals("https://metaso.cn/api/mcp", metaso.endpoint)
        assertTrue(metaso.environmentTemplate.isBlank())
        val yuque = requireNotNull(McpConnectorCatalog.byId("yuque"))
        assertEquals("npx -y yuque-mcp", yuque.command)
        assertEquals("YUQUE_PERSONAL_TOKEN=", yuque.environmentTemplate)

        // 云效官方托管端点实测 401 invalid token＝活。
        assertEquals(
            "https://openapi-rdc.aliyuncs.com/ai/mcp",
            requireNotNull(McpConnectorCatalog.byId("yunxiao")).endpoint,
        )
        // 腾讯联网搜索的 source 头必须预填，否则按默认渠道计费口径走错。
        assertTrue(
            McpConnectorTemplates.byId("tencent_websearch").headersText
                .contains("source: tx_cloud_user"),
        )

        // mcp SDK 2.x 断裂：四个 PyPI 包必须显式压回 1.x（wolai 要带 cli extra）。
        listOf("caiyun", "niutrans", "vidu").forEach { id ->
            assertTrue(
                "$id 必须钉 mcp<2",
                requireNotNull(McpConnectorCatalog.byId(id)).command.contains("\"mcp<2\""),
            )
        }
        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("wolai")).command.contains("\"mcp[cli]<2\""),
        )
        // py3.13 无 pydantic-core wheel，源码构建会卡在 rustup 下载，必须钉 3.12。
        assertTrue(
            requireNotNull(McpConnectorCatalog.byId("volc_ecs")).command.contains("--python 3.12"),
        )
        // gitcode 收 gitcode-api 官方 SDK 的 mcp extra；npm mcp-gitcode 是二进制下载器，不收。
        assertEquals(
            "uvx --from gitcode-api[mcp] gitcode-api serve",
            requireNotNull(McpConnectorCatalog.byId("gitcode")).command,
        )
        // apifox 项目 id 走命令参数，令牌走 env，两者缺一不可。
        assertTrue(requireNotNull(McpConnectorCatalog.byId("apifox")).command.contains("--project-id="))
        // cos 四键骨架：地域预填北京，其余等用户填。
        val cosEnv = requireNotNull(McpConnectorCatalog.byId("cos")).environmentTemplate
        assertTrue(cosEnv.contains("SecretId=") && cosEnv.contains("SecretKey="))
        assertTrue(cosEnv.contains("Bucket=") && cosEnv.contains("Region=ap-beijing"))
        assertTrue(requireNotNull(McpConnectorCatalog.byId("pushplus")).environmentTemplate.contains("PUSHPLUS_TOKEN="))
    }

    @Test
    fun mainlandUnusablePaymentEntriesAreGone() {
        listOf("stripe", "plaid", "square").forEach { id ->
            assertNull("$id 在中国大陆个人开不了户，不该留在目录里", McpConnectorCatalog.byId(id))
        }
        // PayPal 中国个人可注册跨境收款，保留。
        assertNotNull(McpConnectorCatalog.byId("paypal"))
    }

    @Test
    fun cloudDriveEntriesKeepVerifiedShapes() {
        // 官方端点实测：GET /sse 回 text/event-stream 与 endpoint 事件，POST 一律 405。
        val netdisk = requireNotNull(McpConnectorCatalog.byId("baidu_netdisk"))
        assertEquals(McpConnectorCategory.CLOUD, netdisk.category)
        assertEquals(McpConnectorAuth.BEARER, netdisk.auth)
        assertEquals("https://mcp-pan.baidu.com/sse", netdisk.endpoint)
        assertTrue(netdisk.domestic)
        assertTrue(netdisk.hintRes != null)
        assertTrue(netdisk.tokenUrl.startsWith("https://openapi.baidu.com/oauth/2.0/authorize"))
        // 微云是网盘，归「网盘」而不是办公文档。
        assertEquals(
            McpConnectorCategory.CLOUD,
            requireNotNull(McpConnectorCatalog.byId("weiyun")).category,
        )
        // 115/123 走内置适配器的账号页，不经过通用 MCP 表单。
        listOf("pan115" to "115", "pan123" to "123").forEach { (id, providerId) ->
            val entry = requireNotNull(McpConnectorCatalog.byId(id))
            assertEquals(McpConnectorCategory.CLOUD, entry.category)
            assertEquals(McpConnectorAuth.CLOUD_DRIVE, entry.auth)
            assertEquals(providerId, entry.cloudProviderId)
            assertTrue(entry.domestic)
        }
    }

    @Test
    fun lookupByIdFindsEveryEntry() {
        McpConnectorCatalog.ALL.forEach { entry ->
            assertEquals(entry, McpConnectorCatalog.byId(entry.id))
        }
    }

    @Test
    fun everyEntryCarriesTheOneBestPreset() {
        // 每个条目点 `+` 只有一条推荐路径：浏览器登录，或一张已填好其余各项的表单。
        McpConnectorCatalog.ALL.forEach { entry ->
            when (entry.auth) {
                McpConnectorAuth.OAUTH, McpConnectorAuth.BEARER, McpConnectorAuth.HEADERS,
                McpConnectorAuth.URL_KEY, McpConnectorAuth.PUBLIC ->
                    assertTrue("${entry.id} 缺少官方端点", entry.endpoint.startsWith("https://"))
                McpConnectorAuth.COMMAND ->
                    assertTrue("${entry.id} 缺少启动命令", entry.command.isNotBlank())
                // 手动地址可能按用户或服务生成，入口链接比虚构固定端点更有用。
                McpConnectorAuth.MANUAL ->
                    assertTrue("${entry.id} 缺少配置入口", entry.tokenUrl.isNotBlank() || entry.hintRes != null)
                McpConnectorAuth.CLOUD_DRIVE ->
                    assertTrue("${entry.id} 缺少内置云盘适配器", !entry.cloudProviderId.isNullOrBlank())
                McpConnectorAuth.CUSTOM -> Unit
            }
            // 推荐方式的输入项也必须已经预置好名字/骨架，用户只补值。
            when (entry.auth) {
                McpConnectorAuth.HEADERS -> assertTrue(
                    "${entry.id} 缺少请求头模板",
                    McpConnectorTemplates.byId(entry.headersTemplateId).headersText.isNotBlank(),
                )
                McpConnectorAuth.URL_KEY -> assertTrue(
                    "${entry.id} 缺少查询参数名",
                    entry.keyParam.isNotBlank(),
                )
                McpConnectorAuth.COMMAND -> {
                    val template = entry.environmentTemplate + "\n" + entry.optionalEnvironmentTemplate
                    if (template.isNotBlank()) {
                        McpCommandLine.parseEnvironment(template)
                    }
                }
                else -> Unit
            }
        }
    }

    @Test
    fun connectedMatchesEndpointIgnoringQueryString() {
        // 运行时的 URL 参数密钥只在出站地址上拼，库里的地址保持干净；
        // 反过来，旧数据里带着 ?key= 的地址也不该被当成另一台服务器。
        val endpoints = McpConnectorCatalog.normalizedEndpoints(
            listOf("https://mcp.example.com/mcp?ak=secret", "https://other.example.com/sse#frag"),
        )
        assertEquals(
            setOf("https://mcp.example.com/mcp", "https://other.example.com/sse"),
            endpoints,
        )
        val amap = requireNotNull(McpConnectorCatalog.byId("amap"))
        assertTrue(
            McpConnectorCatalog.isConnected(
                amap,
                McpConnectorCatalog.normalizedEndpoints(listOf("${amap.endpoint}?key=abc")),
            ),
        )
    }

    @Test
    fun quarkScanUsesGenericUrlKeyAuth() {
        val quark = requireNotNull(McpConnectorCatalog.byId("quark_scan"))
        assertEquals(McpConnectorCategory.OFFICE, quark.category)
        assertEquals(McpConnectorAuth.URL_KEY, quark.auth)
        assertEquals("https://scan-mcp.quark.cn/mcp", quark.endpoint)
        assertEquals("aiApiKey", quark.keyParam)
        assertTrue(quark.domestic)
        assertTrue(quark.tokenUrl.startsWith("https://scan.quark.cn/"))
        assertTrue(quark.keywords.contains("夸克扫描王"))
    }
}