package io.github.mangi.eta.ui.screens.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpKeyValueFieldsTest {

    @Test
    fun environmentParsesOnePairPerLine() {
        val fields = McpKeyValueFields.parseEnvironment(
            "TAVILY_API_KEY=tvly-123\n\n  BASE_URL = https://example.com  \r\n",
        )

        assertEquals(
            listOf(
                McpKeyValueField("TAVILY_API_KEY", "tvly-123"),
                McpKeyValueField("BASE_URL", "https://example.com"),
            ),
            fields,
        )
    }

    @Test
    fun environmentKeepsFirstSeparatorAndRestOfValue() {
        val fields = McpKeyValueFields.parseEnvironment("FLAGS=a=b=c")

        assertEquals(listOf(McpKeyValueField("FLAGS", "a=b=c")), fields)
    }

    @Test
    fun headersKeepColonInsideValue() {
        val fields = McpKeyValueFields.parseHeaders("Authorization:Bearer abc\nX-Origin: https://a.b")

        assertEquals(
            listOf(
                McpKeyValueField("Authorization", "Bearer abc"),
                McpKeyValueField("X-Origin", "https://a.b"),
            ),
            fields,
        )
    }

    @Test
    fun lineWithoutSeparatorBecomesEmptyValuedKey() {
        assertEquals(
            listOf(McpKeyValueField("API_KEY", "")),
            McpKeyValueFields.parseEnvironment("API_KEY"),
        )
    }

    @Test
    fun composeRoundTripsParsedText() {
        val text = "TAVILY_API_KEY=tvly-123\nBASE_URL=https://example.com"

        assertEquals(
            text,
            McpKeyValueFields.compose(
                McpKeyValueFields.parseEnvironment(text),
                McpKeyValueFields.ENVIRONMENT_SEPARATOR,
            ),
        )
    }

    @Test
    fun composeDropsNamelessRowsAndTrims() {
        val composed = McpKeyValueFields.compose(
            listOf(
                McpKeyValueField(" API_KEY ", " secret "),
                McpKeyValueField("   ", "orphan"),
                McpKeyValueField("EMPTY", ""),
            ),
            McpKeyValueFields.ENVIRONMENT_SEPARATOR,
        )

        assertEquals("API_KEY=secret\nEMPTY=", composed)
    }

    @Test
    fun composeHeadersUsesColonSpaceAndKeepsValueColons() {
        val composed = McpKeyValueFields.compose(
            listOf(McpKeyValueField("X-Origin", "https://a.b")),
            McpKeyValueFields.HEADER_SEPARATOR,
        )

        assertEquals("X-Origin: https://a.b", composed)
    }

    @Test
    fun secretHeadersAreMasked() {
        val separator = McpKeyValueFields.HEADER_SEPARATOR

        assertTrue(McpKeyValueFields.isSecretKey("Authorization", separator))
        assertTrue(McpKeyValueFields.isSecretKey("cookie", separator))
        assertTrue(McpKeyValueFields.isSecretKey("X-Api-Key", separator))
        assertFalse(McpKeyValueFields.isSecretKey("X-Client-Version", separator))
        assertFalse(McpKeyValueFields.isSecretKey("", separator))
    }

    @Test
    fun secretEnvironmentKeysAreMasked() {
        val separator = McpKeyValueFields.ENVIRONMENT_SEPARATOR

        assertTrue(McpKeyValueFields.isSecretKey("TAVILY_API_KEY", separator))
        assertTrue(McpKeyValueFields.isSecretKey("access_token", separator))
        assertTrue(McpKeyValueFields.isSecretKey("DB_PASSWORD", separator))
        assertFalse(McpKeyValueFields.isSecretKey("BASE_URL", separator))
        assertFalse(McpKeyValueFields.isSecretKey("Authorization", separator))
    }
}
