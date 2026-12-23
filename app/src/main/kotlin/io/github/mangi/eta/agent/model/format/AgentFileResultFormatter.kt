package io.github.mangi.eta.agent.model.format

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings
import java.util.Locale
import org.json.JSONObject

/** 文件轨迹只保留操作结果与规模，不把路径、正文或搜索条件带入持久摘要。 */
internal object AgentFileResultFormatter {
    fun summarize(toolName: String, json: JSONObject): String? = when (toolName) {
        "write_file" -> summarizeWrite(json)
        "read_file" -> summarizeRead(json)
        "stat_file" -> summarizeStat(json)
        "edit_file" -> json.nonNegativeLong("replacements")?.let {
            AppStrings.quantity(
                R.plurals.trace_res_replacements,
                it.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                "已替换 %1\$d 处",
                "已替换 %1\$d 处",
                it,
            )
        }
        "list_directory" -> json.optJSONArray("entries")?.let { entries ->
            val count = entries.length()
            if (count == 0) AppStrings.get(R.string.trace_file_dir_empty, "目录为空")
            else withScope(
                AppStrings.quantity(
                    R.plurals.trace_file_dir_listed,
                    count,
                    "已列出 %1\$d 项内容",
                    "已列出 %1\$d 项内容",
                    count,
                ),
                json,
                AppStrings.get(R.string.trace_res_has_more, "还有更多"),
            )
        }
        "read_document" -> summarizeDocument(json)
        "write_document" -> summarizeDocumentWrite(json)
        "edit_document" -> summarizeDocumentEdit(json)
        "glob_files", "grep_files" -> json.optJSONArray("matches")?.let { matches ->
            val count = matches.length()
            val label = when {
                count == 0 && toolName == "glob_files" ->
                    AppStrings.get(R.string.trace_file_no_files, "未找到匹配文件")
                count == 0 -> AppStrings.get(R.string.trace_res_no_matches, "未找到匹配内容")
                toolName == "glob_files" -> AppStrings.quantity(
                    R.plurals.trace_file_found_files,
                    count,
                    "找到 %1\$d 个文件",
                    "找到 %1\$d 个文件",
                    count,
                )
                else -> AppStrings.quantity(
                    R.plurals.trace_res_found_matches,
                    count,
                    "找到 %1\$d 处匹配",
                    "找到 %1\$d 处匹配",
                    count,
                )
            }
            if (count == 0) {
                if (json.opt("partial") == true) {
                    "$label · ${AppStrings.get(R.string.trace_file_scan_limited, "扫描范围有限")}"
                } else {
                    label
                }
            } else {
                withScope(label, json, AppStrings.get(R.string.trace_res_has_more, "还有更多"))
            }
        }
        else -> null
    }

    private fun summarizeWrite(json: JSONObject): String? {
        val bytes = json.nonNegativeLong("bytes_written") ?: return null
        val formatted = formatBytes(bytes)
        return when (json.optString("mode")) {
            "append" -> AppStrings.get(R.string.trace_file_appended, "已追加 %1\$s", formatted)
            "overwrite" -> AppStrings.get(R.string.trace_file_written, "已写入 %1\$s", formatted)
            else -> null
        }
    }

    private fun summarizeRead(json: JSONObject): String? {
        val bytes = json.nonNegativeLong("bytes_read") ?: return null
        if (json.opt("start_line_reached") == false) {
            return when (json.opt("truncated") as? Boolean) {
                true -> AppStrings.get(
                    R.string.trace_file_line_not_reached_more,
                    "尚未到达目标行 · 可继续读取",
                )
                false -> AppStrings.get(
                    R.string.trace_file_line_not_reached_eof,
                    "未到达目标行 · 已到文件末尾",
                )
                null -> AppStrings.get(R.string.trace_file_line_not_reached, "尚未到达目标行")
            }
        }
        val isTruncated = json.opt("truncated") == true || json.opt("has_more") == true
        val formatted = formatBytes(bytes)
        val label = if (isTruncated) {
            AppStrings.get(R.string.trace_res_read_prefix, "已读前 %1\$s", formatted)
        } else {
            AppStrings.get(R.string.trace_file_read, "已读取 %1\$s", formatted)
        }
        return withScope(label, json, AppStrings.get(R.string.trace_res_has_more, "还有更多"))
    }

    private fun summarizeStat(json: JSONObject): String? {
        val file = json.optJSONObject("file") ?: return null
        return when (file.optString("kind")) {
            "file" -> file.nonNegativeLong("size_bytes")?.let {
                AppStrings.get(R.string.trace_file_kind_file_size, "文件 · %1\$s", formatBytes(it))
            }
            "directory" -> AppStrings.get(R.string.trace_file_kind_dir, "目录")
            "symlink" -> AppStrings.get(R.string.trace_file_kind_symlink, "符号链接")
            "other" -> AppStrings.get(R.string.trace_file_kind_other, "其他文件类型")
            else -> null
        }
    }

    /**
     * 文档三条结果形状各报一个规模：页面按张、PDF 正文按页、其余正文按段，路径与正文都不进折叠行。
     *
     * 段数后面不再补字符数：同一行放两个数会把「送了多少」讲成「读到哪」，
     * 剩余量已经由 [withScope] 的续读口径给出。
     */
    private fun summarizeDocument(json: JSONObject): String? = when (json.optString("result_shape")) {
        "document_pages" -> json.optJSONArray("pages")?.let {
            withScope("已读 ${it.length()} 页", json, "可继续读取")
        }

        // 页数相同、给的是画面还是文字是两件事，折叠行要分得开：模型据此判断这一轮有没有正文可读。
        "document_page_text" -> json.optJSONArray("pages")?.let {
            val limited = json.has("pages_without_text") || json.has("pages_unreadable")
            withScope("已读 ${it.length()} 页正文", json, "可继续读取").let { line ->
                if (limited && "采集范围有限" !in line) "$line · 采集范围有限" else line
            }
        }

        "document_text" -> json.optJSONArray("blocks")?.let {
            val capped = json.opt("block_count_is_lower_bound") == true ||
                json.opt("entry_name_scan_capped") == true ||
                json.opt("media_rows_capped") == true
            // 段数之外只补一个媒体条数：写完文档的下一轮要看得见"图真进去了"，条目名与格式不进折叠行。
            val media = json.nonNegativeLong("media_count")
                ?.takeIf { count -> count > 0 }
                ?.let { count -> " · 含 $count 张图" }
                .orEmpty()
            withScope("已读 ${it.length()} 段$media", json, "可继续读取").let { line ->
                if (capped && "采集范围有限" !in line) "$line · 采集范围有限" else line
            }
        }

        else -> null
    }

    /**
     * 生成侧的折叠行只报落了多少字节、正文有没有回读核对过；路径与标题不进这一行。
     *
     * `verification.readback` 的三档直接决定这一行讲完成还是讲缺口：字节确实落到了盘上不等于正文核对过，
     * 把未回读压成"已生成"就是把未确认写成已确认。
     */
    private fun summarizeDocumentWrite(json: JSONObject): String? {
        val bytes = json.nonNegativeLong("bytes") ?: return null
        val label = "已生成 ${formatBytes(bytes)}"
        // 图片只在真写进去时补一段：请求了但被容器不收（xlsx、PPTX 的 blocks）时这一列不存在，折叠行也就不会出现"含 0 张图"。
        val images = json.nonNegativeLong("images_written")
            ?.takeIf { it > 0 }
            ?.let { "$label · 含 $it 张图" }
            ?: label
        return when (json.optJSONObject("verification")?.optString("readback")) {
            "digest_matched" -> "$images · 正文已回读"
            "mismatch" -> "$images · 回读内容不一致"
            "skipped" -> "$images · 未回读正文"
            else -> images
        }
    }

    /** 就地替换的折叠行：命中数与落盘校验分开说；预演那一次盘上什么都没动，不能写成"已替换"。 */
    private fun summarizeDocumentEdit(json: JSONObject): String? {
        val hits = json.optJSONArray("hits") ?: return null
        val total = (0 until hits.length()).sumOf { index -> hits.optInt(index) }
        if (json.optBoolean("dry_run")) return "替换预演 · 命中 $total 处 · 未落盘"
        val bytes = json.nonNegativeLong("bytes_after") ?: return null
        val label = "已替换 $total 处 · ${formatBytes(bytes)}"
        return when (json.optJSONObject("verification")?.optString("readback")) {
            "digest_matched" -> "$label · 正文已回读"
            "mismatch" -> "$label · 回读内容不一致"
            "skipped" -> "$label · 未回读正文"
            else -> label
        }
    }

    private fun withScope(label: String, json: JSONObject, continuation: String): String =
        buildList {
            add(label)
            val hasMore = json.opt("truncated") == true || json.opt("has_more") == true
            if (hasMore) add(continuation)
            if (json.opt("partial") == true) {
                add(AppStrings.get(R.string.trace_file_scan_limited, "扫描范围有限"))
            }
        }.joinToString(" · ")

    private fun JSONObject.nonNegativeLong(key: String): Long? =
        (opt(key) as? Number)?.toString()?.toLongOrNull()?.takeIf { it >= 0 }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) {
            return AppStrings.quantity(
                R.plurals.trace_unit_bytes,
                bytes.toInt(),
                "%1\$d 字节",
                "%1\$d 字节",
                bytes,
            )
        }
        val units = listOf("KiB", "MiB", "GiB", "TiB", "PiB", "EiB")
        var size = bytes / 1024.0
        var unit = 0
        while (size >= 1024 && unit < units.lastIndex) {
            size /= 1024
            unit++
        }
        return "${String.format(Locale.ROOT, "%.1f", size).removeSuffix(".0")} ${units[unit]}"
    }
}
