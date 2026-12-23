package io.github.mangi.eta.agent.tool.chat

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.media.MAX_AGENT_IMAGE_BYTES
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.core.DeviceLocalTime
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.agent.tool.Bound

/** 读取聊天应用的图片缓存；系统个人数据由原生 Provider 通道负责。 */
internal class ChatImageSearchTools(private val root: BoundedRootCommandExecutor) {
    fun execute(name: String, args: JSONObject): AgentModelClient.ToolResult? =
        when (name) {
            "search_qq_chat_images" -> searchQqChatImages(args)
            "search_wechat_chat_images" -> searchWechatChatImages(args)
            else -> null
        }

    private fun searchQqChatImages(args: JSONObject): AgentModelClient.ToolResult =
        searchPrivateChatImages(
            tool = "search_qq_chat_images",
            directory = QQ_CHAT_IMAGES_DIRECTORY,
            pathFilter =
                "\\( -path '*/chatimg/*' -o -path '*/chatraw/*' -o -path '*/chatthumb/*' \\)",
            unavailableCode = "QQ_CHAT_IMAGES_UNAVAILABLE",
            unavailableMessage = "QQ 聊天图片缓存暂时不可访问",
            args = args,
            kind = ::qqImageKind,
        )

    private fun searchWechatChatImages(args: JSONObject): AgentModelClient.ToolResult =
        searchPrivateChatImages(
            tool = "search_wechat_chat_images",
            directory = WECHAT_CHAT_IMAGES_DIRECTORY,
            pathFilter = "-path '*/image/*'",
            unavailableCode = "WECHAT_CHAT_IMAGES_UNAVAILABLE",
            unavailableMessage = "微信聊天图片缓存暂时不可访问",
            args = args,
            kind = { "image" },
        )

    private fun searchPrivateChatImages(
        tool: String,
        directory: String,
        pathFilter: String,
        unavailableCode: String,
        unavailableMessage: String,
        args: JSONObject,
        kind: (String) -> String,
    ): AgentModelClient.ToolResult {
        // 一次 find+sort 要扫整个缓存目录，比一次数据库查询贵得多；参数错了不值得先跑一遍。
        DeviceListPaging.rejectOutOfRange(
            args,
            Bound("limit", 1, MAX_LIMIT),
            Bound("offset", 0, DeviceListPaging.MAX_OFFSET),
        )?.let { return sensitive(error("INVALID_ARGUMENT", "$it；翻页请用上一页的 next_offset")) }
        val window = DeviceListPaging.window(args, defaultLimit = DEFAULT_LIMIT, maxLimit = MAX_LIMIT)
        // 在 shell 侧按修改时间切页：多取一条只为判断后面还有没有，它属于下一页、不能混进这一页。
        val result =
            root.execute(
                "test -d $directory && " +
                    "find $directory -type f $pathFilter -size -${CHAT_IMAGE_MAX_FILE_BYTES}c " +
                    "-printf '%T@|%s|%p\\n' 2>/dev/null | sort -rn | " +
                    "sed -n '${window.offset + 1},${window.offset + window.limit + 1}p'",
                timeoutMillis = QUERY_TIMEOUT_MS,
                maxOutputBytes = MAX_OUTPUT_BYTES,
            )
        if (!result.ok) return sensitive(error(unavailableCode, unavailableMessage))

        val keyword = args.optString("query").trim().lowercase(Locale.ROOT)
        val fetched =
            result.stdout
                .lineSequence()
                .mapNotNull { privateChatImageRow(it, directory, kind) }
                .toList()
        val page = fetched.take(window.limit)
        // 输出被字节上限截断时，后面必然还有没看到的文件。
        val hasMore = fetched.size > window.limit || result.truncated
        val items =
            page.filter {
                keyword.isBlank() || it.optString("path").lowercase(Locale.ROOT).contains(keyword)
            }
        return sensitive(
            JSONObject()
                .put("ok", true)
                .put("tool", tool)
                .put("items", JSONArray(items))
                .put("count", items.size)
                .put("offset", window.offset)
                .put("has_more", hasMore)
                .put("truncated", hasMore || result.truncated)
                .apply {
                    if (hasMore && window.offset + page.size <= DeviceListPaging.MAX_OFFSET) {
                        put("next_offset", window.offset + page.size)
                    }
                }
                .apply {
                    if (keyword.isNotBlank() && hasMore) {
                        // 游标落在原始文件流上：这一页匹配得少，不代表后面的页里没有。
                        put(
                            "notice",
                            "分页按修改时间在全部缓存文件上推进，query 只筛选当前这一页；" +
                                "这一页匹配少就继续用 next_offset 往后翻，别据此断言没有这张图",
                        )
                    }
                }
                .apply { if (result.truncated) put("scan_truncated", true) }
                .toString()
        )
    }

    private fun privateChatImageRow(
        line: String,
        directory: String,
        kind: (String) -> String,
    ): JSONObject? {
        val fields = line.split('|', limit = 3)
        if (fields.size != 3) return null
        val modifiedAt = fields[0].toDoubleOrNull()?.toLong() ?: return null
        val size = fields[1].toLongOrNull() ?: return null
        val path = fields[2]
        if (!path.startsWith("$directory/")) return null
        return JSONObject()
            .put("path", path)
            .put("name", path.substringAfterLast('/'))
            .put("kind", kind(path))
            .put("modified_at_epoch_seconds", modifiedAt)
            .put("modified_at_local", DeviceLocalTime.of(modifiedAt, DeviceLocalTime.Unit.SECONDS))
            .put("size_bytes", size)
    }

    private fun qqImageKind(path: String): String =
        when {
            "/chatraw/" in path -> "original"
            "/chatimg/" in path -> "image"
            "/chatthumb/" in path -> "thumbnail"
            else -> "other"
        }

    private fun error(code: String, message: String): String =
        JSONObject().put("ok", false).put("code", code).put("message", message).toString()

    private fun sensitive(content: String) =
        AgentModelClient.ToolResult(content = content, sensitive = true)

    private companion object {
        const val DEFAULT_LIMIT = 10
        const val MAX_LIMIT = 30
        /** 一次目录扫描：微信/QQ 的图片目录可能有数万条目，冷缓存下 15 秒不够走完。 */
        const val QUERY_TIMEOUT_MS = 60_000L
        const val MAX_OUTPUT_BYTES = 512 * 1024
        const val QQ_CHAT_IMAGES_DIRECTORY =
            "/storage/emulated/0/Android/data/com.tencent.mobileqq/Tencent/MobileQQ/chatpic"
        const val WECHAT_CHAT_IMAGES_DIRECTORY =
            "/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg"
        const val CHAT_IMAGE_CANDIDATE_LIMIT = 120
        const val CHAT_IMAGE_MAX_FILE_BYTES = MAX_AGENT_IMAGE_BYTES.toLong()
    }
}
