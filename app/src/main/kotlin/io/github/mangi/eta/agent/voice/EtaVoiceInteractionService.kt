package io.github.mangi.eta.agent.voice

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import io.github.mangi.eta.core.AssistantContextFlags

class EtaVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        activeService = this
        if (invocationEffectSupported()) {
            setInvocationEffectEnabled(true)
        }
    }

    override fun onShutdown() {
        if (activeService === this) activeService = null
        super.onShutdown()
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        startActivity(
            Intent(this, EtaVoiceAssistActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun showEtaSession() {
        showSession(Bundle(), AssistantContextFlags.forSdk(Build.VERSION.SDK_INT))
    }

    companion object {
        @Volatile
        private var activeService: EtaVoiceInteractionService? = null

        internal fun requestSession(): Boolean {
            val service = activeService ?: return false
            service.showEtaSession()
            return true
        }
    }
}

class EtaVoiceAssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 导出的 ASSIST 入口可能被任意应用显式拉起；只接受系统/桌面/当前默认助手的调用，
        // 避免第三方应用借这里弹出语音面板并开麦。
        if (isTrustedAssistLaunch()) {
            if (!EtaVoiceInteractionService.requestSession()) {
                EtaAssistantOverlayService.show(this, null)
            }
        }
        finish()
    }

    private fun isTrustedAssistLaunch(): Boolean {
        if (EtaVoiceInteractionService.isActiveAssistant(this)) return true
        // getLaunchedFromPackage 是 API 34 才有的；33 上没有这个信息，只信默认助手判断。
        val launcher = if (android.os.Build.VERSION.SDK_INT >= 34) launchedFromPackage else null
        if (launcher == null) return false
        if (launcher == "android" || launcher == "com.android.systemui") return true
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homePackage = packageManager.resolveActivity(home, 0)?.activityInfo?.packageName
        return launcher == homePackage
    }
}

/** 当前系统设置里选中的语音助手是不是本应用。 */
internal fun EtaVoiceInteractionService.Companion.isActiveAssistant(context: android.content.Context): Boolean {
    val expected = android.content.ComponentName(context, EtaVoiceInteractionService::class.java)
    val current = android.provider.Settings.Secure.getString(
        context.contentResolver,
        // 公开 API 没有这个常量名，系统设置页写入的就是这个键。
        "voice_interaction_service",
    ) ?: return false
    return android.content.ComponentName.unflattenFromString(current) == expected
}

/**
 * 平台侧 `setInvocationEffectEnabled` 是 API 36.1 加的，而 36.1 只能靠 `SDK_INT_FULL` 判
 * （量纲是 3600000 那一族，见 HANDOFF §八十八）。这里按 §八十四 的口径收在 37：
 * 代价是 36.1 的机器少一次点亮，收益是不去读那条曾经静默吃掉整张审批通知的字段。
 * 单独抽出这个口子是为了让 36/37 差分能跑（§八十九 数的 6 处会翻面的判据之一），
 * 不是为了将来改成 36.1 判断——那样等于把 §八十四 的教训撤回来。
 */
internal fun invocationEffectSupported(): Boolean = Build.VERSION.SDK_INT >= 37
