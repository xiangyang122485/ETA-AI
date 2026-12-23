package io.github.mangi.eta.agent.model

import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.model.catalog.AgentToolSchema

/**
 * 云盘的五条工具：账号、列目录、取下载地址、加离线任务、看离线任务。
 *
 * 两家都走官方开放平台，不碰网页 Cookie；工具只在对应云盘连上后才发布（见 AgentToolCapabilities）。
 * 上传没有放进这一批：115 的分片要 STS 加区间签名、123 要分片预签名，两家都没有可用的凭据在本机验证，
 * 与其给模型一条注定失败的入口，不如先不给。
 */
internal object AgentCloudDriveToolCatalog {
    val names: Set<String> = setOf(
        "cloud_drive_account",
        "cloud_drive_list",
        "cloud_drive_download_url",
        "cloud_drive_offline_add",
        "cloud_drive_offline_list",
    )

    fun appendTo(tools: JSONArray) {
        tools.put(
            AgentToolSchema.function(
                name = "cloud_drive_account",
                description = "Report the connected cloud drives and their account state: provider, display name, VIP level and space usage. Only providers the user connected in the cloud-drive page appear; a provider missing from the list is NOT connected, so do not guess its contents. Token values are never returned. Call this before cloud_drive_list when you are unsure which drive the user means.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put("properties", JSONObject().put("provider", providerSchema("Optional; omit to report every connected drive."))),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "cloud_drive_list",
                description = "List one directory of a connected cloud drive (115 or 123). Entries carry id, name, directory, size_bytes, updated_at and - for 115 files - pick_code, which cloud_drive_download_url needs. Paging is cursor-based: pass cursor from the previous reply, and stop when next_cursor is absent. dir_id is the folder id (\"0\" is the root of both providers). Listing is read-only; it never changes anything on the account.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("provider", providerSchema("Which drive to read."))
                            .put("dir_id", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Folder id to list; \"0\" or omitted means the root."))
                            .put("limit", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100)
                                .put("description", "Entries per page; default 30."))
                            .put("cursor", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Opaque next_cursor from the previous page; omit for the first page.")),
                    )
                    .put("required", JSONArray().put("provider")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "cloud_drive_download_url",
                description = "Get a direct download URL for one file. For 123 pass file_id (the id from cloud_drive_list). For 115 pass pick_code instead: 115 only issues URLs for pick codes, so copy pick_code from cloud_drive_list. The URL is temporary and personal - hand it to the user or a download tool, do not publish it. 123 player/VIP rules may still apply to the returned link.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("provider", providerSchema("Which drive the file belongs to."))
                            .put("file_id", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "123 only: file id from cloud_drive_list."))
                            .put("pick_code", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "115 only: pick_code of the file, copied from cloud_drive_list.")),
                    )
                    .put("required", JSONArray().put("provider")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "cloud_drive_offline_add",
                description = "Start cloud-side offline downloads for one or more http(s)/ftp links. This writes to the user's account: only call it with links the user gave or explicitly approved. 115 accepts up to 20 links per call; 123 accepts one link per call and needs a numeric dir_id. Results are per link (ok, info_hash or task_id, and a message when rejected) - a rejected link is not retried automatically.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("provider", providerSchema("Which drive should download the links."))
                            .put("urls", JSONObject().put("type", "array").put("minItems", 1).put("maxItems", 20)
                                .put("items", JSONObject().put("type", "string").put("maxLength", 4096))
                                .put("description", "Links to download; 123 takes exactly one."))
                            .put("dir_id", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "Destination folder id; omitted or \"0\" means the root. 123 requires a numeric id.")),
                    )
                    .put("required", JSONArray().put("provider").put("urls")),
            ),
        )
        tools.put(
            AgentToolSchema.function(
                name = "cloud_drive_offline_list",
                description = "Inspect offline download tasks. On 115 the platform keeps a task list: list it page by page and report name, size, progress and status per task. On 123 the platform only tracks what a task id refers to, so pass the task_id that cloud_drive_offline_add returned to read its progress and status. Progress is what the platform reports; 100 does not mean the file is already visible in cloud_drive_list.",
                parameters = JSONObject()
                    .put("type", "object")
                    .put(
                        "properties",
                        JSONObject()
                            .put("provider", providerSchema("Which drive to ask."))
                            .put("page", JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 1000)
                                .put("description", "115 only: task-list page; default 1."))
                            .put("task_id", JSONObject().put("type", "string").put("maxLength", 64)
                                .put("description", "123 only: task id returned by cloud_drive_offline_add.")),
                    )
                    .put("required", JSONArray().put("provider")),
            ),
        )
    }

    private fun providerSchema(description: String): JSONObject = JSONObject()
        .put("type", "string")
        .put("enum", JSONArray().put("115").put("123"))
        .put("description", description)
}
