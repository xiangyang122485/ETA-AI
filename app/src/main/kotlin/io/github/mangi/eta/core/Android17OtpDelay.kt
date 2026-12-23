package io.github.mangi.eta.core

import android.os.Build

/**
 * 安卓 17 起，系统会把含动态密码的短信延迟约 3 小时才允许应用读取，通知内容还可能被延迟或脱敏
 * （官方行为变更，不分 targetSdk）。读验证码的工具因此要附一句"没读到不等于没收到"。
 *
 * 要不要附这句话是**档位判断**，全仓只在这里写一次：在 16 上带它就是撒谎——系统并没有延迟放行，
 * 却叫模型去解释一个不存在的限制；反过来在 17 上漏带，模型会把"系统还没放行"读成"没收到验证码"。
 * 这条判据两侧的差分由 `Android17DecisionDifferentialTest` 钉住（§八十九 数出的 5 处验证码提示都走这个口子）。
 */
internal object Android17OtpDelay {
    val applies: Boolean get() = Build.VERSION.SDK_INT >= 37
}
