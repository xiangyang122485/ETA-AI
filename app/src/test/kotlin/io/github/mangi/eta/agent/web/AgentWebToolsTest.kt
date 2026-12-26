package io.github.mangi.eta.agent.web

import io.github.mangi.eta.core.DeviceLocalTime
import io.github.mangi.eta.data.model.CustomWebFetchConfig
import io.github.mangi.eta.data.model.CustomWebSearchConfig
import io.github.mangi.eta.data.model.WebHttpMethod
import io.github.mangi.eta.data.model.WebToolBackend
import io.github.mangi.eta.plugin.PluginWebFetchResult
import io.github.mangi.eta.plugin.PluginWebSearchResult
import io.github.mangi.eta.plugin.WebFetchProviderContribution
import io.github.mangi.eta.plugin.WebSearchProviderContribution
import java.time.Instant
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWebToolsTest {
    @Test fun cachedPagesShareTheSameSnapshotWithoutAnotherRequest() {
        val source = "第一行\n" + "a".repeat(998) + "😀" + "正文".repeat(900)
        WebFixtureServer { WebFixtureResponse(body = source.toByteArray()) }.use { server ->
            tools().use { tools ->
                val first = call(tools, "fetch_url", JSONObject().put("url", server.url()).put("max_chars", 1000))
                assertTrue(first.toString(), first.getBoolean("ok"))
                val id = first.getString("document_id")
                val content = StringBuilder(first.getString("text"))
                var page = first
                while (page.getBoolean("has_more")) {
                    page = call(tools, "fetch_url", JSONObject().put("document_id", id).put("offset_chars", page.getInt("next_offset_chars")).put("max_chars", 1000))
                    assertTrue(page.toString(), page.getBoolean("ok"))
                    assertEquals(first.getString("retrieved_at"), page.getString("retrieved_at"))
                    content.append(page.getString("text"))
                }
                assertEquals(source, content.toString())
                assertEquals(1, server.requests.size)
                assertFalse(page.getBoolean("source_truncated"))
            }
        }
    }

    /**
     * #148：`retrieved_at` 是模型判断"这份网页有多新"的唯一依据。给它 UTC 的 ISO 就得自己加时区，
     * 而同一轮里设备各列都是本地写法——两种口径混在一轮里最容易讲错时刻。
     */
    @Test fun theFetchStampIsWrittenInTheLocalShapeThatReadsBackToTheClock() {
        WebFixtureServer { WebFixtureResponse(body = "正文".toByteArray()) }.use { server ->
            tools().use { tools ->
                assertLocalStamp(
                    call(tools, "fetch_url", JSONObject().put("url", server.url())).getString("retrieved_at"),
                    "fetch_url 的 retrieved_at",
                )
            }
        }
    }

    /** 搜索和读取两条出口各自印一次时刻，就得各自钉一次——只改一条时另一条仍然是对的，最容易漏。 */
    @Test fun theSearchStampUsesTheSameLocalShapeAsTheFetchStamp() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/custom/search" -> JSONObject().put(
                    "data",
                    JSONObject().put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("headline", "搜索结果标题")
                                .put("link", "https://example.test/item")
                                .put("desc", "搜索结果摘要"),
                        ),
                    ),
                ).toString()
                else -> JSONObject().put("data", JSONObject().put("markdown", "自定义正文").put("page_title", "自定义标题")).toString()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json").body(body.toResponseBody()).build()
        }).build()
        val config = WebToolsRuntimeConfig(
            searchBackend = WebToolBackend.CUSTOM,
            fetchBackend = WebToolBackend.CUSTOM,
            customSearch = CustomWebSearchConfig(
                url = "https://search.example.test/custom/search",
                resultsPath = "data.items",
                titleField = "headline",
                urlField = "link",
                snippetField = "desc",
            ),
            customFetch = CustomWebFetchConfig(
                url = "https://fetch.example.test/custom/fetch",
                contentField = "data.markdown",
                titleField = "data.page_title",
            ),
        )
        AgentWebTools(
            WebHttpTransport(client),
            runtimeConfig = { config },
            now = { Instant.parse("2026-10-05T08:00:00Z") },
        ).use { tools ->
            assertLocalStamp(
                call(tools, "web_search", JSONObject().put("query", "example")).getString("retrieved_at"),
                "web_search 的 retrieved_at",
            )
            assertLocalStamp(
                call(tools, "fetch_url", JSONObject().put("url", "https://example.test/target")).getString("retrieved_at"),
                "自定义 fetch_url 的 retrieved_at",
            )
        }
    }

    @Test fun pluginSearchProviderTakesOverCoreWebSearch() {
        var receivedQuery = ""
        var receivedLimit = 0
        val contribution = WebSearchProviderContribution("brave", "Brave Search") { request, _ ->
            receivedQuery = request.query
            receivedLimit = request.maxResults
            listOf(
                PluginWebSearchResult(
                    title = "插件结果标题",
                    url = "https://example.test/plugin-result",
                    snippet = "插件返回的摘要",
                    siteName = "Example",
                ),
                PluginWebSearchResult(
                    title = "超出的结果",
                    url = "https://example.test/extra",
                    snippet = "不应返回给模型",
                ),
            )
        }
        val config = WebToolsRuntimeConfig(searchPluginKey = "demo/brave")
        AgentWebTools(
            WebHttpTransport(OkHttpClient()),
            runtimeConfig = { config },
            pluginSearchProvider = { key -> if (key == "demo/brave") "demo" to contribution else null },
            now = { Instant.parse("2026-10-05T08:00:00Z") },
        ).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", "eta plugin").put("max_results", 1))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("plugin:demo/brave", result.getString("provider"))
            assertEquals("plugin://demo/brave", result.getString("search_url"))
            assertEquals("plugin", result.getString("scope"))
            assertEquals(1, result.getInt("count"))
            assertTrue(result.getBoolean("truncated"))
            assertEquals("插件结果标题", result.getJSONArray("results").getJSONObject(0).getString("title"))
            assertEquals("eta plugin", receivedQuery)
            assertEquals(1, receivedLimit)
        }
    }

    @Test fun failedPluginSearchFallsBackToConfiguredSearchAndReportsReason() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = JSONObject().put(
                "results",
                JSONArray().put(
                    JSONObject()
                        .put("title", "回退结果")
                        .put("url", "https://example.test/fallback")
                        .put("snippet", "来自内置配置的搜索"),
                ),
            ).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json").body(body.toResponseBody()).build()
        }).build()
        val failing = WebSearchProviderContribution("brave", "Brave Search") { _, _ ->
            throw WebSearchException("SEARCH_RATE_LIMITED", "plugin upstream limited")
        }
        val config = WebToolsRuntimeConfig(
            searchBackend = WebToolBackend.DEEPSEEK,
            searchPluginKey = "demo/brave",
            deepSeekBaseUrl = "https://api.deepseek.com",
            deepSeekApiKey = "sk-deepseek-test",
        )
        AgentWebTools(
            WebHttpTransport(client),
            runtimeConfig = { config },
            pluginSearchProvider = { key -> if (key == "demo/brave") "demo" to failing else null },
        ).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", "fallback").put("max_results", 3))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("deepseek", result.getString("provider"))
            assertEquals("plugin:demo/brave", result.getString("fallback_from"))
            assertTrue(result.getString("fallback_reason"), result.getString("fallback_reason").contains("SEARCH_RATE_LIMITED"))
            assertEquals("回退结果", result.getJSONArray("results").getJSONObject(0).getString("title"))
        }
    }

    @Test fun pluginFetchProviderTakesOverCoreFetchUrl() {
        var receivedUrl = ""
        val contribution = WebFetchProviderContribution("reader", "Reader") { request, _ ->
            receivedUrl = request.url
            PluginWebFetchResult(
                finalUrl = "https://example.test/canonical",
                title = "插件读取标题",
                content = "# 插件读取正文\n\n[来源](https://example.test/source)",
                contentType = "text/markdown",
            )
        }
        val config = WebToolsRuntimeConfig(fetchPluginKey = "demo/reader")
        AgentWebTools(
            WebHttpTransport(OkHttpClient()),
            runtimeConfig = { config },
            pluginFetchProvider = { key -> if (key == "demo/reader") "demo" to contribution else null },
            now = { Instant.parse("2026-10-05T08:00:00Z") },
        ).use { tools ->
            val result = call(tools, "fetch_url", JSONObject().put("url", "https://example.test/page"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("plugin:demo/reader", result.getString("provider"))
            assertEquals("https://example.test/page", result.getString("requested_url"))
            assertEquals("https://example.test/canonical", result.getString("final_url"))
            assertEquals("插件读取标题", result.getString("title"))
            assertEquals("markdown", result.getString("format"))
            assertTrue(result.getString("text").contains("插件读取正文"))
            assertEquals("https://example.test/page", receivedUrl)
        }
    }

    @Test fun failedPluginFetchFallsBackToConfiguredFetchAndReportsReason() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = JSONObject().put(
                "data",
                JSONObject()
                    .put("markdown", "回退读取正文")
                    .put("page_title", "回退读取标题"),
            ).toString()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json").body(body.toResponseBody()).build()
        }).build()
        val failing = WebFetchProviderContribution("reader", "Reader") { _, _ ->
            throw WebSearchException("WEB_FETCH_PLUGIN_FAILED", "plugin reader failed")
        }
        val config = WebToolsRuntimeConfig(
            fetchBackend = WebToolBackend.CUSTOM,
            fetchPluginKey = "demo/reader",
            customFetch = CustomWebFetchConfig(
                url = "https://fetch.example.test/custom/fetch",
                contentField = "data.markdown",
                titleField = "data.page_title",
            ),
        )
        AgentWebTools(
            WebHttpTransport(client),
            runtimeConfig = { config },
            pluginFetchProvider = { key -> if (key == "demo/reader") "demo" to failing else null },
        ).use { tools ->
            val result = call(tools, "fetch_url", JSONObject().put("url", "https://example.test/page"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("custom", result.getString("provider"))
            assertEquals("plugin:demo/reader", result.getString("fallback_from"))
            assertTrue(result.getString("fallback_reason"), result.getString("fallback_reason").contains("WEB_FETCH_PLUGIN_FAILED"))
            assertEquals("回退读取标题", result.getString("title"))
            assertTrue(result.getString("text").contains("回退读取正文"))
        }
    }

    private fun assertLocalStamp(stamp: String, label: String) {
        assertTrue(
            "$label 要写成家门的写法（日期与时间之间是空格、偏移跟在秒后面），别在同一个结果里留两种口径：$stamp",
            LOCAL_STAMP.matches(stamp),
        )
        assertEquals(
            "$label 换算回来必须正好是注入的那个时刻，否则模型报出去的「新鲜到」就是假的：$stamp",
            Instant.parse("2026-10-05T08:00:00Z"),
            DeviceLocalTime.parse(stamp),
        )
    }

    private companion object {
        val LOCAL_STAMP = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2} [+-]\d{2}:\d{2}""")
    }

    @Test fun snapshotIdsExpireAcrossRunsAndAfterEviction() {
        WebFixtureServer { WebFixtureResponse(body = "text".toByteArray()) }.use { server ->
            tools().use { tools ->
                val first = call(tools, "fetch_url", JSONObject().put("url", server.url("/0"))).getString("document_id")
                repeat(4) { call(tools, "fetch_url", JSONObject().put("url", server.url("/${it + 1}"))) }
                assertEquals("WEB_DOCUMENT_EXPIRED", call(tools, "fetch_url", JSONObject().put("document_id", first)).getString("code"))
                tools().use { other -> assertEquals("WEB_DOCUMENT_EXPIRED", call(other, "fetch_url", JSONObject().put("document_id", first)).getString("code")) }
            }
        }
    }

    @Test fun failedInitialPageDoesNotEvictAUsableSnapshot() {
        WebFixtureServer { WebFixtureResponse(body = "text".toByteArray()) }.use { server ->
            tools().use { tools ->
                val first = call(tools, "fetch_url", JSONObject().put("url", server.url("/0"))).getString("document_id")
                repeat(3) { call(tools, "fetch_url", JSONObject().put("url", server.url("/${it + 1}"))) }
                val invalid = call(tools, "fetch_url", JSONObject().put("url", server.url("/invalid")).put("offset_chars", 100))
                assertEquals("INVALID_CONTENT_RANGE", invalid.getString("code"))
                assertTrue(call(tools, "fetch_url", JSONObject().put("document_id", first)).getBoolean("ok"))
            }
        }
    }

    @Test fun linksCrossingPageBoundariesRemainAvailableOnBothPages() {
        val content = "x".repeat(985) + " https://example.test/long/source " + "tail".repeat(100)
        WebFixtureServer { WebFixtureResponse(body = content.toByteArray()) }.use { server ->
            tools().use { tools ->
                val first = call(tools, "fetch_url", JSONObject().put("url", server.url()).put("max_chars", 1000))
                val second = call(tools, "fetch_url", JSONObject().put("document_id", first.getString("document_id"))
                    .put("offset_chars", first.getInt("next_offset_chars")).put("max_chars", 1000))
                assertEquals("https://example.test/long/source", first.getJSONArray("links").getJSONObject(0).getString("url"))
                assertEquals("https://example.test/long/source", second.getJSONArray("links").getJSONObject(0).getString("url"))
            }
        }
    }

    @Test fun numberedHtmlReferenceSplitAcrossPagesKeepsItsTarget() {
        val html = "<main>" + "x".repeat(994) + "<a href='/source'>link</a></main>"
        WebFixtureServer { WebFixtureResponse(headers = mapOf("Content-Type" to "text/html"), body = html.toByteArray()) }.use { server ->
            tools().use { tools ->
                val first = call(tools, "fetch_url", JSONObject().put("url", server.url()).put("max_chars", 1000))
                assertTrue(first.getString("text").endsWith("["))
                val second = call(tools, "fetch_url", JSONObject().put("document_id", first.getString("document_id"))
                    .put("offset_chars", first.getInt("next_offset_chars")).put("max_chars", 1000))
                assertTrue(second.getString("text").startsWith("1]"))
                assertEquals(server.url("/source"), first.getJSONArray("links").getJSONObject(0).getString("url"))
                assertEquals(server.url("/source"), second.getJSONArray("links").getJSONObject(0).getString("url"))
            }
        }
    }

    @Test fun htmlReturnsNumberedSourcesAndSeparatesSourceLossFromPagination() {
        WebFixtureServer { WebFixtureResponse(headers = mapOf("Content-Type" to "text/html"), body = "<title>标题</title><main>正文<a href='/source'>来源</a></main>".toByteArray()) }.use { server ->
            tools().use { tools ->
                val result = call(tools, "fetch_url", JSONObject().put("url", server.url()))
                assertEquals("标题", result.getString("title"))
                assertTrue(result.getString("text").contains("[1]"))
                assertEquals(server.url("/source"), result.getJSONArray("links").getJSONObject(0).getString("url"))
                assertEquals("untrusted_web_content", result.getString("source_role"))
                assertFalse(result.getBoolean("has_more"))
            }
        }
    }

    @Test fun challengeAndHttpErrorsCannotLookLikeEmptySuccessfulSearch() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(202).message("Accepted")
                .body("<form id='challenge-form'></form>".toResponseBody()).build()
        }).build()
        AgentWebTools(WebHttpTransport(client)).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", "example"))
            assertFalse(result.getBoolean("ok"))
            assertEquals("SEARCH_CHALLENGE", result.getString("code"))
        }
    }

    @Test fun englishSearchFallsBackToBingWhenPrimaryEngineFails() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            when {
                request.url.host.endsWith("duckduckgo.com") ->
                    builder.code(503).message("Busy").body("busy".toResponseBody())
                request.url.host.endsWith("bing.com") && request.url.queryParameter("format") == "rss" ->
                    builder.header("Content-Type", "application/rss+xml")
                        .body("<rss version='2.0'><channel></channel></rss>".toResponseBody())
                else ->
                    builder.header("Content-Type", "text/html")
                        .body(
                            ("<ol><li class='b_algo'><h2><a href='https://example.test/bing'>Bing 结果</a></h2>" +
                                "<div class='b_caption'><p>Bing 摘要</p></div></li></ol>").toResponseBody(),
                        )
            }.build()
        }).build()
        AgentWebTools(WebHttpTransport(client)).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", "eta search"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("bing", result.getString("provider"))
            assertEquals("duckduckgo_html", result.getString("fallback_from"))
            assertEquals(2, result.getJSONArray("engines_tried").length())
            assertEquals("https://example.test/bing", result.getJSONArray("results").getJSONObject(0).getString("url"))
        }
    }

    @Test fun successfulSearchReturnsSourcesWithoutOpeningSharedBrowser() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/html")
                .body("<div id='links'><div class='web-result'><h2><a class='result__a' href='https://example.test/page'>来源</a></h2><div class='result__snippet'>摘要</div></div></div>".toResponseBody()).build()
        }).build()
        AgentWebTools(WebHttpTransport(client)).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", "example"))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("duckduckgo_html", result.getString("provider"))
            assertEquals("first_page", result.getString("scope"))
            assertEquals("https://example.test/page", result.getJSONArray("results").getJSONObject(0).getString("url"))
        }
    }

    @Test fun invalidParametersAndClosedToolsHaveStableErrors() {
        val tools = tools()
        assertEquals("INVALID_ARGUMENT", call(tools, "fetch_url", JSONObject().put("url", "https://example.test").put("document_id", "id")).getString("code"))
        tools.close()
        assertEquals("WEB_CANCELLED", call(tools, "fetch_url", JSONObject().put("url", "https://example.test")).getString("code"))
    }

    @Test fun deepSeekSearchSendsBearerAndReturnsSummaryMetadata() {
        var capturedAuth: String? = null
        var capturedPath: String? = null
        var capturedBody: JSONObject? = null
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            capturedAuth = request.header("Authorization")
            capturedPath = request.url.encodedPath
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            capturedBody = JSONObject(buffer.readUtf8())
            val responseJson = JSONObject().put(
                "results",
                JSONArray().put(
                    JSONObject()
                        .put("rerank_score", 2.4)
                        .put("title", "DeepSeek Search 指南")
                        .put("url", "https://api-docs.deepseek.com/zh-cn/guides/search/")
                        .put("snippet", "短摘要")
                        .put("summary", "长摘要：Search 和 Fetch 接口为 Agent 提供实时网页内容。")
                        .put("content", "")
                        .put("site_name", "DeepSeek Docs")
                        .put("date", "2026-10-17T00:00:00Z")
                        .put("authority", 3),
                ),
            )
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body(responseJson.toString().toResponseBody()).build()
        }).build()
        val config = WebToolsRuntimeConfig(
            searchBackend = WebToolBackend.DEEPSEEK,
            deepSeekBaseUrl = "https://api.deepseek.com",
            deepSeekApiKey = "sk-deepseek-test",
        )
        val longQuery = "DeepSeek ".repeat(20)
        AgentWebTools(WebHttpTransport(client), runtimeConfig = { config }).use { tools ->
            val result = call(tools, "web_search", JSONObject().put("query", longQuery).put("max_results", 5))
            assertTrue(result.toString(), result.getBoolean("ok"))
            assertEquals("deepseek", result.getString("provider"))
            assertEquals("Bearer sk-deepseek-test", capturedAuth)
            assertEquals("/v1/tools/search", capturedPath)
            assertEquals(128, capturedBody?.getString("query")?.length)
            assertEquals(5, capturedBody?.getInt("count"))
            assertTrue(result.getBoolean("truncated"))
            val item = result.getJSONArray("results").getJSONObject(0)
            assertEquals("DeepSeek Search 指南", item.getString("title"))
            assertEquals("短摘要", item.getString("snippet"))
            assertEquals("长摘要：Search 和 Fetch 接口为 Agent 提供实时网页内容。", item.getString("summary"))
            assertEquals("DeepSeek Docs", item.getString("site_name"))
            assertEquals(3, item.getInt("authority"))
        }
    }

    @Test fun deepSeekFetchCachesMarkdownAndFallsBackToLocalWhenRemoteFails() {
        var remoteCalls = 0
        var localCalls = 0
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            if (request.url.host == "api.deepseek.com") {
                remoteCalls++
                if (remoteCalls == 1) {
                    val json = JSONObject()
                        .put("title", "远端标题")
                        .put("content", "# 标题\n\n" + "正文段落 ".repeat(300) + "https://example.test/ref")
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .header("Content-Type", "application/json")
                        .body(json.toString().toResponseBody()).build()
                } else {
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body("{}".toResponseBody()).build()
                }
            } else {
                localCalls++
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", "text/html; charset=utf-8")
                    .body("<title>本地回退标题</title><main>本地静态正文</main>".toResponseBody()).build()
            }
        }).build()
        val config = WebToolsRuntimeConfig(
            fetchBackend = WebToolBackend.DEEPSEEK,
            deepSeekBaseUrl = "https://api.deepseek.com/v1",
            deepSeekApiKey = "sk-deepseek-test",
        )
        AgentWebTools(WebHttpTransport(client), runtimeConfig = { config }).use { tools ->
            val first = call(tools, "fetch_url", JSONObject().put("url", "https://example.test/doc1").put("max_chars", 1000))
            assertTrue(first.toString(), first.getBoolean("ok"))
            assertEquals("deepseek", first.getString("provider"))
            assertEquals("远端标题", first.getString("title"))
            assertEquals("markdown", first.getString("format"))
            assertTrue(first.getBoolean("has_more"))
            val secondPage = call(
                tools,
                "fetch_url",
                JSONObject()
                    .put("document_id", first.getString("document_id"))
                    .put("offset_chars", first.getInt("next_offset_chars"))
                    .put("max_chars", 1000),
            )
            assertTrue(secondPage.getBoolean("ok"))
            assertEquals(1, remoteCalls)
            assertEquals(0, localCalls)

            val fallback = call(tools, "fetch_url", JSONObject().put("url", "https://example.test/doc2"))
            assertTrue(fallback.toString(), fallback.getBoolean("ok"))
            assertEquals("builtin_local", fallback.getString("provider"))
            assertEquals("deepseek", fallback.getString("fallback_from"))
            assertEquals("本地回退标题", fallback.getString("title"))
            assertTrue(fallback.getString("text").contains("本地静态正文"))
            assertEquals(2, remoteCalls)
            assertEquals(1, localCalls)
        }
    }

    @Test fun customSearchAndFetchMapConfiguredJsonPaths() {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/custom/search" -> JSONObject().put(
                    "data",
                    JSONObject().put(
                        "items",
                        JSONArray().put(
                            JSONObject()
                                .put("headline", "自定义搜索标题")
                                .put("link", "https://example.test/item")
                                .put("desc", "自定义搜索摘要"),
                        ),
                    ),
                ).toString()
                "/custom/fetch" -> JSONObject().put(
                    "data",
                    JSONObject()
                        .put("page_title", "自定义读取标题")
                        .put("markdown", "自定义抓取正文内容"),
                ).toString()
                else -> error("unexpected path: ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "application/json")
                .body(body.toResponseBody()).build()
        }).build()
        val config = WebToolsRuntimeConfig(
            searchBackend = WebToolBackend.CUSTOM,
            fetchBackend = WebToolBackend.CUSTOM,
            customSearch = CustomWebSearchConfig(
                method = WebHttpMethod.POST,
                url = "https://search.example.test/custom/search",
                resultsPath = "data.items",
                titleField = "headline",
                urlField = "link",
                snippetField = "desc",
            ),
            customFetch = CustomWebFetchConfig(
                method = WebHttpMethod.POST,
                url = "https://fetch.example.test/custom/fetch",
                contentField = "data.markdown",
                titleField = "data.page_title",
            ),
        )
        AgentWebTools(WebHttpTransport(client), runtimeConfig = { config }).use { tools ->
            val search = call(tools, "web_search", JSONObject().put("query", "测试 \"引号\""))
            assertTrue(search.toString(), search.getBoolean("ok"))
            assertEquals("custom", search.getString("provider"))
            assertEquals("自定义搜索标题", search.getJSONArray("results").getJSONObject(0).getString("title"))

            val fetch = call(tools, "fetch_url", JSONObject().put("url", "https://example.test/target"))
            assertTrue(fetch.toString(), fetch.getBoolean("ok"))
            assertEquals("custom", fetch.getString("provider"))
            assertEquals("自定义读取标题", fetch.getString("title"))
            assertEquals("自定义抓取正文内容", fetch.getString("text"))
        }
    }

    private fun tools() = AgentWebTools(WebHttpTransport(OkHttpClient()), now = { Instant.parse("2026-10-05T08:00:00Z") })
    private fun call(tools: AgentWebTools, name: String, args: JSONObject): JSONObject = JSONObject(tools.execute(name, args))
}
