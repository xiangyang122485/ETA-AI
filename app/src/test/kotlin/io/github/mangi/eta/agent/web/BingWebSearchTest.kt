package io.github.mangi.eta.agent.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BingWebSearchTest {

    @Test
    fun parsesRssItemsAndStripsHtmlFromDescriptions() {
        val rss = """
            <?xml version="1.0" encoding="utf-8"?>
            <rss version="2.0"><channel>
              <item>
                <title>Eta 搜索增强</title>
                <link>https://example.test/eta</link>
                <description>&lt;p&gt;中文摘要 &amp; 说明&lt;/p&gt;</description>
              </item>
              <item>
                <title>Second</title>
                <link>https://example.test/second</link>
                <description>plain</description>
              </item>
            </channel></rss>
        """.trimIndent()
        val page = BingWebSearch.parseRss(rss, "https://www.bing.com/search?q=x&format=rss", 5)
        assertEquals("bing", page.provider)
        assertEquals(2, page.results.size)
        assertEquals("Eta 搜索增强", page.results[0].title)
        assertEquals("https://example.test/eta", page.results[0].url)
        assertEquals("中文摘要 & 说明", page.results[0].snippet)
    }

    @Test
    fun parsesHtmlResultBlocks() {
        val html = """
            <html><body><ol id="b_results">
              <li class="b_algo"><h2><a href="https://example.test/a">标题 A</a></h2>
                <div class="b_caption"><p>摘要 A</p></div></li>
              <li class="b_algo"><h2><a href="https://example.test/b">标题 B</a></h2>
                <div class="b_caption"><p>摘要 B</p></div></li>
            </ol></body></html>
        """.trimIndent()
        val page = BingWebSearch.parseHtml(html, "https://www.bing.com/search?q=x", 5)
        assertEquals(2, page.results.size)
        assertEquals("https://example.test/a", page.results[0].url)
        assertEquals("摘要 B", page.results[1].snippet)
    }

    @Test
    fun captchaPageIsNotAnEmptyResultList() {
        val error = assertThrows(WebSearchException::class.java) {
            BingWebSearch.parseHtml(
                "<html><head><title>Captcha</title></head><body><form id='b_captcha'></form></body></html>",
                "https://www.bing.com/search?q=x",
                5,
            )
        }
        assertEquals("SEARCH_CHALLENGE", error.code)
    }

    @Test
    fun rejectsNonBingResponseHost() {
        val error = assertThrows(WebSearchException::class.java) {
            BingWebSearch.parseRss("<rss></rss>", "https://evil.test/search", 5)
        }
        assertTrue(error.code == "SEARCH_PARSE_FAILED")
    }
}
