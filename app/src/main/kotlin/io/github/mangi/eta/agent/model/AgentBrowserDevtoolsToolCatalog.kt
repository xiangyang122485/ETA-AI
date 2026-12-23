package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 内置浏览器面向模型的结构化控制接口：不止调试，也承担查询、操作与同源请求。
 *
 * 与 `browser_use` 分开，是因为它交回的是结构化数据、接受的是选择器与动作，不需要模型先看截图再猜坐标。
 * 人类这一侧仍然只看浏览器 UI。
 */
internal object AgentBrowserDevtoolsToolCatalog {
    const val TOOL_NAME = "browser_devtools"

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = TOOL_NAME,
                description = "Structured access to Eta's offscreen browser; no screenshots or coordinates needed." +
                    "console: recent logs/errors; filter level, resume since_id, limit 20 (max 50), clear history." +
                    "network: fetch/XHR records; filter URL, method, errors, since_id; optionally include resource timings." +
                    "network_body reads a retained text body by record id (latest 20, max 8 KB each); binary/media/>1 MB bodies are skipped or marked truncated." +
                    "dom returns selector outerHTML (default document root, max_chars 4000–8000); query returns matching tags, text, attributes, position, visibility and enabled state (30, max 50). Results include returned, total and more; use query for structure/forms." +
                    "act performs click/type/select/submit/focus by selector and text; it dispatches script events and may not count as human input. Use touch for one real host-generated down/move/up on a visible selector (scroll first); touch cannot type." +
                    "eval runs page JavaScript, awaits Promises by default and returns a bounded JSON-safe value; each call requires approval." +
                    "request makes one HTTP(S) request in page login state and requires approval; same-origin may use login, cross-origin only credentials=omit. Credential-bearing URL/body/content_type is rejected." +
                    "Never read, write or expose passwords, verification codes, cookies, tokens or keys, even with login or approval. Sensitive fields are masked and credential-input writes rejected; the user handles login, password changes, 2FA and recovery. Never access others' systems/data without authorization or bypass access controls; approval cannot waive these limits." +
                    "media lists downloadable network/resource/video/audio/Blob items with masked URLs; HLS/DASH manifests are downloadable, segments are not." +
                    "download accepts media_id (preferred; signed URL stays out of model context) or URL and saves to Download/Eta. Blob writes are chunked; HLS/DASH use a background merge and return download_id. Live streams run to end/stop; DASH remux failures save audio separately; DRM errors explicitly; HTTP(S) uses system downloader; segments are not merged." +
                    "download_status reports progress/result/error (and separate audio path); download_cancel stops by id and keeps partial files. Hooks capture page-load fetch/XHR; iframes are out of scope. Use browser_use for visual judgement/upload, touch instead of guessed coordinates." ,
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put(
                                "action",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "The single action to run.")
                                    .put(
                                        "enum",
                                        JSONArray()
                                            .put("console")
                                            .put("network")
                                            .put("network_body")
                                            .put("dom")
                                            .put("query")
                                            .put("act")
                                            .put("touch")
                                            .put("request")
                                            .put("eval")
                                            .put("media")
                                            .put("download")
                                            .put("download_status")
                                            .put("download_cancel"),
                                    ),
                            )
                            .put(
                                "level",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("all").put("error").put("warn").put("info").put("log").put("debug"))
                                    .put("description", "console only: filter to one level; default all."),
                            )
                            .put(
                                "since_id",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Return only records newer than this id: pass the last value from the previous result to resume without duplicates."),
                            )
                            .put(
                                "limit",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "Max items returned by console, network, query or media; default 20 (30 for query and media), range 1 to 50; more=true when exceeded."),
                            )
                            .put(
                                "clear",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "console: whether to clear history after this batch; default false."),
                            )
                            .put(
                                "url_contains",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "network: keep only records whose URL contains this text (case-insensitive)."),
                            )
                            .put(
                                "method",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "network: keep only this HTTP method; request uses it as the request method, default GET."),
                            )
                            .put(
                                "only_errors",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "network: keep only failed records (error or status >= 400); default false."),
                            )
                            .put(
                                "include_resources",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "network: whether to attach resource load timings from performance (scripts, styles, images and so on); default false."),
                            )
                            .put(
                                "id",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "network_body: id of the request whose stored body to read."),
                            )
                            .put(
                                "selector",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "CSS selector for dom, query, act or touch; dom omits it to use the whole document root."),
                            )
                            .put(
                                "max_chars",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "dom: max characters of the returned outerHTML, default 4000, range 200 to 8000."),
                            )
                            .put(
                                "operation",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("click").put("type").put("select").put("submit").put("focus"))
                                    .put("description", "act: operation to run; select and type take the option or input text in text."),
                            )
                            .put(
                                "text",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "act: text for type or select; password and credential inputs reject writes."),
                            )
                            .put(
                                "submit",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "act: whether type submits the enclosing form after input; default false."),
                            )
                            .put(
                                "url",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "request: target URL, or the direct download URL for download; http or https only (download also accepts in-page blob:)."),
                            )
                            .put(
                                "media_id",
                                JSONObject()
                                    .put("type", "integer")
                                    .put("description", "download: media id to download, from media results; takes precedence over url."),
                            )
                            .put(
                                "download_id",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "download_status or download_cancel: task id from the download receipt."),
                            )
                            .put(
                                "filename",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "download: file name to save as, inferred from the media name or URL when omitted; a missing extension is filled in from the MIME type."),
                            )
                            .put(
                                "body",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "request: request body, max 8000 characters; rejected when credential fields appear."),
                            )
                            .put(
                                "content_type",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "request: Content-Type, e.g. application/json; unset when empty."),
                            )
                            .put(
                                "credentials",
                                JSONObject()
                                    .put("type", "string")
                                    .put("enum", JSONArray().put("omit").put("same-origin").put("include"))
                                    .put("description", "request: whether to send the login state, default same-origin; cross-origin requests allow omit only."),
                            )
                            .put(
                                "expression",
                                JSONObject()
                                    .put("type", "string")
                                    .put("description", "eval: JavaScript to run in the page, max 8000 characters; the result is returned as a JSON-safe copy."),
                            )
                            .put(
                                "await_promise",
                                JSONObject()
                                    .put("type", "boolean")
                                    .put("description", "eval: whether to await a Promise returned by the expression, default true; pass false to read only the synchronous value."),
                            ),
                    )
                    .put("required", JSONArray().put("action")),
            ),
        )
    }
}
