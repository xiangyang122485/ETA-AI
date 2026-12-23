package io.github.mangi.eta.agent.cloud

import org.json.JSONArray
import org.json.JSONObject

/**
 * 云盘工具的参数口径与结果整形。
 *
 * 参数错误一律折成 INVALID_ARGUMENT 并说明这次收到的是什么，不悄悄换默认值；
 * 没连上的云盘给 CLOUD_DRIVE_NOT_CONNECTED 并指向云盘页，不假装空目录。
 */
internal class CloudDriveTools(
    private val pan115: Pan115Client,
    private val pan123: Pan123Client,
) {

    fun execute(toolName: String, args: JSONObject): String = try {
        when (toolName) {
            "cloud_drive_account" -> account(args)
            "cloud_drive_list" -> list(args)
            "cloud_drive_download_url" -> downloadUrl(args)
            "cloud_drive_offline_add" -> offlineAdd(args)
            "cloud_drive_offline_list" -> offlineList(args)
            else -> failure("UNKNOWN_TOOL", "未知云盘工具：$toolName")
        }
    } catch (error: CloudDriveException) {
        failure(error.code, error.message.orEmpty())
    } catch (error: Exception) {
        failure("CLOUD_DRIVE_FAILED", "云盘操作失败：${error.message ?: "未知原因"}")
    }

    private fun account(args: JSONObject): String {
        val requested = args.optString("provider").trim()
        val accounts = JSONArray()
        val disconnected = JSONArray()
        val providers = if (requested.isBlank()) {
            CloudDriveProvider.entries
        } else {
            listOf(provider(args))
        }
        for (provider in providers) {
            if (!connected(provider)) {
                disconnected.put(provider.id)
                continue
            }
            accounts.put(accountJson(provider))
        }
        if (requested.isNotBlank() && accounts.length() == 0) {
            throw CloudDriveException(
                "CLOUD_DRIVE_NOT_CONNECTED",
                "${requested} 还没连接；先在设置 → 云盘里完成授权",
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("accounts", accounts)
            .put("disconnected", disconnected)
            .apply {
                if (disconnected.length() > 0) {
                    put("note", "disconnected 里的云盘没有连接，它们的内容不可见；让用户先在云盘页完成授权。")
                }
            }
            .toString()
    }

    private fun list(args: JSONObject): String {
        val provider = provider(args)
        val dirId = args.optString("dir_id").trim().ifBlank { "0" }
        if (dirId.length > 64) throw invalid("dir_id 最多 64 个字符")
        val limit = intArg(args, "limit", 1, MAX_PAGE_SIZE, DEFAULT_PAGE_SIZE)
        val cursor = args.optString("cursor").trim().ifBlank { "0" }
        val page = when (provider) {
            CloudDriveProvider.Pan115 -> {
                val offset = cursor.toLongOrNull() ?: throw invalid("cursor 必须是上一页返回的 next_cursor（数字），这次是「$cursor」")
                pan115.list(dirId, limit, offset)
            }
            CloudDriveProvider.Pan123 -> {
                val last = cursor.toLongOrNull() ?: throw invalid("cursor 必须是上一页返回的 next_cursor，这次是「$cursor」")
                pan123.list(dirId, limit, last.toString())
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("provider", provider.id)
            .put("dir_id", dirId)
            .put("count", page.entries.size)
            .put("entries", JSONArray().apply {
                page.entries.forEach { entry ->
                    put(
                        JSONObject()
                            .put("id", entry.id)
                            .put("name", entry.name)
                            .put("directory", entry.directory)
                            .put("size_bytes", entry.sizeBytes)
                            .put("updated_at", entry.updatedAtMillis)
                            .apply {
                                if (provider == CloudDriveProvider.Pan115 && entry.pickCode.isNotBlank()) {
                                    put("pick_code", entry.pickCode)
                                }
                            },
                    )
                }
            })
            .apply {
                page.nextCursor?.let { put("next_cursor", it) }
                page.total?.let { put("total", it) }
            }
            .toString()
    }

    private fun downloadUrl(args: JSONObject): String {
        val provider = provider(args)
        val url = when (provider) {
            CloudDriveProvider.Pan115 -> {
                val pickCode = args.optString("pick_code").trim()
                if (pickCode.isBlank()) throw invalid("115 只按 pick_code 发下载地址；从 cloud_drive_list 的 pick_code 字段取一条填进来")
                pan115.downloadUrl(pickCode)
            }
            CloudDriveProvider.Pan123 -> {
                val fileId = args.optString("file_id").trim()
                if (fileId.isBlank()) throw invalid("123 需要 file_id；从 cloud_drive_list 的 id 字段取一条填进来")
                if (fileId.toLongOrNull() == null) throw invalid("123 的 file_id 必须是数字，这次是「$fileId」")
                pan123.downloadUrl(fileId)
            }
        }
        return JSONObject()
            .put("ok", true)
            .put("provider", provider.id)
            .put("url", url)
            .put("note", "地址是临时的个人链接，交给用户或下载工具即可，不要公开。")
            .toString()
    }

    private fun offlineAdd(args: JSONObject): String {
        val provider = provider(args)
        val urls = args.optJSONArray("urls")
            ?: throw invalid("offline_add 需要 urls 数组")
        if (urls.length() == 0) throw invalid("urls 不能为空")
        if (urls.length() > MAX_OFFLINE_URLS) throw invalid("一次最多 $MAX_OFFLINE_URLS 条链接，这次有 ${urls.length()} 条")
        val links = buildList {
            for (index in 0 until urls.length()) {
                val url = urls.optString(index).trim()
                if (!url.matches(URL_PATTERN)) throw invalid("第 ${index + 1} 条链接不是 http(s)/ftp 地址：$url")
                add(url)
            }
        }
        val dirId = args.optString("dir_id").trim().ifBlank { "0" }
        return when (provider) {
            CloudDriveProvider.Pan115 -> JSONObject()
                .put("ok", true)
                .put("provider", provider.id)
                .put("results", pan115.offlineAdd(links, dirId))
                .toString()
            CloudDriveProvider.Pan123 -> {
                if (links.size != 1) throw invalid("123 一次只受理一条链接，这次有 ${links.size} 条")
                if (dirId.toLongOrNull() == null) throw invalid("123 的 dir_id 必须是数字目录 id，这次是「$dirId」")
                val taskId = pan123.offlineAdd(links.single(), dirId)
                JSONObject()
                    .put("ok", true)
                    .put("provider", provider.id)
                    .put("results", JSONArray().put(
                        JSONObject().put("url", links.single()).put("ok", true).put("task_id", taskId),
                    ))
                    .toString()
            }
        }
    }

    private fun offlineList(args: JSONObject): String {
        val provider = provider(args)
        return when (provider) {
            CloudDriveProvider.Pan115 -> {
                val page = intArg(args, "page", 1, 1_000, 1)
                val tasks = pan115.offlineList(page)
                JSONObject()
                    .put("ok", true)
                    .put("provider", provider.id)
                    .put("page", page)
                    .put("tasks", JSONArray().apply {
                        tasks.forEach { task ->
                            put(
                                JSONObject()
                                    .put("id", task.id)
                                    .put("name", task.name)
                                    .put("url", task.url)
                                    .put("size_bytes", task.sizeBytes)
                                    .put("progress", task.progressPercent)
                                    .put("status", task.status)
                                    .put("added_at", task.addedAtMillis),
                            )
                        }
                    })
                    .toString()
            }
            CloudDriveProvider.Pan123 -> {
                val taskId = args.optString("task_id").trim()
                if (taskId.isBlank()) throw invalid("123 只能按 task_id 查进度；用 cloud_drive_offline_add 返回的 task_id")
                val (progress, status) = pan123.offlineStatus(taskId)
                JSONObject()
                    .put("ok", true)
                    .put("provider", provider.id)
                    .put("task_id", taskId)
                    .put("progress", progress)
                    .put("status", status)
                    .toString()
            }
        }
    }

    private fun accountJson(provider: CloudDriveProvider): JSONObject {
        val account = when (provider) {
            CloudDriveProvider.Pan115 -> pan115.userInfo()
            CloudDriveProvider.Pan123 -> pan123.userInfo()
        }
        return JSONObject()
            .put("provider", provider.id)
            .put("connected", true)
            .put("display_name", account.displayName)
            .put("user_id", account.userId)
            .apply {
                if (account.vipLevel.isNotBlank()) put("vip_level", account.vipLevel)
                if (account.vipExpiresAtMillis > 0) put("vip_expires_at", account.vipExpiresAtMillis)
                put("total_bytes", account.totalBytes)
                put("used_bytes", account.usedBytes)
                if (account.remainingBytes > 0) put("remaining_bytes", account.remainingBytes)
            }
    }

    private fun connected(provider: CloudDriveProvider): Boolean = when (provider) {
        CloudDriveProvider.Pan115 -> pan115.connected()
        CloudDriveProvider.Pan123 -> pan123.connected()
    }

    private fun provider(args: JSONObject): CloudDriveProvider {
        val raw = args.optString("provider").trim()
        if (raw.isBlank()) throw invalid("provider 必填，只能是 115 或 123")
        return CloudDriveProvider.fromId(raw) ?: throw invalid("provider 只能是 115 或 123，这次是「$raw」")
    }

    private fun intArg(args: JSONObject, name: String, min: Int, max: Int, default: Int): Int {
        if (!args.has(name) || args.isNull(name)) return default
        val value = runCatching { args.get(name) }.getOrNull()
        val number = when (value) {
            is Number -> value.toDouble()
            else -> (value as? String)?.toDoubleOrNull() ?: throw invalid("$name 必须是整数")
        }
        if (number != Math.floor(number) || number < min || number > max) {
            throw invalid("$name 必须是 $min–$max 之间的整数，这次是 $value")
        }
        return number.toInt()
    }

    private fun invalid(message: String): CloudDriveException =
        CloudDriveException("INVALID_ARGUMENT", message)

    private fun failure(code: String, message: String): String =
        JSONObject()
            .put("ok", false)
            .put("code", code)
            .put("message", message)
            .toString()

    private companion object {
        const val DEFAULT_PAGE_SIZE = 30
        const val MAX_PAGE_SIZE = 100
        const val MAX_OFFLINE_URLS = 20
        val URL_PATTERN = Regex("^(https?|ftp)://\\S+$", RegexOption.IGNORE_CASE)
    }
}
