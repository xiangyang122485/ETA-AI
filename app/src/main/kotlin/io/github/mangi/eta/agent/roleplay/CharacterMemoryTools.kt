package io.github.mangi.eta.agent.roleplay

import android.content.Context
import io.github.mangi.eta.agent.model.catalog.AgentMemoryToolCatalog
import io.github.mangi.eta.agent.model.provider.AgentModelClient
import io.github.mangi.eta.agent.tool.Bound
import io.github.mangi.eta.agent.tool.DeviceListPaging
import io.github.mangi.eta.data.repository.AgentMemoryException
import io.github.mangi.eta.data.repository.AgentMemoryMutation
import io.github.mangi.eta.data.repository.AgentMemoryWriteResult
import io.github.mangi.eta.data.repository.CharacterMemoryRepository
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** 角色作用域由 Runtime 绑定，模型参数不能选择其他角色或现实记忆。 */
internal class CharacterMemoryTools(
    private val context: Context,
    private val characterId: String,
    private val enabled: () -> Boolean,
) {
    fun execute(call: AgentModelClient.ToolCall): AgentModelClient.ToolResult {
        if (!enabled()) return result(error("MEMORY_DISABLED", "记忆已在设置中关闭"))
        return try {
            val args = JSONObject(call.argumentsJson)
            val value = when (call.name) {
                GET -> {
                    // 游标形状先核：`optInt` 把 null/"2"/2.5 当缺席或截断，交回空游标的模型会读到第 1 行。
                    DeviceListPaging.rejectOutOfRange(
                        args,
                        Bound("start_line", 1, Int.MAX_VALUE),
                        Bound("start_char", 0, Int.MAX_VALUE),
                    )?.let { return result(error("INVALID_ARGUMENT", it)) }
                    val read = CharacterMemoryRepository.read(
                        context, characterId,
                        query = args.optString("query").takeIf(String::isNotBlank),
                        startLine = args.optInt("start_line", 1),
                        maxChars = args.optInt("max_chars", 12_000),
                        startChar = args.optInt("start_char", 0),
                    )
                    JSONObject().put("ok", true).put("revision", read.snapshot.revision)
                        .put("bytes", read.snapshot.byteSize).put("line_count", read.snapshot.lineCount)
                        .put("start_line", read.startLine ?: JSONObject.NULL)
                        .put("end_line", read.endLine ?: JSONObject.NULL)
                        .put("start_char", read.startChar)
                        .put("matched_lines", read.matchedLines).put("has_more", read.hasMore)
                        .put("line_truncated", read.lineTruncated)
                        // 没有下一页就让游标键不出现（同 #177：空游标会被当成"还有下一页"传回来）。
                        .apply {
                            read.nextStartLine?.let { put("next_start_line", it) }
                            if (read.nextStartLine != null) put("next_start_char", read.nextStartChar)
                        }
                        .put("content", read.content)
                        .apply {
                            if (read.skippedLongLines.isNotEmpty()) {
                                put("skipped_long_lines", JSONArray(read.skippedLongLines))
                                put(
                                    "notice",
                                    "第 ${read.skippedLongLines.joinToString("、")} 行本身超过单页上限，搜索结果没有展开这一行；" +
                                        "用 character_memory_get 的 start_line 分页读取这一行，别把没展开当成没有内容。",
                                )
                            } else if (read.lineTruncated) {
                                put(
                                    "notice",
                                    "第 ${read.endLine} 行超过单页上限，这一页只到该行第 ${read.nextStartChar} 字；" +
                                        "用 start_line=${read.nextStartLine}&start_char=${read.nextStartChar} 继续读这一行。",
                                )
                            }
                        }
                }
                WRITE -> {
                    val revision = args.getString("revision")
                    val mutation = when (args.getString("mode")) {
                        "replace_range" -> AgentMemoryMutation.ReplaceRange(
                            revision, args.getInt("start_line"), args.getInt("end_line"), args.getString("content"),
                        )
                        "append" -> AgentMemoryMutation.Append(revision, args.getString("content"))
                        "clear" -> AgentMemoryMutation.Clear(revision)
                        else -> return result(error("INVALID_MEMORY_MODE", "角色记忆写入模式无效"))
                    }
                    when (val written = CharacterMemoryRepository.mutate(context, characterId, mutation)) {
                        is AgentMemoryWriteResult.Success -> JSONObject().put("ok", true)
                            .put("revision", written.snapshot.revision).put("bytes", written.snapshot.byteSize)
                            .put("line_count", written.snapshot.lineCount)
                        is AgentMemoryWriteResult.Conflict -> error(
                            "MEMORY_CONFLICT", "剧情记忆已发生变化，请先调用 character_memory_get 获取最新内容",
                        ).put("revision", written.snapshot.revision)
                    }
                }
                else -> error("UNKNOWN_TOOL", "未知角色记忆工具")
            }
            result(value)
        } catch (failure: AgentMemoryException) {
            result(error(failure.code, failure.message ?: "角色记忆操作失败"))
        } catch (_: JSONException) {
            result(error("INVALID_TOOL_ARGUMENTS", "角色记忆工具参数无效"))
        }
    }

    private fun result(value: JSONObject) = AgentModelClient.ToolResult(value.toString(), sensitive = true)

    private fun error(code: String, message: String) =
        JSONObject().put("ok", false).put("code", code).put("message", message)

    companion object {
        const val GET = "character_memory_get"
        const val WRITE = "character_memory_write"
        val NAMES = setOf(GET, WRITE)

        fun appendSchemas(tools: JSONArray) {
            val schemas = JSONArray().also { AgentMemoryToolCatalog.appendTo(it) }
            for (index in 0 until schemas.length()) {
                val schema = schemas.getJSONObject(index)
                val function = schema.getJSONObject("function")
                val name = function.getString("name")
                // 只搬精选层的两条：档案层那三条读写的是用户的真实档案，角色会话借用同一份 schema
                // 会把剧情写进现实档案里，而角色记忆那份文件根本没有档案层。
                if (name != "memory_get" && name != "memory_write") continue
                val read = name == "memory_get"
                function.put("name", if (read) GET else WRITE)
                function.put("description", if (read) {
                    "Read this character's persistent story memory. It contains fictional events, relationships, and scene continuity shared by this character's conversations. Use query or bounded pages. If a single line is longer than max_chars, continue with start_char using the reported next_start_line/next_start_char instead of assuming the line ended there. This does not read the user's real-world MEMORY.md."
                } else {
                    "Atomically update this character's persistent story memory with fictional events, relationships, and scene continuity. Keep '# 核心记忆' concise and update stale facts instead of duplicating them. Never put story facts in real-world MEMORY.md or treat fictional actions as completed device operations. Use the revision from character_memory_get or the run-start character memory."
                })
                if (!read) function.getJSONObject("parameters").getJSONObject("properties")
                    .getJSONObject("revision").put("description", "Exact SHA-256 revision from character_memory_get or the run-start character memory.")
                tools.put(schema)
            }
        }
    }
}
