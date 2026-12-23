package io.github.mangi.eta.agent.tool

import io.github.mangi.eta.data.db.EtaDatabase
import android.content.Context
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.skill.SkillIndexService
import io.github.mangi.eta.agent.skill.SkillLoader
import io.github.mangi.eta.agent.skill.SkillResourceReader
import io.github.mangi.eta.core.AgentLogger
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AgentLocalSkillResourceToolTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val openTools = mutableListOf<AgentLocalTools>()

    @Before
    fun setUp() {
        EtaDatabase.closeForTests()
        RuntimeEnvironment.getApplication().deleteDatabase("eta.db")
    }

    @After
    fun tearDown() {
        openTools.forEach { runCatching { it.close() } }
        openTools.clear()
    }

    @Test
    fun enabledSkillResourceIsReadAndTruncatedWithoutTerminalPermission() {
        val fixture = fixture()
        val fullText = "guide-" + "x".repeat(700)
        File(fixture.skillRoot, "references/guide.md").apply {
            parentFile?.mkdirs()
            writeText(fullText)
        }

        val json = execute(
            fixture,
            relativePath = "references/guide.md",
            maxChars = 512,
        )

        assertTrue(json.toString(), json.getBoolean("ok"))
        assertEquals("references/guide.md", json.getString("relativePath"))
        assertEquals(512, json.getString("text").length)
        assertEquals(fullText.length, json.getInt("totalChars"))
        assertTrue(json.getBoolean("truncated"))
    }

    @Test
    fun traversalIsRejectedByCoreResourceReader() {
        val fixture = fixture()

        val json = execute(fixture, relativePath = "../outside.txt", maxChars = 512)

        assertFalse(json.optBoolean("ok", false))
        assertEquals("INVALID_RELATIVE_PATH", json.getString("code"))
    }

    @Test
    fun pagesWalkedByNextOffsetStitchBackTheWholeResource() {
        val fixture = fixture()
        val full = buildString {
            repeat(40) { append("line-").append(it).append(": ").append("abcd".repeat(8)).append('\n') }
        }
        write(fixture, "references/guide.md", full)

        val first = execute(fixture, "references/guide.md", maxChars = 512, offset = 0)
        assertTrue(first.getBoolean("truncated"))
        assertEquals(full.length, first.getInt("totalChars"))
        assertFalse("第一页从头开始，不该报半行开头", first.has("startsMidline"))

        val stitched = StringBuilder(first.getString("text"))
        var offset = first.getInt("nextOffset")
        var pages = 1
        while (true) {
            val page = execute(fixture, "references/guide.md", maxChars = 512, offset = offset)
            assertTrue(page.toString(), page.getBoolean("ok"))
            assertEquals("两页读的必须是同一份长度的文件", full.length, page.getInt("totalChars"))
            stitched.append(page.getString("text"))
            pages++
            if (!page.getBoolean("truncated")) {
                assertFalse("最后一页不该再给游标", page.has("nextOffset"))
                break
            }
            val next = page.getInt("nextOffset")
            assertTrue("游标停在原地就是把余下内容当没了", next > offset)
            offset = next
            assertTrue("翻页翻不出尽头", pages < 40)
        }
        assertEquals("按游标翻完必须正好等于原文", full, stitched.toString())
    }

    @Test
    fun offsetPastTheEndIsEmptyPageAndAnInvalidOffsetIsRefused() {
        val fixture = fixture()
        write(fixture, "references/guide.md", "guide-" + "x".repeat(300))

        val past = execute(fixture, "references/guide.md", maxChars = 512, offset = 900_000)
        assertTrue(past.toString(), past.getBoolean("ok"))
        assertEquals(0, past.getString("text").length)
        assertFalse("越界是空页，不该谎报还有更多", past.getBoolean("truncated"))
        assertFalse("空页没有正文可看，不该报半行开头", past.has("startsMidline"))

        val negative = execute(fixture, "references/guide.md", maxChars = 512, offset = -5)
        assertFalse(
            "负 offset 被静默当成 0 等于替模型从头再读一遍：" + negative,
            negative.optBoolean("ok", false),
        )
        assertEquals(
            "负 offset 被静默当成 0 等于替模型从头再读一遍，必须拒掉",
            "INVALID_ARGUMENT",
            negative.getString("code"),
        )
    }

    @Test
    fun aPageCutInsideAnEmojiKeepsWholeCharactersAndSaysSo() {
        val fixture = fixture()
        // 511 个单格字符再接 emoji：maxChars=512 的切点正好落进第一个代理对的中间。
        val full = "x".repeat(511) + "🙂".repeat(300)
        write(fixture, "references/guide.md", full)

        val first = execute(fixture, "references/guide.md", maxChars = 512, offset = 0)
        val firstPage = first.getString("text")
        assertEquals("页尾落单高代理必须退回来，不能吐半个字", 511, firstPage.length)
        assertFalse("页尾不许留下半个代理对", firstPage.last().isHighSurrogate())
        assertEquals(full.length, first.getInt("totalChars"))
        assertEquals(511, first.getInt("nextOffset"))

        // 512 是第一个 emoji 的下半截：从这里续读，起点必须自己挪到下一个完整字符。
        val second = execute(fixture, "references/guide.md", maxChars = 512, offset = 512)
        val secondPage = second.getString("text")
        assertTrue(second.toString(), second.getBoolean("ok"))
        assertFalse("开头不能是孤立低代理", secondPage.first().isLowSurrogate())
        assertFalse("页尾不能是孤立高代理", secondPage.last().isHighSurrogate())
        assertTrue("这一页确实是从中间接上的", second.getBoolean("startsMidline"))
        assertTrue(second.getString("pageNote").isNotEmpty())

        val rest = execute(fixture, "references/guide.md", maxChars = 64_000, offset = first.getInt("nextOffset"))
        assertEquals("两头对齐后两页接起来仍是原文", full, firstPage + rest.getString("text"))
    }

    @Test
    fun skillsReadPagesTheBodyInsteadOfSilentlyCuttingTheTail() {
        val fixture = fixture()
        val body = buildString {
            repeat(30) { append("step-").append(it).append(": ").append("do-this".repeat(4)).append('\n') }
        }
        write(fixture, "SKILL.md", SKILL_HEADER + body)

        val whole = executeSkillRead(fixture, maxChars = 64_000)
        assertTrue(whole.toString(), whole.getBoolean("ok"))
        assertFalse(whole.getBoolean("bodyTruncated"))
        val fullBody = whole.getString("bodyMarkdown")
        assertTrue("一页就读完了，这一条测不出分页：$fullBody", fullBody.length > 512)
        assertTrue(fullBody.contains("step-0"))
        assertTrue(fullBody.contains("step-29"))
        assertEquals(fullBody.length, whole.getInt("bodyTotalChars"))
        assertFalse("没有续读游标时不该给", whole.has("bodyNextOffset"))

        val first = executeSkillRead(fixture, maxChars = 512)
        assertTrue("正文超一页必须自己说这是截断", first.getBoolean("bodyTruncated"))
        assertEquals(512, first.getString("bodyMarkdown").length)
        assertFalse(
            "旧的 `take + 省略号` 把省略号当正文塞回去，模型只能把它当文件本来如此",
            first.getString("bodyMarkdown").endsWith("\n..."),
        )
        assertEquals(fullBody.length, first.getInt("bodyTotalChars"))

        val stitched = StringBuilder(first.getString("bodyMarkdown"))
        var offset = first.getInt("bodyNextOffset")
        var pages = 1
        while (true) {
            val page = executeSkillRead(fixture, maxChars = 512, offset = offset)
            assertTrue(page.getBoolean("ok"))
            assertEquals("两次读必须指向同一份正文", fullBody.length, page.getInt("bodyTotalChars"))
            stitched.append(page.getString("bodyMarkdown"))
            pages++
            if (!page.getBoolean("bodyTruncated")) break
            val next = page.getInt("bodyNextOffset")
            assertTrue("游标停在原地就是把余下正文当没了", next > offset)
            offset = next
            assertTrue("翻页翻不出尽头", pages < 40)
        }
        assertEquals("按游标翻完必须正好等于整篇正文", fullBody, stitched.toString())

        val negative = executeSkillRead(fixture, maxChars = 512, offset = -1)
        assertFalse("正文读取也要拒负 offset：" + negative, negative.optBoolean("ok", false))
        assertEquals("两个技能读取工具共用同一个 offset 口子", "INVALID_ARGUMENT", negative.getString("code"))
    }

    @Test
    fun aNonNumericOffsetIsRefusedInsteadOfReadAsZero() {
        val fixture = fixture()
        write(fixture, "references/guide.md", "guide-" + "x".repeat(300))

        val json = JSONObject(
            fixture.tools.execute(
                AgentModelClient.ToolCall(
                    id = "resource-bad-offset",
                    name = "skills_read_resource",
                    argumentsJson = JSONObject()
                        .put("skillId", "resource-demo")
                        .put("relativePath", "references/guide.md")
                        .put("offset", "12 起步")
                        .toString(),
                ),
            ).content,
        )

        assertFalse("offset 是脏值时不许当成 0 从头再读：" + json, json.optBoolean("ok", false))
        assertEquals(
            "`optInt` 会把脏 offset 静默换成 0，必须走 getInt 让目录契约自己报错",
            "INVALID_ARGUMENT",
            json.getString("code"),
        )
    }

    private fun write(fixture: Fixture, relativePath: String, text: String) {
        File(fixture.skillRoot, relativePath).apply {
            parentFile?.mkdirs()
            writeText(text)
        }
    }

    private fun fixture(): Fixture {
        val context = RuntimeEnvironment.getApplication() as Context
        val skillsRoot = temporaryFolder.newFolder("skills")
        val skillRoot = File(skillsRoot, "resource-demo").also { it.mkdirs() }
        File(skillRoot, "SKILL.md").writeText(SKILL_HEADER + "# Resource demo\n")
        val indexService = SkillIndexService(context, skillsRoot)
        indexService.listSkillsForManagement(forceRefresh = true)
        val tools = AgentLocalTools(
            context = context,
            logger = NoOpLogger,
            terminalToolsEnabled = { false },
            skillIndexService = indexService,
            skillLoader = SkillLoader(skillsRoot),
            skillResourceReader = SkillResourceReader(skillsRoot),
            runAvailableSkillIds = setOf("resource-demo"),
        )
        openTools += tools
        return Fixture(skillRoot = skillRoot, tools = tools)
    }

    private fun execute(fixture: Fixture, relativePath: String, maxChars: Int, offset: Int = 0): JSONObject {
        val result = fixture.tools.execute(
            AgentModelClient.ToolCall(
                id = "resource-1",
                name = "skills_read_resource",
                argumentsJson = JSONObject()
                    .put("skillId", "resource-demo")
                    .put("relativePath", relativePath)
                    .put("maxChars", maxChars)
                    .apply { if (offset != 0) put("offset", offset) }
                    .toString(),
            ),
        )
        return JSONObject(result.content)
    }

    private fun executeSkillRead(fixture: Fixture, maxChars: Int, offset: Int = 0): JSONObject {
        val result = fixture.tools.execute(
            AgentModelClient.ToolCall(
                id = "read-1",
                name = "skills_read",
                argumentsJson = JSONObject()
                    .put("skillId", "resource-demo")
                    .put("maxChars", maxChars)
                    .apply { if (offset != 0) put("offset", offset) }
                    .toString(),
            ),
        )
        return JSONObject(result.content)
    }

    private data class Fixture(
        val skillRoot: File,
        val tools: AgentLocalTools,
    )

    private object NoOpLogger : AgentLogger {
        override fun debug(message: () -> String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String) = Unit
        override fun error(message: String, throwable: Throwable?) = Unit
    }

    private companion object {
        val SKILL_HEADER = """
            ---
            name: resource-demo
            description: Read bounded reference files in tests.
            ---

        """.trimIndent()
    }
}
