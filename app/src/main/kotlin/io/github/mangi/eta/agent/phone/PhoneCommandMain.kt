package io.github.mangi.eta.agent.phone

import android.content.Context
import android.os.Looper
import android.os.Process
import kotlin.system.exitProcess
import org.json.JSONObject

/** 由 Eta 的已授权 Root 执行器启动；仅接受固定业务动作，正文只走 stdin。 */
internal object PhoneCommandMain {
    const val MARKER = "ETA_PHONE_RESULT:"

    @JvmStatic
    @Suppress("DEPRECATION")
    fun main(arguments: Array<String>) {
        val result =
            try {
                // 这条助手进程现在多半由 adb（uid 2000 shell）拉起：入口只挡"根本没提权"的普通 App 身份，
                // 每个调用能不能落到系统接口交给系统判，别在入口替 adb 说不行。
                val uid = Process.myUid()
                if (uid != 0 && uid != 2000)
                    PhoneOperation.error("PRIVILEGED_IDENTITY_REQUIRED", "需要特权执行身份（本机为 adb）")
                // provider 会核对 AttributionSource 的包名是否属于这个 UID，所以按 UID 给真的那个名字。
                val callerPackage = if (uid == 2000) "com.android.shell" else "root"
                val input = System.`in`.readNBytes(128 * 1024 + 1)
                if (input.size > 128 * 1024) PhoneOperation.error("PHONE_INPUT_LIMIT", "请求超过大小限制")
                val request = JSONObject(input.toString(Charsets.UTF_8))
                if (request.optInt("version") != 1)
                    PhoneOperation.error("PHONE_PROTOCOL_UNSUPPORTED", "请求协议不兼容")
                val tool = PhoneOperation.text(request, "tool", true, 80)!!
                if (tool !in PhoneOperation.tools && tool != "capabilities")
                    PhoneOperation.error("UNKNOWN_TOOL", "未知一方应用操作")
                val userId = PhoneOperation.integer(request, "user_id", 0, 21474).toInt()
                if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
                val activityThread = Class.forName("android.app.ActivityThread")
                val thread = activityThread.getMethod("systemMain").invoke(null)
                val context = activityThread.getMethod("getSystemContext").invoke(thread) as Context
                val access = RootPhoneProviderAccess(userId, callerPackage)
                if (tool == "capabilities") {
                    val sources = JSONObject()
                    val queries = NativePersonalQueries(access, userId)
                    for (name in listOf("search_media", "search_notes", "search_messages")) {
                        sources.put(
                            name,
                            try {
                                queries.probe(name)
                            } catch (_: Exception) {
                                false
                            },
                        )
                    }
                    val calendar =
                        try {
                            access
                                .query(
                                    android.net.Uri.parse(
                                        "content://$userId@com.android.calendar/events"
                                    ),
                                    arrayOf("_id"),
                                    "0",
                                    null,
                                    null,
                                )
                                ?.use { true } ?: false
                        } catch (_: Exception) {
                            false
                        }
                    PhoneOperation.ok("capabilities")
                        .put("version", 1)
                        .put("caller_package", access.callerPackage)
                        .put("calendar", calendar)
                        .put("sources", sources)
                } else
                    PhoneOperations.execute(
                        context,
                        tool,
                        request.getJSONObject("arguments"),
                        userId,
                        access,
                    )
            } catch (failure: PhoneOperationFailure) {
                PhoneOperation.failure(failure.code, failure.message ?: "请求无效")
            } catch (failure: Throwable) {
                // 异常身份必须带上：这条通道下面挂着日历/便签/闹钟/短信/Wi-Fi 整族工具，
                // 一句光秃秃的"起不来"会让人去重启一条本来好着的通道（HANDOFF §九十一、§九十二）。
                PhoneOperation.failure(
                    "PHONE_BRIDGE_UNAVAILABLE",
                    "当前系统无法启动原生应用操作通道（${failure.javaClass.simpleName}）",
                )
            }
        val encoded = result.toString()
        println(
            MARKER +
                if (encoded.toByteArray(Charsets.UTF_8).size <= 512 * 1024) encoded
                else
                    PhoneOperation.failure("PHONE_OUTPUT_LIMIT", "结果超过大小限制，请先查询当前状态")
                        .put("status", "unconfirmed")
        )
        exitProcess(0)
    }
}
