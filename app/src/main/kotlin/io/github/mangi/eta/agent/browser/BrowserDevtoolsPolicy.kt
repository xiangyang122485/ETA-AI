package io.github.mangi.eta.agent.browser

import java.net.URI

/**
 * 浏览器底层能力的硬边界：凭据隔离与网络出口。
 *
 * 这些拒绝**不看审批档位**——用户授权也不能放开。凭据（密码、验证码、Cookie、Web Storage、
 * 访问令牌）既不能读也不能写；登录、改密、绑定与验证码只能由用户本人在浏览器界面上完成。
 * 脚本也不直接开网络通道，需要接口数据时走 `request` 动作，它带着单独的审批与脱敏。
 */
internal object BrowserDevtoolsPolicy {
    private val CREDENTIAL_TOKENS = Regex(
        "(?i)\\b(?:cookie|localstorage|sessionstorage|indexeddb|caches|credentials?|authorization|bearer|" +
            "set-cookie|password|passwd|pwd|autofill|autocomplete|one[-_]?time[-_]?code|otp|csrf|xsrf|" +
            "access_token|refresh_token|id_token|sessionid|jsessionid|api_key|apikey|x-api-key|" +
            "client_secret|private_key|secret)\\b",
    )

    private val NETWORK_TOKENS = Regex(
        "(?i)(?:\\bfetch\\s*\\(|\\bXMLHttpRequest\\b|\\bsendBeacon\\b|\\bWebSocket\\b|\\bEventSource\\b)",
    )

    private val DYNAMIC_CODE_TOKENS = Regex("(?i)(?:\\beval\\s*\\(|\\bFunction\\s*\\()")

    /** 请求体、URL 与类型里出现这些字段名，就按"代理想提交凭据"处理。 */
    private val SECRET_FIELDS = Regex(
        "(?i)(?:password|passwd|pwd|authorization|proxy-authorization|cookie|set-cookie|" +
            "access_token|refresh_token|id_token|token|sessionid|jsessionid|api_key|apikey|x-api-key|" +
            "client_secret|private_key|csrf|xsrf|one[-_]?time[-_]?code|otp)",
    )

    fun expressionReason(expression: String): String? {
        val text = expression.trim()
        if (text.isEmpty()) return null
        if (CREDENTIAL_TOKENS.containsMatchIn(text)) {
            return "凭据隔离：密码、验证码、Cookie、Web Storage、凭据管理接口与访问令牌既不能读取也不能写入。" +
                "登录、改密与账号安全只能由用户本人操作；用户授权也不解除这条限制。"
        }
        if (NETWORK_TOKENS.containsMatchIn(text)) {
            return "脚本不能直接发起网络请求（fetch、XMLHttpRequest、WebSocket 等）。" +
                "需要接口数据时改用 request 动作：它会单独请求用户授权，并对响应中的凭据字段脱敏。"
        }
        if (DYNAMIC_CODE_TOKENS.containsMatchIn(text)) {
            return "脚本里不能再嵌套 eval 或 Function 动态拼代码，这会让凭据隔离失去检查点；请把要执行的代码直接写进 expression。"
        }
        return null
    }

    fun requestReason(method: String, url: String, body: String, contentType: String): String? {
        val target = url.trim()
        if (target.isEmpty()) return "request 需要 url。"
        if (target.startsWith("javascript:", ignoreCase = true) ||
            target.startsWith("file:", ignoreCase = true) ||
            target.startsWith("content:", ignoreCase = true) ||
            target.startsWith("data:", ignoreCase = true)
        ) {
            return "页面请求只支持 http 与 https。"
        }
        if ("://" in target) {
            val uri = runCatching { URI(target) }.getOrNull() ?: return "url 无法解析。"
            val scheme = uri.scheme?.lowercase()
            if (scheme != "http" && scheme != "https") return "页面请求只支持 http 与 https。"
            if (!uri.userInfo.isNullOrBlank()) {
                return "URL 里不能内嵌用户名或密码；凭据不能由代理提交。"
            }
        }
        if (SECRET_FIELDS.containsMatchIn(target)) {
            return "请求 URL 里出现了凭据字段（如 password、token、cookie）；这类内容不能由代理提交，" +
                "登录与账号安全操作请交给用户本人。"
        }
        if (SECRET_FIELDS.containsMatchIn(body)) {
            return "请求体里出现了凭据字段（如 password、token、secret）；这类内容不能由代理提交，" +
                "改密、绑定与验证码请交给用户本人。"
        }
        if (SECRET_FIELDS.containsMatchIn(contentType)) {
            return "content_type 不应包含凭据字段。"
        }
        if (method !in setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")) {
            return "method 无效。"
        }
        return null
    }

    /**
     * 下载直链只放行 http/https（外加页面内的 `blob:`）。
     *
     * 这里刻意不拦签名参数（`token`、`sig`、`Expires` 这类）：签名媒体地址是内容地址，
     * 不是账号凭据，拦下来等于"能看见却不能下"。但密码、会话、授权头这类字段仍然拒绝，
     * 并且调用方不该把它们写进回包——真实地址只在宿主内部解析，模型只拿 media_id。
     */
    fun downloadReason(url: String): String? {
        val target = url.trim()
        if (target.isEmpty()) return "download 需要 url。"
        if (target.startsWith("blob:", ignoreCase = true)) return null
        val uri = runCatching { URI(target) }.getOrNull() ?: return "url 无法解析。"
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return "只能下载 http 或 https 地址。"
        if (!uri.userInfo.isNullOrBlank()) {
            return "URL 里不能内嵌用户名或密码；凭据不能由代理提交。"
        }
        if (DOWNLOAD_SECRET_FIELDS.containsMatchIn(target)) {
            return "URL 里出现了密码、会话或授权字段。请改用 media 返回的 media_id，让宿主自己解析地址。"
        }
        return null
    }

    /** 与请求策略共用"凭据"口径，但放过签名媒体地址常见的 `token`、`sig`、`Expires`。 */
    private val DOWNLOAD_SECRET_FIELDS = Regex(
        "(?i)\\b(?:password|passwd|pwd|authorization|cookie|set-cookie|sessionid|jsessionid|" +
            "access_token|refresh_token|id_token|api_key|apikey|x-api-key|client_secret|private_key|csrf|xsrf)\\b",
    )
}
