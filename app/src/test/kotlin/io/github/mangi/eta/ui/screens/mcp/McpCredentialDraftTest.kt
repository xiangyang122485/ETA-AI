package io.github.mangi.eta.ui.screens.mcp

import io.github.mangi.eta.data.model.McpAuthorizationType
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class McpCredentialDraftTest {

    @Test
    fun bearerTokenIsTrimmedAndStoredAsBearer() {
        val draft = draft(McpCredentialMethod.BEARER, token = "  sk-demo  ")
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.BEARER, draft.authorizationType)
        assertEquals("sk-demo", draft.bearerToken)
        assertTrue(draft.headers.isEmpty())
    }

    @Test
    fun blankBearerIsRejected() {
        val draft = draft(McpCredentialMethod.BEARER, token = "   ")
        assertEquals(CredentialDraftError.ValueRequired, draft.error)
    }

    @Test
    fun headersTextBecomesCustomHeadersOnly() {
        val draft = draft(
            McpCredentialMethod.HEADERS,
            headersText = "Authorization: Bearer abc\nX-Trace: 1",
        )
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.CUSTOM_HEADERS, draft.authorizationType)
        assertEquals("Bearer abc", draft.headers["Authorization"])
        assertEquals("1", draft.headers["X-Trace"])
        assertTrue(draft.bearerToken.isEmpty())
    }

    @Test
    fun emptyHeadersAreRejectedInsteadOfSilentlyBecomingNoAuth() {
        assertEquals(
            CredentialDraftError.HeadersEmpty,
            draft(McpCredentialMethod.HEADERS, headersText = "  \n ").error,
        )
    }

    @Test
    fun reservedHeadersAreRefused() {
        val draft = draft(McpCredentialMethod.HEADERS, headersText = "Host: example.com")
        assertTrue(draft.error is CredentialDraftError.HeadersInvalid)
    }

    @Test
    fun urlKeyNeedsBothNameAndValue() {
        val ok = draft(McpCredentialMethod.URL_KEY, urlKeyName = " ak ", urlKeyValue = " secret ")
        assertTrue(ok.isValid)
        assertEquals(McpAuthorizationType.URL_KEY, ok.authorizationType)
        assertEquals("ak", ok.urlKeyParam)
        assertEquals("secret", ok.urlKeyValue)

        assertEquals(
            CredentialDraftError.UrlKeyIncomplete,
            draft(McpCredentialMethod.URL_KEY, urlKeyName = "ak", urlKeyValue = " ").error,
        )
        assertEquals(
            CredentialDraftError.UrlKeyIncomplete,
            draft(McpCredentialMethod.URL_KEY, urlKeyName = " ", urlKeyValue = "secret").error,
        )
    }

    @Test
    fun basicAuthBecomesAuthorizationHeader() {
        val draft = draft(
            McpCredentialMethod.BASIC,
            basicUser = " user ",
            basicPassword = "p@ss",
        )
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.CUSTOM_HEADERS, draft.authorizationType)
        val expected = "Basic " + Base64.getEncoder()
            .encodeToString("user:p@ss".toByteArray(Charsets.UTF_8))
        assertEquals(expected, draft.headers["Authorization"])
    }

    @Test
    fun basicAuthRequiresUsername() {
        assertEquals(
            CredentialDraftError.ValueRequired,
            draft(McpCredentialMethod.BASIC, basicUser = "  ", basicPassword = "x").error,
        )
    }

    @Test
    fun noneCarriesNothing() {
        val draft = draft(McpCredentialMethod.NONE)
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.NONE, draft.authorizationType)
        assertNull(draft.error)
        assertTrue(draft.bearerToken.isEmpty() && draft.headers.isEmpty())
    }

    @Test
    fun catalogAuthMapsToTheMatchingFormMethod() {
        assertEquals(McpCredentialMethod.BEARER, credentialMethodFor(McpConnectorAuth.BEARER, false))
        assertEquals(McpCredentialMethod.HEADERS, credentialMethodFor(McpConnectorAuth.HEADERS, false))
        assertEquals(McpCredentialMethod.URL_KEY, credentialMethodFor(McpConnectorAuth.URL_KEY, false))
        assertEquals(McpCredentialMethod.NONE, credentialMethodFor(McpConnectorAuth.PUBLIC, true))
        assertEquals(McpCredentialMethod.NONE, credentialMethodFor(McpConnectorAuth.COMMAND, true))
        assertEquals(McpCredentialMethod.NONE, credentialMethodFor(McpConnectorAuth.MANUAL, true))
        // 浏览器登录失败后沿用模板头；没有模板就只能让用户贴令牌。
        assertEquals(McpCredentialMethod.HEADERS, credentialMethodFor(McpConnectorAuth.OAUTH, true))
        assertEquals(McpCredentialMethod.BEARER, credentialMethodFor(McpConnectorAuth.OAUTH, false))
        // 自定义条目没有推荐档，从「无认证」起步，方式由用户自选。
        assertEquals(McpCredentialMethod.NONE, credentialMethodFor(McpConnectorAuth.CUSTOM, true))
        assertEquals(McpCredentialMethod.NONE, credentialMethodFor(McpConnectorAuth.CUSTOM, false))
    }

    @Test
    fun bearerCanCarryExtraHeadersAlongsideTheToken() {
        val draft = draft(
            McpCredentialMethod.BEARER,
            token = "sk-demo",
            headersText = "X-Project: eta",
        )
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.BEARER, draft.authorizationType)
        assertEquals("eta", draft.headers["X-Project"])
    }

    @Test
    fun urlKeyCanCarryExtraHeadersAlongsideTheKey() {
        val draft = draft(
            McpCredentialMethod.URL_KEY,
            urlKeyName = "key",
            urlKeyValue = "secret",
            headersText = "X-Client: eta",
        )
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.URL_KEY, draft.authorizationType)
        assertEquals("eta", draft.headers["X-Client"])
    }

    @Test
    fun basicCanCarryExtraHeadersAlongsideTheAuthorizationHeader() {
        val draft = draft(
            McpCredentialMethod.BASIC,
            basicUser = "user",
            basicPassword = "p@ss",
            headersText = "X-Client: eta",
        )
        assertTrue(draft.isValid)
        assertTrue(draft.headers.keys.containsAll(setOf("Authorization", "X-Client")))
    }

    @Test
    fun noneStillAllowsPlainExtraHeaders() {
        val draft = draft(McpCredentialMethod.NONE, headersText = "X-Client: eta")
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.NONE, draft.authorizationType)
        assertEquals("eta", draft.headers["X-Client"])
    }

    @Test
    fun oauthOnlyMarksTheModeAndKeepsExtraHeaders() {
        val draft = draft(McpCredentialMethod.OAUTH, headersText = "X-Client: eta")
        assertTrue(draft.isValid)
        assertEquals(McpAuthorizationType.OAUTH2, draft.authorizationType)
        assertEquals("eta", draft.headers["X-Client"])
        assertTrue(draft.bearerToken.isEmpty())
    }

    @Test
    fun brokenExtraHeadersAreRejectedInsteadOfDropped() {
        val draft = draft(
            McpCredentialMethod.BEARER,
            token = "sk-demo",
            headersText = "not-a-header-line",
        )
        assertTrue(draft.error is CredentialDraftError.HeadersInvalid)
    }

    private fun draft(
        method: McpCredentialMethod,
        token: String = "",
        headersText: String = "",
        urlKeyName: String = "",
        urlKeyValue: String = "",
        basicUser: String = "",
        basicPassword: String = "",
    ): McpCredentialDraft = buildMcpCredentialDraft(
        method = method,
        token = token,
        headersText = headersText,
        urlKeyName = urlKeyName,
        urlKeyValue = urlKeyValue,
        basicUser = basicUser,
        basicPassword = basicPassword,
    )
}
