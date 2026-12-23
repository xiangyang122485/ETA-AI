package io.github.mangi.eta.ui.screens.mcp

import io.github.mangi.eta.agent.mcp.McpCustomHeaders
import io.github.mangi.eta.data.model.McpAuthorizationType
import java.util.Base64

/**
 * 表单里选定的凭证方式落成三块内容：数据库里的鉴权档与参数名、Keystore 里的值。
 *
 * 一次只保存一个主凭证；附加请求头可以与任何主凭证并存（例如 Bearer + 项目头、
 * URL 密钥 + 客户端头），运行时会把两者都带上。
 */
internal data class McpCredentialDraft(
    val authorizationType: String = McpAuthorizationType.NONE,
    val bearerToken: String = "",
    val headers: Map<String, String> = emptyMap(),
    val urlKeyParam: String = "",
    val urlKeyValue: String = "",
    val error: CredentialDraftError? = null,
) {
    val isValid: Boolean get() = error == null
}

internal sealed interface CredentialDraftError {
    data object ValueRequired : CredentialDraftError
    data object UrlKeyIncomplete : CredentialDraftError
    data object HeadersEmpty : CredentialDraftError
    data class HeadersInvalid(val message: String?) : CredentialDraftError
}

internal fun buildMcpCredentialDraft(
    method: McpCredentialMethod,
    token: String,
    headersText: String,
    urlKeyName: String,
    urlKeyValue: String,
    basicUser: String,
    basicPassword: String,
): McpCredentialDraft {
    // 请求头档本身就是凭证；其余方式里这一格是可选的附加头。
    if (method == McpCredentialMethod.HEADERS) {
        return runCatching { McpCustomHeaders.parse(headersText) }.fold(
            onSuccess = { headers ->
                if (headers.isEmpty()) {
                    McpCredentialDraft(error = CredentialDraftError.HeadersEmpty)
                } else {
                    McpCredentialDraft(
                        authorizationType = McpAuthorizationType.CUSTOM_HEADERS,
                        headers = headers,
                    )
                }
            },
            onFailure = { failure ->
                McpCredentialDraft(error = CredentialDraftError.HeadersInvalid(failure.message))
            },
        )
    }
    val extraHeaders = if (headersText.isBlank()) {
        emptyMap()
    } else {
        runCatching { McpCustomHeaders.parse(headersText) }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                return McpCredentialDraft(error = CredentialDraftError.HeadersInvalid(failure.message))
            },
        )
    }
    return when (method) {
        McpCredentialMethod.NONE -> McpCredentialDraft(headers = extraHeaders)

        McpCredentialMethod.BEARER -> token.trim().takeIf { it.isNotEmpty() }?.let { value ->
            McpCredentialDraft(
                authorizationType = McpAuthorizationType.BEARER,
                bearerToken = value,
                headers = extraHeaders,
            )
        } ?: McpCredentialDraft(error = CredentialDraftError.ValueRequired)

        McpCredentialMethod.URL_KEY -> {
            val name = urlKeyName.trim()
            val value = urlKeyValue.trim()
            if (name.isEmpty() || value.isEmpty()) {
                McpCredentialDraft(error = CredentialDraftError.UrlKeyIncomplete)
            } else {
                McpCredentialDraft(
                    authorizationType = McpAuthorizationType.URL_KEY,
                    urlKeyParam = name,
                    urlKeyValue = value,
                    headers = extraHeaders,
                )
            }
        }

        McpCredentialMethod.BASIC -> {
            val user = basicUser.trim()
            if (user.isEmpty()) {
                McpCredentialDraft(error = CredentialDraftError.ValueRequired)
            } else {
                McpCredentialDraft(
                    authorizationType = McpAuthorizationType.CUSTOM_HEADERS,
                    headers = extraHeaders + mapOf("Authorization" to basicHeader(user, basicPassword)),
                )
            }
        }

        // 登录要等用户去浏览器完成，凭据在添加流程里拿到；这里只定档。
        McpCredentialMethod.OAUTH -> McpCredentialDraft(
            authorizationType = McpAuthorizationType.OAUTH2,
            headers = extraHeaders,
        )

        McpCredentialMethod.HEADERS -> error("headers handled above")
    }
}

/** 目录条目落到表单时默认选中的方式；有请求头模板的按模板填，其余按令牌。 */
internal fun credentialMethodFor(
    auth: McpConnectorAuth,
    hasHeaderTemplate: Boolean,
): McpCredentialMethod = when (auth) {
    McpConnectorAuth.BEARER -> McpCredentialMethod.BEARER
    McpConnectorAuth.HEADERS -> McpCredentialMethod.HEADERS
    McpConnectorAuth.URL_KEY -> McpCredentialMethod.URL_KEY
    McpConnectorAuth.PUBLIC, McpConnectorAuth.MANUAL, McpConnectorAuth.COMMAND,
    McpConnectorAuth.CLOUD_DRIVE -> McpCredentialMethod.NONE
    // 自定义条目没有推荐档，从「无认证」起步，用户在方式下拉里自选。
    McpConnectorAuth.CUSTOM -> McpCredentialMethod.NONE
    McpConnectorAuth.OAUTH ->
        if (hasHeaderTemplate) McpCredentialMethod.HEADERS else McpCredentialMethod.BEARER
}

internal fun basicHeader(user: String, password: String): String =
    "Basic " + Base64.getEncoder()
        .encodeToString("$user:$password".toByteArray(Charsets.UTF_8))
