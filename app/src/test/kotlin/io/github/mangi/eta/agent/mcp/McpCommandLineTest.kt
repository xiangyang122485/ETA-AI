package io.github.mangi.eta.agent.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置页里那一行命令行与那份环境变量表，落到子进程之前先在这里对账：
 * 切错一段参数或放过一个不合法的键名，坏的都是以后每次调用。
 */
class McpCommandLineTest {
    @Test
    fun splitsPlainArguments() {
        assertEquals(
            listOf("python3", "-m", "demo", "--verbose"),
            McpCommandLine.split("python3  -m\t demo  --verbose "),
        )
    }

    @Test
    fun quotedSegmentsStayOneArgument() {
        assertEquals(
            listOf("python3", "-m", "demo server", "-c", "print('hi there')"),
            McpCommandLine.split("python3 -m 'demo server' -c \"print('hi there')\""),
        )
    }

    @Test
    fun escapesApplyOutsideSingleQuotesOnly() {
        assertEquals(listOf("a b", "a\\b"), McpCommandLine.split("""a\ b 'a\b'"""))
    }

    @Test
    fun unbalancedQuoteIsRejected() {
        assertMessage("引号没有闭合") { McpCommandLine.split("python3 'demo") }
    }

    @Test
    fun blankCommandIsRejected() {
        assertMessage("不能为空") { McpCommandLine.split("   ") }
    }

    @Test
    fun tooManyArgumentsAreRejected() {
        assertMessage("参数过多") { McpCommandLine.split(List(65) { "a" }.joinToString(" ")) }
    }

    @Test
    fun overlongCommandIsRejected() {
        assertMessage("过长") { McpCommandLine.split("x".repeat(McpCommandLine.MAX_COMMAND_CHARS + 1)) }
    }

    @Test
    fun normalizeKeepsTheTypedLineWithoutEdgeSpaces() {
        assertEquals("python3 -m demo", McpCommandLine.normalize("  python3 -m demo  "))
    }

    @Test
    fun shellWordsProtectEverythingTheyWrap() {
        assertEquals("""'a'\''b' 'c d'""", McpCommandLine.toShellWords(listOf("a'b", "c d")))
    }

    @Test
    fun environmentLinesBecomeEntriesAndKeepInnerEqualsSigns() {
        assertEquals(
            mapOf("API_KEY" to "secret", "ENDPOINT" to "https://x/y?a=b", "MODE" to "fast"),
            McpCommandLine.parseEnvironment(
                """
                # nothing
                API_KEY=secret

                MODE = fast
                ENDPOINT=https://x/y?a=b
                """.trimIndent().replace("# nothing", ""),
            ),
        )
    }

    @Test
    fun blankEnvironmentValueDropsTheEntry() {
        assertEquals(mapOf("ONLY" to "1"), McpCommandLine.parseEnvironment("ONLY=1\nGONE="))
    }

    @Test
    fun environmentNameMustLookLikeAPosixVariable() {
        assertMessage("不合法") { McpCommandLine.parseEnvironment("1BAD=x") }
        assertMessage("不合法") { McpCommandLine.parseEnvironment("A B=x") }
        assertMessage("KEY=VALUE") { McpCommandLine.parseEnvironment("NOEQUALS") }
    }

    @Test
    fun duplicatedEnvironmentNamesAreRejected() {
        assertMessage("重复") { McpCommandLine.parseEnvironment("K=1\nK=2") }
    }

    @Test
    fun tooManyEnvironmentEntriesAreRejected() {
        val raw = (1..McpCommandLine.MAX_ENVIRONMENT_ENTRIES + 1).joinToString("\n") { "K$it=v" }
        assertMessage("条数过多") { McpCommandLine.parseEnvironment(raw) }
    }

    @Test
    fun storedEntriesRenderBackInTheOrderTheFieldWasWritten() {
        val text = McpCommandLine.toEnvironmentText(mapOf("ZED" to "1", "API_KEY" to "2"))
        assertEquals("API_KEY=2\nZED=1", text)
        assertEquals(mapOf("ZED" to "1", "API_KEY" to "2"), McpCommandLine.parseEnvironment(text))
    }

    @Test
    fun emptyTemplateValuesAreReportedBeforeLaunch() {
        // 空值在 parseEnvironment 里等于删除，启动前必须按模板把缺的键名找回来。
        val template = "GITEE_ACCESS_TOKEN=\nAPI_BASE_URL=https://example.com"
        assertEquals(
            listOf("GITEE_ACCESS_TOKEN"),
            McpCommandLine.missingTemplateValues(
                McpCommandLine.parseEnvironment("API_BASE_URL=https://example.com"),
                template,
            ),
        )
        assertTrue(
            McpCommandLine.missingTemplateValues(
                McpCommandLine.parseEnvironment("GITEE_ACCESS_TOKEN=t\nAPI_BASE_URL=https://example.com"),
                template,
            ).isEmpty(),
        )
    }

    @Test
    fun optionalTemplateValuesArePrefilledButNotRequired() {
        val template = "SDKAPPID=\nSECRETKEY="
        val optional = "SDKAPPID=\nSECRETKEY="
        assertTrue(
            McpCommandLine.missingTemplateValues(
                McpCommandLine.parseEnvironment(""),
                template,
                optional,
            ).isEmpty(),
        )
        // 未列入可选的键仍按必填处理。
        assertEquals(
            listOf("SECRETKEY"),
            McpCommandLine.missingTemplateValues(
                McpCommandLine.parseEnvironment("SDKAPPID=1400000000"),
                template,
                optional = "SDKAPPID=",
            ),
        )
    }

    private fun assertMessage(contains: String, block: () -> Unit) {
        val message = runCatching(block).exceptionOrNull()?.message
        assertTrue(
            "失败原因里看不到「$contains」：$message",
            message?.contains(contains) == true,
        )
    }
}
