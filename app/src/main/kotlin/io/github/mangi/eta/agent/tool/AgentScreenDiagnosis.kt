package io.github.mangi.eta.agent.tool

import org.json.JSONObject

/**
 * 识屏时的屏态诊断：命中支付、验证码、登录这类必须由用户本人完成的页面时，
 * 在观察结果里如实标出，避免模型继续代点、代输。
 *
 * 判据只认界面文字与密码框这类客观事实，不做“看起来像”的推断：
 * 登录页要求同时看到密码输入框和登录按钮，避免把设置里的“修改密码”误判成登录。
 */
internal object AgentScreenDiagnosis {
    const val STATE_NEEDS_HUMAN = "needs_human"
    const val STATE_NORMAL = "normal"

    const val REASON_PAYMENT = "payment"
    const val REASON_CAPTCHA = "captcha"
    const val REASON_LOGIN = "login"

    data class Facts(
        val texts: List<String>,
        val hasPasswordField: Boolean,
    )

    data class Verdict(
        val state: String,
        val reason: String = "",
        val evidence: String = "",
    ) {
        val needsHuman: Boolean get() = state == STATE_NEEDS_HUMAN

        fun toJson(): JSONObject = JSONObject()
            .put("state", state)
            .apply {
                if (reason.isNotBlank()) put("reason", reason)
                if (evidence.isNotBlank()) put("evidence", evidence)
            }
    }

    private val PAYMENT = listOf(
        "确认支付", "立即支付", "支付密码", "指纹支付", "面容支付", "免密支付",
        "输入密码完成支付", "付款码", "收银台",
        "confirm payment", "pay now", "payment password",
    )

    private val CAPTCHA = listOf(
        "拖动滑块", "滑动验证", "人机验证", "安全验证", "图形验证码", "短信验证码", "获取验证码",
        "captcha", "verify you are human", "slide to verify",
    )

    private val LOGIN_WORDS = listOf("登录", "登陆", "sign in", "log in", "login")

    fun classify(facts: Facts): Verdict {
        val joined = facts.texts.joinToString("\n").lowercase()
        PAYMENT.firstOrNull { it in joined }?.let {
            return Verdict(STATE_NEEDS_HUMAN, REASON_PAYMENT, it)
        }
        CAPTCHA.firstOrNull { it in joined }?.let {
            return Verdict(STATE_NEEDS_HUMAN, REASON_CAPTCHA, it)
        }
        if (facts.hasPasswordField) {
            LOGIN_WORDS.firstOrNull { it in joined }?.let {
                return Verdict(STATE_NEEDS_HUMAN, REASON_LOGIN, it)
            }
        }
        return Verdict(STATE_NORMAL)
    }

    fun humanNote(reason: String): String = when (reason) {
        REASON_PAYMENT -> "当前页涉及支付，必须由用户本人确认；不要代点支付或输入支付密码。"
        REASON_CAPTCHA -> "当前页是验证码/人机验证，必须由用户本人完成；不要尝试代过。"
        REASON_LOGIN -> "当前页是登录页，账号与密码必须由用户本人输入；不要代输。"
        else -> "当前页需要用户本人处理；不要代为操作。"
    }
}
