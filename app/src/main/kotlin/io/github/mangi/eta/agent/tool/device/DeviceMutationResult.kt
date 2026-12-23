package io.github.mangi.eta.agent.tool.device

import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import org.json.JSONObject

/** 命令返回和状态读回分开报告，未知结果不能伪装成已改变。 */
internal object DeviceMutationResult {
    fun observed(
        tool: String,
        userId: Int,
        scope: String,
        before: Any?,
        after: Any?,
        expected: Any,
        commandAccepted: Boolean,
        failureCode: String? = null,
        matchesExpected: Boolean = after == expected,
    ): JSONObject {
        val verified = commandAccepted && after != null && matchesExpected
        val changed: Any = if (before != null && after != null) before != after else JSONObject.NULL
        return JSONObject()
            .put("ok", verified).put("tool", tool).put("user_id", userId).put("scope", scope)
            .put("before", before ?: JSONObject.NULL).put("after", after ?: JSONObject.NULL)
            .put("expected", expected).put("command_accepted", commandAccepted)
            .put("changed", changed).put("verified", verified)
            .put("status", if (verified) "verified" else if (commandAccepted) "unconfirmed" else "failed")
            .also { result ->
                if (!verified) {
                    result.put("code", failureCode ?: "STATE_CHANGE_UNCONFIRMED")
                    result.put("message", if (commandAccepted) "操作请求已提交，目标状态未确认；先读取一次当前状态再决定后续操作，不要直接重复执行" else "系统接口未成功完成操作")
                    notSentNotice(result.optString("code"))?.let { result.put("notice", it) }
                }
            }
    }

    /** 失败归因顺序：执行器/通道自己的码最具体，其次超时，最后才是笼统失败。 */
    fun failureCodeOf(result: BoundedRootCommandExecutor.Result): String? = when {
        result.ok -> null
        result.errorCode.isNotBlank() -> result.errorCode
        result.timedOut -> "ROOT_COMMAND_TIMEOUT"
        else -> "ROOT_COMMAND_FAILED"
    }

    /**
     * 命令没发到手机上时，把原因和下一步说清。
     *
     * 与"发出去了但没生效"是两种事故：前者的原样重试不会成功，模型得先让人去开通道/重新配对。
     * 只认执行器现场给出的码，不按 stderr 文案猜。
     */
    fun notSentNotice(code: String): String? = when (code) {
        "ADB_KEY_NOT_PAIRED" ->
            "这条命令没有发到手机上：手机已不再信任 Eta 的 adb 密钥（配对失效）。" +
                "需要在 Eta 的「ADB 执行身份」里用手机显示的 6 位配对码重新配对后再试；原样重复调用不会成功。"
        "ADB_KEY_NOT_AUTHORIZED", "ADB_AUTH_DENIED" ->
            "这条命令没有发到手机上：手机还没有授权 Eta 的 adb 密钥，先按手机上的提示确认授权再试。"
        "ADB_UNREACHABLE" ->
            "这条命令没有发到手机上：adb 执行身份当前连不上手机（无线调试或局域网连接不可用）。" +
                "先确认无线调试开着、Eta 已连上再重试；原样重复调用不会成功。"
        "ROOT_REQUIRED", "ROOT_UNAVAILABLE" ->
            "这条命令没有发到手机上：当前没有可用的特权执行身份（adb 执行身份未开启，也没有可用的 root）。"
        else -> null
    }
}
