package io.github.mangi.eta.agent.phone

import android.content.Context
import android.content.pm.PackageManager
import android.telephony.SmsManager
import org.json.JSONObject

/**
 * 直接用系统短信服务发送（uid 2000 持有 SEND_SMS）。
 *
 * 返回 submitted 只代表已交给系统，没有送达回执；正文与完整号码都不回显，
 * 结果里只留尾号和字数，避免进日志或会话历史。
 */
internal class SmsOperations(private val context: Context) {
    fun send(args: JSONObject): JSONObject {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY))
            PhoneOperation.error("DEVICE_UNSUPPORTED", "本机没有电话功能")
        val recipient =
            PhoneOperation.text(args, "to", true, 40)!!
                .filterNot { it == ' ' || it == '-' }
        if (!NUMBER.matches(recipient))
            PhoneOperation.error("INVALID_ARGUMENT", "to 必须是电话号码")
        val body = PhoneOperation.text(args, "text", true, 1_000)!!
        if (body.isBlank()) PhoneOperation.error("INVALID_ARGUMENT", "text 不能为空")
        try {
            manager().sendTextMessage(recipient, null, body, null, null)
        } catch (_: SecurityException) {
            PhoneOperation.error("SMS_PERMISSION_DENIED", "系统没有授予发送短信的权限")
        } catch (_: IllegalArgumentException) {
            PhoneOperation.error("INVALID_ARGUMENT", "号码或短信内容不被系统接受")
        } catch (_: Exception) {
            PhoneOperation.error("SMS_SEND_FAILED", "系统短信服务没有接受这次发送")
        }
        return PhoneOperation.ok("send_sms")
            .put("status", "submitted")
            .put("verified", false)
            .put("to_suffix", recipient.takeLast(4))
            .put("characters", body.codePointCount(0, body.length))
            .put("notice", "短信已交给系统发送，但没有送达回执；是否送达以对方收到为准，不要重复发送")
    }

    @Suppress("DEPRECATION")
    private fun manager(): SmsManager = SmsManager.getDefault()

    private companion object {
        val NUMBER = Regex("""^\+?[0-9]{2,20}$""")
    }
}
