package io.github.mangi.eta.agent.notes

import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 协议层的单测：这一层不碰 Android，所以 URL、错误码、分页与截断这些最容易在真机上事后才发现的错，
 * 全部在这里先钉住。真机侧（唤醒 Provider、OkHttp）留给装机验收。
 */
class NotesCliProtocolTest {
    @Test
    fun addressesStayOnTheLoopbackAndFollowTheDocumentedRoutes() {
        assertEquals("http://127.0.0.1:18080/api/v1", NotesCliProtocol.baseUrl(NotesCliProtocol.DEFAULT_PORT))
        // 服务只听回环：换成别的地址等于把便签正文往外发。
        assertEquals("http://127.0.0.1:18081/api/v1", NotesCliProtocol.baseUrl(18081))
        assertEquals(
            "content://com.android.notes.cli.wake/wake?cli_token=notes_cli_wake",
            NotesCliProtocol.wakeUri("com.android.notes"),
        )
        assertEquals("com.vivo.notes.cli.permission.WAKE", NotesCliProtocol.permissionName("com.vivo.notes"))
        assertEquals("/notes/ab12CD_34", NotesCliProtocol.notePath("ab12CD_34"))
        assertEquals("/notes?limit=100&page=2", NotesCliProtocol.listPath(2, 100))
    }

    @Test
    fun searchQueryIsEscapedSoSpacesStaySpaces() {
        // URLEncoder 默认把空格写成 +；+ 只有按表单编码解析才等于空格，所以这里必须换成 %20。
        assertEquals("/notes/search?query=hello%20world&limit=5", NotesCliProtocol.searchPath("hello world", 5))
        // 输入里的真加号已经被 URLEncoder 转成 %2B，替换不会误伤它。
        assertEquals("/notes/search?query=a%2Bb&limit=1", NotesCliProtocol.searchPath("a+b", 1))
        val chinese = NotesCliProtocol.searchPath("会议 纪要", 30)
        assertFalse("非 ASCII 必须转义：$chinese", chinese.contains("会"))
        assertFalse("空格不能留成 +：$chinese", chinese.contains("+"))
        // 换行原样拼进 URL 会直接把请求行截断。
        assertFalse(NotesCliProtocol.searchPath("a\nb", 1).contains("\n"))
    }

    @Test
    fun portOnlyAcceptsARealTcpPort() {
        assertEquals(18080, NotesCliProtocol.portFromText(" 18080\n"))
        assertEquals(1, NotesCliProtocol.portFromText("1"))
        assertEquals(65535, NotesCliProtocol.portFromText("65535"))
        listOf("0", "65536", "-1", "18080 18081", "", "port=18080", null).forEach { raw ->
            assertNull("不该当端口用：$raw", NotesCliProtocol.portFromText(raw))
        }
    }

    @Test
    fun noteIdsAreFilteredBeforeTheyReachTheUrlPath() {
        assertEquals("n810e769e", NotesCliProtocol.validId("n810e769e"))
        assertEquals("A_b-1", NotesCliProtocol.validId("A_b-1"))
        assertEquals("123", NotesCliProtocol.validId("123"))
        // 这些全都可能来自模型给出的参数，拼进路径就是越界访问别的路由。
        // 纯数字（DMP 那种索引 ID）放过去：它不是安全问题，服务端只会回 404，由错误码去解释。
        listOf(null, "", "  ", "../other", "a/b", "a?b", "a#b", "a b", "a%0A", "a".repeat(65))
            .forEach { raw -> assertNull("不该放行：$raw", NotesCliProtocol.validId(raw)) }
    }

    @Test
    fun healthReplyNeedsBothEnvelopeAndInnerStatus() {
        assertTrue(NotesCliProtocol.isHealthy("""{"status":"success","data":{"status":"ok"}}"""))
        // 外层 success 但服务自己说不健康：仍算不在线，不能拿它去发业务请求。
        assertFalse(NotesCliProtocol.isHealthy("""{"status":"success","data":{"status":"degraded"}}"""))
        assertFalse(NotesCliProtocol.isHealthy("""{"status":"error"}"""))
        assertFalse(NotesCliProtocol.isHealthy("""{"status":"success","data":{}}"""))
        assertFalse(NotesCliProtocol.isHealthy("not json"))
        assertFalse(NotesCliProtocol.isHealthy(null))
    }

    @Test
    fun envelopeReadersTolerateJunkWithoutThrowing() {
        val body = """{"status":"success","data":{"id":"n1","title":"会议"},"meta":{"total":7}}"""
        assertEquals("success", NotesCliProtocol.rootStatus(body))
        assertEquals("会议", NotesCliProtocol.payload(body)?.getString("title"))
        assertNull(NotesCliProtocol.payload("""{"status":"success","data":"字符串"}"""))
        assertNull(NotesCliProtocol.payload("not json"))
        assertEquals("TOKEN_EXPIRED", NotesCliProtocol.serverErrorCode("""{"error":{"code":"TOKEN_EXPIRED"}}"""))
        assertNull(NotesCliProtocol.serverErrorCode("""{"status":"success"}"""))
        // `rows` 把"读不出结构"和"便签里真没有"分开：null＝没读到，空列表＝读到了、就是没有。
        // 旧的 `payloadArray` 两种都给空列表（这两行原来还把它当契约钉着），于是服务端一改版，
        // 调用方就报"没有找到便签"——那是把我们的解析失败说成用户没数据。
        val rows = NotesCliProtocol.rows("""{"data":[{"id":"a"},null,{"id":"b"}]}""")
        assertEquals(listOf("a", "b"), rows?.map { it.getString("id") })
        assertEquals(0, NotesCliProtocol.rows("""{"data":[]}""")?.size)
        assertNull(NotesCliProtocol.rows("""{"data":{"id":"a"}}"""))
        assertNull(NotesCliProtocol.rows("not json"))
        assertNull(NotesCliProtocol.rows("""{"status":"success"}"""))
        // 一整批全不是对象，同样是结构变了，不许读成"读到了但没有"。
        assertNull(NotesCliProtocol.rows("""{"data":[null,"x"]}"""))
    }

    @Test
    fun serverCodesMapToReasonsTheUserCanActOn() {
        fun code(status: Int, serverCode: String? = null) =
            NotesCliProtocol.errorCode(status, serverCode?.let { """{"error":{"code":"$it"}}""" })
        // 令牌过期与令牌无效要分开：前者是"重新复制一次"，后者是"这把令牌本来就不对"。
        assertEquals("NOTES_CLI_TOKEN_EXPIRED", code(401, "TOKEN_EXPIRED"))
        assertEquals("NOTES_CLI_TOKEN_INVALID", code(401))
        assertEquals("NOTES_CLI_SCOPE_DENIED", code(403))
        assertEquals("NOTES_CLI_FOLDER_FORBIDDEN", code(403, "FOLDER_FORBIDDEN"))
        assertEquals("NOTES_CLI_NOT_FOUND", code(404))
        assertEquals("NOTES_CLI_REJECTED", code(400))
        assertEquals("NOTES_CLI_SERVER_ERROR", code(503))
        assertEquals("NOTES_CLI_FAILED", code(302))
        listOf(
            "NOTES_CLI_TOKEN_EXPIRED", "NOTES_CLI_TOKEN_INVALID", "NOTES_CLI_SCOPE_DENIED",
            "NOTES_CLI_FOLDER_FORBIDDEN", "NOTES_CLI_NOT_FOUND", "NOTES_CLI_REJECTED",
            "NOTES_CLI_SERVER_ERROR", "NOTES_CLI_FAILED",
        ).forEach { value ->
            assertTrue("$value 得有指路的说明", NotesCliProtocol.failureMessage(value).isNotBlank())
            assertFalse("$value 不该把英文码回显给用户", NotesCliProtocol.failureMessage(value).contains(value))
        }
    }

    @Test
    fun modelFacingNoteKeepsOnlyFieldsThatExist() {
        val detail = JSONObject()
            .put("id", "n1")
            .put("title", "会议")
            .put("folder", "工作")
            .put("updated", 1_700_000_000_000L)
            .put("content", "正文".repeat(900))
            .put("snippet", "<em>会议</em>纪要")
        val note = NotesCliProtocol.note(detail, ZoneOffset.ofHours(8))
        assertEquals("n1", note.getString("note_id"))
        assertEquals("工作", note.getString("folder"))
        assertEquals(1_700_000_000_000L, note.getLong("updated_at"))
        // 给人看的这份时间固定在 +08:00，模型不必自己换算时区。
        assertEquals("2023-11-15 06:13:20 +08:00", note.getString("updated_local"))
        assertEquals("会议纪要", note.getString("snippet"))
        // 正文按单字段上限截：长度必须正好钉在上限上，不能整篇塞进结果。
        assertEquals(NotesCliProtocol.MAX_FIELD_CHARS, note.getString("content").length)

        // 列表行没有 content；空字段留着只会让模型以为正文是空的。
        val row = NotesCliProtocol.note(JSONObject().put("id", "n2").put("snippet", "<em>x</em>"), ZoneOffset.ofHours(8))
        assertFalse(row.has("content"))
        assertEquals("x", row.getString("snippet"))
        assertTrue(row.isNull("updated_at"))
        assertTrue(row.isNull("updated_local"))
        // 没有 folder 时用 parent_id 顶上，两个都没有才是 NULL。
        assertEquals("p1", NotesCliProtocol.note(JSONObject().put("id", "n3").put("parent_id", "p1"),
            ZoneOffset.ofHours(8)).getString("folder"))
    }

    @Test
    fun detailReadKeepsAtLeastAsMuchAsTheNativeSourceAndTheCreateLimit() {
        // read_note 是明确要读一条便签，上限必须和原生来源对齐（NoteOperations.read 用 24000）；
        // 列表/搜索仍然按 1500 截，否则一次搜索能把整本便签塞进上下文。
        val long = "甲".repeat(NotesCliProtocol.MAX_DETAIL_CHARS + 500)
        val detail = JSONObject().put("id", "n1").put("content", long)
        assertEquals(
            NotesCliProtocol.MAX_DETAIL_CHARS,
            NotesCliProtocol.note(detail, contentLimit = NotesCliProtocol.MAX_DETAIL_CHARS).getString("content").length,
        )
        assertEquals(NotesCliProtocol.MAX_FIELD_CHARS, NotesCliProtocol.note(detail).getString("content").length)
        // 我们允许写进去的最长正文，必须能整条读回来——否则这条工具自己建的东西自己都读不全。
        assertTrue(NotesCliProtocol.MAX_DETAIL_CHARS >= NotesCliProtocol.MAX_CONTENT_CODE_POINTS)
    }

    @Test
    fun timeFilterSortAndPagingHappenOnOurSide() {
        val undated = JSONObject().put("id", "undated").put("title", "没有时间")
        val rows = listOf(row("old", 1_000L), row("mid", 2_000L), row("new", 3_000L), undated)

        // 读不到时间的记录不参与时间命中——按"没有这个信息"处理，不按 1970 处理。
        val window = NotesCliProtocol.select(rows, 1_000L, 3_000L, "newest", 0, 10)
        assertEquals(listOf("mid", "old"), window.rows.map { it.getString("id") })
        assertFalse(window.hasMore)
        // 结束时间是开区间：正好落在边界上的那条不该出现。
        assertEquals(listOf("old"), NotesCliProtocol.select(rows, null, 2_000L, "newest", 0, 10).rows.map { it.getString("id") })
        assertEquals(listOf("new"), NotesCliProtocol.select(rows, 3_000L, null, "newest", 0, 10).rows.map { it.getString("id") })

        // 读不到时间的记录在两种排序里都排末尾：让它按 -1 参与升序，等于把"不知道"说成"这是最旧的一条"。
        assertEquals(
            listOf("old", "mid", "new", "undated"),
            NotesCliProtocol.select(rows, null, null, "oldest", 0, 10).rows.map { it.getString("id") },
        )

        val firstPage = NotesCliProtocol.select(rows, null, null, "newest", 0, 2)
        assertEquals(listOf("new", "mid"), firstPage.rows.map { it.getString("id") })
        assertTrue(firstPage.hasMore)
        val secondPage = NotesCliProtocol.select(rows, null, null, "newest", 2, 2)
        assertEquals(listOf("old", "undated"), secondPage.rows.map { it.getString("id") })
        assertFalse(secondPage.hasMore)
        // 越界偏移只给空页，不许回第一页的内容冒充。
        assertTrue(NotesCliProtocol.select(rows, null, null, "newest", 99, 10).rows.isEmpty())
    }

    @Test
    fun createTitleIsNeverEmptyAndNeverLongerThanTheServerAllows() {
        assertEquals("标题", NotesCliProtocol.titleForCreate("标题", "正文"))
        // 工具参数里 title 可省，而便签要求标题非空：拿正文第一行顶上。
        assertEquals("第一行", NotesCliProtocol.titleForCreate(null, "\n  第一行\n第二行"))
        assertEquals("第一行", NotesCliProtocol.titleForCreate("   ", "第一行\n第二行"))
        assertTrue(NotesCliProtocol.titleForCreate(null, "   ").isEmpty())

        val long = "标".repeat(NotesCliProtocol.MAX_TITLE_CODE_POINTS + 20)
        val capped = NotesCliProtocol.titleForCreate(long, "正文")
        assertEquals(NotesCliProtocol.MAX_TITLE_CODE_POINTS, capped.codePointCount(0, capped.length))
        assertEquals(long.take(NotesCliProtocol.MAX_TITLE_CODE_POINTS), capped)

        // 表情是代理对：按码点截不许把一对劈开留下半个字符。
        val truncated = NotesCliProtocol.titleForCreate("🙂".repeat(70), "正文")
        assertEquals(NotesCliProtocol.MAX_TITLE_CODE_POINTS, truncated.codePointCount(0, truncated.length))
        assertEquals(NotesCliProtocol.MAX_TITLE_CODE_POINTS * 2, truncated.length)
        assertFalse("截断处留下半个代理对", Character.isHighSurrogate(truncated.last()))
    }

    @Test
    fun tokenNeverSurvivesIntoTextWeKeep() {
        val token = "abcdefghijklmnop"
        val message = "Connect to http://127.0.0.1:18080/api/v1/notes failed: Bearer $token refused"
        val redacted = NotesCliProtocol.redact(message, token)
        assertFalse(redacted.contains(token))
        assertTrue(redacted.contains("***"))
        // 令牌没配过的机器上这段是空串：不该把整段文本吃掉，也不该把 null 变成 "null"。
        assertEquals(message, NotesCliProtocol.redact(message, ""))
        assertEquals("", NotesCliProtocol.redact(null, token))
    }

    @Test
    fun keywordHitsAlwaysComeFromTheSearchEndpoint() {
        val search = NotesCliProtocol.SearchSource.SEARCH_SCAN
        val server = NotesCliProtocol.SearchSource.SERVER_SEARCH
        val list = NotesCliProtocol.SearchSource.LIST_SCAN
        // _plain_ 条件：服务端一次就能给到这一页，不必我们自己排序。
        assertEquals(server, NotesCliProtocol.searchSource("会议", null, null, "newest", 0, 10))
        // 没有关键词才许扫列表：列表端点（§4.5）只有 id/title/folder/updated，扫它等于把关键词丢掉。
        assertEquals(list, NotesCliProtocol.searchSource(null, null, null, "newest", 0, 10))
        assertEquals(list, NotesCliProtocol.searchSource("   ", null, null, "newest", 0, 10))
        // 第 100 条之后的关键词命中只能自己切片（搜索端点没有 page 参数）。
        assertEquals(search, NotesCliProtocol.searchSource("会议", null, null, "newest", 90, 20))
    }

    /**
     * 这一族单独成一个测试：只有让它独自跑红，才能证明"15:02 装机那版会把关键词丢掉"是实测而不是推断。
     * （混在同一段里的断言，JUnit 只报第一条失败，就说不清红在哪一条了。）
     */
    @Test
    fun aKeywordNeverDegradesIntoTheTitleOnlyListScan() {
        val cases = listOf(
            "旧→新排序" to NotesCliProtocol.searchSource("会议", null, null, "oldest", 0, 10),
            "起始时间" to NotesCliProtocol.searchSource("会议", 1_000L, null, "newest", 0, 10),
            "结束时间" to NotesCliProtocol.searchSource("会议", null, 200_000L, "newest", 0, 10),
            "深翻页" to NotesCliProtocol.searchSource("会议", null, null, "newest", 500, 10),
            "时间+排序" to NotesCliProtocol.searchSource("会议", 1L, 2L, "oldest", 0, 10),
        )
        cases.forEach { (label, source) ->
            assertNotEquals(
                "带着关键词走 [$label] 绝不许落到 LIST_SCAN（列表端点没有正文和摘要可比）",
                NotesCliProtocol.SearchSource.LIST_SCAN,
                source,
            )
        }
    }

    @Test
    fun wakeUriCoversBothDomesticAndExportedPackages() {
        assertEquals(listOf("com.android.notes", "com.vivo.notes"), NotesCliProtocol.packages)
        NotesCliProtocol.packages.forEach { pkg ->
            assertTrue(NotesCliProtocol.wakeUri(pkg).startsWith("content://$pkg.cli.wake/"))
        }
        // 唤醒口令是文档里的固定字符串，不是凭据；默认端口与端口文件路径只能有这一处定义。
        assertEquals(18080, NotesCliProtocol.DEFAULT_PORT)
        assertEquals("Documents/notes-cli/notes-cli-port", NotesCliProtocol.PORT_FILE)
        assertEquals(1500, NotesCliProtocol.MAX_FIELD_CHARS)
    }

    /**
     * 截了哪一列必须自己点名：结果里 1500 字的开头和整篇正文长得一模一样，
     * 模型会把前缀当成全文（`search_notes` 一次能带回多条，这条比 read_note 更容易踩）。
     */
    @Test
    fun aClippedNoteFieldNamesItself() {
        val long = NotesCliProtocol.note(
            JSONObject()
                .put("id", "n1")
                .put("content", "长".repeat(NotesCliProtocol.MAX_FIELD_CHARS + 1))
                .put("snippet", "摘".repeat(NotesCliProtocol.MAX_FIELD_CHARS + 1)),
            ZoneOffset.ofHours(8),
        )
        val fields = long.getJSONArray("truncated_fields")
        assertEquals(listOf("content", "snippet"), (0 until fields.length()).map(fields::getString))

        val short = NotesCliProtocol.note(
            JSONObject().put("id", "n2").put("content", "不长的正文").put("snippet", "摘要"),
            ZoneOffset.ofHours(8),
        )
        assertFalse("没截的列不许报", short.has("truncated_fields"))

        // read_note 走全文上限 + 分页，分页自己会标；这里不该再叠一层静默截断。
        val detail = NotesCliProtocol.note(
            JSONObject().put("id", "n3").put("content", "甲".repeat(NotesCliProtocol.MAX_DETAIL_CHARS)),
            ZoneOffset.ofHours(8),
            contentLimit = NotesCliProtocol.MAX_DETAIL_CHARS,
        )
        assertFalse("整条读回不截就不许多报", detail.has("truncated_fields"))
    }

    private fun row(id: String, updated: Long) = JSONObject().put("id", id).put("updated", updated).put("title", id)
}
