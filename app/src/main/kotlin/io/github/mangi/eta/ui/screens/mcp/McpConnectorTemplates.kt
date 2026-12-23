package io.github.mangi.eta.ui.screens.mcp

import androidx.annotation.StringRes
import io.github.mangi.eta.R

/**
 * 连接器模板：只预填地址、请求头名与帮助文案，连接本身仍走通用 HTTP MCP。
 *
 * 三家的凭证形态不同（腾讯文档原始 Authorization、飞书 X-Lark-MCP-*、企业微信授权 URL），
 * 这里不替用户保存任何值，空着的头值由用户自己填。
 */
internal data class McpConnectorTemplate(
    val id: String,
    @StringRes val nameRes: Int,
    val url: String,
    val headersText: String,
    @StringRes val hintRes: Int?,
)

internal object McpConnectorTemplates {
    const val CUSTOM_ID = "custom"

    /** 飞书官方文档列出的通用与云文档工具；不带头就发现不到任何工具。 */
    internal val FEISHU_ALLOWED_TOOLS = listOf(
        "search-user",
        "get-user",
        "fetch-file",
        "search-doc",
        "create-doc",
        "fetch-doc",
        "update-doc",
        "list-docs",
        "get-comments",
        "add-comments",
    ).joinToString(",")

    val CUSTOM = McpConnectorTemplate(
        id = CUSTOM_ID,
        nameRes = R.string.mcp_connector_custom,
        url = "",
        headersText = "",
        hintRes = null,
    )

    val TENCENT_DOCS = McpConnectorTemplate(
        id = "tencent_docs",
        nameRes = R.string.mcp_connector_tencent_docs,
        url = "https://docs.qq.com/openapi/mcp",
        headersText = "Authorization: ",
        hintRes = R.string.mcp_connector_hint_tencent_docs,
    )

    val FEISHU = McpConnectorTemplate(
        id = "feishu",
        nameRes = R.string.mcp_connector_feishu,
        url = "https://mcp.feishu.cn/mcp",
        headersText = "X-Lark-MCP-UAT: \n" +
            "X-Lark-MCP-Allowed-Tools: " + FEISHU_ALLOWED_TOOLS,
        hintRes = R.string.mcp_connector_hint_feishu,
    )

    val WECOM = McpConnectorTemplate(
        id = "wecom",
        nameRes = R.string.mcp_connector_wecom,
        url = "",
        headersText = "",
        hintRes = R.string.mcp_connector_hint_wecom,
    )

    /** GitHub Copilot MCP 只认个人访问令牌，Bearer 由运行时补，模板不预填头。 */
    val GITHUB = McpConnectorTemplate(
        id = "github",
        nameRes = R.string.mcp_catalog_name_github,
        url = "https://api.githubcopilot.com/mcp/",
        headersText = "",
        hintRes = R.string.mcp_catalog_hint_github,
    )

    val SLACK = McpConnectorTemplate(
        id = "slack",
        nameRes = R.string.mcp_catalog_name_slack,
        url = "https://mcp.slack.com/mcp",
        headersText = "",
        hintRes = R.string.mcp_catalog_hint_slack,
    )

    val TIANYANCHA = McpConnectorTemplate(
        id = "tianyancha",
        nameRes = R.string.mcp_catalog_name_tianyancha,
        url = "https://mcp.tianyancha.com/mcp",
        headersText = "Authorization: ",
        hintRes = R.string.mcp_catalog_hint_tianyancha,
    )

    val JUHE = McpConnectorTemplate(
        id = "juhe",
        nameRes = R.string.mcp_catalog_name_juhe,
        url = "https://mcp.juhe.cn/mcp",
        headersText = "Authorization: Bearer ",
        hintRes = R.string.mcp_catalog_hint_juhe,
    )

    val WENJUAN = McpConnectorTemplate(
        id = "wenjuan",
        nameRes = R.string.mcp_catalog_name_wenjuan,
        url = "https://mcp.wenjuan.com",
        headersText = "API-Key: ",
        hintRes = R.string.mcp_catalog_hint_wenjuan,
    )

    val TUNIU = McpConnectorTemplate(
        id = "tuniu",
        nameRes = R.string.mcp_catalog_name_tuniu,
        url = "https://openapi.tuniu.cn/mcp/hotel",
        headersText = "apiKey: ",
        hintRes = R.string.mcp_catalog_hint_tuniu,
    )

    val WPS365 = McpConnectorTemplate(
        id = "wps365",
        nameRes = R.string.mcp_catalog_name_wps365,
        url = "https://openapi.wps.cn/mcp/v2/kso-yundoc/message",
        headersText = "Authorization: Bearer ",
        hintRes = R.string.mcp_catalog_hint_wps365,
    )

    val FEISHU_PROJECT = McpConnectorTemplate(
        id = "feishu_project",
        nameRes = R.string.mcp_catalog_name_feishu_project,
        url = "https://project.feishu.cn/mcp_server/v1",
        headersText = "X-Mcp-Token: ",
        hintRes = R.string.mcp_catalog_hint_feishu_project,
    )

    val TENCENT_WEBSEARCH = McpConnectorTemplate(
        id = "tencent_websearch",
        nameRes = R.string.mcp_catalog_name_tencent_websearch,
        url = "https://agent.html5.qq.com/prosearch/sse",
        headersText = "TENCENTCLOUD_SECRET_ID: \nTENCENTCLOUD_SECRET_KEY: \nsource: tx_cloud_user",
        hintRes = R.string.mcp_catalog_hint_tencent_websearch,
    )

    val MODAO = McpConnectorTemplate(
        id = "modao",
        nameRes = R.string.mcp_catalog_name_modao,
        url = "https://modao.cc/agent-py/ai/mcp",
        headersText = "modao-token: ",
        hintRes = R.string.mcp_catalog_hint_modao,
    )

    val ALL = listOf(CUSTOM, TENCENT_DOCS, FEISHU, WECOM, GITHUB, SLACK, TIANYANCHA, JUHE, WENJUAN, TUNIU, WPS365, FEISHU_PROJECT, TENCENT_WEBSEARCH, MODAO)

    fun byId(id: String?): McpConnectorTemplate =
        ALL.firstOrNull { it.id == id } ?: CUSTOM
}
