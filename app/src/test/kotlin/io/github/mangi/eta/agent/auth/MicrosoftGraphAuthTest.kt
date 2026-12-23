package io.github.mangi.eta.agent.auth

import io.github.mangi.eta.agent.mcp.McpOAuthCredential
import io.github.mangi.eta.agent.mcp.McpOAuthException
import io.github.mangi.eta.agent.runtime.AgentRunController
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class MicrosoftGraphAuthTest {

    private val controller = AgentRunController()

    @Test
    fun deviceCodePrefersCompleteVerificationUri() {
        val http = FakeHttp()
        http.deviceCodeHandler = {
            response(
                200,
                """
                {"device_code":"dc","user_code":"ABC-123","verification_uri":"https://microsoft.com/devicelogin",
                 "verification_uri_complete":"https://microsoft.com/devicelogin?code=ABC-123",
                 "expires_in":900,"interval":5}
                """.trimIndent(),
            )
        }
        val device = MicrosoftGraphAuth.startDeviceCode(controller, http)
        assertEquals("dc", device.deviceCode)
        assertEquals("ABC-123", device.userCode)
        assertEquals("https://microsoft.com/devicelogin?code=ABC-123", device.verificationUri)
        assertEquals(900L, device.expiresInSeconds)
        assertEquals(5L, device.intervalSeconds)
        assertEquals(MicrosoftGraphAuth.CLIENT_ID, http.deviceForm?.get("client_id"))
        assertEquals(MicrosoftGraphAuth.SCOPE, http.deviceForm?.get("scope"))
    }

    @Test
    fun deviceCodeRejectsIncompleteResponse() {
        val http = FakeHttp()
        http.deviceCodeHandler = { response(200, """{"device_code":"dc"}""") }
        val failure = expectMcpOAuth { MicrosoftGraphAuth.startDeviceCode(controller, http) }
        assertEquals("oauth_invalid_response", failure.code)
        assertTrue(failure.message.contains("不完整"))
    }

    @Test
    fun pollingWaitsUntilUserApproves() {
        val http = FakeHttp()
        val waits = mutableListOf<Long>()
        var calls = 0
        http.tokenHandler = {
            calls += 1
            if (calls == 1) {
                response(400, """{"error":"authorization_pending"}""")
            } else {
                response(
                    200,
                    """{"access_token":"access","refresh_token":"refresh","expires_in":3600,"token_type":"Bearer"}""",
                )
            }
        }
        val device = MicrosoftGraphAuth.startDeviceCode(controller, http)
        val credential = MicrosoftGraphAuth.pollForToken(
            device,
            controller,
            http,
            waitMillis = { waits += it },
        )
        assertEquals("access", credential.accessToken)
        assertEquals("refresh", credential.refreshToken)
        assertEquals(MicrosoftGraphAuth.TOKEN_ENDPOINT, credential.tokenEndpoint)
        assertEquals(MicrosoftGraphAuth.GRAPH_RESOURCE, credential.resource)
        assertEquals(MicrosoftGraphAuth.CLIENT_ID, credential.clientId)
        assertEquals("none", credential.tokenEndpointAuthMethod)
        assertNotNull(credential.expiresAt)
        assertTrue(credential.isFresh())
        assertEquals(listOf(5_000L, 5_000L), waits)
    }

    @Test
    fun slowDownIncreasesPollingInterval() {
        val http = FakeHttp()
        val waits = mutableListOf<Long>()
        var calls = 0
        http.tokenHandler = {
            calls += 1
            when (calls) {
                1 -> response(400, """{"error":"slow_down"}""")
                2 -> response(400, """{"error":"authorization_pending"}""")
                else -> response(200, """{"access_token":"a","refresh_token":"r","expires_in":60}""")
            }
        }
        val device = MicrosoftGraphAuth.startDeviceCode(controller, http)
        MicrosoftGraphAuth.pollForToken(device, controller, http, waitMillis = { waits += it })
        assertEquals(listOf(5_000L, 10_000L, 10_000L), waits)
    }

    @Test
    fun pollingReportsExpiredAndDenied() {
        val http = FakeHttp()
        http.tokenHandler = { response(400, """{"error":"expired_token"}""") }
        var device = MicrosoftGraphAuth.startDeviceCode(controller, http)
        var failure = expectMcpOAuth {
            MicrosoftGraphAuth.pollForToken(device, controller, http, waitMillis = {})
        }
        assertEquals("oauth_login_expired", failure.code)

        http.tokenHandler = { response(400, """{"error":"access_denied"}""") }
        device = MicrosoftGraphAuth.startDeviceCode(controller, http)
        failure = expectMcpOAuth {
            MicrosoftGraphAuth.pollForToken(device, controller, http, waitMillis = {})
        }
        assertEquals("oauth_access_denied", failure.code)
    }

    @Test
    fun pollingStopsWhenClockPassesExpiry() {
        val http = FakeHttp()
        http.tokenHandler = { response(400, """{"error":"authorization_pending"}""") }
        val device = MicrosoftGraphAuth.startDeviceCode(controller, http)
            .copy(expiresInSeconds = 1, intervalSeconds = 1)
        var now = 0L
        val failure = expectMcpOAuth {
            MicrosoftGraphAuth.pollForToken(
                device,
                controller,
                http,
                waitMillis = {},
                nowNanos = {
                    now += 1_000_000_000L
                    now
                },
            )
        }
        assertEquals("oauth_login_expired", failure.code)
    }

    @Test
    fun refreshKeepsPreviousRefreshTokenWhenServerOmitsIt() {
        val http = FakeHttp()
        http.tokenHandler = {
            response(200, """{"access_token":"new-access","expires_in":1800}""")
        }
        val previous = credential(
            accessToken = "old-access",
            refreshToken = "keep-me",
            expiresAt = System.currentTimeMillis() - 1_000L,
        )
        val refreshed = MicrosoftGraphAuth.refresh(previous, controller, http)
        assertEquals("new-access", refreshed.accessToken)
        assertEquals("keep-me", refreshed.refreshToken)
        assertEquals(previous.clientId, refreshed.clientId)
        assertEquals(previous.scope, refreshed.scope)
        assertTrue(refreshed.isFresh())
        assertEquals("refresh_token", http.tokenForm?.get("grant_type"))
        assertEquals("keep-me", http.tokenForm?.get("refresh_token"))
    }

    @Test
    fun refreshReportsExpiredSession() {
        val http = FakeHttp()
        http.tokenHandler = { response(400, """{"error":"invalid_grant"}""") }
        val failure = expectMcpOAuth {
            MicrosoftGraphAuth.refresh(
                credential("a", "r", System.currentTimeMillis() - 1_000L),
                controller,
                http,
            )
        }
        assertEquals("oauth_session_expired", failure.code)
    }

    @Test
    fun accountFallsBackToUserPrincipalName() {
        val http = FakeHttp()
        http.getHandler = { _, _ ->
            response(
                200,
                """{"displayName":"Eta","mail":"","userPrincipalName":"eta@outlook.com"}""",
            )
        }
        val account = MicrosoftGraphAuth.fetchAccount("token", controller, http)
        assertEquals("eta@outlook.com", account.address)
        assertEquals("Eta", account.displayName)
    }

    private fun expectMcpOAuth(block: () -> Unit): McpOAuthException {
        try {
            block()
        } catch (failure: McpOAuthException) {
            return failure
        }
        fail("应当抛出 McpOAuthException")
        error("unreachable")
    }

    private fun response(status: Int, json: String) = OAuthHttpResponse(status, JSONObject(json))

    private fun credential(accessToken: String, refreshToken: String, expiresAt: Long) =
        McpOAuthCredential(
            accessToken = accessToken,
            refreshToken = refreshToken,
            expiresAt = expiresAt,
            clientId = MicrosoftGraphAuth.CLIENT_ID,
            clientSecret = null,
            tokenEndpoint = MicrosoftGraphAuth.TOKEN_ENDPOINT,
            authorizationEndpoint = "https://microsoft.com/devicelogin",
            issuer = MicrosoftGraphAuth.ISSUER,
            scope = MicrosoftGraphAuth.SCOPE,
            resource = MicrosoftGraphAuth.GRAPH_RESOURCE,
            tokenEndpointAuthMethod = "none",
        )

    private class FakeHttp : MicrosoftAuthHttp {
        var deviceCodeHandler: () -> OAuthHttpResponse = { deviceResponse() }
        var tokenHandler: () -> OAuthHttpResponse = { response(200, "{}") }
        var getHandler: (String, String) -> OAuthHttpResponse = { _, _ -> response(200, "{}") }
        var deviceForm: Map<String, String>? = null
        var tokenForm: Map<String, String>? = null

        override fun postForm(
            url: String,
            form: Map<String, String>,
            controller: AgentRunController,
        ): OAuthHttpResponse = if (url == MicrosoftGraphAuth.DEVICE_CODE_ENDPOINT) {
            deviceForm = form
            deviceCodeHandler()
        } else {
            tokenForm = form
            tokenHandler()
        }

        override fun get(
            url: String,
            bearerToken: String,
            controller: AgentRunController,
        ): OAuthHttpResponse = getHandler(url, bearerToken)

        private companion object {
            fun deviceResponse() = OAuthHttpResponse(
                200,
                JSONObject(
                    """
                    {"device_code":"dc","user_code":"ABC-123","verification_uri":"https://microsoft.com/devicelogin",
                     "expires_in":900,"interval":5}
                    """.trimIndent(),
                ),
            )

            fun response(status: Int, json: String) = OAuthHttpResponse(status, JSONObject(json))
        }
    }
}
